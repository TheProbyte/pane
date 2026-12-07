package tv.latentdiffusion.launcher

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * Chime (TheProbyte/clock) and its timers, for the ring round the dot. Chime answers only Pane and tells Pane the
 * moment a timer starts, pauses, rings or goes, so nothing here polls. Without Chime, there's simply no ring.
 */
class ChimeLink(private val ctx: Context, private val onChange: () -> Unit) {
    class T(val id: Long, val label: String, val total: Long, val endsWall: Long, val left: Long, val running: Boolean, val ringing: Boolean) {
        /** Ms to go now. */
        fun remaining(): Long = if (running) endsWall - System.currentTimeMillis() else left
    }

    @Volatile var timers: List<T> = emptyList()
        private set
    private val main = Handler(Looper.getMainLooper())
    private var watching = false
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    val installed: Boolean
        get() = try { ctx.packageManager.getPackageInfo(PKG, 0); true } catch (e: Exception) { false }

    fun start() {
        if (watching || !installed) return
        try {
            ctx.contentResolver.registerContentObserver(URI, true, observer)
            watching = true
        } catch (e: Exception) { }
        refresh()
    }

    fun stop() {
        if (!watching) return
        watching = false
        try { ctx.contentResolver.unregisterContentObserver(observer) } catch (e: Exception) { }
    }

    fun refresh() {
        Thread {
            val out = ArrayList<T>()
            try {
                ctx.contentResolver.query(URI, null, null, null, null)?.use { c ->
                    while (c.moveToNext()) out.add(T(c.getLong(0), c.getString(1) ?: "", c.getLong(2), c.getLong(3), c.getLong(4), c.getInt(5) == 1, c.getInt(6) == 1))
                }
            } catch (e: Exception) { }
            main.post { timers = out; onChange() }
        }.start()
    }

    /** The timer the ring shows: one ringing, else the soonest running, else a paused one. */
    fun shown(): T? = timers.firstOrNull { it.ringing }
        ?: timers.filter { it.running }.minByOrNull { it.endsWall }
        ?: timers.firstOrNull { !it.running && it.left in 1 until it.total }

    private fun call(method: String, arg: String?, extras: Bundle? = null): Boolean = try {
        ctx.contentResolver.call(AUTHORITY, method, arg, extras) != null
    } catch (e: Exception) { false }

    /** Starts a timer in Chime without opening it; false if Chime isn't there (or too old to take it). */
    fun startTimer(seconds: Int, label: String = ""): Boolean = installed && call("start", seconds.toString(), Bundle().apply { putString("label", label) })
    /**
     * Opens Chime straight to its weather, which asks for the weather again as it opens. False if Chime isn't there
     * (or is too old to know it), so the caller can open Chime plainly. [noAnimation]: as Pane opens apps, its own opening already played.
     */
    fun openWeather(noAnimation: Boolean): Boolean = installed && try {
        var flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
        if (noAnimation) flags = flags or android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION
        ctx.startActivity(android.content.Intent(ACTION_WEATHER).setPackage(PKG).addFlags(flags))
        true
    } catch (e: Exception) { false }

    fun toggle(id: Long) = call("toggle", id.toString())
    fun cancel(id: Long) = call("cancel", id.toString())

    companion object {
        const val PKG = "com.theprobyte.clock"
        const val AUTHORITY = "com.theprobyte.clock.pane"
        private const val ACTION_WEATHER = "com.theprobyte.clock.SHOW_WEATHER"
        val URI: Uri = Uri.parse("content://$AUTHORITY/timers")

        /** "4:32", "1:05:00", "0:09". */
        fun clock(ms: Long): String {
            val s = ((ms + 999) / 1000).coerceAtLeast(0)
            val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
            return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(java.util.Locale.US, "%d:%02d", m, sec)
        }
    }
}
