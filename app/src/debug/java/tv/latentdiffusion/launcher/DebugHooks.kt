package tv.latentdiffusion.launcher

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import java.io.File

/**
 * Debug builds only (never in what's installed from Releases): CI opens each screen with
 * `am start ... --es shot <name>` and takes a screenshot, so a change can be looked at before it reaches
 * the phone. Nothing here asks the internet for anything: updates are switched off and the photo is drawn.
 */
object DebugHooks {
    /** On an emulator (no graphics card), live blurs are left out: they stop it. A debug build on a phone keeps them. */
    val soft: Boolean = android.os.Build.HARDWARE.let { it == "ranchu" || it == "goldfish" }

    /** True when the intent was a screenshot request (and has been dealt with). */
    fun handle(a: MainActivity, i: Intent?): Boolean {
        val shot = i?.getStringExtra("shot") ?: return false
        i.removeExtra("shot")
        val s = a.store
        s.autoUpdate = false
        s.vaultUpdates = false
        s.tourDone = true
        s.developMorning = false
        if (shot == "welcome") { s.setupDone = false; a.setup.show(first = true); return true }
        s.setupDone = true
        closeAll(a)
        fill(a)
        val photo = !shot.startsWith("grain")
        // Grain alone: the sunburst at a chosen time of day (minutes after midnight).
        Sunburst.pinned = when (shot) {
            "grain_dawn" -> 6f * 60f + 40f
            "grain", "grain_hold", "grain_hold_ring" -> 12f * 60f + 30f
            "grain_sunset" -> 17f * 60f + 20f
            "grain_night" -> 23f * 60f
            else -> -1f
        }
        s.filmStock = true
        CalendarPage.demo = plans()
        backdrop(a, photo)
        a.arc.postDelayed({ go(a, shot) }, 700L)
        return true
    }

