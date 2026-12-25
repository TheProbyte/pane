package tv.latentdiffusion.launcher

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts small secrets with a key that lives in the phone's hardware keystore. */
object Secret {
    private const val ALIAS = "kade_dexcom"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return kg.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    fun decrypt(blob: String?): String? = try {
        val b = Base64.decode(blob ?: return null, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        String(c.doFinal(b, 12, b.size - 12))
    } catch (e: Exception) {
        null
    }
}

/**
 * Live glucose from Dexcom Share (the service Dexcom Follow uses), signed in with the sharer's
 * own Dexcom account. US servers, mg/dL. Polls every 5 minutes while the home screen is showing.
 * Unofficial: Dexcom can change it. For glancing only, not for treatment decisions.
 */
class Glucose(private val ctx: Context, private val store: Store, private val onChange: () -> Unit) {

    var value: Int? = null
        private set
    var trend: String = ""
        private set
    /** When the reading was taken (ms since epoch). */
    var takenAt: Long = 0L
        private set
    var lastError: String? = null
        private set

    /** Readings from the last three hours (a whole day once you've looked that far back), oldest first: (time ms, mg/dL). */
    @Volatile var history: List<Pair<Long, Int>> = emptyList()
        private set

    val low get() = store.glucoseLow
    val high get() = store.glucoseHigh
    val fresh get() = value != null && System.currentTimeMillis() - takenAt < 15L * 60 * 1000

    /** Urgently low: under 55, or under the low line and still dropping. */
    val urgent: Boolean
        get() {
            val v = value ?: return false
            if (!fresh) return false
            return v < 55 || (v < low && trend in FALLING)
        }

    /** What the home screen shows: "142 →", plus how old it is once it's stale ("142 →  40m ago", "142 →  8h ago"). */
    fun label(stale: Boolean, ageMin: Int): String {
        val v = value ?: return "– –"
        val base = "$v ${arrow(trend)}".trim()
        return if (stale) "$base  ${age(ageMin)} ago" else base
    }

    private fun age(min: Int): String = when {
        min < 60 -> "${min}m"
        min < 48 * 60 -> "${min / 60}h"
        else -> "${min / (24 * 60)}d"
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: String? = null
    private var running = false
    @Volatile private var busy = false
    private val loop = Runnable { refresh() }
    /**
     * Pane no longer gives up for good after Dexcom says no (a short lockout says "wrong password" too, and it
     * clears by itself): it keeps trying, once each time, further and further apart ([backoff]). Older versions
     * could leave this set; it's cleared on start.
     */
    val authFailed get() = store.dexcomPaused
    private var failures = 0
    /**
     * After a first "wrong password", when to try once more by itself. Dexcom gives that same answer during a
     * temporary lockout (too many sign-ins), which clears after 10–15 quiet minutes.
     */
    @Volatile var retryAt: Long = 0L
        private set

    init {
        // An update restarts the app: carry on with the same Dexcom session and show the last reading right away,
        // instead of signing in again (frequent sign-ins are what get an account locked).
        session = Secret.decrypt(store.dexcomSession)
        restoreLast()
        if (store.dexcomPaused) store.dexcomPaused = false
        if (store.dexcomStrikes > 0) retryAt = store.dexcomLoginAt + backoff(store.dexcomStrikes)
    }

    private fun restoreLast() {
        val o = try { JSONObject(store.dexcomLast ?: return) } catch (e: Exception) { return }
        val at = o.optLong("at")
        if (!o.has("v") || System.currentTimeMillis() - at > 24L * 3600_000L) return
        value = o.getInt("v")
        trend = o.optString("t")
        takenAt = at
        val h = o.optJSONArray("h") ?: return
        history = (0 until h.length() / 2).map { h.getLong(2 * it) to h.getInt(2 * it + 1) }
    }

    private fun saveLast() {
        val v = value
        if (v == null) { store.dexcomLast = null; return }
        val h = JSONArray()
        for ((t, g) in history) { h.put(t); h.put(g) }
        store.dexcomLast = JSONObject().put("v", v).put("t", trend).put("at", takenAt).put("h", h).toString()
    }

    /** The number on screen came from Bug Tile, so Pane isn't signing in to Dexcom at all. */
    @Volatile var viaBug = false
        private set
    /** The Bug Tile login seen to be the same person as the one here (its fingerprint), so its readings stand in. */
    @Volatile private var sameAs: String? = null
    /** How many hours back [history] is complete. */
    @Volatile private var wide = 0
    private var watchingBug = false
    /** Bug Tile just got a new reading: here it is, seconds later. */
    private val bugWatch = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { if (running && (viaBug || store.glucoseFromBug)) refresh() }
    }

