package com.ultron.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * State shared, in this process, between the wake service, the HUD plugin and
 * the accessibility service. Main thread only.
 */
object WakeBus {
    const val PREFS = "ultron_wake"
    const val KEY_ENABLED = "enabled"
    const val KEY_PENDING = "pending_command"
    const val KEY_PENDING_AT = "pending_at"
    const val PENDING_TTL_MS = 120_000L

    /** Is the Ultron activity on screen? (The wake service pauses while it is.) */
    var appForeground = false
        set(value) {
            field = value
            foregroundListener?.invoke(value)
        }
    var foregroundListener: ((Boolean) -> Unit)? = null

    var state = "off" // off | starting | listening | paused | backoff | error
    var detail = ""
    var onDevice = false

    /** The HUD plugin forwards these to the web page as "wake" events. */
    var eventListener: ((Map<String, Any?>) -> Unit)? = null

    fun publish(state: String, detail: String = "") {
        this.state = state
        this.detail = detail
        eventListener?.invoke(mapOf("type" to "state", "state" to state, "detail" to detail))
    }

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Opt-in "Ultron" wake phrase while other apps are in use.
 *
 * A microphone foreground service: Android shows its notification for as long
 * as it runs, with a Stop action. It is only started from the user's switch in
 * the app (Android 14+ forbids starting a microphone service from the
 * background) and never restarts itself. When the phrase is heard it posts a
 * notification the user taps to talk; it does not open the app by itself.
 * The conversation, and the user's API key, stay in the app.
 */
class WakeService : Service() {
    companion object {
        const val ACTION_START = "com.ultron.mobile.wake.START"
        const val ACTION_STOP = "com.ultron.mobile.wake.STOP"
        const val EXTRA_FROM_WAKE = "com.ultron.mobile.FROM_WAKE"
        private const val CH_LISTENING = "ultron_listening"
        private const val CH_WAKE = "ultron_wake"
        private const val NOTIF_LISTENING = 4101
        private const val NOTIF_WAKE = 4102
        private const val MAX_HARD_ERRORS = 12
        private const val WAKE_COOLDOWN_MS = 5_000L

        // Fuzzy list of how speech-to-text tends to hear "Ultron" (same as the HUD).
        private val WAKE = Regex("""\b(ultron|ultrons|ultran|altron|alltron|all tron|ul tron|ultra on)\b[,.!?]?\s*""", RegexOption.IGNORE_CASE)
        private val GET_UP = Regex("""^(get up|wake up)[,.!?]?\s*""", RegexOption.IGNORE_CASE)

        var running = false
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, WakeService::class.java).setAction(ACTION_START))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WakeService::class.java))
        }

        /** The words after the wake phrase, or null if it was not said. "" means just "Ultron". */
        fun commandAfterWake(text: String): String? {
            val m = WAKE.find(text) ?: return null
            return text.substring(m.range.last + 1).replace(GET_UP, "").trim()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var useOnDevice = true
    private var session = 0
    private var hardErrors = 0
    private var lastWakeAt = 0L
    private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The notification's Stop button: the user turned it off.
            WakeBus.prefs(this).edit().putBoolean(WakeBus.KEY_ENABLED, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        createChannels()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // The microphone type exists from Android 11; before that no type is needed.
                startForeground(NOTIF_LISTENING, listeningNotification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_LISTENING, listeningNotification("Starting…"))
            }
        } catch (e: RuntimeException) {
            // SecurityException (no mic permission) or ForegroundServiceStartNotAllowedException
            // (started while Ultron was in the background): don't try to get around it.
            WakeBus.publish("error", "Android did not allow background listening: ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            stopped = false
            WakeBus.foregroundListener = { fg -> main.post { onAppForeground(fg) } }
            onAppForeground(WakeBus.appForeground)
        }
        return START_NOT_STICKY // never restarted by the system from the background
    }

    override fun onDestroy() {
        stopped = true
        running = false
        main.removeCallbacksAndMessages(null)
        session++
        recognizer?.destroy()
        recognizer = null
        WakeBus.foregroundListener = null
        if (WakeBus.state != "error") WakeBus.publish("off")
        super.onDestroy()
    }

    // ------------------------------------------------------------ listening

    private fun onAppForeground(fg: Boolean) {
        if (stopped) return
        if (fg) {
            // The HUD has its own microphone while it is open.
            cancelRecognizer()
            setState("paused", "Paused while Ultron is open")
        } else {
            hardErrors = 0
            scheduleListen(500)
        }
    }

    private fun scheduleListen(delayMs: Long) {
        if (stopped) return
        val s = ++session
        main.postDelayed({ if (s == session) listen() }, delayMs)
    }

    private fun idleGap(): Long {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (pm.isPowerSaveMode) 2_000L else 400L
    }

    private fun inCall(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun listen() {
        if (stopped || WakeBus.appForeground) return
        if (inCall()) {
            setState("paused", "Paused during a call")
            scheduleListen(5_000)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            fail("No speech recognizer on this phone. Install or enable Google speech services.")
            return
        }
        val s = ++session
        val rec = recognizer ?: createRecognizer().also { recognizer = it }
        rec.setRecognitionListener(Listener(s))
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        try {
            rec.startListening(intent)
            setState("listening", if (WakeBus.onDevice) "Listening for “Ultron” (on-device)" else "Listening for “Ultron”")
        } catch (e: RuntimeException) {
            softError(recreate = true, "recognizer failed to start")
        }
    }

    private fun createRecognizer(): SpeechRecognizer {
        // On-device recognition keeps audio on the phone and uses less battery.
        if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        ) {
            WakeBus.onDevice = true
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        }
        WakeBus.onDevice = false
        return SpeechRecognizer.createSpeechRecognizer(this)
    }

    private fun cancelRecognizer() {
        session++
        main.removeCallbacksAndMessages(null)
        recognizer?.cancel()
    }

    private inner class Listener(private val s: Int) : RecognitionListener {
        private fun current() = s == session && !stopped

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onResults(results: Bundle?) {
            if (!current()) return
            hardErrors = 0
            val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val command = heard.firstNotNullOfOrNull { commandAfterWake(it) }
            if (command != null) onWake(command)
            scheduleListen(idleGap())
        }

        override fun onError(error: Int) {
            if (!current()) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    hardErrors = 0
                    scheduleListen(idleGap())
                }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    if (WakeBus.onDevice) {
                        useOnDevice = false // fall back to the standard recognizer
                        softError(recreate = true, "on-device language unavailable")
                    } else {
                        fail("This language is not available for speech recognition on this phone.")
                    }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    fail("Microphone permission was removed. Allow it in Android Settings > Apps > Ultron.")
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> softError(recreate = false, "waiting for network")
                else -> softError(recreate = true, "recognizer error $error")
            }
        }
    }

    /** Transient failure: back off (1 s, 2 s, 4 s ... 60 s) and try again; give up after many. */
    private fun softError(recreate: Boolean, why: String) {
        hardErrors++
        if (hardErrors > MAX_HARD_ERRORS) {
            fail("Stopped after repeated recognizer errors ($why).")
            return
        }
        if (recreate) {
            recognizer?.destroy()
            recognizer = null
        }
        val delay = (1_000L shl (hardErrors - 1).coerceIn(0, 6)).coerceAtMost(60_000L)
        setState("backoff", "Retrying in ${delay / 1000}s ($why)")
        scheduleListen(delay)
    }

    private fun fail(why: String) {
        WakeBus.publish("error", why)
        WakeBus.prefs(this).edit().putBoolean(WakeBus.KEY_ENABLED, false).apply()
        NotificationManagerCompat.from(this).let { nm ->
            if (nm.areNotificationsEnabled()) {
                nm.notify(NOTIF_WAKE, simpleNotification(CH_WAKE, "Ultron stopped listening", why, openAppIntent(false)))
            }
        }
        stopSelf()
    }

    private fun setState(state: String, detail: String) {
        WakeBus.publish(state, detail)
        if (running) {
            NotificationManagerCompat.from(this).let { nm ->
                if (nm.areNotificationsEnabled()) nm.notify(NOTIF_LISTENING, listeningNotification(detail))
            }
        }
    }

    // ------------------------------------------------------------- wake

    private fun onWake(command: String) {
        val now = System.currentTimeMillis()
        if (now - lastWakeAt < WAKE_COOLDOWN_MS) return
        lastWakeAt = now
        WakeBus.prefs(this).edit()
            .putString(WakeBus.KEY_PENDING, command)
            .putLong(WakeBus.KEY_PENDING_AT, now)
            .apply()
        WakeBus.eventListener?.invoke(mapOf("type" to "wake", "command" to command))
        val nm = NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) return
        val text = if (command.isEmpty()) "Tap to talk" else "“$command” — tap to answer"
        val n = NotificationCompat.Builder(this, CH_WAKE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ultron is ready")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setTimeoutAfter(WakeBus.PENDING_TTL_MS)
            .setContentIntent(openAppIntent(true))
            // On the lock screen show that Ultron heard you, not what you said.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(simpleNotification(CH_WAKE, "Ultron is ready", "Unlock and tap to talk", openAppIntent(true)))
            .build()
        nm.notify(NOTIF_WAKE, n)
    }

    // ------------------------------------------------------ notifications

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_LISTENING, "Background listening", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Ultron listens for its wake phrase"
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_WAKE, "Wake phrase heard", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Tap to talk to Ultron after saying “Ultron”"
            },
        )
    }

    private fun openAppIntent(fromWake: Boolean): PendingIntent {
        val launch = (packageManager.getLaunchIntentForPackage(packageName) ?: Intent()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_FROM_WAKE, fromWake)
        }
        return PendingIntent.getActivity(
            this,
            if (fromWake) 1 else 0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun listeningNotification(detail: String): Notification {
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, WakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CH_LISTENING)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ultron is listening for its name")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent(false))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop listening", stop)
            .build()
    }

    private fun simpleNotification(channel: String, title: String, text: String, tap: PendingIntent): Notification =
        NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
}
