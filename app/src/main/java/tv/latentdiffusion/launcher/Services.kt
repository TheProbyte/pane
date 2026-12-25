package tv.latentdiffusion.launcher

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.accessibility.AccessibilityEvent

/**
 * Lets the launcher lock the screen (double-tap) and pull down notifications.
 * Turned on by you in Settings → Accessibility → Bloom.
 */
class LockService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        @Volatile var instance: LockService? = null

        fun lock(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) ?: false
        fun notifications(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) ?: false

        fun isEnabled(ctx: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = ComponentName(ctx, LockService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}

/** Lets the launcher read what's playing, and which apps have something waiting ([Dots]) (Settings → Notification access). */
class MediaListener : NotificationListenerService() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    // Notifications come in bursts: looked at once, a moment after the last.
    private val look = Runnable {
        val now = HashSet<String>()
        try {
            val ranks = currentRanking
            for (n in activeNotifications.orEmpty()) if (Dots.counts(n, ranks)) now.add(Dots.keyOf(n))
        } catch (e: Exception) { }
        Dots.set(now)
    }

    private fun soon() {
        main.removeCallbacks(look)
        main.postDelayed(look, 180L)
    }

    override fun onListenerConnected() = soon()
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification?) = soon()
    override fun onNotificationRemoved(sbn: android.service.notification.StatusBarNotification?) = soon()
    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) = soon()
    override fun onListenerDisconnected() {
        main.removeCallbacks(look)
        Dots.set(emptySet())
    }
}

object SystemUi {
    /** Pulls down the notification shade. Tries the status bar directly, then the accessibility service. */
    fun expandNotifications(ctx: Context): Boolean {
        // The accessibility action is the reliable one; the status-bar call is often silently ignored.
        if (LockService.notifications()) return true
        try {
            val sb = ctx.getSystemService("statusbar")
            val m = Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel")
            m.invoke(sb)
            return true
        } catch (e: Throwable) {
            // fall through
        }
        return LockService.notifications()
    }
}

/**
 * The calculator in search. Plain math (+ − × ÷ ^ √, brackets, 17,000, 17k) and everyday phrasing:
 * "25 percent of 17000", "17000 + 15%", "20% off 80", "18% tip on 54.30", "25 is what percent of 200",
 * "percent change from 50 to 75", "12 squared", "square root of 81", "what's 40 divided by 3".
 * Returns null when it isn't math.
 */
object Calc {
    /** [text] is what search shows; [copy] is the bare number a tap copies. */
    class Answer(val text: String, val copy: String)

    private const val N = "(-?(?:\\d+(?:\\.\\d+)?|\\.\\d+))"
    private const val PCT = "(?:%|percent|percentage)"

    fun answer(input: String): Answer? {
        val q = tidy(input) ?: return null
        fun m(p: String) = Regex(p).find(q)
        fun d(r: MatchResult, k: Int) = r.groupValues[k].toDouble()

        // How much of: "25 is what percent of 200", "what percent is 25 of 200", "25 out of 200 as a percent".
        (m("^$N is what ?$PCT of $N$") ?: m("^what ?$PCT (?:is )?$N (?:of|out of) $N$")
            ?: m("^$N ?(?:of|out of|/) ?$N (?:as an?|as|in) $PCT$"))?.let { r ->
            val a = d(r, 1); val b = d(r, 2)
            if (b == 0.0) return null
            val p = a / b * 100
            return Answer("${pretty(a)} is ${pretty(p)}% of ${pretty(b)}", format(p))
        }
        m("^what ?$PCT of $N is $N$")?.let { r ->
            val b = d(r, 1); val a = d(r, 2)
            if (b == 0.0) return null
            val p = a / b * 100
            return Answer("${pretty(a)} is ${pretty(p)}% of ${pretty(b)}", format(p))
        }
        // Change: "percent change from 50 to 75", "50 to 75 percent change".
        (m("^$PCT (?:change|increase|decrease|difference) (?:from )?$N to $N$") ?: m("^(?:from )?$N to $N (?:in )?$PCT(?: change)?$"))?.let { r ->
            val a = d(r, 1); val b = d(r, 2)
            if (a == 0.0) return null
            val p = (b - a) / a * 100
            val sign = if (p > 0) "+" else if (p < 0) "\u2212" else ""
            return Answer("${pretty(a)} \u2192 ${pretty(b)} is $sign${pretty(kotlin.math.abs(p))}%", format(p))
        }
        // Tip: "18% tip on 54.30", "tip 20% on 80".
        (m("^$N ?$PCT tip (?:on |for |of )?$N$") ?: m("^tip (?:of )?$N ?$PCT (?:on |for |of )?$N$"))?.let { r ->
            val rate = d(r, 1); val bill = d(r, 2)
            val tip = bill * rate / 100
            return Answer("Tip ${money(tip)} \u00b7 total ${money(bill + tip)}", String.format(java.util.Locale.US, "%.2f", tip))
        }
        // Discount: "20% off 80".
        m("^$N ?$PCT off (?:of )?$N$")?.let { r ->
            val rate = d(r, 1); val price = d(r, 2)
            val left = price * (1 - rate / 100)
            return Answer("${pretty(rate)}% off ${pretty(price)} = ${pretty(left)} (saves ${pretty(price - left)})", format(left))
        }
        // "25 percent of 17000".
        m("^$N ?$PCT of $N$")?.let { r ->
            val a = d(r, 1); val b = d(r, 2)
            val v = a / 100 * b
            return Answer("${pretty(a)}% of ${pretty(b)} = ${pretty(v)}", format(v))
        }
        val v = eval(q) ?: return null
        return Answer("= ${pretty(v)}", format(v))
    }

