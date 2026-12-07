package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Swipe left on the home screen and a blank pane of frosted glass follows your finger in from the right: the
 * calendar's own glass, edge and spring, from the other side. Draw on it with a finger (two fingers tapped: take
 * back the last line; two fingers swiped right: put it away). The small back button low on the right, Back, or
 * two fingers put it away, and if you drew anything it goes into Notes as a note with your drawing, and the page
 * is blank again. Without Notes it keeps your drawing here for next time.
 */
@SuppressLint("ViewConstructor")
class ScratchPad(
    ctx: Context,
    private val store: Store,
    /** The home screen as it looks now, in screen coordinates (blurred into the glass). */
    private val drawHome: (Canvas) -> Unit,
    /** "Saved to Notes" and the like, on the home screen's pill. */
    private val say: (String) -> Unit,
) : View(ctx) {

    private val d = resources.displayMetrics.density

    var isOpen = false
        private set

    /** The pane's width (the screen) and the soft shadow it casts past its left edge, to the left of it here. */
    private val paneW get() = resources.displayMetrics.widthPixels
    private val shadowW = (26f * d).toInt()
    /** Where the pane starts in this view (the shadow sits before it). */
    private val px0 get() = shadowW.toFloat()
    /** How far in from the pane's edge the frost thins out into clear glass. */
    private val clearW = 34f * d
    private val fullW get() = (paneW + shadowW).toFloat()

    /** Each line as x, y pairs in pixels across the pane. */
    private val strokes = ArrayList<FloatArray>()
    private var live: ArrayList<Float>? = null
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Retro.INK
        strokeWidth = 3.2f * d
    }
    private val path = Path()
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /** The small round back button, low on the right. */
    private val backR = RectF()
    private val btnFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val chevron = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevPath = Path()
    private var bottomInset = 0
    private var backDown = false
    private var backPress = 0f

    init {
        visibility = INVISIBLE
        translationX = paneW.toFloat()
        setOnApplyWindowInsetsListener { _, insets ->
            bottomInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            insets
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Wider than the screen: the shadow sits just past the pane's left edge (off screen once it's open).
        super.onMeasure(MeasureSpec.makeMeasureSpec(fullW.toInt(), MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    // ---------------------------------------------------------------- sliding in and out

    /** The pane follows a spring, so it keeps the speed you let go at and settles without a jolt. */
    private val slide = Spring(230f, 0.9f, 0.4f) { x -> setPane(x) }.apply { minX = -shadowW.toFloat() }
    /** How far the pane moves per finger movement, so it's fully in by the time your finger reaches the edge. */
    private var dragGain = 1f

    private val openX get() = -shadowW.toFloat()
    private val hiddenX get() = paneW.toFloat()

    /** How far in the pane is, 0 (hidden off the right) to 1 (covering the screen). */
    private val progress get() = ((hiddenX - translationX) / fullW).coerceIn(0f, 1f)

    private fun setPane(x: Float) {
        translationX = x
        invalidate()
    }

    /** The first move of a swipe left on home ([fromX]: where the finger is): ready off-screen to the right. */
    fun beginDrag(fromX: Float) {
        slide.stop()
        refreshGlass()
        lookForNotes()
        if (!isOpen) {
            restore()
            setPane(hiddenX)
        }
        dragGain = (fullW / max(1f, fromX)).coerceIn(1f, 1.9f)
        visibility = VISIBLE
    }

    /** Follows the finger: [dx] is how far it has moved left. */
    fun dragTo(dx: Float) {
        setPane(max(openX, hiddenX - dx * dragGain))
    }

    /** Let go: open if it's mostly in or flicked in (leftward is negative), otherwise slide back. */
    fun release(vx: Float) {
        val v = vx * dragGain
        if (vx < -500f * d || (progress > 0.42f && vx < 300f * d)) open(v) else slideOut(v)
    }

    fun open(v: Float = 0f) {
        if (!isOpen && visibility != VISIBLE) { restore(); refreshGlass(); lookForNotes(); setPane(hiddenX) }
        isOpen = true
        visibility = VISIBLE
        slide.start(translationX, v, openX) {}
    }

    private fun slideOut(v: Float = 0f) {
        isOpen = false
        live = null
        slide.start(translationX, max(v, 0f), hiddenX) { if (!isOpen) visibility = INVISIBLE }
    }

    fun hide() = close()

    /** Back, the back button, or two fingers swiped right: what you drew goes into Notes, the page clears. */
    fun close(v: Float = 0f) {
        if (!isOpen) return
        live = null
        if (strokes.isNotEmpty()) {
            if (notesThere && sendToNotes()) {
                strokes.clear()
                store.scratch = ""
                say("Saved to Notes")
            } else {
                store.scratch = inkJson()
                if (!notesThere) say("Kept here (Notes isn't installed)")
            }
        } else store.scratch = ""
        slideOut(v)
    }

    /** A small spring (stiffness in 1/s², damping ratio), stepped each frame; never overshoots past fully in. */
    private inner class Spring(
        val k: Float,
        val zeta: Float,
        val eps: Float,
        val apply: (Float) -> Unit,
    ) : android.view.Choreographer.FrameCallback {
        private var x = 0f
        private var v = 0f
        private var target = 0f
        private var last = 0L
        private var running = false
        private var done: () -> Unit = {}
        var minX = -Float.MAX_VALUE

        fun start(from: Float, velocity: Float, to: Float, onDone: () -> Unit) {
            x = from; v = velocity; target = to; done = onDone
            if (!running) {
                running = true
                last = 0L
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }

        fun stop() {
            if (!running) return
            running = false
            android.view.Choreographer.getInstance().removeFrameCallback(this)
        }

        override fun doFrame(t: Long) {
            if (!running) return
            val dt = if (last == 0L) 1f / 60f else ((t - last) / 1e9f).coerceIn(0f, 1f / 24f)
            last = t
            val c = 2f * zeta * sqrt(k)
            val h = dt / 4f
            repeat(4) {
                v += (-k * (x - target) - c * v) * h
                x += v * h
                if (x < minX) { x = minX; if (v < 0f) v = 0f }
            }
            if (abs(x - target) < eps && abs(v) < eps * 30f) {
                x = target
                running = false
                apply(x)
                done()
                return
            }
            apply(x)
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ---------------------------------------------------------------- the glass (the calendar's, mirrored)

    /** The home screen as it was when the pane came in (sharp), and the same deeply blurred and smoked. */
    private val content = android.graphics.RenderNode("scratch-home")
    private val behind = android.graphics.RenderNode("scratch-glass")
    private var behindOk = false
    private val loc = IntArray(2)
    private val veil = Paint()
    private val frost = Paint().apply { shader = GlassDrawable.noise(); alpha = 22 }
    private val clearMask = Paint()
    private val sheen = Paint()
    private val spec = Paint()
    private val specM = android.graphics.Matrix()
    private val shade = Paint()
    private var shadersFor = -1

    private fun refreshGlass() {
        val dm = HomeBackdrop.screenSize(context)
        val w = max(1, dm.first)
        val h = max(1, dm.second)
        content.setPosition(0, 0, w, h)
        val rc = content.beginRecording(w, h)
        try {
            drawHome(rc)
        } catch (e: Exception) {
        } finally {
            content.endRecording()
        }
        behind.setPosition(0, 0, w, h)
        val bc = behind.beginRecording(w, h)
        bc.drawRenderNode(content)
        behind.endRecording()
        val r = 34f * d
        behind.setRenderEffect(android.graphics.RenderEffect.createChainEffect(
            android.graphics.RenderEffect.createColorFilterEffect(GLASS_TINT),
            android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.CLAMP),
        ))
        behindOk = true
        invalidate()
    }

    private fun edgeShaders(h: Int) {
        if (shadersFor == h) return
        shadersFor = h
        val x0 = px0
        val x1 = px0 + clearW
        // The frost thins out smoothly toward the edge (no line where it changes).
        clearMask.shader = android.graphics.LinearGradient(x0, 0f, x1, 0f,
            intArrayOf(Retro.withAlpha(Color.BLACK, 0.78f), Retro.withAlpha(Color.BLACK, 0.5f), Retro.withAlpha(Color.BLACK, 0.14f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.22f, 0.6f, 1f), android.graphics.Shader.TileMode.CLAMP)
        clearMask.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        // A soft sheen gathering at the edge, where the glass catches the light.
        sheen.shader = android.graphics.LinearGradient(x0, 0f, x0 + clearW * 0.5f, 0f,
            Retro.withAlpha(Color.WHITE, 0.09f), Color.TRANSPARENT, android.graphics.Shader.TileMode.CLAMP)
        // A fine highlight that slides along the edge as the pane moves.
        spec.shader = android.graphics.LinearGradient(0f, -h * 0.5f, 0f, h * 0.5f,
            intArrayOf(Retro.withAlpha(Color.WHITE, 0.06f), Retro.withAlpha(Color.WHITE, 0.32f), Retro.withAlpha(Color.WHITE, 0.06f)),
            floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
        shade.shader = android.graphics.LinearGradient(0f, 0f, x0, 0f,
            intArrayOf(Color.TRANSPARENT, Retro.withAlpha(Retro.BG, 0.08f), Retro.withAlpha(Retro.BG, 0.24f)),
            floatArrayOf(0f, 0.65f, 1f), android.graphics.Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val x0 = px0
        val w = paneW.toFloat()
        val h = height.toFloat()
        val glass = behindOk && c.isHardwareAccelerated
        if (glass) {
            // Keep what's behind exactly where it is on screen while the pane slides.
            getLocationOnScreen(loc)
            c.save()
            c.clipRect(x0, 0f, x0 + w, h)
            c.translate(-loc[0].toFloat(), -loc[1].toFloat())
            c.drawRenderNode(behind)
            c.restore()
            veil.color = Retro.withAlpha(Retro.BG, 0.2f)
        } else {
            veil.color = Retro.withAlpha(Retro.SHEET, 0.97f)
        }
        c.drawRect(x0, 0f, x0 + w, h, veil)
        c.drawRect(x0, 0f, x0 + w, h, frost)

        // The leading edge, while it's on screen: the frost thins into clear glass (the home screen shows
        // through sharper there, bent a touch), with a soft sheen and a fine highlight right at the edge.
        val edgeA = ((1f - progress) / 0.1f).coerceIn(0f, 1f)
        if (edgeA > 0.01f) {
            edgeShaders(height)
            if (glass) {
                val xe = kotlin.math.ceil(x0 + clearW)
                val sc = c.saveLayer(x0, 0f, xe, h, null)
                c.save()
                c.translate(-loc[0].toFloat(), -loc[1].toFloat())
                c.scale(1.05f, 1f, loc[0] + x0, 0f)
                c.drawRenderNode(content)
                c.restore()
                clearMask.alpha = (255 * edgeA).toInt()
                c.drawRect(x0 - 1f, 0f, xe + 4f, h, clearMask) // covers the layer's every pixel
                c.restoreToCount(sc)
            }
            sheen.alpha = (255 * edgeA).toInt()
            c.drawRect(x0, 0f, x0 + clearW, h, sheen)
            specM.setTranslate(0f, h * (0.25f + 0.5f * progress))
            spec.shader?.setLocalMatrix(specM)
            spec.alpha = (255 * edgeA).toInt()
            c.drawRect(x0, 0f, x0 + 0.8f * d, h, spec)
            c.drawRect(0f, 0f, x0, h, shade)
        }

        c.save()
        c.translate(x0, 0f)
        for (s in strokes) drawLine(c, s, s.size)
        live?.let { l -> drawLine(c, FloatArray(l.size) { l[it] }, l.size) }
        if (strokes.isEmpty() && live == null) {
            // A quiet word in the middle until you start.
            hint.typeface = Fonts.display
            hint.textSize = 30f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.28f)
            c.drawText("Draw anything", w / 2f, h * 0.45f, hint)
            hint.typeface = Fonts.body
            hint.textSize = 14f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.22f)
            c.drawText(if (notesThere) "Back keeps it in Notes" else "Back puts it away", w / 2f, h * 0.45f + 30f * d, hint)
        }
        drawBack(c, w, h)
        c.restore()
    }

    /** The back button: a small round of lighter glass with a chevron, low on the right by your thumb. */
    private fun drawBack(c: Canvas, w: Float, h: Float) {
        val size = 46f * d
        val right = w - 20f * d
        val bottom = h - bottomInset - 18f * d
        backR.set(right - size, bottom - size, right, bottom)
        val s = 1f - 0.08f * backPress
        val cx = backR.centerX()
        val cy = backR.centerY()
        val rad = size / 2f * s
        btnFill.color = Retro.withAlpha(Color.WHITE, 0.08f + 0.08f * backPress)
        c.drawCircle(cx, cy, rad, btnFill)
        btnLine.strokeWidth = max(1f, 0.8f * d)
        btnLine.color = Retro.withAlpha(Color.WHITE, 0.2f)
        c.drawCircle(cx, cy, rad, btnLine)
        chevron.strokeWidth = 2.2f * d
        chevron.color = Retro.withAlpha(Retro.INK, 0.85f)
        val a = 6f * d * s
        chevPath.reset()
        chevPath.moveTo(cx + a * 0.45f, cy - a)
        chevPath.lineTo(cx - a * 0.55f, cy)
        chevPath.lineTo(cx + a * 0.45f, cy + a)
        c.drawPath(chevPath, chevron)
    }

    /** A smooth line through the points (midpoints joined by curves). */
    private fun drawLine(c: Canvas, p: FloatArray, n: Int) {
        if (n < 4) return
        path.reset()
        path.moveTo(p[0], p[1])
        var i = 2
        while (i + 3 < n) {
            val mx = (p[i] + p[i + 2]) / 2f
            val my = (p[i + 1] + p[i + 3]) / 2f
            path.quadTo(p[i], p[i + 1], mx, my)
            i += 2
        }
        path.lineTo(p[n - 2], p[n - 1])
        c.drawPath(path, ink)
    }

    // ---------------------------------------------------------------- touch: draw, two fingers to undo or put away

    private var twoFingers = false
    /** Two fingers moving right: the pane follows them out. */
    private var closing = false
    private var twoX0 = 0f
    private var paneAt = 0f
    private var lastX = 0f
    private var lastT = 0L
    private var vx = 0f

    private fun meanX(e: MotionEvent): Float {
        var s = 0f
        for (i in 0 until e.pointerCount) s += e.getRawX(i)
        return s / max(1, e.pointerCount)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isOpen) return true
        val x = e.x - px0
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                slide.stop()
                twoFingers = false
                closing = false
                val hit = 8f * d
                if (x >= backR.left - hit && x <= backR.right + hit && e.y >= backR.top - hit && e.y <= backR.bottom + hit) {
                    backDown = true
                    backPress = 1f
                    invalidate()
                    return true
                }
                live = arrayListOf(x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger: this wasn't a line. Tapped: take back the last one; swiped right: put it away.
                if (backDown) return true
                live = null
                twoFingers = true
                twoX0 = meanX(e)
                paneAt = translationX
                lastX = twoX0; lastT = e.eventTime; vx = 0f
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (backDown) {
                    val inside = x >= backR.left - 16f * d && x <= backR.right + 16f * d && e.y >= backR.top - 16f * d && e.y <= backR.bottom + 16f * d
                    val p = if (inside) 1f else 0f
                    if (p != backPress) { backPress = p; invalidate() }
                    return true
                }
                if (twoFingers) {
                    val mx = meanX(e)
                    if (e.eventTime > lastT) vx = (mx - lastX) / ((e.eventTime - lastT) / 1000f) * 0.6f + vx * 0.4f
                    lastX = mx; lastT = e.eventTime
                    val dx = mx - twoX0
                    if (!closing && dx > 24f * d) closing = true
                    if (closing) setPane(max(openX, paneAt + dx))
                    return true
                }
                val l = live ?: return true
                for (hh in 0 until e.historySize) { l.add(e.getHistoricalX(hh) - px0); l.add(e.getHistoricalY(hh)) }
                l.add(x); l.add(e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (backDown) {
                    backDown = false
                    val go = backPress > 0.5f
                    backPress = 0f
                    invalidate()
                    if (go) {
                        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        close()
                    }
                    return true
                }
                if (closing) {
                    closing = false
                    twoFingers = false
                    if (vx > 450f * d || (progress < 0.6f && vx > -300f * d)) close(vx) else open(vx)
                    return true
                }
                if (twoFingers) {
                    if (strokes.isNotEmpty()) {
                        strokes.removeAt(strokes.size - 1)
                        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                } else live?.let { l ->
                    // A tap is a dot.
                    if (l.size == 2) { l.add(l[0] + 0.5f); l.add(l[1] + 0.5f) }
                    strokes.add(l.toFloatArray())
                }
                live = null
                twoFingers = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                live = null
                twoFingers = false
                backDown = false
                backPress = 0f
                if (closing) { closing = false; open() }
                invalidate()
            }
        }
        return true
    }

    // ---------------------------------------------------------------- keeping and sending

    /** Whether Notes is installed, looked at each time the pane comes in (not every frame). */
    private var notesThere = false
    private fun lookForNotes() {
        notesThere = try { context.packageManager.getPackageInfo(NOTES, 0); true } catch (e: Exception) { false }
    }

    /** Every length as a part of the page's width, the way Notes keeps drawings. */
    private fun inkJson(): String {
        val w = max(1f, paneW.toFloat())
        val k = JSONArray()
        for (s in strokes) {
            val p = JSONArray()
            for (v in s) p.put(Math.round(v / w * 10000f) / 10000.0)
            k.put(JSONObject().put("c", Retro.INK).put("w", Math.round(ink.strokeWidth / w * 10000f) / 10000.0).put("p", p))
        }
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        return JSONObject().put("tall", Math.round(h / w * 1000f) / 1000.0).put("k", k).toString()
    }

    /** Brings back a drawing kept from before (Notes wasn't there to take it). */
    private fun restore() {
        strokes.clear()
        val j = store.scratch
        if (!j.startsWith("{")) return
        try {
            val w = paneW.toFloat()
            val a = JSONObject(j).getJSONArray("k")
            for (i in 0 until a.length()) {
                val p = a.getJSONObject(i).getJSONArray("p")
                strokes.add(FloatArray(p.length()) { (p.getDouble(it) * w).toFloat() })
            }
        } catch (e: Exception) { }
    }

    /** Hands the drawing to Notes quietly; Notes checks it really came from Pane. */
    private fun sendToNotes(): Boolean = try {
        val i = Intent(NOTES_ACTION).setPackage(NOTES).putExtra(EXTRA_INK, inkJson())
        if (Build.VERSION.SDK_INT >= 34) {
            val opts = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }
            context.sendBroadcast(i, null, opts.toBundle())
            true
        } else false
    } catch (e: Exception) { false }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        shadersFor = -1
        if (!isOpen && visibility != VISIBLE) translationX = hiddenX
    }

    companion object {
        const val NOTES = "com.theprobyte.notes"
        const val NOTES_ACTION = "com.theprobyte.notes.FROM_PANE"
        const val EXTRA_INK = "com.theprobyte.notes.extra.INK"
        /** Smoked glass: a little less color and light than what's behind (the calendar's). */
        private val GLASS_TINT = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
            setSaturation(0.8f)
            postConcat(android.graphics.ColorMatrix(floatArrayOf(
                0.78f, 0f, 0f, 0f, 10f,
                0f, 0.78f, 0f, 0f, 9f,
                0f, 0f, 0.78f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f,
            )))
        })
    }
}
