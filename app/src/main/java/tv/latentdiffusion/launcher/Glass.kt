package tv.latentdiffusion.launcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View

/** Glass that lights up under a thumb (see [Press]). */
interface Lit { val touch: TouchLight }

/**
 * Light gathering where a thumb presses glass: a soft round glow at [x], [y] (in the glass's own
 * pixels), as strong as [k]. Its gradient is made once and moved, never remade while it follows the thumb.
 */
class TouchLight {
    var k = 0f
    var x = 0f
    var y = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val m = Matrix()
    private var madeFor = 0
    private var shader: Shader? = null

    fun draw(c: Canvas, path: Path, color: Int, reach: Float) {
        if (k <= 0.004f) return
        val sh = shader?.takeIf { madeFor == color } ?: RadialGradient(0f, 0f, 1f,
            intArrayOf(Retro.withAlpha(color, 0.28f), Retro.withAlpha(color, 0.1f), Color.TRANSPARENT), floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP).also { shader = it; madeFor = color; paint.shader = it }
        m.setScale(reach, reach)
        m.postTranslate(x, y)
        sh.setLocalMatrix(m)
        paint.alpha = (255 * k.coerceIn(0f, 1f)).toInt()
        c.drawPath(path, paint)
    }
}

/**
 * The house glass (the same in Notes, Crate and Chime), at three depths, with fine film grain and no hard
 * outlines: edges come from light instead.
 * - [Depth.WELL]: sunk into the surface, for fields you type in (a soft shadow inside the top edge, light
 *   catching the lower lip).
 * - [Depth.PANEL]: raised panes (a faint edge, light along the top).
 * - [Depth.FLOAT]: things that float and are pressed (brighter light on top).
 *
 * In Bloom the photo is the frost. A pane sitting on something already frosted (a Settings tile on the
 * Settings page, a field in a sheet) is see-through, so the photo behind carries on through it; one that
 * floats over home by itself gets the photo from [GlassDrawable], or with no photo is [solid].
 * [radius] in pixels; [corners] rounds only the top or the bottom for panes along an edge.
 */
