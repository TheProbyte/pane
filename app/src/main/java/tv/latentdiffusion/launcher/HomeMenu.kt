package tv.latentdiffusion.launcher

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Hold anywhere on the home screen: a glass bubble springs out of your finger. Keep holding and
 * slide onto a row, let go, and it happens — or let go first and tap. Along the bottom, quick
 * switches flip in place: night mode, weather on the glass, and the layout lock.
 */
class HomeMenu(private val view: View, private val env: Env) {

    interface Env {
        val store: Store
        fun glassPanel(c: Canvas, r: RectF, rad: Float, a: Float)
        /** 0 tick, 1 long, 2 confirm, 3 soft. */
        fun buzz(kind: Int)
        /** "look", "widgets", "photo", "dot", "settings". */
        fun action(key: String)
        /** A quick switch changed: "night", "weather", "lock". */
        fun toggled(key: String)
        fun safeTop(): Float
        /** What else there is to switch right now: "next" (photo), "sets", "profiles". */
        fun extras(): Set<String>
    }

    private val d = view.resources.displayMetrics.density
    var isOpen = false
        private set
    /** How far open it is (0–1), for things that should step back while it's up. */
    val amount get() = openP.value.coerceIn(0f, 1f)

    /** The rows this time: the photo, set and profile ones only when there's another to go to. */
    private val labels = ArrayList<String>()
    private val keys = ArrayList<String>()

    private fun buildRows() {
        labels.clear()
        keys.clear()
        fun row(label: String, key: String) { labels.add(label); keys.add(key) }
        val more = env.extras()
        if ("next" in more) row("Next photo", "next")
        if ("sets" in more) row("Switch set", "sets")
        if ("profiles" in more) row("Switch profile", "profiles")
        row("Look", "look")
        row("Widgets", "widgets")
        row("Change photo", "photo")
        row("Move the dot", "dot")
        row("Settings", "settings")
    }
    /** The night mode the switch turns back on (1 after sunset, 2 always). */
    private var lastNight = 2
    private val toggleNames = arrayOf("Night", "Rain on glass", "Lock")
    private val toggleKeys = arrayOf("night", "weather", "lock")

    private val openP = Spring(0f, 380f, 0.7f)
    private val hlY = Spring(0f, 700f, 0.82f)
    private val hlA = Spring(0f, 520f, 1f)
    /** "SLIDE TO PICK": fades out when you let go instead of vanishing. */
    private val hintA = Spring(0f, 160f, 1f)
    private val toggleP = Array(3) { Spring(0f, 420f, 0.62f) }
    private val togglePress = Array(3) { Spring(0f, 600f, 0.5f) }

    private val rect = RectF()
    private var fx = 0f
    private var fy = 0f
    private var openedAt = 0L
    /** The hold that opened it is still down: sliding picks. */
    private var sliding = false
    private var slid = false
    private var hover = NONE
    private var downAt = NONE
    private var swallowing = false

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { letterSpacing = 0.14f }
    private val r2 = RectF()
    private val path = Path()

    private val w get() = 244f * d
    private val headH get() = 34f * d
    private val rowH get() = (if (labels.size > 6) 45f else 48f) * d
    private val togglesH get() = 86f * d

    fun open(x: Float, y: Float) {
        fx = x
        fy = y
        isOpen = true
        sliding = true
        slid = false
        hover = NONE
        downAt = NONE
        swallowing = false
        openedAt = SystemClock.uptimeMillis()
        buildRows()
        openP.snap(0f)
        openP.to(1f)
        hlA.snap(0f)
        hintA.snap(1f)
        for (i in 0..2) toggleP[i].snap(if (toggleOn(i)) 1f else 0f)
        layout()
        view.invalidate()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        sliding = false
        hintA.to(0f)
        hover = NONE
        hlA.to(0f)
        openP.to(0f)
        view.invalidate()
    }