    /** The glucose card opened, or switched to a longer look back. */
    fun lookBack(hours: Int) {
        if (hours > wide || !fresh) refresh()
    }

    /** Screenshots only: a made-up day of readings (Bug Tile isn't there to ask, so nothing goes online). */
    internal fun demo(readings: List<Pair<Long, Int>>) {
        store.glucoseFromBug = true
        history = readings
        wide = 24
        value = readings.last().second
        takenAt = readings.last().first
        trend = "FortyFiveDown"
        onChange()
    }

    private fun forgetSession() {
        session = null
        store.dexcomSession = null
    }

    /**
     * The sensor sends a reading every 5 minutes; ask just after the next one should land
     * instead of on a fixed clock, so the number is never up to 5 minutes behind.
     */
    private fun scheduleNext() {
        main.removeCallbacks(loop)
        if (!running || authFailed) return
        val now = System.currentTimeMillis()
        // Not allowed to sign in yet (cooling off after a "no", or a sign-in moments ago): wait for that first.
        val gate = if (viaBug) 0L else maxOf(retryAt, if (session == null) store.dexcomLoginAt + LOGIN_GAP else 0L)
        if (gate > now) {
            main.postDelayed(loop, maxOf(15_000L, gate - now + 1_000L))
            return
        }
        if (failures > 0) {
            // Offline or Dexcom down: back off (2, 4, 8… up to 15 minutes) instead of hammering it.
            main.postDelayed(loop, minOf(15L * 60 * 1000, 60_000L shl minOf(failures, 4)))
            return
        }
        val wait = if (takenAt <= 0L) 5L * 60 * 1000 else {
            var next = takenAt + 5L * 60 * 1000 + 20_000L
            while (next - now < 15_000L) next += 5L * 60 * 1000
            // A reading that's late keeps us checking each minute until it shows up, then we line up again.
            if (now - takenAt > 6L * 60 * 1000) minOf(next - now, 60_000L) else next - now
        }
        main.postDelayed(loop, wait.coerceIn(15_000L, 6L * 60 * 1000))
    }

    /** Signed in to Dexcom here. */
    val signedIn get() = store.dexcomUser != null && store.dexcomPass != null
    val enabled get() = signedIn || store.glucoseFromBug

    fun start() {
        if (running || authFailed) return
        running = true
        main.removeCallbacks(loop)
        if (!watchingBug && BugTile.there(ctx)) try {
            ctx.contentResolver.registerContentObserver(BugTile.URI, false, bugWatch)
            watchingBug = true
        } catch (e: Exception) { }
        // Coming back to the home screen: fetch now only if a newer reading is probably waiting.
        if (System.currentTimeMillis() - takenAt > 5L * 60 * 1000 + 20_000L || value == null) main.post(loop) else scheduleNext()
    }

    fun stop() {
        running = false
        main.removeCallbacks(loop)
        if (watchingBug) {
            ctx.contentResolver.unregisterContentObserver(bugWatch)
            watchingBug = false
        }
    }

    /** A new login was entered: allowed to try again. */
    fun credentialsChanged() {
        clearStrikes()
        store.dexcomLoginAt = 0L
        store.dexcomAccount = null
        failures = 0
        forgetSession()
        // A different login can be a different person: nothing of the last one's carries over.
        sameAs = null
        viaBug = false
        wide = 0
        value = null
        history = emptyList()
    }

    /** "Try again" after Dexcom turned it down: same saved login, one fresh attempt now. */
    fun tryAgain(report: ((String) -> Unit)? = null) {
        clearStrikes()
        store.dexcomLoginAt = 0L
        failures = 0
        refresh(report)
    }

    private fun clearStrikes() {
        store.dexcomStrikes = 0
        store.dexcomPaused = false
        retryAt = 0L
    }

    fun signOut() {
        store.dexcomUser = null
        store.dexcomPass = null
        store.dexcomAccount = null
        store.dexcomLast = null
        store.glucoseFromBug = false
        sameAs = null
        viaBug = false
        wide = 0
        clearStrikes()
        forgetSession()
        value = null
        history = emptyList()
        lastError = null
        onChange()
    }

