package tv.latentdiffusion.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RenderNode
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Home with film grain and no photo: a 70s sunburst behind the clock, in the ring colours, that follows the
 * day. Low and wide at dawn, high and pale at noon, wide and orange at sunset; at night, stars and the moon.
 * Where the sun sits comes from the sunrise and sunset Bloom already works out ([Night.sunTimes]).
 *
 * Kept cheap: the sky is worked out once a minute and recorded into two [RenderNode]s (the still part, and
 * the rays). A frame only replays them, the rays turned a little; nothing is made per frame. The rays turn
 * for a few seconds after arriving home and while the dot is held, easing in and out, and are still
 * otherwise (always, when the phone's animations are off).
 */
class Sunburst(private val d: Float) {
    /** Screenshots pin the time of day (minutes after midnight); -1 follows the clock. */
    companion object {
        /** Screenshots only: the time to draw (minutes after midnight), or -1 for now. */
        @Volatile var pinned = -1f

        /** The colour of the light right now: warm and low at the ends of the day, pale at noon, blue at night. */
        fun toneNow(lat: Float, lon: Float): Int {
            val cal = java.util.Calendar.getInstance()
            val (rise, set) = Night.sunTimes(lat, lon, cal)
            val mins = if (pinned >= 0f) pinned else cal.get(java.util.Calendar.HOUR_OF_DAY) * 60f + cal.get(java.util.Calendar.MINUTE)
            if (mins < rise - 40f || mins > set + 40f) return Retro.blend(Retro.RING[2], Color.parseColor("#5A6A8C"), 0.6f)
            val p = ((mins - rise) / (set - rise).coerceAtLeast(60f)).coerceIn(0f, 1f)
            val up = sin(PI * p).toFloat().coerceIn(0f, 1f)
            val low = if (p > 0.5f) Retro.RING[0] else Retro.blend(Retro.RING[0], Retro.RING[1], 0.45f)
            return Retro.blend(low, Retro.blend(Retro.RING[1], Retro.INK, 0.55f), up)
        }
    }

    private val still = RenderNode("sunburst")
    private val rays = RenderNode("sunburst-rays")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wash = Paint()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val m = Matrix()
    private val wedges = Path()
    private val moon = Path()
    private val cut = Path()

    private var key = 0L
    private var w = 0
    private var h = 0
    private var sx = 0f
    private var sy = 0f
    private var night = false

    private var angle = 0f
    private val turn = Motion.gentle(0f)
    private var turnUntil = 0L
    private var last = 0L

    init {
        // Twelve wedges round the sun, made once in a 1×1 space.
        val n = 12
        for (i in 0 until n) {
            val a0 = (i * 2.0 * PI / n).toFloat()
            val a1 = a0 + (PI / n).toFloat() * 0.62f
            wedges.moveTo(cos(a0) * 0.24f, sin(a0) * 0.24f)
            wedges.lineTo(cos(a0), sin(a0))
            wedges.lineTo(cos(a1), sin(a1))
            wedges.lineTo(cos(a1) * 0.24f, sin(a1) * 0.24f)
            wedges.close()
        }
    }

    /** Just came home: the rays turn for a few seconds. */
    fun wake(now: Long) { turnUntil = now + 6000L }

    /** The colours or the place changed: work the sky out again on the next frame. */
    fun stale() { key = 0L }

    private fun hash(i: Int, salt: Int): Float {
        var x = i * 374761393 + salt * 668265263
        x = (x xor (x ushr 13)) * 1274126177
        return ((x xor (x ushr 16)) and 0xFFFF) / 65535f
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /**
     * Draws the sky. [held]: the dot is being held (the rays turn). [lat], [lon]: the last place Bloom knew.
     * Returns true while the rays are turning (so the screen keeps redrawing only then).
     */
    fun draw(c: Canvas, vw: Int, vh: Int, lat: Float, lon: Float, held: Boolean, now: Long): Boolean {
        if (vw <= 0 || vh <= 0) return false
        val minute = System.currentTimeMillis() / 60_000L
        val ringKey = (Retro.RING[0] * 31 + Retro.RING[1]) * 31 + Retro.RING[2]
        val k = minute * 31 + ringKey + (pinned * 7f).toLong() + vw * 13L + vh * 17L
        if (k != key) { key = k; w = vw; h = vh; record(lat, lon, c.isHardwareAccelerated) }

        // (Not on an emulator with no graphics card: redrawing home every frame stops it.)
        val want = Motion.on && !HomeBackdrop.soft && (held || now < turnUntil)
        turn.to(if (want) 1f else 0f)
        val dt = if (last == 0L) 1f / 60f else ((now - last) / 1000f).coerceIn(0f, 0.05f)
        val easing = turn.step(dt, now)
        val moving = !night && Motion.on && (want || easing || turn.value > 0.002f)
        if (moving) { angle = (angle + 2.2f * turn.value * dt) % 360f; last = now } else last = 0L

        if (c.isHardwareAccelerated) {
            c.drawRenderNode(still)
            if (!night) {
                c.save()
                c.rotate(angle, sx, sy)
                c.drawRenderNode(rays)
                c.restore()
            }
        } else {
            sky(c, lat, lon)
            if (!night) { c.save(); c.rotate(angle, sx, sy); rays(c); c.restore() }
        }
        return moving
    }

    private fun record(lat: Float, lon: Float, hardware: Boolean) {
        place(lat, lon)
        if (!hardware) return
        still.setPosition(0, 0, w, h)
        sky(still.beginRecording(w, h), lat, lon)
        still.endRecording()
        rays.setPosition(0, 0, w, h)
        rays(rays.beginRecording(w, h))
        rays.endRecording()
    }

    // What the last place() worked out.
    private var up = 0f      // how high the sun is, 0 on the horizon to 1 at noon
    private var edge = 0f    // how close to dawn or sunset, 1 right at it
    private var dusk = false // the evening side of the day
    private var dark = 0f    // 0 day … 1 full night
    private var across = 0f  // where along its path the sun or moon is, 0 to 1
    private var tone = 0
    private var reach = 0f

    private fun place(lat: Float, lon: Float) {
        val cal = java.util.Calendar.getInstance()
        val (rise, set) = Night.sunTimes(lat, lon, cal)
        val mins = if (pinned >= 0f) pinned else cal.get(java.util.Calendar.HOUR_OF_DAY) * 60f + cal.get(java.util.Calendar.MINUTE)
        val day = (set - rise).coerceAtLeast(60f)
        val p = (mins - rise) / day
        // Twilight: 40 minutes either side, the sun just under the edge of things.
        val tw = 40f
        dark = when {
            mins < rise - tw || mins > set + tw -> 1f
            mins < rise -> (rise - mins) / tw
            mins > set -> (mins - set) / tw
            else -> 0f
        }
        night = dark >= 1f
        if (night) {
            val len = 1440f - day
            across = (((mins - set + 1440f) % 1440f) / len).coerceIn(0f, 1f)
            up = sin(PI * across).toFloat()
            sx = w * (0.16f + 0.68f * across)
            sy = h * (0.40f - 0.26f * up)
            tone = Retro.blend(Retro.RING[2], Color.parseColor("#5A6A8C"), 0.6f)
            return
        }
        across = p.coerceIn(0f, 1f)
        up = sin(PI * across).toFloat().coerceIn(0f, 1f)
        edge = (1f - up * 1.6f).coerceIn(0f, 1f)
        dusk = p > 0.5f
        sx = w * (0.14f + 0.72f * across)
        // In twilight it sinks a little further, so it's half gone by the time the stars come.
        sy = h * (0.46f - 0.30f * up + 0.07f * dark)
        val low = if (dusk) Retro.RING[0] else Retro.blend(Retro.RING[0], Retro.RING[1], 0.45f)
        val high = Retro.blend(Retro.RING[1], Retro.INK, 0.55f)
        tone = Retro.blend(low, high, up)
        reach = w * lerp(if (dusk) 0.98f else 0.86f, 0.56f, up)
    }

    /** The still part: a wash from the top, then the sun's bands (or the stars and the moon). */
    private fun sky(c: Canvas, lat: Float, lon: Float) {
        val fade = 1f - 0.55f * dark
        wash.shader = LinearGradient(0f, 0f, 0f, h * 0.62f,
            Retro.withAlpha(tone, if (night) 0.20f else lerp(0.24f, 0.13f, up) * fade), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h * 0.62f, wash)
        if (night) { stars(c); moon(c); return }
        // A soft light, then the sun as 70s bands in the ring colours, the widest faintest.
        glow.shader = RadialGradient(sx, sy, reach, intArrayOf(Retro.withAlpha(tone, 0.20f * fade), Retro.withAlpha(tone, 0.07f * fade), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(sx, sy, reach, glow)
        val core = reach * 0.30f
        val bands = intArrayOf(Retro.STRIPE[0], Retro.RING[0], Retro.RING[1], Retro.blend(Retro.RING[1], Retro.INK, 0.5f))
        paint.style = Paint.Style.FILL
        for (i in bands.indices) {
            val r = core * (1f - i * 0.21f)
            // Pale at noon, deeper toward the horizon.
            val a = (0.07f + 0.032f * i + 0.05f * edge) * fade
            paint.color = Retro.withAlpha(Retro.blend(bands[i], tone, 0.35f * up), a)
            c.drawCircle(sx, sy, r, paint)
        }
    }

    /** The rays, drawn round the sun at no angle (the frame turns them). */
    private fun rays(c: Canvas) {
        if (night) return
        val fade = 1f - 0.7f * dark
        m.setScale(reach, reach)
        m.postTranslate(sx, sy)
        c.save()
        c.concat(m)
        glow.shader = RadialGradient(0f, 0f, 1f, intArrayOf(Retro.withAlpha(tone, lerp(0.10f, 0.06f, up) * fade), Retro.withAlpha(tone, 0.03f * fade), Color.TRANSPARENT),
            floatArrayOf(0.2f, 0.62f, 1f), Shader.TileMode.CLAMP)
        c.drawPath(wedges, glow)
        c.restore()
    }

    private fun stars(c: Canvas) {
        paint.style = Paint.Style.FILL
        for (i in 0 until 46) {
            val x = hash(i, 1) * w
            val y = hash(i, 2) * h * 0.58f
            val big = hash(i, 3)
            // Fainter toward the bottom, so they thin out before the dot and the apps.
            val a = (0.16f + 0.42f * hash(i, 4)) * (1f - y / (h * 0.62f))
            paint.color = Retro.withAlpha(if (i % 7 == 0) Retro.RING[1] else Retro.INK, a)
            c.drawCircle(x, y, (0.7f + 0.9f * big) * d, paint)
        }
    }

    private fun moon(c: Canvas) {
        val r = 17f * d
        glow.shader = RadialGradient(sx, sy, r * 5f, intArrayOf(Retro.withAlpha(Retro.INK, 0.10f), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        c.drawCircle(sx, sy, r * 5f, glow)
        // A crescent: the disc with a bite out of it (so nothing dark is painted over the grain).
        moon.rewind(); moon.addCircle(sx, sy, r, Path.Direction.CW)
        cut.rewind(); cut.addCircle(sx + r * 0.52f, sy - r * 0.22f, r * 0.92f, Path.Direction.CW)
        moon.op(cut, Path.Op.DIFFERENCE)
        paint.color = Retro.withAlpha(Retro.INK, 0.62f)
        c.drawPath(moon, paint)
        paint.color = Retro.withAlpha(Retro.INK, 0.06f)
        c.drawCircle(sx, sy, r, paint)
    }
}