    private fun layout() {
        val h = headH + labels.size * rowH + togglesH + 6f * d
        val vw = view.width.toFloat()
        var left = if (fx > vw / 2f) fx - w - 22f * d else fx + 22f * d
        left = left.coerceIn(14f * d, vw - w - 14f * d)
        val top = (fy - h * 0.4f).coerceIn(env.safeTop(), max(env.safeTop(), view.height - h - 36f * d))
        rect.set(left, top, left + w, top + h)
    }

    private fun toggleOn(i: Int): Boolean {
        val s = env.store
        return when (i) {
            0 -> s.nightMode != 0
            1 -> s.weatherGlass
            else -> s.lockLayout
        }
    }

    private fun toggleState(i: Int): String {
        val s = env.store
        return when (i) {
            0 -> arrayOf("Off", "After sunset", "On")[s.nightMode.coerceIn(0, 2)]
            1 -> if (s.weatherGlass) "When it rains" else "Off"
            else -> if (s.lockLayout) "Locked" else "Off"
        }
    }

    /** Which row (0–4) or switch (10–12) is at (x, y); -1 inside but on nothing; -2 outside. */
    private fun at(x: Float, y: Float): Int {
        if (!rect.contains(x, y)) return OUTSIDE
        val rowsTop = rect.top + headH
        val k = ((y - rowsTop) / rowH).toInt()
        if (y >= rowsTop && k in labels.indices) return k
        val tTop = rowsTop + labels.size * rowH
        if (y >= tTop) {
            val col = ((x - rect.left) / (rect.width() / 3f)).toInt().coerceIn(0, 2)
            return 10 + col
        }
        return NONE
    }

    private fun moveHighlight(h: Int) {
        if (h in labels.indices) {
            if (hlA.value < 0.05f) hlY.snap(h.toFloat()) else hlY.to(h.toFloat())
            hlA.to(1f)
        } else {
            hlA.to(0f)
        }
    }