    /** Made-up plans for the calendar's picture: a few this month, a few in April. */
    private fun plans(): Map<java.time.LocalDate, List<CalendarPage.Ev>> {
        val out = HashMap<java.time.LocalDate, List<CalendarPage.Ev>>()
        val names = arrayOf("Dentist", "Lunch with Sam", "Flight", "Book club", "Run")
        for (m in arrayOf(java.time.YearMonth.now(), java.time.YearMonth.now().withMonth(4))) {
            for ((k, day) in intArrayOf(3, 9, 10, 16, 22, 27).withIndex()) {
                val date = m.atDay(day)
                val at = date.atTime(9 + k, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                out[date] = List(1 + k % 2) { n ->
                    CalendarPage.Ev(100L + k * 2 + n, names[(k + n) % names.size], at, at + 3_600_000L, false, null, Retro.RETRO_RING[(k + n * 2) % 5])
                }
            }
        }
        return out
    }

    private fun closeAll(a: MainActivity) {
        a.undoPill.dismiss()
        a.debugCloseLook()
        if (a.placer.isOpen) a.placer.close()
        a.arc.closeHomeMenu()
        if (a.calendar.isOpen) a.calendar.closeNow()
        if (a.sheet.isOpen) a.sheet.hide()
        if (a.setup.isShowing) a.setup.hide()
        a.arc.reset()
    }

    /** Whatever apps the emulator has, put round the dot and into the rings. */
    private fun fill(a: MainActivity) {
        val s = a.store
        if (s.quick(0) != null) return
        val apps = a.repo.apps.filter { !it.isShortcut && !it.isWeb }
        if (apps.isEmpty()) return
        var n = 0
        for (q in 0 until s.quickCount) s.setQuick(q, apps[n++ % apps.size].key)
        for (r in 0 until s.ringCount) for (j in 0 until s.slotCount) s.setSlot(r, j, apps[n++ % apps.size].key)
        a.arc.dataChanged()
    }

    /** A made-up photo (dusk over hills), or film grain alone. */
    private fun backdrop(a: MainActivity, photo: Boolean) {
        val s = a.store
        val want = if (photo) 2 else 1
        val f = File(a.filesDir, "backdrop.jpg")
        if (photo && !f.exists()) {
            try { f.outputStream().use { demoPhoto().compress(Bitmap.CompressFormat.JPEG, 90, it) } } catch (e: Exception) { }
        }
        if (s.backdrop != want || (photo && a.backdropBitmap() == null)) {
            s.backdrop = want
            a.reloadBackdrop()
        }
    }

    private fun demoPhoto(): Bitmap {
        val w = 1080
        val h = 2400
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h * 0.7f,
            intArrayOf(Color.parseColor("#23355C"), Color.parseColor("#8A5A7A"), Color.parseColor("#F0A35E"), Color.parseColor("#F7D58B")),
            floatArrayOf(0f, 0.45f, 0.8f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = RadialGradient(w * 0.68f, h * 0.56f, 520f, intArrayOf(Color.parseColor("#FFF3C4"), Color.parseColor("#66F7C36B"), Color.TRANSPARENT),
            floatArrayOf(0f, 0.3f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(w * 0.68f, h * 0.56f, 520f, p)
        p.shader = null
        val hills = intArrayOf(Color.parseColor("#6B4A6A"), Color.parseColor("#3F3558"), Color.parseColor("#232742"), Color.parseColor("#12162A"))
        for ((k, col) in hills.withIndex()) {
            val base = h * (0.6f + 0.1f * k)
            val path = Path()
            path.moveTo(0f, h.toFloat())
            path.lineTo(0f, base)
            var x = 0f
            var up = k % 2 == 0
            while (x < w) {
                val step = 220f + 60f * k
                path.quadTo(x + step / 2f, base + (if (up) -150f else 90f) + 30f * k, x + step, base + (if (up) 40f else -30f))
                x += step
                up = !up
            }
            path.lineTo(w.toFloat(), h.toFloat())
            path.close()
            p.color = col
            c.drawPath(path, p)
        }
        return b
    }

    private fun touch(a: MainActivity, action: Int, x: Float, y: Float, down: Long) {
        val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        a.arc.dispatchTouchEvent(e)
        e.recycle()
    }

    /** Holds the dot, then slides out onto a ring (and stays there for the picture). */
    private fun hold(a: MainActivity, out: Float) {
        val arc = a.arc
        val x = arc.dotX()
        val y = arc.dotY()
        val down = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, x, y, down)
        if (out > 0f) arc.postDelayed({
            val d = arc.resources.displayMetrics.density
            for (k in 1..6) touch(a, MotionEvent.ACTION_MOVE, x - out * d * k / 6f * 0.5f, y - out * d * k / 6f, down)
        }, 500L)
    }

    private fun go(a: MainActivity, shot: String) {
        when (shot) {
            "home", "grain", "grain_dawn", "grain_sunset", "grain_night" -> {}
            "hold", "grain_hold" -> hold(a, 0f)
            "hold_ring", "grain_hold_ring" -> hold(a, 120f)
            "search" -> a.openSearch()
            "settings" -> a.openSettings()
            "calendar" -> { a.calendarDrag(0f, true, 0f); a.calendar.open() }
            "calendar_april" -> {
                a.calendarDrag(0f, true, 0f); a.calendar.open()
                a.calendar.postDelayed({ a.calendar.debugMonth(java.time.YearMonth.now().withMonth(4)) }, 900L)
            }
            "widgets" -> a.openWidgetEditor()
            "select" -> {
                a.openWidgetEditor()
                a.arc.postDelayed({ a.arc.widgetPieces()?.firstOrNull { it.type == HomeWidgets.DATE }?.let { a.arc.selectPiece(it.uid) } }, 900L)
            }
            "menu" -> a.arc.openHomeMenuAt(a.arc.width * 0.5f, a.arc.height * 0.4f)
            "undo" -> a.undoPill.show("Removed Camera", Retro.RING[1]) {}
            "look" -> a.openLookEditor()
            "place" -> {
                // Two made-up photos in the album (one wide, so there's a crop to see), then Place each photo.
                val dir = File(a.filesDir, "album").apply { mkdirs() }
                try {
                    val tall = demoPhoto()
                    val one = File(dir, "1.jpg")
                    if (!one.exists()) one.outputStream().use { tall.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    val two = File(dir, "2.jpg")
                    if (!two.exists()) {
                        val wide = Bitmap.createBitmap(tall, 0, tall.height / 3, tall.width, tall.width * 2 / 3)
                        two.outputStream().use { wide.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    }
                } catch (e: Exception) { }
                a.placeAlbumPhotos()
            }
            else -> if (shot.startsWith("settings_")) {
                a.openSettings()
                a.setup.postDelayed({ a.setup.debugPage(shot.removePrefix("settings_").toIntOrNull() ?: 0) }, 600L)
            }
        }
    }
}