class Glass(
    private val radius: Float,
    private val density: Float,
    private val depth: Depth = Depth.PANEL,
    private val solid: Boolean = false,
    private val corners: Corners = Corners.ALL,
) : Drawable(), Lit {
    override val touch = TouchLight()
    enum class Depth { WELL, PANEL, FLOAT }
    enum class Corners { ALL, TOP, BOTTOM }

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grain = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = GlassDrawable.noise(); alpha = if (depth == Depth.WELL) 10 else GRAIN }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.3f * density }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()
    private val radii = FloatArray(8)
    private var built = false
    private var fixedFill: Int? = null

    /** A soft light inside the glass in this colour (a Settings tile's, from its icon), around [glowX], [glowY]. */
    var glow: Int? = null
        set(v) { field = v; built = false; invalidateSelf() }
    var glowX = 0f
    var glowY = 0f
    /** A tint of its own (a chosen state), instead of the depth's. */
    var fill: Int?
        get() = fixedFill
        set(v) { fixedFill = v; invalidateSelf() }

    override fun onBoundsChange(bounds: android.graphics.Rect) { built = false }

    private fun build() {
        built = true
        r.set(bounds)
        r.inset(density / 2f, density / 2f)
        val rr = minOf(radius, r.height() / 2f, r.width() / 2f)
        val top = if (corners != Corners.BOTTOM) rr else 0f
        val bot = if (corners != Corners.TOP) rr else 0f
        radii[0] = top; radii[1] = top; radii[2] = top; radii[3] = top
        radii[4] = bot; radii[5] = bot; radii[6] = bot; radii[7] = bot
        // A pane along an edge runs off it, so no line shows there.
        if (corners == Corners.TOP) r.bottom += 2f * density
        if (corners == Corners.BOTTOM) r.top -= 2f * density
        path.rewind()
        path.addRoundRect(r, radii, Path.Direction.CW)
        val y0 = bounds.top.toFloat()
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val clear = Color.TRANSPARENT
        if (depth == Depth.WELL) {
            rim.shader = LinearGradient(0f, y0, 0f, y0 + h,
                intArrayOf(Retro.withAlpha(Color.BLACK, 0.45f), Retro.withAlpha(Color.WHITE, 0.07f)), null, Shader.TileMode.CLAMP)
            shade.shader = LinearGradient(0f, y0, 0f, y0 + minOf(12f * density, h),
                intArrayOf(Retro.withAlpha(Color.BLACK, 0.30f), clear), null, Shader.TileMode.CLAMP)
        } else {
            val strong = depth == Depth.FLOAT
            rim.shader = LinearGradient(0f, y0, 0f, y0 + h,
                intArrayOf(Retro.withAlpha(Retro.INK, if (strong) 0.16f else 0.10f), Retro.withAlpha(Retro.INK, 0.04f)), null, Shader.TileMode.CLAMP)
            glint.shader = LinearGradient(0f, y0, 0f, y0 + minOf(glintReach(depth) * density, h),
                intArrayOf(Retro.withAlpha(Color.WHITE, glintAlpha(depth)), clear), null, Shader.TileMode.CLAMP)
        }
        val g = glow
        light.shader = if (g == null) null else {
            val reach = maxOf(bounds.width(), bounds.height()).toFloat() * 0.95f
            RadialGradient(bounds.left + glowX, y0 + glowY, reach.coerceAtLeast(1f),
                intArrayOf(Retro.withAlpha(g, 0.22f), Retro.withAlpha(g, 0.08f), clear), floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP)
        }
    }

    override fun draw(c: Canvas) {
        if (!built) build()
        bg.color = fixedFill ?: when {
            depth == Depth.WELL -> Retro.withAlpha(Color.BLACK, 0.30f)
            solid && depth == Depth.FLOAT -> Retro.withAlpha(Retro.CHIP, 0.96f)
            solid -> Retro.withAlpha(Retro.SHEET, 0.94f)
            // See-through: over the plain background these come out as the sheet and chip colours.
            depth == Depth.FLOAT -> Retro.withAlpha(Retro.INK, 0.085f)
            else -> Retro.withAlpha(Retro.INK, 0.055f)
        }
        c.drawPath(path, bg)
        if (glow != null) c.drawPath(path, light)
        c.drawPath(path, grain)
        if (depth == Depth.WELL) c.drawPath(path, shade)
        touch.draw(c, path, glow ?: Color.WHITE, maxOf(r.height() * 0.9f, r.width() * 0.6f))
        c.drawPath(path, rim)
        if (depth != Depth.WELL) {
            // Pressed, the light on its top edge dims, as if the glass gave a little.
            glint.alpha = (255 * (1f - 0.5f * touch.k.coerceIn(0f, 1f))).toInt()
            c.drawPath(path, glint)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Frost's fine grain, the same on every pane. */
        const val GRAIN = 26
        /** Light catching the top edge: how bright, and how far down the sides it fades (dp). */
        fun glintAlpha(depth: Depth) = if (depth == Depth.FLOAT) 0.40f else 0.30f
        fun glintReach(depth: Depth) = if (depth == Depth.FLOAT) 70f else 90f

        /**
         * A pane that floats over home by itself (a sheet, a menu, the pill): the photo frosted through it
         * when there is one ([src]: the photo and its blur), else solid glass.
         */
        fun over(v: View, src: Pair<Bitmap, Bitmap>?, radius: Float, density: Float,
                 depth: Depth = Depth.PANEL, corners: Corners = Corners.ALL): Drawable =
            if (src != null) GlassDrawable(v, src.first, src.second, radius, density, depth).also {
                it.allCorners = corners == Corners.ALL
                it.flipped = corners == Corners.BOTTOM
            } else Glass(radius, density, depth, solid = true, corners = corners)
    }
}

/**
 * What you press, made of the same glass: see-through, dark and grained, but domed (light along the top
 * edge, a soft sheen over the top half, no outline). With an [accent] it's glass tinted that colour,
 * brightest at the top, and what's on it is drawn in [on] (the accent, lightened), so a main action reads
 * first without a flat block of paint. Pill-shaped, or a circle in a square.
 */
