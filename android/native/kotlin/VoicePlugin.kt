package com.ultron.mobile

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import app.tauri.PermissionState
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.util.Locale
import java.util.UUID

@InvokeArg
class ListenArgs {
    var lang: String? = null
}

@InvokeArg
class SpeakArgs {
    var text: String = ""
    var lang: String? = null
}

/**
 * Ultron's ears and mouth on Android.
 *
 * The Android WebView has no Web Speech API, so the HUD calls these commands
 * (through the Rust `ultronvoice` shim) instead:
 *   listen { lang }       -> { text }   one sentence; "" on silence / no match
 *   speak  { text, lang } -> {}         resolves when the utterance ends
 *   stop                  -> {}         cancels both
 *
 * Every pending call is always settled exactly once: on its result, on stop(),
 * on a watchdog timeout, or when the activity is destroyed. All state is only
 * touched on the main looper.
 */
@TauriPlugin(
    permissions = [
        Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone"),
    ],
)
class VoicePlugin(private val activity: Activity) : Plugin(activity) {
    private companion object {
        const val LISTEN_TIMEOUT_MS = 30_000L // recognizer went quiet without a callback
        const val TTS_INIT_TIMEOUT_MS = 10_000L
        const val TTS_RETRY_BASE_MS = 2_000L // after a failed init: 2 s, 4 s, 8 s ... up to 60 s
        const val TTS_RETRY_MAX_MS = 60_000L
        const val SPEAK_BASE_TIMEOUT_MS = 15_000L
        const val SPEAK_MS_PER_CHAR = 120L
        const val SPEAK_MAX_TIMEOUT_MS = 180_000L
        const val MAX_QUEUED_SPEAK = 32
        val RETRY_BACKOFF_MS = longArrayOf(300L, 700L, 1_500L)
    }

    private enum class TtsState { INITIALIZING, READY, FAILED }

    private val main = Handler(Looper.getMainLooper())
    private var destroyed = false

    // ------------------------------------------------------------ listen state
    private var recognizer: SpeechRecognizer? = null
    private var pendingListen: Invoke? = null
    private var listenLang: String? = null
    private var listenSession = 0 // bumps on every start / cancel; stale callbacks are ignored
    private var retries = 0
    private var listenTimeout: Runnable? = null

    // --------------------------------------------------------------- tts state
    private var tts: TextToSpeech? = null
    private var ttsState = TtsState.INITIALIZING
    private val ttsWaiting = mutableListOf<Pair<Invoke, SpeakArgs>>()
    private val pendingSpeak = mutableMapOf<String, Invoke>()
    private val speakTimeouts = mutableMapOf<String, Runnable>()
    private var ttsGeneration = 0 // identifies the current engine; callbacks from older ones are ignored
    private var ttsInitTimeout: Runnable? = null
    private var ttsFailures = 0
    private var ttsRetryAt = 0L // SystemClock.elapsedRealtime() before which no re-init is attempted

    override fun load(webView: WebView) {
        super.load(webView)
        main.post { initTts() }
    }