    /** Lower case, no "what is …?", no thousands commas or currency signs, 17k → 17000. */
    private fun tidy(input: String): String? {
        var s = input.lowercase(java.util.Locale.US).trim()
        for (p in listOf("what is ", "what's ", "whats ", "how much is ", "calculate ", "calc ", "solve ", "=")) {
            if (s.startsWith(p)) s = s.removePrefix(p).trim()
        }
        s = s.trimEnd('?', '=', ' ')
        s = s.replace(Regex("[$\u20ac\u00a3]"), "")
        s = s.replace(Regex("(?<=\\d),(?=\\d{3}\\b)"), "")
        s = s.replace(Regex("(\\d+(?:\\.\\d+)?)k\\b")) { format(it.groupValues[1].toDouble() * 1000) }
        s = s.replace("per cent", "percent").replace(Regex("\\bpct\\b"), "percent")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s.ifEmpty { null }
    }

    /** Plain math, after turning words into symbols. */
    fun eval(input: String): Double? {
        var s = tidy(input) ?: return null
        for ((w, sym) in listOf(
            "to the power of" to "^", "raised to" to "^", "multiplied by" to "*", "divided by" to "/",
            "square root of" to "\u221a", "sqrt" to "\u221a", "squared" to "^2", "cubed" to "^3",
            "times" to "*", "plus" to "+", "minus" to "-", "over" to "/", "mod" to "%", "percent" to "%",
        )) s = s.replace(w, sym)
        s = s.replace(Regex("%\\s*of\\s*"), "%*")
        s = s.replace('\u00d7', '*').replace('x', '*').replace('\u00f7', '/').replace(" ", "")
        if (s.isEmpty() || s.none { it in "+-*/%^\u221a" } || s.any { it !in "0123456789.+-*/%^()\u221a" }) return null
        return try {
            val p = Parser(s)
            val v = p.expr().x
            if (p.i != s.length || v.isNaN() || v.isInfinite()) null else v
        } catch (e: Exception) {
            null
        }
    }

    fun format(v: Double): String =
        if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')

    /** 4250 → "4,250", 1234.5678 → "1,234.57", 0.1 + 0.2 → "0.3". */
    fun pretty(v: Double): String = java.text.NumberFormat.getNumberInstance(java.util.Locale.US).apply {
        maximumFractionDigits = if (kotlin.math.abs(v) >= 1000) 2 else 6
    }.format(v)

    private fun money(v: Double): String = java.text.NumberFormat.getNumberInstance(java.util.Locale.US).apply {
        minimumFractionDigits = 2; maximumFractionDigits = 2
    }.format(v)

    /** A value, and whether it was written as a percent ("15%"), which changes what + and − do with it. */
    private class V(val x: Double, val pct: Boolean = false)

    private class Parser(val s: String) {
        var i = 0
        fun expr(): V {
            var v = term()
            while (i < s.length && (s[i] == '+' || s[i] == '-')) {
                val op = s[i++]
                val r = term()
                // Like a calculator: "17000 + 15%" adds 15% of 17000.
                val rx = if (r.pct && !v.pct) v.x * r.x else r.x
                v = V(if (op == '+') v.x + rx else v.x - rx)
            }
            return v
        }
        fun term(): V {
            var v = power()
            while (i < s.length && (s[i] == '*' || s[i] == '/' || s[i] == '%')) {
                val op = s[i++]
                val r = power()
                v = V(when (op) { '*' -> v.x * r.x; '/' -> v.x / r.x; else -> v.x % r.x })
            }
            return v
        }
        fun power(): V {
            val b = unary()
            if (i < s.length && s[i] == '^') { i++; return V(Math.pow(b.x, power().x)) }
            return b
        }
        fun unary(): V {
            if (i < s.length && s[i] == '-') { i++; val u = unary(); return V(-u.x, u.pct) }
            if (i < s.length && s[i] == '+') { i++; return unary() }
            if (i < s.length && s[i] == '\u221a') { i++; return V(Math.sqrt(unary().x)) }
            return postfix()
        }
        /** "15%" is 0.15 (a "%" followed by a number is still modulo: "17%5"). */
        fun postfix(): V {
            val a = atom()
            if (i < s.length && s[i] == '%' && (i + 1 >= s.length || s[i + 1] !in "0123456789.(\u221a")) {
                i++
                return V(a.x / 100, true)
            }
            return a
        }
        fun atom(): V {
            if (i < s.length && s[i] == '(') {
                i++
                val v = expr()
                if (i < s.length && s[i] == ')') i++ else throw IllegalStateException()
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw IllegalStateException()
            return V(s.substring(start, i).toDouble())
        }
    }
}
