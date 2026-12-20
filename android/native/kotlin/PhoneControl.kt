package com.ultron.mobile

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import java.util.UUID

/**
 * What Ultron may do on the phone, and the rules around it. Enforced here in
 * native code, not only in the UI:
 *
 * - Nothing happens while a banking, payment, wallet, trading or other
 *   financial app is in the foreground, and Ultron never opens or acts on one.
 * - Every action is requested first and performed only with its one-time,
 *   short-lived confirmation token. Calls and messages are always sensitive.
 * - Calls and messages only open the dialer / composer with the fields filled
 *   in: the user still presses Call or Send. Ultron holds no CALL_PHONE or
 *   SEND_SMS permission. Settings are only opened, never changed.
 * - The accessibility service is opt-in (Android Settings > Accessibility),
 *   cannot read screen content, and only sees which app is in front plus the
 *   back / home / recents / notifications buttons.
 * - Emergency stop: turns off background listening and the accessibility
 *   service and drops every pending request.
 */
object ActionPolicy {
    private const val TOKEN_TTL_MS = 60_000L

    /** Known financial apps (banks, UPI, wallets, brokers, crypto). */
    val FINANCIAL_PACKAGES = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
        "com.google.android.apps.walletnfcrel", // Google Wallet
        "com.samsung.android.spay", // Samsung Wallet / Pay
        "com.samsung.android.samsungpay.gear",
        "com.phonepe.app",
        "net.one97.paytm",
        "in.org.npci.upiapp", // BHIM
        "in.amazon.mShop.android.shopping", // Amazon Pay lives inside the shopping app
        "com.mobikwik_new",
        "com.freecharge.android",
        "com.whatsapp.payments",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.revolut.revolut",
        "com.transferwise.android",
        "com.sbi.lotusintouch", // SBI YONO
        "com.sbi.SBIFreedomPlus",
        "com.csam.icici.bank.imobile",
        "com.snapwork.hdfc",
        "com.axis.mobile",
        "com.msf.kbank.mobile", // Kotak
        "com.zerodha.kite3",
        "com.nextbillion.groww",
        "com.upstox.pro",
        "com.coinbase.android",
        "com.binance.dev",
        "piuk.blockchain.android",
    )

    /** Package-name words that mark a financial app even if it is not listed. */
    private val FINANCIAL_WORDS = Regex(
        """(^|[._])(bank|banking|pay|payment|payments|wallet|upi|finance|fintech|invest|trading|trade|broker|stock|loan|credit|card|crypto|coin|money|cash)s?([._]|$)""",
        RegexOption.IGNORE_CASE,
    )

    fun isFinancial(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg in FINANCIAL_PACKAGES || FINANCIAL_WORDS.containsMatchIn(pkg)
    }

    /** Package of the app in front, as last seen by the accessibility service. */
    @Volatile var foregroundPackage: String? = null

    enum class Kind(val sensitive: Boolean, val needsAccessibility: Boolean) {
        HOME(false, true),
        BACK(false, true),
        RECENTS(false, true),
        NOTIFICATIONS(false, true),
        OPEN_APP(false, false),
        DIAL(true, false),
        MESSAGE(true, false),
        OPEN_SETTINGS(true, false),
    }

    data class Request(val kind: Kind, val target: String, val text: String, val summary: String, val expires: Long)

    private val pending = mutableMapOf<String, Request>()

    sealed class Outcome {
        data class Ok(val message: String) : Outcome()
        data class Refused(val reason: String) : Outcome()
    }

    /** Validate a request and issue a one-time confirmation token. */
    fun request(kind: Kind, target: String, text: String): Pair<String, Request> {
        refuseReason(kind, target, text)?.let { throw IllegalArgumentException(it) }
        val summary = when (kind) {
            Kind.HOME -> "Go to the home screen"
            Kind.BACK -> "Press Back"
            Kind.RECENTS -> "Show recent apps"
            Kind.NOTIFICATIONS -> "Open the notification shade"
            Kind.OPEN_APP -> "Open $target"
            Kind.DIAL -> "Open the dialer with $target (you press Call)"
            Kind.MESSAGE -> "Open a message to $target (you press Send): “${text.take(80)}”"
            Kind.OPEN_SETTINGS -> "Open Android Settings (nothing is changed)"
        }
        prune()
        val token = UUID.randomUUID().toString()
        val req = Request(kind, target, text, summary, System.currentTimeMillis() + TOKEN_TTL_MS)
        pending[token] = req
        return token to req
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        pending.entries.removeAll { it.value.expires < now }
    }

    private fun refuseReason(kind: Kind, target: String, text: String): String? {
        if (isFinancial(foregroundPackage)) return "A financial app is open. Ultron does not act while banking or payment apps are in use."
        if (kind == Kind.OPEN_APP && isFinancial(target)) return "Ultron does not open banking, payment or other financial apps."
        if (kind == Kind.DIAL || kind == Kind.MESSAGE) {
            if (!Regex("""^\+?[0-9 ()\-]{3,20}$""").matches(target)) return "That does not look like a phone number."
        }
        if (kind == Kind.MESSAGE && Regex("""\b(otp|one[- ]time password|cvv|pin|password|upi)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text))
            return "Ultron does not send codes, PINs or passwords."
        if (kind.needsAccessibility && UltronAccessibilityService.instance == null)
            return "Turn on Ultron in Android Settings > Accessibility first."
        return null
    }

    /** Perform a confirmed request. Sensitive actions need confirmed = true. */
    fun perform(ctx: Context, token: String, confirmed: Boolean): Outcome {
        prune()
        val req = pending.remove(token) ?: return Outcome.Refused("That request expired or was already used. Ask again.")
        if (req.kind.sensitive && !confirmed) return Outcome.Refused("Not confirmed.")
        // The front app may have changed since the request.
        refuseReason(req.kind, req.target, req.text)?.let { return Outcome.Refused(it) }
        return try {
            when (req.kind) {
                Kind.HOME -> global(AccessibilityService.GLOBAL_ACTION_HOME)
                Kind.BACK -> global(AccessibilityService.GLOBAL_ACTION_BACK)
                Kind.RECENTS -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
                Kind.NOTIFICATIONS -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                Kind.OPEN_APP -> {
                    val launch = ctx.packageManager.getLaunchIntentForPackage(req.target)
                        ?: return Outcome.Refused("${req.target} is not installed.")
                    ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Outcome.Ok(req.summary)
                }
                Kind.DIAL -> {
                    ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(req.target))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Outcome.Ok(req.summary)
                }
                Kind.MESSAGE -> {
                    val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(req.target)))
                        .putExtra("sms_body", req.text)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                    Outcome.Ok(req.summary)
                }
                Kind.OPEN_SETTINGS -> {
                    ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Outcome.Ok(req.summary)
                }
            }
        } catch (e: RuntimeException) {
            Outcome.Refused("Android could not do that: ${e.javaClass.simpleName}")
        }
    }

    private fun global(action: Int): Outcome {
        val svc = UltronAccessibilityService.instance ?: return Outcome.Refused("The accessibility service is off.")
        return if (svc.performGlobalAction(action)) Outcome.Ok("Done") else Outcome.Refused("Android refused the action.")
    }

    /** Emergency stop: everything off, every pending request dropped. */
    fun emergencyStop(ctx: Context) {
        pending.clear()
        WakeBus.prefs(ctx).edit().putBoolean(WakeBus.KEY_ENABLED, false).apply()
        WakeService.stop(ctx)
        UltronAccessibilityService.instance?.let { svc ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) svc.disableSelf()
        }
    }

    fun pendingCount(): Int {
        prune()
        return pending.size
    }
}

/**
 * Opt-in accessibility service. Configured (res/xml/ultron_accessibility.xml)
 * to receive only window-change events and to NOT retrieve window content: it
 * learns which app is in front (to keep Ultron away from financial apps) and
 * can press back / home / recents / notifications when the user confirms.
 */
class UltronAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: UltronAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { ActionPolicy.foregroundPackage = it }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        ActionPolicy.foregroundPackage = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}