    /** Fetches now (in the background). [report] hears a short status when given. */
    fun refresh(report: ((String) -> Unit)? = null) {
        if (!enabled || busy || authFailed) return
        busy = true
        Thread {
            val msg = try {
                fetch()
                lastError = null
                failures = 0
                if (store.dexcomStrikes != 0 || retryAt != 0L) clearStrikes()
                saveLast()
                val v = value
                if (viaBug) "From Bug Tile: $v mg/dL ${arrow(trend)}"
                else if (v == null) "Signed in to Dexcom, but there's no reading from the last 24 hours. Check that Share is on in the Dexcom app."
                else "Connected: $v mg/dL ${arrow(trend)}"
            } catch (e: TooSoon) {
                // Not an error: just holding off so sign-ins don't pile up. scheduleNext waits for the right moment.
                "Waiting until ${clock(System.currentTimeMillis() + e.waitMs)} before signing in to Dexcom again."
            } catch (e: Exception) {
                lastError = e.message ?: "couldn't reach Dexcom"
                if ((lastError ?: "").startsWith("wrong")) {
                    forgetSession()
                    store.dexcomAccount = null
                    val strikes = store.dexcomStrikes + 1
                    store.dexcomStrikes = strikes
                    retryAt = System.currentTimeMillis() + backoff(strikes)
                    "Dexcom said the password was wrong. It says that during a short lockout too, so Pane will try again at ${clock(retryAt)}." +
                        (if (report != null) " If you just typed it in, check it: the Dexcom username, email, or phone with +1 in front." else "")
                } else if ((lastError ?: "").startsWith("locked")) {
                    // Dexcom said outright that it's locked: any try now only extends it.
                    forgetSession()
                    retryAt = System.currentTimeMillis() + LOCK_WAIT
                    "Dexcom has locked sign-ins for a while (too many tries). Pane will leave it alone and try again at ${clock(retryAt)}."
                } else {
                    failures++
                    "Dexcom: $lastError"
                }
            } finally {
                busy = false
            }
            main.post {
                onChange()
                report?.invoke(msg)
                scheduleNext()
            }
        }.start()
    }

    /** The newest readings from Bug Tile, if it has them and they're the right person's. */
    private fun fromBug(): Boolean {
        if (!BugTile.there(ctx)) return false
        val now = System.currentTimeMillis()
        val got = BugTile.read(ctx, now - DAY) ?: return false
        if (signedIn) {
            val same = got.who == BugTile.fingerprint(store.dexcomUser ?: "") || got.who == sameAs || matches(got.all)
            if (same) sameAs = got.who
            // Someone else's, or Bug Tile has fallen behind: Pane asks Dexcom itself.
            if (!same || now - got.all.first().time > 11L * 60 * 1000) return false
        } else if (!store.glucoseFromBug) return false
        history = got.all.map { it.time to it.value }.sortedBy { it.first }
        wide = 24
        val r = got.all.first()
        value = r.value
        trend = r.trend
        takenAt = r.time
        return true
    }

    /** Whether these are the readings already here: at least 6 at the same moments, every one the same number. */
    private fun matches(bug: List<BugTile.Reading>): Boolean {
        val mine = history.associate { it.first / 60_000L to it.second }
        val both = bug.mapNotNull { r -> mine[r.time / 60_000L]?.let { it == r.value } }
        return both.size >= 6 && both.all { it }
    }

    private fun fetch() {
        viaBug = fromBug()
        if (viaBug) return
        if (!signedIn) throw IllegalStateException("Bug Tile has no readings to share. Open it and check it's signed in.")
        if (session == null) login()
        try {
            readLatest()
        } catch (e: SessionExpired) {
            forgetSession()
            login()
            readLatest()
        }
    }

    private class SessionExpired : Exception()
    private class TooSoon(val waitMs: Long) : Exception()

    /**
     * Signs in, at most once every [LOGIN_GAP] and never while cooling off after a "no". Dexcom locks an account
     * for a while when it sees too many sign-ins, and then answers "wrong password" even when it's right.
     */
    private fun login() {
        val user = store.dexcomUser ?: throw IllegalStateException("not signed in")
        val pass = Secret.decrypt(store.dexcomPass) ?: throw IllegalStateException("password unreadable, sign in again")
        val now = System.currentTimeMillis()
        val wait = maxOf(retryAt, store.dexcomLoginAt + LOGIN_GAP) - now
        if (wait > 0) throw TooSoon(wait)
        store.dexcomLoginAt = now
        val accountId = store.dexcomAccount ?: unquote(post("General/AuthenticatePublisherAccount", JSONObject()
            .put("accountName", user).put("password", pass).put("applicationId", APP_ID).toString()))
        val s = unquote(post("General/LoginPublisherAccountById", JSONObject()
            .put("accountId", accountId).put("password", pass).put("applicationId", APP_ID).toString()))
        if (s.isBlank() || s == NULL_ID) throw IllegalStateException("sign-in failed")
        if (accountId.isNotBlank() && accountId != NULL_ID) store.dexcomAccount = accountId
        session = s
        store.dexcomSession = try { Secret.encrypt(s) } catch (e: Exception) { null }
    }