class Lens(private val density: Float, accent: Int? = null) : Drawable(), Lit {
    override val touch = TouchLight()
    var accent: Int? = accent
        set(v) { if (v != field) { field = v; built = false; invalidateSelf() } }
    /** How strongly it's tinted (0 to 1). */
    var tint = 1f
        set(v) { if (v != field) { field = v; invalidateSelf() } }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wash = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grain = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = GlassDrawable.noise(); alpha = 14 }
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
    private val r = RectF()
    private val path = Path()
    private var built = false

    override fun onBoundsChange(bounds: android.graphics.Rect) { built = false }

    private fun build() {
        built = true
        val top = bounds.top.toFloat()
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val clear = Color.TRANSPARENT
        val a = accent
        r.set(bounds)
        r.inset(density / 2f, density / 2f)
        path.rewind()
        path.addRoundRect(r, r.height() / 2f, r.height() / 2f, Path.Direction.CW)
        bg.color = Retro.withAlpha(Retro.INK, 0.07f)
        wash.shader = if (a == null) null else LinearGradient(0f, top, 0f, top + h,
            intArrayOf(Retro.withAlpha(a, 0.5f), Retro.withAlpha(a, 0.27f)), null, Shader.TileMode.CLAMP)
        sheen.shader = LinearGradient(0f, top, 0f, top + h * 0.6f,
            intArrayOf(Retro.withAlpha(Color.WHITE, if (a != null) 0.13f else 0.08f), clear), null, Shader.TileMode.CLAMP)
        val edge = if (a != null) Retro.blend(a, Color.WHITE, 0.35f) else Retro.INK
        rim.shader = LinearGradient(0f, top, 0f, top + h,
            intArrayOf(Retro.withAlpha(edge, if (a != null) 0.5f else 0.2f), Retro.withAlpha(edge, 0.03f)), null, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        if (!built) build()
        c.drawPath(path, bg)
        val a = accent
        if (a != null) {
            wash.alpha = (255 * tint.coerceIn(0f, 1f)).toInt()
            c.drawPath(path, wash)
        }
        c.drawPath(path, grain)
        // Light gathers under the thumb, and the dome's sheen flattens as it's pressed in.
        touch.draw(c, path, if (a != null) on(a) else Color.WHITE, maxOf(r.height() * 1.3f, minOf(r.width() * 0.45f, r.height() * 2.4f)))
        sheen.alpha = (255 * (1f - 0.5f * touch.k.coerceIn(0f, 1f))).toInt()
        c.drawPath(path, sheen)
        c.drawPath(path, rim)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** What's written or drawn on glass tinted [accent]: the accent, lightened to read on it. */
        fun on(accent: Int): Int = Retro.blend(accent, Color.WHITE, 0.3f)

        /** A main action: mustard glass, its words in lightened mustard. */
        fun main(t: android.widget.TextView, accent: Int = Retro.RING[1]) {
            t.background = Lens(t.resources.displayMetrics.density, accent).apply { tint = 0.32f }
            t.setTextColor(on(accent))
            Press.attach(t)
        }

        /** A quiet button or pill: plain glass, cream words. */
        fun plain(t: android.widget.TextView) {
            t.background = Lens(t.resources.displayMetrics.density)
            t.setTextColor(Retro.INK)
            Press.attach(t)
        }
    }
}

/** Light gathering under your thumb on glass you press (a button, a Settings tile), and leaving as you let go. */
object Press {
    private val springs = java.util.WeakHashMap<View, Spring>()
    private val runs = java.util.WeakHashMap<View, Motion.Runner>()
    private val waiting = java.util.WeakHashMap<View, Runnable>()
    /** How long a finger rests before the press shows: a scroll passing over is gone by then and lights nothing. */
    private const val WAIT_MS = 90L

    private fun lightOf(v: View): TouchLight? = (v as? Lit)?.touch ?: (v.background as? Lit)?.touch

    /** [v] presses in to [scale] and bounces back, lit under the thumb if its background is glass. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun attach(v: View, scale: Float = 0.94f) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> down(view, e.x, e.y, scale)
                MotionEvent.ACTION_UP -> up(view, e.x, e.y, true)
                MotionEvent.ACTION_CANCEL -> up(view, e.x, e.y, false)
            }
            false
        }
    }

    fun down(v: View, x: Float, y: Float, scale: Float) {
        waiting.remove(v)?.let { v.removeCallbacks(it) }
        val r = Runnable { waiting.remove(v); Motion.squeeze(v, scale); light(v, x, y, true) }
        waiting[v] = r
        v.postDelayed(r, WAIT_MS)
    }

    /** The finger up: a tap too quick to have shown the press gets a short one; a scroll ([tapped] false) none. */
    fun up(v: View, x: Float, y: Float, tapped: Boolean) {
        val r = waiting.remove(v)
        if (r != null) {
            v.removeCallbacks(r)
            if (!tapped) return
            Motion.squeeze(v, 1f, from = 0.97f)
            light(v, x, y, true)
            light(v, x, y, false)
            return
        }
        Motion.squeeze(v, 1f)
        light(v, x, y, false)
    }

    private fun light(v: View, x: Float, y: Float, down: Boolean) {
        val l = lightOf(v) ?: return
        if (down) { l.x = x; l.y = y }
        val s = springs.getOrPut(v) { Motion.follow(l.k) }
        if (down && !Motion.on) return
        s.to(if (down) 1f else 0f)
        if (runs[v] == null) runs[v] = Motion.run(v, s, { k -> l.k = k.coerceAtLeast(0f); v.invalidate() }) { runs.remove(v) }
    }
}