    /**
     * Create the TTS engine. Main thread. Only one engine ever exists: any
     * previous one is shut down first, and an init already in flight is not
     * duplicated.
     */
    private fun initTts() {
        if (destroyed || (ttsState == TtsState.INITIALIZING && tts != null)) return
        releaseTts()
        val gen = ++ttsGeneration
        ttsState = TtsState.INITIALIZING
        val timeout = Runnable { onTtsInit(gen, TextToSpeech.ERROR) }
        ttsInitTimeout = timeout
        main.postDelayed(timeout, TTS_INIT_TIMEOUT_MS)
        val engine = try {
            TextToSpeech(activity) { status -> main.post { onTtsInit(gen, status) } }
        } catch (e: RuntimeException) {
            null
        }
        if (engine == null) {
            onTtsInit(gen, TextToSpeech.ERROR)
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finishSpeak(utteranceId)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finishSpeak(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = finishSpeak(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finishSpeak(utteranceId)
        })
        tts = engine
    }

    /** Main thread. Settles every speak call that waited for the engine. */
    private fun onTtsInit(gen: Int, status: Int) {
        // A stale engine, or a late callback after the init timeout already failed it.
        if (gen != ttsGeneration || ttsState != TtsState.INITIALIZING) return
        ttsInitTimeout?.let { main.removeCallbacks(it) }
        ttsInitTimeout = null
        if (status == TextToSpeech.SUCCESS && !destroyed && tts != null) {
            ttsState = TtsState.READY
            ttsFailures = 0
        } else {
            failTts()
        }
        val queued = ttsWaiting.toList()
        ttsWaiting.clear()
        queued.forEach { (invoke, args) -> say(invoke, args) }
    }

    /**
     * The engine failed to start or broke mid-session. Release it and allow a
     * new attempt on a later speak() after a growing backoff, so a missing or
     * crashed engine (for example one installed or updated later) can recover
     * without a restart, and without a retry loop running in the background.
     */
    private fun failTts() {
        releaseTts()
        ttsState = TtsState.FAILED
        ttsFailures++
        val backoff = (TTS_RETRY_BASE_MS shl (ttsFailures - 1).coerceIn(0, 5)).coerceAtMost(TTS_RETRY_MAX_MS)
        ttsRetryAt = SystemClock.elapsedRealtime() + backoff
    }

    /** Main thread. Shuts the current engine down and settles its utterances. */
    private fun releaseTts() {
        ttsInitTimeout?.let { main.removeCallbacks(it) }
        ttsInitTimeout = null
        pendingSpeak.keys.toList().forEach { settleSpeak(it) }
        tts?.let {
            it.stop()
            it.shutdown()
        }
        tts = null
    }

    // ------------------------------------------------------------------ listen

    @Command
    fun listen(invoke: Invoke) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", invoke, "micPermission")
            return
        }
        main.post { beginListen(invoke) }
    }

    @PermissionCallback
    private fun micPermission(invoke: Invoke) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) {
            main.post { beginListen(invoke) }
        } else {
            invoke.reject("Microphone permission was denied. Allow it in Android Settings > Apps > Ultron.")
        }
    }

    private fun beginListen(invoke: Invoke) {
        if (destroyed) return invoke.reject("Ultron is closing.")
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            return invoke.reject("No speech recognizer on this phone. Install or enable Google speech services.")
        }
        // One sentence at a time: a newer listen settles the older one.
        finishListen("", null)
        pendingListen = invoke
        listenLang = invoke.parseArgs(ListenArgs::class.java).lang?.takeIf { it.isNotBlank() }
        retries = 0
        startRecognizer()
    }

    private fun startRecognizer() {
        if (pendingListen == null || destroyed) return
        // Cancel whatever is still running first, or the recognizer answers BUSY / CLIENT.
        recognizer?.cancel()
        val session = ++listenSession
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }
        rec.setRecognitionListener(Listener(session))
        armListenTimeout(session)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
            listenLang?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
        }
        try {
            rec.startListening(intent)
        } catch (e: RuntimeException) {
            retryOrFail(session, recreate = true, "Speech recognizer failed to start: ${e.message}")
        }
    }

    private fun armListenTimeout(session: Int) {
        listenTimeout?.let { main.removeCallbacks(it) }
        val r = Runnable {
            if (session == listenSession) {
                recognizer?.cancel()
                finishListen("", null)
            }
        }
        listenTimeout = r
        main.postDelayed(r, LISTEN_TIMEOUT_MS)
    }

    /**
     * A transient recognizer failure (busy, client glitch, service dropped):
     * try again after a short, growing pause instead of letting the HUD spin
     * in a tight listen loop. After the last retry the call fails, which turns
     * the mic off in the HUD.
     */
    private fun retryOrFail(session: Int, recreate: Boolean, failure: String) {
        if (session != listenSession || pendingListen == null) return
        listenTimeout?.let { main.removeCallbacks(it) }
        if (recreate) {
            recognizer?.destroy()
            recognizer = null
        }
        if (retries >= RETRY_BACKOFF_MS.size) {
            finishListen(null, failure)
            return
        }
        val delay = RETRY_BACKOFF_MS[retries++]
        main.postDelayed({ if (session == listenSession) startRecognizer() }, delay)
    }

    private inner class Listener(private val session: Int) : RecognitionListener {
        private fun current() = session == listenSession && pendingListen != null

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onResults(results: Bundle?) {
            if (!current()) return
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            finishListen(text, null)
        }

        override fun onError(error: Int) {
            if (!current()) return
            when (error) {
                // Silence and "didn't catch that" are normal: the HUD just listens again.
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finishListen("", null)
                SpeechRecognizer.ERROR_CLIENT ->
                    retryOrFail(session, recreate = false, "Speech recognizer keeps failing (client error).")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                    retryOrFail(session, recreate = true, "Speech recognizer is busy (error $error). Try again shortly.")
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    finishListen(null, "Microphone permission is missing.")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    finishListen(null, "Speech recognition needs a network connection (or an offline language pack).")
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    finishListen(null, "This language is not available for speech recognition on this phone.")
                else -> finishListen(null, "Speech recognizer error $error")
            }
        }
    }

    /** Settle the pending listen (if any). Main thread. */
    private fun finishListen(text: String?, error: String?) {
        listenTimeout?.let { main.removeCallbacks(it) }
        listenTimeout = null
        listenSession++ // anything still in flight for the old call is now stale
        val invoke = pendingListen ?: return
        pendingListen = null
        if (error != null) {
            invoke.reject(error)
        } else {
            val ret = JSObject()
            ret.put("text", text.orEmpty())
            invoke.resolve(ret)
        }
    }

    // ------------------------------------------------------------------- speak

    @Command
    fun speak(invoke: Invoke) {
        val args = invoke.parseArgs(SpeakArgs::class.java)
        if (args.text.isBlank()) return invoke.resolve()
        main.post {
            when {
                destroyed -> invoke.resolve()
                ttsWaiting.size >= MAX_QUEUED_SPEAK -> say(invoke, args) // rejects unless READY
                ttsState == TtsState.INITIALIZING -> ttsWaiting.add(invoke to args)
                ttsState == TtsState.FAILED && SystemClock.elapsedRealtime() >= ttsRetryAt -> {
                    ttsWaiting.add(invoke to args)
                    initTts() // recovery attempt; settles the queue either way
                }
                else -> say(invoke, args)
            }
        }
    }

    /** Main thread. */
    private fun say(invoke: Invoke, args: SpeakArgs) {
        val engine = tts
        if (ttsState != TtsState.READY || engine == null) {
            invoke.reject("Text-to-speech is not available. Check Android Settings > Text-to-speech output.")
            return
        }
        args.lang?.takeIf { it.isNotBlank() }?.let {
            val locale = Locale.forLanguageTag(it)
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) engine.language = locale
        }
        val id = UUID.randomUUID().toString()
        pendingSpeak[id] = invoke
        // Some engines never report onDone: resolve anyway after a generous,
        // length-based limit so the HUD always gets back to listening.
        val limit = (SPEAK_BASE_TIMEOUT_MS + SPEAK_MS_PER_CHAR * args.text.length).coerceAtMost(SPEAK_MAX_TIMEOUT_MS)
        val watchdog = Runnable { settleSpeak(id) }
        speakTimeouts[id] = watchdog
        main.postDelayed(watchdog, limit)
        if (engine.speak(args.text, TextToSpeech.QUEUE_ADD, null, id) == TextToSpeech.ERROR) {
            // The engine died (e.g. its service was killed or updated): drop it
            // so a later speak() re-creates it after the backoff.
            settleSpeak(id)
            failTts()
        }
    }

    private fun finishSpeak(id: String?) {
        if (id != null) main.post { settleSpeak(id) }
    }

    /** Main thread. Resolves one utterance exactly once. */
    private fun settleSpeak(id: String) {
        speakTimeouts.remove(id)?.let { main.removeCallbacks(it) }
        pendingSpeak.remove(id)?.resolve()
    }

    // -------------------------------------------------------------------- stop

    @Command
    fun stop(invoke: Invoke) {
        main.post {
            stopAll()
            invoke.resolve()
        }
    }

    /** Main thread. Cancels everything and settles every pending call. */
    private fun stopAll() {
        recognizer?.cancel()
        finishListen("", null)
        tts?.stop()
        val queued = ttsWaiting.map { it.first }
        ttsWaiting.clear()
        queued.forEach { it.resolve() }
        pendingSpeak.keys.toList().forEach { settleSpeak(it) }
    }

    // --------------------------------------------------------------- lifecycle

    /**
     * Tauri 2.12: PluginManager.onDestroy -> Plugin.triggerOnDestroy calls
     * onDestroy(activity) (and the deprecated no-arg onDestroy) on the main
     * thread, so release everything synchronously here.
     */
    override fun onDestroy(activity: AppCompatActivity) {
        destroyed = true
        stopAll()
        main.removeCallbacksAndMessages(null) // pending retries, watchdogs, init timeout
        recognizer?.destroy()
        recognizer = null
        ttsGeneration++ // invalidate any init callback still in flight
        releaseTts()
        ttsState = TtsState.FAILED
        super.onDestroy(activity)
    }
}
