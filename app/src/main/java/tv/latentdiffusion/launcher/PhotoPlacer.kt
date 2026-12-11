package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import kotlin.math.max

/** Where an album photo sits on the screen: how far it's zoomed in past filling it, and the photo's point at the middle. */
object Place {
    /** As far in as a photo goes (4 times past filling the screen). */
    const val MAX = 4f

    /** The part of a [pw]×[ph] photo that fills a [w]×[h] screen, placed as [p] says (kept inside the photo). */
    fun src(pw: Int, ph: Int, w: Float, h: Float, p: FloatArray, out: RectF) {
        val s = max(w / pw, h / ph) * p[0].coerceIn(1f, MAX)
        val vw = w / s
        val vh = h / s
        val cx = keep(p[1] * pw, vw / 2f, pw - vw / 2f)
        val cy = keep(p[2] * ph, vh / 2f, ph - vh / 2f)
        out.set(cx - vw / 2f, cy - vh / 2f, cx + vw / 2f, cy + vh / 2f)
    }

    /** As home fits a photo with nothing set: filling the screen, at the Position setting. */
    fun fitted(pw: Int, ph: Int, w: Float, h: Float): FloatArray {
        val f = FloatArray(3)
        HomeBackdrop.fit(pw, ph, w, h, f)
        val vw = w / f[0]
        val vh = h / f[0]
        return floatArrayOf(1f, (f[1] + vw / 2f) / pw, (f[2] + vh / 2f) / ph)
    }

    private fun keep(v: Float, lo: Float, hi: Float) = if (lo >= hi) (lo + hi) / 2f else v.coerceIn(lo, hi)

    /** [src] drawn to fill a new [w]×[h] picture: what home then shows as is. */
    fun render(photo: Bitmap, w: Int, h: Int, p: FloatArray): Bitmap {
        val r = RectF()
        src(photo.width, photo.height, w.toFloat(), h.toFloat(), p, r)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val m = Matrix()
        m.setRectToRect(r, RectF(0f, 0f, w.toFloat(), h.toFloat()), Matrix.ScaleToFit.FILL)
        Canvas(out).drawBitmap(photo, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }
}

/**
 * Place each photo: the album's photos one at a time, full screen and exactly as home will show them.
 * Pinch to size one, drag to move it, double tap to put it back as it was fitted. The dock, low by the
 * thumb: back and forward through them (going round), which one of how many, and Done. Each is kept as
 * you leave it; Back is Done too.
 */
@SuppressLint("ViewConstructor")
class PhotoPlacer(
    ctx: Context,
    private val store: Store,
    private val files: () -> List<File>,
    /** Closed: the names of the photos whose place changed. */
    private val closed: (Set<String>) -> Unit,
) : FrameLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    var isOpen = false
        private set

    private var list: List<File> = emptyList()
    private var index = 0
    private var photo: Bitmap? = null
    private var name: String? = null
    /** The photo before, fading out under the new one. */
    private var old: Bitmap? = null
    private val oldM = Matrix()
    private val fade = Motion.settle(1f)
    private var fadeRun: Motion.Runner? = null
    private var gen = 0

    /** This photo's place as it is now: zoom past filling, and its point at the screen's middle (parts of it). */
    private var z = 1f
    private var cx = 0.5f
    private var cy = 0.5f
    /** Its place when it came up, to know if it moved. */
    private val start = FloatArray(3)
    private val changed = HashSet<String>()

    private val m = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val tmp = RectF()
    private val screen = RectF()
    private val cur = FloatArray(3)