    private fun clock(ms: Long): String =
        java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
            .format(java.time.format.DateTimeFormatter.ofPattern("h:mm a"))

    private fun read(minutes: Int, count: Int): JSONArray {
        val q = "?sessionId=" + URLEncoder.encode(session, "UTF-8") + "&minutes=$minutes&maxCount=$count"
        val body = try {
            post("Publisher/ReadPublisherLatestGlucoseValues$q", "{}")
        } catch (e: IllegalStateException) {
            if ((e.message ?: "").contains("Session", ignoreCase = true)) throw SessionExpired() else throw e
        }
        return JSONArray(body)
    }

    private fun timeOf(r: JSONObject) = Regex("\\d+").find(r.optString("WT"))?.value?.toLongOrNull() ?: System.currentTimeMillis()

    private fun readLatest() {
        // As far back as the card looks, once; then only what's new since the last one (with a little overlap),
        // added to what's here. The newest is the number on screen, the rest feed the graph.
        val now = System.currentTimeMillis()
        val hours = store.glucoseSpan.coerceIn(3, 24)
        val newest = history.lastOrNull()?.first ?: 0L
        val since = ((now - newest) / 60_000L + 15L)
        val whole = wide < hours || since > hours * 60L
        val minutes = if (whole) hours * 60 else since.toInt()
        var arr = read(minutes, minutes / 5 + 4)
        val points = HashMap<Long, Int>()
        if (!whole) for ((t, v) in history) if (t > now - DAY) points[t] = v
        for (k in 0 until arr.length()) {
            val r = arr.getJSONObject(k)
            points[timeOf(r)] = r.optInt("Value")
        }
        history = points.toList().sortedBy { it.first }
        if (whole) wide = hours
        if (arr.length() == 0) arr = read(1440, 1)
        if (arr.length() == 0) { value = null; return }
        val r = arr.getJSONObject(0)
        value = r.getInt("Value")
        trend = r.opt("Trend")?.toString() ?: ""
        takenAt = timeOf(r)
    }

    private fun post(path: String, json: String): String {
        val c = URL("$BASE/$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "Pane")
            c.outputStream.use { it.write(json.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val codeName = try { JSONObject(text).optString("Code") } catch (e: Exception) { "" }
                throw IllegalStateException(when {
                    codeName.contains("Session") -> "Session expired"
                    codeName.contains("MaxAttempts", ignoreCase = true) || codeName.contains("Locked", ignoreCase = true) ->
                        "locked for a while after too many sign-ins ($codeName)"
                    codeName.contains("Password") || codeName.contains("AccountNotFound") -> "wrong username or password ($codeName)"
                    codeName.isNotEmpty() -> codeName + (try { ": " + JSONObject(text).optString("Message") } catch (e: Exception) { "" })
                    else -> "HTTP $code"
                })
            }
            return text
        } finally {
            c.disconnect()
        }
    }

    private fun unquote(s: String) = s.trim().trim('"')

    companion object {
        private const val BASE = "https://share2.dexcom.com/ShareWebServices/Services"
        private const val APP_ID = "d89443d2-327c-4a6f-89e5-496bbb0317db"
        private const val DAY = 24L * 3600 * 1000
        private const val NULL_ID = "00000000-0000-0000-0000-000000000000"
        private val FALLING = setOf("SingleDown", "DoubleDown", "6", "7")
        /** The shortest time between two sign-ins. With the session kept across updates, real sign-ins are rare. */
        private const val LOGIN_GAP = 10L * 60 * 1000
        /**
         * How long to leave Dexcom alone after the [n]th "wrong password" in a row before trying again by itself:
         * 20 minutes, then 1 hour, 3 hours, then every 6 hours. Each try is a single sign-in, too few to keep a
         * lockout going, and it heals on its own once Dexcom lets it in.
         */
        private fun backoff(n: Int): Long = when {
            n <= 1 -> 20L * 60 * 1000
            n == 2 -> 60L * 60 * 1000
            n == 3 -> 3L * 3600 * 1000
            else -> 6L * 3600 * 1000
        }
        /** How long to wait when Dexcom says outright that sign-ins are locked. */
        private const val LOCK_WAIT = 45L * 60 * 1000

        fun arrow(trend: String): String = when (trend) {
            "DoubleUp", "1" -> "⇈"
            "SingleUp", "2" -> "↑"
            "FortyFiveUp", "3" -> "↗"
            "Flat", "4" -> "→"
            "FortyFiveDown", "5" -> "↘"
            "SingleDown", "6" -> "↓"
            "DoubleDown", "7" -> "⇊"
            else -> ""
        }
    }
}