    /** Returns true while it's using the touch. */
    fun onTouch(e: MotionEvent): Boolean {
        if (!isOpen && !swallowing) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sliding = false
                hintA.to(0f)
                val h = at(e.x, e.y)
                if (h == OUTSIDE) {
                    // A tap outside just closes it (and does nothing else).
                    swallowing = true
                    close()
                    return true
                }
                downAt = h
                hover = h
                moveHighlight(h)
                if (h >= 10) togglePress[h - 10].to(1f)
                view.invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (swallowing) return true
                if (sliding && hypot(e.x - fx, e.y - fy) > 14f * d) slid = true
                val h = at(e.x, e.y)
                if (h != hover) {
                    if (hover >= 10) togglePress[hover - 10].to(0f)
                    hover = h
                    if (sliding || downAt != NONE) {
                        if (h >= 0) env.buzz(SOFT)
                        moveHighlight(h)
                        if (h >= 10) togglePress[h - 10].to(1f)
                    }
                    view.invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (swallowing) { swallowing = false; return true }
                val h = at(e.x, e.y)
                for (t in togglePress) t.to(0f)
                if (sliding) {
                    sliding = false
                    hintA.to(0f)
                    // Slid onto something and let go: do it. Let go where you started: stay open for a tap.
                    if (slid && h >= 0) pick(h) else { hover = NONE; moveHighlight(NONE) }
                } else if (h >= 0 && h == downAt) {
                    pick(h)
                } else {
                    moveHighlight(NONE)
                }
                downAt = NONE
                view.invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                swallowing = false
                sliding = false
                hintA.to(0f)
                downAt = NONE
                for (t in togglePress) t.to(0f)
                moveHighlight(NONE)
            }
        }
        return true
    }

    private fun pick(h: Int) {
        if (h in labels.indices) {
            env.buzz(CONFIRM)
            close()
            env.action(keys[h])
            return
        }
        if (h >= 10) {
            val i = h - 10
            val s = env.store
            when (i) {
                // Back on to whichever it was (after sunset, or always).
                0 -> if (s.nightMode == 0) s.nightMode = lastNight else { lastNight = s.nightMode; s.nightMode = 0 }
                1 -> s.weatherGlass = !s.weatherGlass
                else -> s.lockLayout = !s.lockLayout
            }
            env.buzz(TICK)
            toggleP[i].to(if (toggleOn(i)) 1f else 0f)
            env.toggled(toggleKeys[i])
            hover = NONE
            moveHighlight(NONE)
        }
    }

    /** Returns true while animating. */
    fun draw(c: Canvas, dt: Float, now: Long): Boolean {
        var moving = false
        moving = openP.step(dt, now) or moving
        moving = hlY.step(dt, now) or moving
        moving = hlA.step(dt, now) or moving
        moving = hintA.step(dt, now) or moving
        for (s in toggleP) moving = s.step(dt, now) or moving
        for (s in togglePress) moving = s.step(dt, now) or moving
        val p = openP.value
        if (p <= 0.01f && !isOpen) return moving
        layout()
        val a = p.coerceIn(0f, 1f)
        fill.color = Retro.withAlpha(Retro.BG, 0.28f * a)
        c.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), fill)
        c.save()
        // Springs out of your finger.
        val k = 0.45f + 0.55f * p
        val px = fx.coerceIn(rect.left, rect.right)
        val py = fy.coerceIn(rect.top, rect.bottom)
        c.scale(k, k, px, py)
        env.glassPanel(c, rect, 24f * d, a)

        small.typeface = Fonts.bodyMedium
        small.textSize = 11f * d
        small.color = Retro.withAlpha(Retro.DIM, a)
        c.drawText("HOME", rect.left + 20f * d, rect.top + 24f * d, small)
        val hA = hintA.value.coerceIn(0f, 1f)
        if (hA > 0.01f) {
            small.color = Retro.withAlpha(Retro.FAINT, a * hA)
            val hint = "SLIDE TO PICK"
            c.drawText(hint, rect.right - 20f * d - small.measureText(hint), rect.top + 24f * d, small)
        }

        // The highlight glides from row to row.
        val ha = hlA.value.coerceIn(0f, 1f) * a
        val rowsTop = rect.top + headH
        if (ha > 0.01f) {
            val y = rowsTop + hlY.value * rowH
            r2.set(rect.left + 8f * d, y + 3f * d, rect.right - 8f * d, y + rowH - 3f * d)
            fill.color = Retro.withAlpha(Retro.INK, 0.11f * ha)
            c.drawRoundRect(r2, 14f * d, 14f * d, fill)
        }

        val el = now - openedAt
        label.typeface = Fonts.body
        label.textSize = 16f * d
        for (i in labels.indices) {
            // Rows arrive one after another.
            val t = ((el - i * 28L) / 240f).coerceIn(0f, 1f)
            val e = 1f - (1f - t) * (1f - t) * (1f - t)
            val ra = a * e
            if (t < 1f) moving = true
            val top = rowsTop + i * rowH
            val dx = 12f * d * (1f - e)
            if (i > 0) {
                fill.color = Retro.withAlpha(Retro.INK, 0.08f * ra)
                c.drawRect(rect.left + 18f * d, top, rect.right - 18f * d, top + 1f * d, fill)
            }
            val cy = top + rowH / 2f
            icon(c, keys[i], rect.left + 32f * d + dx, cy, Retro.withAlpha(if (hover == i) Retro.RING[1] else Retro.INK, ra * 0.9f))
            label.color = Retro.withAlpha(Retro.INK, ra)
            c.drawText(labels[i], rect.left + 56f * d + dx, cy + 5.5f * d, label)
        }

        // Quick switches.
        val tTop = rowsTop + labels.size * rowH
        fill.color = Retro.withAlpha(Retro.INK, 0.08f * a)
        c.drawRect(rect.left + 18f * d, tTop, rect.right - 18f * d, tTop + 1f * d, fill)
        val colW = rect.width() / 3f
        for (i in 0..2) {
            val t = ((el - (labels.size + i) * 28L) / 240f).coerceIn(0f, 1f)
            val ra = a * (1f - (1f - t) * (1f - t))
            if (t < 1f) moving = true
            val cx = rect.left + colW * i + colW / 2f
            val cy = tTop + 30f * d
            val on = toggleP[i].value.coerceIn(0f, 1.2f)
            val press = 1f - 0.1f * togglePress[i].value
            val r = 17f * d * press
            fill.color = Retro.withAlpha(Retro.blend(Retro.BG, Retro.RING[1], min(1f, on)), ra * (0.45f + 0.55f * min(1f, on)))
            c.drawCircle(cx, cy, r, fill)
            stroke.strokeWidth = 1f * d
            stroke.color = Retro.withAlpha(Retro.INK, ra * 0.22f * (1f - min(1f, on)))
            c.drawCircle(cx, cy, r, stroke)
            toggleIcon(c, i, cx, cy, Retro.withAlpha(Retro.blend(Retro.INK, Retro.BG, min(1f, on)), ra))
            small.textSize = 10f * d
            small.letterSpacing = 0.06f
            small.color = Retro.withAlpha(Retro.INK, ra * 0.85f)
            val n = toggleNames[i]
            c.drawText(n, cx - small.measureText(n) / 2f, cy + 33f * d, small)
            small.color = Retro.withAlpha(Retro.DIM, ra)
            val st = toggleState(i)
            c.drawText(st, cx - small.measureText(st) / 2f, cy + 46f * d, small)
            small.letterSpacing = 0.14f
        }
        c.restore()
        return moving
    }

    private fun icon(c: Canvas, key: String, cx: Float, cy: Float, col: Int) {
        stroke.color = col
        stroke.strokeWidth = 1.6f * d
        fill.color = col
        val u = d
        when (key) {
            "next" -> { // the next photo: a frame with an arrow through it
                r2.set(cx - 8f * u, cy - 6.5f * u, cx + 4f * u, cy + 6.5f * u)
                c.drawRoundRect(r2, 2f * u, 2f * u, stroke)
                c.drawLine(cx - 2f * u, cy, cx + 8f * u, cy, stroke)
                c.drawLine(cx + 8f * u, cy, cx + 4.8f * u, cy - 3.2f * u, stroke)
                c.drawLine(cx + 8f * u, cy, cx + 4.8f * u, cy + 3.2f * u, stroke)
            }
            "sets" -> { // sets: photos in a pile
                r2.set(cx - 8f * u, cy - 3f * u, cx + 4f * u, cy + 7f * u)
                c.drawRoundRect(r2, 2f * u, 2f * u, stroke)
                c.drawLine(cx - 5f * u, cy - 6f * u, cx + 7f * u, cy - 6f * u, stroke)
                c.drawLine(cx + 7.4f * u, cy - 5.6f * u, cx + 7.4f * u, cy + 4f * u, stroke)
            }
            "profiles" -> { // profiles: two homes, one behind the other
                r2.set(cx - 7f * u, cy - 7f * u, cx + 2f * u, cy + 7f * u)
                c.drawRoundRect(r2, 2.4f * u, 2.4f * u, stroke)
                r2.set(cx + 5f * u, cy - 5f * u, cx + 7.4f * u, cy + 5f * u)
                c.drawRoundRect(r2, 1.2f * u, 1.2f * u, fill)
            }
            "look" -> { // look: a sun-ish dial
                c.drawCircle(cx, cy, 7f * u, stroke)
                path.reset()
                r2.set(cx - 7f * u, cy - 7f * u, cx + 7f * u, cy + 7f * u)
                path.arcTo(r2, -90f, 180f, true)
                path.close()
                c.drawPath(path, fill)
            }
            "widgets" -> { // widgets: four tiles
                val s = 5.6f * u
                val g = 1.6f * u
                for (k in 0..3) {
                    val x = cx - s - g / 2f + (k % 2) * (s + g)
                    val y = cy - s - g / 2f + (k / 2) * (s + g)
                    r2.set(x, y, x + s, y + s)
                    c.drawRoundRect(r2, 1.6f * u, 1.6f * u, stroke)
                }
            }
            "photo" -> { // photo: a frame with a hill and a sun
                r2.set(cx - 8f * u, cy - 6.5f * u, cx + 8f * u, cy + 6.5f * u)
                c.drawRoundRect(r2, 2f * u, 2f * u, stroke)
                path.reset()
                path.moveTo(cx - 7f * u, cy + 5f * u); path.lineTo(cx - 2f * u, cy - 0.5f * u)
                path.lineTo(cx + 2f * u, cy + 3f * u); path.lineTo(cx + 4.5f * u, cy + 1f * u); path.lineTo(cx + 7f * u, cy + 5f * u)
                c.drawPath(path, stroke)
                c.drawCircle(cx + 3.5f * u, cy - 3f * u, 1.4f * u, fill)
            }
            "dot" -> { // the dot, with a ring around it
                c.drawCircle(cx, cy, 3.4f * u, fill)
                c.drawCircle(cx, cy, 7.5f * u, stroke)
            }
            else -> { // settings: a gear
                c.drawCircle(cx, cy, 3f * u, stroke)
                for (k in 0 until 8) {
                    val ang = Math.toRadians(k * 45.0)
                    val x0 = cx + 5.4f * u * kotlin.math.cos(ang).toFloat()
                    val y0 = cy + 5.4f * u * kotlin.math.sin(ang).toFloat()
                    val x1 = cx + 8f * u * kotlin.math.cos(ang).toFloat()
                    val y1 = cy + 8f * u * kotlin.math.sin(ang).toFloat()
                    c.drawLine(x0, y0, x1, y1, stroke)
                }
                c.drawCircle(cx, cy, 5.6f * u, stroke)
            }
        }
    }

    private fun toggleIcon(c: Canvas, i: Int, cx: Float, cy: Float, col: Int) {
        stroke.color = col
        stroke.strokeWidth = 1.6f * d
        fill.color = col
        val u = d
        when (i) {
            0 -> { // a crescent moon
                path.reset()
                r2.set(cx - 7f * u, cy - 7f * u, cx + 7f * u, cy + 7f * u)
                path.addOval(r2, Path.Direction.CW)
                val cut = Path()
                r2.set(cx - 3f * u, cy - 9f * u, cx + 11f * u, cy + 5f * u)
                cut.addOval(r2, Path.Direction.CW)
                path.op(cut, Path.Op.DIFFERENCE)
                c.drawPath(path, fill)
            }
            1 -> { // raindrops
                for ((dx, dy) in listOf(-4f to -2f, 3f to -4f, 1f to 4f)) {
                    val x = cx + dx * u
                    val y = cy + dy * u
                    path.reset()
                    path.moveTo(x, y - 4f * u)
                    path.quadTo(x + 3f * u, y + 0.5f * u, x, y + 2.5f * u)
                    path.quadTo(x - 3f * u, y + 0.5f * u, x, y - 4f * u)
                    c.drawPath(path, fill)
                }
            }
            else -> { // a padlock
                r2.set(cx - 6f * u, cy - 1f * u, cx + 6f * u, cy + 7f * u)
                c.drawRoundRect(r2, 2f * u, 2f * u, fill)
                r2.set(cx - 4f * u, cy - 8f * u, cx + 4f * u, cy + 2f * u)
                c.drawArc(r2, 180f, 180f, false, stroke)
                c.drawLine(cx - 4f * u, cy - 3f * u, cx - 4f * u, cy - 1f * u, stroke)
                c.drawLine(cx + 4f * u, cy - 3f * u, cx + 4f * u, cy - 1f * u, stroke)
            }
        }
    }

    companion object {
        private const val NONE = -1
        private const val OUTSIDE = -2
        private const val TICK = 0
        private const val CONFIRM = 2
        private const val SOFT = 3
    }
}