    private val dock = LinearLayout(ctx)
    private val prev = TextView(ctx)
    private val next = TextView(ctx)
    private val count = TextView(ctx)
    private val hint = TextView(ctx)
    private val done = TextView(ctx)

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean {
            zoomBy(g.scaleFactor, g.focusX, g.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            panBy(dx, dy)
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            // Back to how home fitted it.
            val p = photo ?: return true
            val f = Place.fitted(p.width, p.height, width.toFloat(), height.toFloat())
            z = f[0]; cx = f[1]; cy = f[2]
            tick()
            invalidate()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isOpen) return false
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN && hint.alpha > 0f) {
            Motion.glide(hint, Motion.leave(), alpha = 0f)
        }
        return true
    }

    /** The photo's scale on screen (pixels per photo pixel). */
    private fun scaleOf(p: Bitmap) = max(width.toFloat() / p.width, height.toFloat() / p.height) * z

    private fun zoomBy(k: Float, fx: Float, fy: Float) {
        val p = photo ?: return
        val s0 = scaleOf(p)
        // The photo's point under the fingers stays under them.
        val px = cx * p.width + (fx - width / 2f) / s0
        val py = cy * p.height + (fy - height / 2f) / s0
        z = (z * k).coerceIn(1f, Place.MAX)
        val s1 = scaleOf(p)
        cx = (px - (fx - width / 2f) / s1) / p.width
        cy = (py - (fy - height / 2f) / s1) / p.height
        keepInside(p)
        invalidate()
    }

    private fun panBy(dx: Float, dy: Float) {
        val p = photo ?: return
        val s = scaleOf(p)
        cx += dx / s / p.width
        cy += dy / s / p.height
        keepInside(p)
        invalidate()
    }

    /** The screen never shows past the photo's edges. */
    private fun keepInside(p: Bitmap) {
        cur[0] = z; cur[1] = cx; cur[2] = cy
        Place.src(p.width, p.height, width.toFloat(), height.toFloat(), cur, tmp)
        cx = tmp.centerX() / p.width
        cy = tmp.centerY() / p.height
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val k = fade.value.coerceIn(0f, 1f)
        val o = old
        if (o != null && k < 1f) {
            paint.alpha = 255
            c.drawBitmap(o, oldM, paint)
        }
        val p = photo ?: return
        cur[0] = z; cur[1] = cx; cur[2] = cy
        Place.src(p.width, p.height, width.toFloat(), height.toFloat(), cur, tmp)
        screen.set(0f, 0f, width.toFloat(), height.toFloat())
        m.setRectToRect(tmp, screen, Matrix.ScaleToFit.FILL)
        paint.alpha = (255 * k).toInt()
        c.drawBitmap(p, m, paint)
    }

    // ---------------------------------------------------------------- opening, going through, closing

    /** Opens on the album photo [first] (the one showing now), or the first. */
    fun open(first: String) {
        list = files()
        if (list.isEmpty()) return
        changed.clear()
        index = list.indexOfFirst { it.name == first }.coerceAtLeast(0)
        isOpen = true
        visibility = VISIBLE
        alpha = 0f
        hint.alpha = 1f
        photo = null
        old = null
        load(index)
        Motion.glide(this, Motion.sheet(), alpha = 1f)
        dock.translationY = 40f * d
        Motion.glide(dock, Motion.sheet(), y = 0f)
    }

    fun close() {
        if (!isOpen) return
        keep()
        isOpen = false
        Motion.glide(dock, Motion.leave(), y = 40f * d)
        Motion.glide(this, Motion.leave(), alpha = 0f) {
            if (!isOpen) { visibility = GONE; photo = null; old = null }
        }
        closed(HashSet(changed))
    }

    /** Keeps where this photo sits now (or forgets it, back as home fits it). */
    private fun keep() {
        val n = name ?: return
        val p = photo ?: return
        val now = floatArrayOf(z, cx, cy)
        if (same(now, start)) return
        val fitted = Place.fitted(p.width, p.height, width.toFloat(), height.toFloat())
        store.setAlbumPlace(n, if (same(now, fitted)) null else now)
        changed.add(n)
    }

    private fun same(a: FloatArray, b: FloatArray) =
        kotlin.math.abs(a[0] - b[0]) < 0.002f && kotlin.math.abs(a[1] - b[1]) < 0.0015f && kotlin.math.abs(a[2] - b[2]) < 0.0015f

    private fun go(step: Int) {
        if (list.size < 2) return
        tick()
        keep()
        index = (index + step + list.size) % list.size
        load(index)
    }

    /** Reads photo [i] in the background, then fades it in over the one before. */
    private fun load(i: Int) {
        val f = list[i]
        val g = ++gen
        count.text = "${i + 1} of ${list.size}"
        Thread {
            val bmp = try { BitmapFactory.decodeFile(f.absolutePath) } catch (e: Throwable) { null }
            post {
                if (g != gen || !isOpen || bmp == null) return@post
                val was = photo
                if (was != null) { old = was; oldM.set(m) }
                photo = bmp
                name = f.name
                val w = if (width > 0) width.toFloat() else HomeBackdrop.screenSize(context).first.toFloat()
                val h = if (height > 0) height.toFloat() else HomeBackdrop.screenSize(context).second.toFloat()
                val p = store.albumPlace(f.name) ?: Place.fitted(bmp.width, bmp.height, w, h)
                z = p[0]; cx = p[1]; cy = p[2]
                start[0] = z; start[1] = cx; start[2] = cy
                fadeRun?.cancel()
                if (was == null) { fade.snap(1f); invalidate() } else {
                    fade.snap(0f)
                    fade.to(1f)
                    fadeRun = Motion.run(this, fade, { invalidate() }) { old = null; invalidate() }
                }
            }
        }.start()
    }

    private fun tick() {
        if (store.haptics != 0) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    init {
        visibility = GONE
        isClickable = true
        setWillNotDraw(false)

        dock.orientation = LinearLayout.HORIZONTAL
        dock.gravity = Gravity.CENTER_VERTICAL
        dock.isClickable = true
        dock.background = Glass(30f * d, d, Glass.Depth.FLOAT, solid = true)
        dock.setPadding(dp(10), dp(10), dp(10), dp(10))

        fun arrow(t: TextView, s: String, step: Int) {
            t.text = s
            t.gravity = Gravity.CENTER
            t.typeface = Fonts.bodyMedium
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            Lens.plain(t)
            t.setOnClickListener { go(step) }
        }
        arrow(prev, "‹", -1)
        arrow(next, "›", 1)

        val mid = LinearLayout(ctx)
        mid.orientation = LinearLayout.VERTICAL
        mid.gravity = Gravity.CENTER
        count.typeface = Fonts.bodyMedium
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        count.setTextColor(Retro.INK)
        count.gravity = Gravity.CENTER
        count.fontFeatureSettings = "tnum"
        hint.text = "Pinch and drag · double tap to reset"
        hint.typeface = Fonts.body
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        hint.setTextColor(Retro.withAlpha(Retro.INK, 0.6f))
        hint.gravity = Gravity.CENTER
        mid.addView(count)
        mid.addView(hint)

        done.text = "Done"
        done.gravity = Gravity.CENTER
        done.typeface = Fonts.bodyMedium
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        done.setPadding(dp(20), 0, dp(20), 0)
        Lens.main(done)
        done.setOnClickListener { tick(); close() }

        dock.addView(prev, LinearLayout.LayoutParams(dp(52), dp(52)))
        dock.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dock.addView(next, LinearLayout.LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(10) })
        dock.addView(done, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
        addView(dock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(16)
        })
        setOnApplyWindowInsetsListener { _, insets ->
            val bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            (dock.layoutParams as LayoutParams).bottomMargin = bottom + dp(14)
            dock.requestLayout()
            insets
        }
    }
}
