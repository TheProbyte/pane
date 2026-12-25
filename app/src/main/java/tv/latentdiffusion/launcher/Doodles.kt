package tv.latentdiffusion.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Drawings pinned to home from the pad. Each is a small file of its lines (in dp, trimmed to what's drawn), named
 * by the piece that shows it, so it can be as big or small as you like and stay sharp.
 */
object Doodles {
    /** [k]: colour, width (dp) and points (dp) of each line. */
    class Doodle(val w: Float, val h: Float, private val colors: IntArray, private val widths: FloatArray, private val paths: Array<Path>) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private var pic: Bitmap? = null
        private var picAt = 0f
        private var picTint: Int? = null
        private val show = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val box = RectF()

        /**
         * Draws it at [d] px per dp from 0, 0, on a canvas already scaled by [scale]. [tint]: every line in this
         * colour, or null for its own. The lines are drawn once, a little larger than they show, and again only
         * when it has grown or shrunk by a step, so home only ever draws a picture.
         */
        fun draw(c: Canvas, d: Float, scale: Float, a: Float, tint: Int?) {
            val want = d * scale.coerceIn(0.05f, 4f)
            val p = pic
            val still = if (p != null && picTint == tint && picAt >= want && picAt < want * STEP * STEP) p else make(want * STEP, tint)
            box.set(0f, 0f, w * d, h * d)
            show.alpha = (255 * a.coerceIn(0f, 1f)).toInt()
            c.drawBitmap(still ?: return, null, box, show)
        }

        private fun make(px: Float, tint: Int?): Bitmap? = try {
            // Never more pixels than a screenful.
            val k = min(px, sqrt(4_000_000f / (w * h).coerceAtLeast(1f)))
            val b = Bitmap.createBitmap(ceil(w * k).toInt().coerceAtLeast(1), ceil(h * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.scale(b.width / w, b.height / h)
            for (i in paths.indices) {
                ink.color = tint ?: colors[i]
                ink.strokeWidth = widths[i]
                c.drawPath(paths[i], ink)
            }
            pic = b
            picAt = px
            picTint = tint
            b
        } catch (e: Throwable) { null }
    }

    private const val STEP = 1.2f
    private val kept = HashMap<String, Doodle?>()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun dir(ctx: Context) = File(ctx.filesDir, "doodles")

    /**
     * Keeps lines (each a colour, a width and x, y pairs, all in dp) as a new drawing: its id and its size in dp.
     * Null if there's nothing in them.
     */
    fun save(ctx: Context, lines: List<Triple<Int, Float, FloatArray>>): Triple<String, Float, Float>? {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for ((_, w, p) in lines) {
            var i = 0
            while (i + 1 < p.size) {
                l = minOf(l, p[i] - w / 2f); r = maxOf(r, p[i] + w / 2f)
                t = minOf(t, p[i + 1] - w / 2f); b = maxOf(b, p[i + 1] + w / 2f)
                i += 2
            }
        }
        if (r <= l || b <= t) return null
        val k = JSONArray()
        for ((color, w, p) in lines) {
            val a = JSONArray()
            for (i in p.indices) a.put(Math.round((p[i] - if (i % 2 == 0) l else t) * 10f) / 10.0)
            k.put(JSONObject().put("c", color).put("w", w.toDouble()).put("p", a))
        }
        val id = "d${System.currentTimeMillis()}"
        val json = JSONObject().put("w", (r - l).toDouble()).put("h", (b - t).toDouble()).put("k", k)
        return try {
            dir(ctx).mkdirs()
            File(dir(ctx), "$id.json").writeText(json.toString())
            kept[id] = read(json)
            Triple(id, r - l, b - t)
        } catch (e: Exception) { null }
    }

    /** The drawing, or null while it's being read ([ready] runs once it's in) or if it's gone. */
    fun get(ctx: Context, id: String, ready: () -> Unit): Doodle? {
        if (kept.containsKey(id)) return kept[id]
        kept[id] = null
        val f = File(dir(ctx), "$id.json")
        worker.execute {
            val doodle = try { read(JSONObject(f.readText())) } catch (e: Exception) { null }
            main.post { if (doodle != null) { kept[id] = doodle; ready() } }
        }
        return null
    }

    private fun read(o: JSONObject): Doodle {
        val a = o.getJSONArray("k")
        val n = a.length()
        val colors = IntArray(n)
        val widths = FloatArray(n)
        val paths = Array(n) { i ->
            val s = a.getJSONObject(i)
            colors[i] = s.optInt("c", Retro.INK)
            widths[i] = s.optDouble("w", 4.0).toFloat()
            val p = s.getJSONArray("p")
            line(FloatArray(p.length()) { p.getDouble(it).toFloat() })
        }
        return Doodle(o.getDouble("w").toFloat(), o.getDouble("h").toFloat(), colors, widths, paths)
    }

    /** The pad's own smooth line through the points. */
    private fun line(p: FloatArray): Path {
        val path = Path()
        if (p.size < 4) return path
        path.moveTo(p[0], p[1])
        var i = 2
        while (i + 3 < p.size) {
            path.quadTo(p[i], p[i + 1], (p[i] + p[i + 2]) / 2f, (p[i + 1] + p[i + 3]) / 2f)
            i += 2
        }
        path.lineTo(p[p.size - 2], p[p.size - 1])
        return path
    }

    /** Throws away drawings no home (yours now, or a profile's) has on it any more. When Pane starts, so Undo has had its chance. */
    fun sweep(ctx: Context, store: Store) {
        val files = dir(ctx).listFiles() ?: return
        if (files.isEmpty()) return
        val used = HashSet<String>()
        for (json in listOf(store.homeWidgetsJson) + Profiles.layouts(store))
            for (m in Regex("\"doodle\":\"([A-Za-z0-9]+)\"").findAll(json)) used.add(m.groupValues[1] + ".json")
        for (f in files) if (f.name !in used) f.delete()
    }
}
