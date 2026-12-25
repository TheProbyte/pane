package tv.latentdiffusion.launcher

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/**
 * Small drawn skies (the same ones as in Chime): sun, moon, clouds, rain, snow, a bolt, fog. [code] is the
 * weather code (Open-Meteo / WMO), centred on a spot and [s] across, faded by [a].
 */
object WeatherArt {
    private enum class Sky { CLEAR, PARTLY, CLOUD, FOG, DRIZZLE, RAIN, SNOW, STORM }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()
    private val bite = Path()
    private val MUSTARD get() = Retro.RETRO_RING[1]
    private val TEAL get() = Retro.RETRO_RING[2]

    private fun sky(code: Int) = when (code) {
        0, 1 -> Sky.CLEAR
        2 -> Sky.PARTLY
        45, 48 -> Sky.FOG
        in 51..57 -> Sky.DRIZZLE
        in 61..67, in 80..82 -> Sky.RAIN
        in 71..77, 85, 86 -> Sky.SNOW
        in 95..99 -> Sky.STORM
        else -> Sky.CLOUD
    }

    fun draw(c: Canvas, code: Int, day: Boolean, cx: Float, cy: Float, s: Float, a: Float) {
        if (code < 0 || a <= 0.01f) return
        val sky = sky(code)
        val u = s / 24f
        val cloudy = sky != Sky.CLEAR
        // The sun or moon: alone in the middle, or peeking from behind a cloud.
        if (sky == Sky.CLEAR || sky == Sky.PARTLY) {
            val bx = if (cloudy) cx + 3f * u else cx
            val by = if (cloudy) cy - 4f * u else cy
            val br = (if (cloudy) 5f else 6.5f) * u
            if (day) {
                p.style = Paint.Style.FILL
                p.color = Retro.withAlpha(MUSTARD, 0.22f * a)
                c.drawCircle(bx, by, br * 1.7f, p)
                p.color = Retro.withAlpha(MUSTARD, a)
                c.drawCircle(bx, by, br, p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1.6f * u
                for (k in 0 until 8) {
                    val ang = Math.PI / 4 * k
                    val ca = kotlin.math.cos(ang).toFloat()
                    val sa = kotlin.math.sin(ang).toFloat()
                    c.drawLine(bx + ca * br * 1.45f, by + sa * br * 1.45f, bx + ca * br * 1.85f, by + sa * br * 1.85f, p)
                }
            } else {
                p.style = Paint.Style.FILL
                p.color = Retro.withAlpha(Retro.INK, 0.9f * a)
                path.reset(); bite.reset()
                path.addCircle(bx, by, br, Path.Direction.CW)
                bite.addCircle(bx + br * 0.55f, by - br * 0.4f, br * 0.85f, Path.Direction.CW)
                path.op(bite, Path.Op.DIFFERENCE)
                c.drawPath(path, p)
            }
        }
        if (cloudy && sky != Sky.FOG) {
            val oy = if (sky == Sky.PARTLY) 3f * u else if (sky == Sky.CLOUD) 0f else -3f * u
            path.reset()
            // Cutting the crescent leaves the path set to punch holes where shapes overlap; a cloud is all one.
            path.fillType = Path.FillType.WINDING
            path.addCircle(cx - 4f * u, cy + oy + 1f * u, 4.2f * u, Path.Direction.CW)
            path.addCircle(cx + 1.5f * u, cy + oy - 1.5f * u, 5.6f * u, Path.Direction.CW)
            path.addCircle(cx + 6.5f * u, cy + oy + 1.5f * u, 3.6f * u, Path.Direction.CW)
            path.addRoundRect(cx - 8.2f * u, cy + oy + 1f * u, cx + 10.1f * u, cy + oy + 5.2f * u, 2.1f * u, 2.1f * u, Path.Direction.CW)
            p.style = Paint.Style.FILL
            p.color = Retro.withAlpha(Retro.blend(Retro.INK, Retro.BG, if (sky == Sky.STORM) 0.45f else 0.12f), a)
            c.drawPath(path, p)
            val below = cy + oy + 7.5f * u
            p.strokeWidth = 1.5f * u
            when (sky) {
                Sky.RAIN, Sky.DRIZZLE -> {
                    p.style = Paint.Style.STROKE
                    p.color = Retro.withAlpha(TEAL, a)
                    val n = if (sky == Sky.RAIN) 3 else 2
                    for (k in 0 until n) {
                        val x = cx - 3.5f * u + k * (if (n == 3) 4.5f else 6f) * u
                        c.drawLine(x + 1f * u, below, x - 0.6f * u, below + 4f * u, p)
                    }
                }
                Sky.SNOW -> {
                    p.style = Paint.Style.FILL
                    p.color = Retro.withAlpha(Retro.INK, a)
                    for (k in 0 until 3) c.drawCircle(cx - 4f * u + k * 4.5f * u, below + 1.5f * u + (k % 2) * 2f * u, 1.1f * u, p)
                }
                Sky.STORM -> {
                    p.style = Paint.Style.FILL
                    p.color = Retro.withAlpha(MUSTARD, a)
                    path.reset()
                    path.moveTo(cx + 1f * u, below - 1f * u); path.lineTo(cx - 2.5f * u, below + 3.5f * u); path.lineTo(cx, below + 3.5f * u)
                    path.lineTo(cx - 1.5f * u, below + 7f * u); path.lineTo(cx + 3f * u, below + 2f * u); path.lineTo(cx + 0.5f * u, below + 2f * u)
                    path.close()
                    c.drawPath(path, p)
                }
                else -> {}
            }
        }
        if (sky == Sky.FOG) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.8f * u
            p.color = Retro.withAlpha(Retro.INK, 0.75f * a)
            for (k in 0 until 3) {
                val y = cy - 4f * u + k * 4f * u
                c.drawLine(cx - 8f * u + (k % 2) * 2f * u, y, cx + 8f * u - (k % 2) * 2f * u, y, p)
            }
        }
    }
}
