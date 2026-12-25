package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Swipe left on the home screen and a blank pane of frosted glass follows your finger in from the right: the
 * calendar's own glass, edge and spring, from the other side. Draw on it with a finger (two fingers tapped: take
 * back the last line; two fingers swiped right: put it away). Low on the right, three small round buttons: the
 * pen's options (colour, thickness, the eraser and Clear page, in a card that rises over them), Aa (type words in the middle of the
 * page instead) and back. Back, the back button, or two fingers put it away, and what you drew and typed goes
 * into Notes as a new note, and the page is blank again. Without Notes it keeps it here for next time.
 */
@SuppressLint("ViewConstructor")
class ScratchPad(
    ctx: Context,
    private val store: Store,
    /** The home screen as it looks now, in screen coordinates (blurred into the glass). */
    private val drawHome: (Canvas) -> Unit,
    /** "Saved to Notes" and the like, on the home screen's pill, with its action ("Open", "Undo") and what it does. */
    private val say: (String, String, (() -> Unit)?) -> Unit,
) : FrameLayout(ctx) {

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

    /** Set by home: puts the drawing (its lines, in dp) and the words on home as widgets, ready to place. False if it couldn't. */
    var onPin: ((List<Triple<Int, Float, FloatArray>>, String) -> Boolean)? = null

    /** One line drawn: its colour, its width in pixels, and its points as x, y pairs across the pane. */
    private class Line(val color: Int, val w: Float, val p: FloatArray)

    private val strokes = ArrayList<Line>()
    private var live: ArrayList<Float>? = null

    /** What two fingers tapped take back: a line drawn, or lines rubbed out or cleared (and the words cleared). */
    private class Step(val added: Line?, val removed: List<Pair<Int, Line>>, val words: String? = null)
    private val steps = ArrayList<Step>()
    /** The page last pinned to home, so two fingers tapped on the empty pad bring it back. */
    private var pinned: Step? = null
    /** The eraser: a finger rubs out whole lines it passes over. */
    private var erasing = false
    private var rubbing: ArrayList<Pair<Int, Line>>? = null
    private var rubX = 0f
    private var rubY = 0f
    private val rubRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    /** The pen as the options card set it. */
    private val penColor get() = colors()[store.scratchColor.coerceIn(0, COLOURS - 1)]
    private val penWidth get() = SIZES[store.scratchSize.coerceIn(0, SIZES.size - 1)] * d

    /** Cream, the rings' colours (they follow the wallpaper), then a blue and a pink. */
    private fun colors() = intArrayOf(
        Retro.INK, Retro.RING[0], Retro.RING[1], Retro.RING[2], Retro.RING[3], Retro.RING[4],
        Color.parseColor("#5FA8D3"), Color.parseColor("#C98BB0"),
    )

    /** Words typed in the middle of the page (Aa). */
    private val words = EditText(ctx)
    private var typing = false

    /** The keyboard's height and the gesture bar's, so the buttons and the words stay above them. */
    private var imeH = 0
    private var navH = 0

    // ---------------------------------------------------------------- buttons and the options card (drawn)

    private val btn = Array(3) { RectF() } // 0 back, 1 Aa, 2 options
    private val btnFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chevPath = Path()
    /** Which button the finger is on (-1 none), and whether it's still over it. */
    private var pressed = -1
    private var pressIn = false

    /** The options card: 0 tucked away … 1 risen over the buttons. */
    private val optP = Spring(0f, 420f, 0.8f)
    private var optOpen = false
    private val card = RectF()
    private val cardFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val swatchAt = FloatArray(COLOURS)
    private val sizeAt = FloatArray(SIZES.size)
    private var rowColours = 0f
    private var rowSizes = 0f
    private var lastFrame = 0L

    // ---------------------------------------------------------------- sliding in and out

    /** The pane follows a spring, so it keeps the speed you let go at and settles without a jolt. */
    private val slide = PaneSpring(230f, 0.9f, 0.4f) { x -> setPane(x) }.apply { minX = -shadowW.toFloat() }
    /** How far the pane moves per finger movement, so it's fully in by the time your finger reaches the edge. */
    private var dragGain = 1f

    private val openX get() = -shadowW.toFloat()
    private val hiddenX get() = paneW.toFloat()

    /** How far in the pane is, 0 (hidden off the right) to 1 (covering the screen). */
    private val progress get() = ((hiddenX - translationX) / fullW).coerceIn(0f, 1f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Wider than the screen: the shadow sits just past the pane's left edge (off screen once it's open).
        super.onMeasure(MeasureSpec.makeMeasureSpec(fullW.toInt(), MeasureSpec.EXACTLY), heightMeasureSpec)
    }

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
        stopTyping()
        showOptions(false)
        slide.start(translationX, max(v, 0f), hiddenX) { if (!isOpen) visibility = INVISIBLE }
    }

    fun hide() = close()

    /** Back, the back button, or two fingers swiped right: what you drew and typed goes into Notes, the page clears. */
    fun close(v: Float = 0f) {
        if (!isOpen) return
        live = null
        stopTyping()
        val text = words.text.toString().trim()
        var tell: (() -> Unit)? = null
        if (strokes.isNotEmpty() || text.isNotEmpty()) {
            if (notesThere && sendToNotes(text)) {
                strokes.clear()
                steps.clear()
                words.setText("")
                words.visibility = GONE
                store.scratch = ""
                tell = {
                    say("Saved to Notes", "Open") {
                        // Straight to Notes, where the new note is at the top.
                        try {
                            context.packageManager.getLaunchIntentForPackage(NotesLink.APP)?.let { context.startActivity(it) }
                        } catch (e: Exception) { }
                    }
                }
            } else {
                store.scratch = keptJson()
                if (!notesThere) tell = { say("Kept here (Notes isn't installed)", "OK", null) }
            }
        } else store.scratch = ""
        slideOut(v)
        // Said once the pad is on its way (the pill sits where home has it, not over the pad's buttons).
        tell?.invoke()
    }

    /** A small spring (stiffness in 1/s², damping ratio), stepped each frame; never overshoots past fully in. */
    private inner class PaneSpring(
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
        if (HomeBackdrop.soft) { behindOk = false; invalidate(); return }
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
        for (s in strokes) drawLine(c, s.p, s.p.size, s.color, s.w)
        live?.let { l -> drawLine(c, FloatArray(l.size) { l[it] }, l.size, penColor, penWidth) }
        if (rubbing != null) {
            // Where the eraser is under your finger.
            rubRing.strokeWidth = 1.5f * d
            rubRing.color = Retro.withAlpha(Retro.INK, 0.55f)
            c.drawCircle(rubX, rubY, RUB * d, rubRing)
        }
        if (strokes.isEmpty() && live == null && !typing && words.text.isNullOrEmpty()) {
            // A quiet word in the middle until you start.
            val mid = (h - imeH) * 0.45f
            hint.typeface = Fonts.display
            hint.textSize = 30f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.28f)
            c.drawText("Draw anything", w / 2f, mid, hint)
            hint.typeface = Fonts.body
            hint.textSize = 14f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.22f)
            c.drawText(if (notesThere) "Back keeps it in Notes" else "Back puts it away", w / 2f, mid + 30f * d, hint)
        }
        c.restore()
    }

    override fun dispatchDraw(c: Canvas) {
        super.dispatchDraw(c) // the words
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 1f / 60f else ((now - lastFrame) / 1e9f).coerceIn(0f, 1f / 24f)
        lastFrame = now
        val moving = optP.step(dt * Motion.speed, now / 1_000_000L)
        c.save()
        c.translate(px0, 0f)
        drawButtons(c, paneW.toFloat(), height.toFloat())
        drawOptions(c, paneW.toFloat())
        c.restore()
        if (moving) postInvalidateOnAnimation() else lastFrame = 0L
    }

    /** Three small rounds of lighter glass, low on the right by your thumb: options, Aa, back. */
    private fun drawButtons(c: Canvas, w: Float, h: Float) {
        val size = 46f * d
        val gap = 10f * d
        val bottom = h - max(imeH, navH) - 18f * d
        var right = w - 20f * d
        for (i in 0 until 3) {
            btn[i].set(right - size, bottom - size, right, bottom)
            right -= size + gap
        }
        for (i in 0 until 3) {
            val r = btn[i]
            val on = (i == 1 && typing) || (i == 2 && optOpen)
            val press = if (pressed == i && pressIn) 1f else 0f
            val s = 1f - 0.08f * press
            val cx = r.centerX()
            val cy = r.centerY()
            val rad = size / 2f * s
            btnFill.color = Retro.withAlpha(Color.WHITE, 0.08f + 0.08f * press + (if (on) 0.1f else 0f))
            c.drawCircle(cx, cy, rad, btnFill)
            btnLine.strokeWidth = max(1f, 0.8f * d)
            btnLine.color = Retro.withAlpha(if (on) Retro.INK else Color.WHITE, if (on) 0.5f else 0.2f)
            c.drawCircle(cx, cy, rad, btnLine)
            when (i) {
                0 -> {
                    glyph.strokeWidth = 2.2f * d
                    glyph.color = Retro.withAlpha(Retro.INK, 0.85f)
                    val a = 6f * d * s
                    chevPath.reset()
                    chevPath.moveTo(cx + a * 0.45f, cy - a)
                    chevPath.lineTo(cx - a * 0.55f, cy)
                    chevPath.lineTo(cx + a * 0.45f, cy + a)
                    c.drawPath(chevPath, glyph)
                }
                1 -> {
                    glyphText.typeface = Fonts.display
                    glyphText.textSize = 17f * d * s
                    glyphText.color = Retro.withAlpha(Retro.INK, 0.9f)
                    c.drawText("Aa", cx, cy + glyphText.textSize * 0.35f, glyphText)
                }
                else -> if (erasing) {
                    // The eraser: an empty round.
                    glyph.strokeWidth = 1.8f * d
                    glyph.color = Retro.withAlpha(Retro.INK, 0.85f)
                    c.drawCircle(cx, cy, 7f * d * s, glyph)
                } else {
                    // The pen as it is: its colour, as thick as it draws (within reason).
                    dot.color = penColor
                    c.drawCircle(cx, cy, (penWidth / 2f).coerceIn(3f * d, 7f * d) * s, dot)
                }
            }
        }
    }

    /** The pen's colours and thicknesses, in a card that rises over the buttons. */
    private fun drawOptions(c: Canvas, w: Float) {
        val p = optP.value
        if (p <= 0.01f) return
        val a = p.coerceIn(0f, 1f)
        val ch = 186f * d
        val bottom = btn[0].top - 12f * d + (1f - p) * 24f * d
        card.set(16f * d, bottom - ch, w - 16f * d, bottom)
        val r = 26f * d
        cardFill.color = Retro.withAlpha(Retro.SHEET, 0.78f * a)
        c.drawRoundRect(card, r, r, cardFill)
        cardRim.strokeWidth = max(1f, 0.8f * d)
        cardRim.color = Retro.withAlpha(Color.WHITE, 0.14f * a)
        c.drawRoundRect(card, r, r, cardRim)

        val inner = card.width() - 40f * d
        // Colours along the top row.
        rowColours = card.top + 38f * d
        val cols = colors()
        val chosen = if (erasing) -1 else store.scratchColor.coerceIn(0, COLOURS - 1)
        for (i in 0 until COLOURS) {
            val x = card.left + 20f * d + inner * (i + 0.5f) / COLOURS
            swatchAt[i] = x
            dot.color = Retro.withAlpha(cols[i], a)
            c.drawCircle(x, rowColours, 13f * d, dot)
            if (i == chosen) {
                btnLine.strokeWidth = 2f * d
                btnLine.color = Retro.withAlpha(Retro.INK, 0.9f * a)
                c.drawCircle(x, rowColours, 18f * d, btnLine)
            }
        }
        // Thicknesses along the bottom row, each a dot as wide as it draws, in the pen's colour.
        rowSizes = card.top + 94f * d
        val size = if (erasing) -1 else store.scratchSize.coerceIn(0, SIZES.size - 1)
        for (i in SIZES.indices) {
            val x = card.left + 20f * d + inner * (i + 0.5f) / SIZES.size
            sizeAt[i] = x
            if (i == size) {
                btnFill.color = Retro.withAlpha(Color.WHITE, 0.12f * a)
                c.drawCircle(x, rowSizes, 19f * d, btnFill)
            }
            dot.color = Retro.withAlpha(penColor, a)
            c.drawCircle(x, rowSizes, max(1.5f * d, SIZES[i] * d / 2f), dot)
        }
        // The eraser, Clear page and Pin to home, side by side along the bottom.
        val pb = card.bottom - 16f * d
        val pw = (card.width() - 32f * d - 16f * d) / 3f
        for (k in pills.indices) {
            val l = card.left + 16f * d + k * (pw + 8f * d)
            pills[k].set(l, pb - 42f * d, l + pw, pb)
        }
        val canClear = strokes.isNotEmpty() || !words.text.isNullOrEmpty()
        for ((k, rr) in pills.withIndex()) {
            val lit = k == 0 && erasing
            btnFill.color = Retro.withAlpha(Color.WHITE, (if (lit) 0.18f else 0.07f) * a)
            c.drawRoundRect(rr, rr.height() / 2f, rr.height() / 2f, btnFill)
            btnLine.strokeWidth = max(1f, 0.8f * d)
            btnLine.color = Retro.withAlpha(if (lit) Retro.INK else Color.WHITE, (if (lit) 0.5f else 0.16f) * a)
            c.drawRoundRect(rr, rr.height() / 2f, rr.height() / 2f, btnLine)
            pillText.typeface = Fonts.bodyMedium
            pillText.textSize = 14f * d
            pillText.color = Retro.withAlpha(Retro.INK, (if (k > 0 && !canClear) 0.35f else 0.9f) * a)
            c.drawText(PILLS[k], rr.centerX(), rr.centerY() + pillText.textSize * 0.35f, pillText)
        }
    }

    /** Eraser, Clear page, Pin to home. */
    private val pills = Array(3) { RectF() }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    private fun showOptions(on: Boolean) {
        if (optOpen == on) return
        optOpen = on
        optP.to(if (on) 1f else 0f)
        lastFrame = 0L
        invalidate()
    }

    /** A smooth line through the points (midpoints joined by curves). */
    private fun drawLine(c: Canvas, p: FloatArray, n: Int, color: Int, width: Float) {
        if (n < 4) return
        ink.color = color
        ink.strokeWidth = width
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

    // ---------------------------------------------------------------- words (Aa)

    private fun startTyping() {
        showOptions(false)
        typing = true
        words.visibility = VISIBLE
        words.isFocusableInTouchMode = true
        words.requestFocus()
        words.setSelection(words.text.length)
        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(words, 0)
        invalidate()
    }

    private fun stopTyping() {
        if (!typing) return
        typing = false
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(words.windowToken, 0)
        words.clearFocus()
        words.isFocusableInTouchMode = false
        if (words.text.isNullOrEmpty()) words.visibility = GONE
        invalidate()
    }

    private val hitR = Rect()
    private fun onWords(e: MotionEvent): Boolean {
        if (words.visibility != VISIBLE) return false
        words.getHitRect(hitR)
        hitR.inset((-12f * d).toInt(), (-12f * d).toInt())
        return hitR.contains(e.x.toInt(), e.y.toInt())
    }

    // ---------------------------------------------------------------- touch: draw, buttons, two fingers to undo or put away

    private var twoFingers = false
    /** Two fingers moving right: the pane follows them out. */
    private var closing = false
    /** This touch only ended typing or tucked the options away: it draws nothing. */
    private var spent = false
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

    private fun buttonAt(x: Float, y: Float, slop: Float): Int {
        for (i in 0 until 3) {
            val r = btn[i]
            if (x >= r.left - slop && x <= r.right + slop && y >= r.top - slop && y <= r.bottom + slop) return i
        }
        return -1
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        // While typing, a touch on the words is theirs (the cursor, selecting); everything else is the pad's.
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return !(typing && onWords(e))
        return false
    }

    private fun tapOptions(x: Float, y: Float): Boolean {
        if (!optOpen || !card.contains(x, y)) return false
        val pad = 6f * d
        if (abs(y - rowColours) < 24f * d) {
            // A colour (or thickness) picks the pen up again, off the eraser.
            val i = swatchAt.indices.minByOrNull { abs(swatchAt[it] - x) } ?: return true
            if (store.scratchColor != i || erasing) { store.scratchColor = i; erasing = false; tick() }
        } else if (abs(y - rowSizes) < 24f * d) {
            val i = sizeAt.indices.minByOrNull { abs(sizeAt[it] - x) } ?: return true
            if (store.scratchSize != i || erasing) { store.scratchSize = i; erasing = false; tick() }
        } else when (pills.indexOfFirst { x >= it.left - pad && x <= it.right + pad && y >= it.top - pad && y <= it.bottom + pad }) {
            0 -> {
                erasing = !erasing
                tick()
                // On: the card tucks away so you can rub out straight away.
                if (erasing) showOptions(false)
            }
            1 -> clearPage()
            2 -> pinPage()
        }
        invalidate()
        return true
    }

    private fun tick() {
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
                spent = false
                pressed = buttonAt(x, e.y, 8f * d)
                if (pressed >= 0) {
                    pressIn = true
                    invalidate()
                    return true
                }
                if (optOpen) {
                    // In the card: pick. Anywhere else: tuck it away (no line).
                    if (!tapOptions(x, e.y)) showOptions(false)
                    spent = true
                    return true
                }
                if (typing) {
                    stopTyping()
                    spent = true
                    return true
                }
                if (erasing) {
                    rubbing = ArrayList()
                    rub(x, e.y)
                    return true
                }
                live = arrayListOf(x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger: this wasn't a line. Tapped: take back the last one; swiped right: put it away.
                if (pressed >= 0 || spent) return true
                live = null
                endRub()
                twoFingers = true
                twoX0 = meanX(e)
                paneAt = translationX
                lastX = twoX0; lastT = e.eventTime; vx = 0f
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressed >= 0) {
                    val inside = buttonAt(x, e.y, 16f * d) == pressed
                    if (inside != pressIn) { pressIn = inside; invalidate() }
                    return true
                }
                if (spent) return true
                if (twoFingers) {
                    val mx = meanX(e)
                    if (e.eventTime > lastT) vx = (mx - lastX) / ((e.eventTime - lastT) / 1000f) * 0.6f + vx * 0.4f
                    lastX = mx; lastT = e.eventTime
                    val dx = mx - twoX0
                    if (!closing && dx > 24f * d) closing = true
                    if (closing) setPane(max(openX, paneAt + dx))
                    return true
                }
                if (rubbing != null) {
                    for (hh in 0 until e.historySize) rub(e.getHistoricalX(hh) - px0, e.getHistoricalY(hh))
                    rub(x, e.y)
                    return true
                }
                val l = live ?: return true
                for (hh in 0 until e.historySize) { l.add(e.getHistoricalX(hh) - px0); l.add(e.getHistoricalY(hh)) }
                l.add(x); l.add(e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (pressed >= 0) {
                    val which = if (pressIn) pressed else -1
                    pressed = -1
                    pressIn = false
                    invalidate()
                    when (which) {
                        0 -> { tick(); close() }
                        1 -> { tick(); if (typing) stopTyping() else startTyping() }
                        2 -> { tick(); stopTyping(); showOptions(!optOpen) }
                    }
                    return true
                }
                if (spent) { spent = false; return true }
                if (closing) {
                    closing = false
                    twoFingers = false
                    if (vx > 450f * d || (progress < 0.6f && vx > -300f * d)) close(vx) else open(vx)
                    return true
                }
                if (rubbing != null) { endRub(); return true }
                if (twoFingers) {
                    if (steps.isNotEmpty()) {
                        undo(steps.removeAt(steps.size - 1))
                        tick()
                    }
                } else live?.let { l ->
                    val still = l.size <= 6 && abs(l[l.size - 2] - l[0]) < 6f * d && abs(l[l.size - 1] - l[1]) < 6f * d
                    if (still && onWords(e)) {
                        // A tap on the words: back to typing them.
                        live = null
                        startTyping()
                        return true
                    }
                    // A tap is a dot.
                    if (l.size == 2) { l.add(l[0] + 0.5f); l.add(l[1] + 0.5f) }
                    val line = Line(penColor, penWidth, l.toFloatArray())
                    strokes.add(line)
                    steps.add(Step(line, emptyList()))
                }
                live = null
                twoFingers = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                live = null
                endRub()
                twoFingers = false
                pressed = -1
                pressIn = false
                spent = false
                if (closing) { closing = false; open() }
                invalidate()
            }
        }
        return true
    }

    // ---------------------------------------------------------------- rubbing out, clearing, taking back

    /** The eraser at [x], [y]: any line passing under it goes (kept in order, to be taken back). */
    private fun rub(x: Float, y: Float) {
        val got = rubbing ?: return
        rubX = x; rubY = y
        var i = strokes.size - 1
        while (i >= 0) {
            val s = strokes[i]
            val r = RUB * d + s.w / 2f
            var k = 0
            var hit = false
            while (k + 1 < s.p.size) {
                val dx = s.p[k] - x
                val dy = s.p[k + 1] - y
                if (dx * dx + dy * dy < r * r) { hit = true; break }
                k += 2
            }
            if (hit) {
                // Where it was among all lines, counting those rubbed out before it this time.
                val at = i + got.count { it.first <= i }
                got.add(at to s)
                strokes.removeAt(i)
                tick()
            }
            i--
        }
        invalidate()
    }

    private fun endRub() {
        val got = rubbing ?: return
        rubbing = null
        if (got.isNotEmpty()) steps.add(Step(null, got.sortedBy { it.first }))
        invalidate()
    }

    /** Clear page: every line and the words go; the pill's Undo brings them back. */
    private fun clearPage() {
        val text = words.text.toString()
        if (strokes.isEmpty() && text.isEmpty()) {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.REJECT)
            return
        }
        val step = Step(null, strokes.mapIndexed { i, s -> i to s }, text)
        strokes.clear()
        stopTyping()
        words.setText("")
        words.visibility = GONE
        steps.add(step)
        erasing = false
        showOptions(false)
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        invalidate()
        say("Page cleared", "Undo") {
            if (isOpen && steps.remove(step)) undo(step)
        }
    }

    /** Pin to home: the page becomes widgets on home and the pad goes; two fingers tapped here bring it back. */
    private fun pinPage() {
        val text = words.text.toString()
        val ok = (strokes.isNotEmpty() || text.isNotBlank()) &&
            onPin?.invoke(strokes.map { s -> Triple(s.color, s.w / d, FloatArray(s.p.size) { s.p[it] / d }) }, text.trim()) == true
        if (!ok) {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.REJECT)
            return
        }
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        pinned = Step(null, strokes.mapIndexed { i, s -> i to s }, text)
        strokes.clear()
        stopTyping()
        words.setText("")
        words.visibility = GONE
        erasing = false
        store.scratch = ""
        slideOut()
    }

    /** Screenshots only: a small drawing on the page ([lines]: x, y pairs across it, 0 to 1), with the pen's options up or not. */
    internal fun debugDraw(lines: List<FloatArray>, options: Boolean) {
        strokes.clear()
        val c = colors()
        for ((i, l) in lines.withIndex()) strokes.add(Line(c[(i * 2 + 1) % c.size], 6f * d, FloatArray(l.size) { l[it] * paneW }))
        showOptions(options)
        invalidate()
    }
    internal fun debugPin() = pinPage()

    /** While it's open, how much of the bottom the pad's buttons (and card) take: the pill sits above them. */
    fun coverBottom(): Int {
        val top = if (optOpen) card.top else btn[0].top
        return if (top > 0f) (height - top + 4f * d).toInt() else 0
    }

    private fun undo(step: Step) {
        if (step === pinned) pinned = null
        step.added?.let { strokes.remove(it) }
        for ((i, s) in step.removed) strokes.add(i.coerceIn(0, strokes.size), s)
        if (!step.words.isNullOrEmpty() && words.text.isNullOrEmpty()) {
            words.setText(step.words)
            words.visibility = VISIBLE
        }
        invalidate()
    }

    // ---------------------------------------------------------------- keeping and sending

    /** Whether Notes is installed, looked at each time the pane comes in (not every frame). */
    private var notesThere = false
    private fun lookForNotes() {
        notesThere = NotesLink.there(context)
    }

    /** Every length as a part of the page's width, the way Notes keeps drawings. */
    private fun inkJson(): JSONObject {
        val w = max(1f, paneW.toFloat())
        val k = JSONArray()
        for (s in strokes) {
            val p = JSONArray()
            for (v in s.p) p.put(Math.round(v / w * 10000f) / 10000.0)
            k.put(JSONObject().put("c", s.color).put("w", Math.round(s.w / w * 10000f) / 10000.0).put("p", p))
        }
        val h = max(height, HomeBackdrop.screenSize(context).second)
        return JSONObject().put("tall", Math.round(h / w * 1000f) / 1000.0).put("k", k)
    }

    /** What's kept here when Notes can't take it: the drawing, and the words with it. */
    private fun keptJson(): String = inkJson().put("text", words.text.toString()).toString()

    /** Brings back a drawing (and words) kept from before. */
    private fun restore() {
        strokes.clear()
        steps.clear()
        pinned?.let { steps.add(it) }
        val j = store.scratch
        if (!j.startsWith("{")) return
        try {
            val w = paneW.toFloat()
            val o = JSONObject(j)
            val a = o.getJSONArray("k")
            for (i in 0 until a.length()) {
                val s = a.getJSONObject(i)
                val p = s.getJSONArray("p")
                strokes.add(Line(
                    s.optInt("c", Retro.INK),
                    (s.optDouble("w", 0.0) * w).toFloat().takeIf { it > 0f } ?: (SIZES[1] * d),
                    FloatArray(p.length()) { (p.getDouble(it) * w).toFloat() },
                ))
            }
            val t = o.optString("text", "")
            if (t.isNotEmpty() && words.text.isNullOrEmpty()) { words.setText(t); words.visibility = VISIBLE }
        } catch (e: Exception) { }
    }

    /** Hands the drawing and words to Notes quietly. */
    private fun sendToNotes(text: String): Boolean =
        NotesLink.keep(context, text, if (strokes.isNotEmpty()) inkJson().toString() else null)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        shadersFor = -1
        if (!isOpen && visibility != VISIBLE) translationX = hiddenX
    }

    init {
        visibility = INVISIBLE
        translationX = paneW.toFloat()
        setWillNotDraw(false)
        clipChildren = false

        words.background = null
        words.typeface = Fonts.display
        words.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
        words.setTextColor(Retro.INK)
        words.setHintTextColor(Retro.withAlpha(Retro.INK, 0.28f))
        words.hint = "Type anything"
        words.gravity = Gravity.CENTER
        words.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        words.isSingleLine = false
        words.maxLines = 8
        words.highlightColor = Retro.withAlpha(Retro.RING[1], 0.35f)
        words.textCursorDrawable = GradientDrawable().apply {
            setColor(Retro.INK)
            setSize((2f * d).toInt().coerceAtLeast(2), (30f * d).toInt())
        }
        words.isFocusableInTouchMode = false
        words.visibility = GONE
        words.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = invalidate() // the hint goes once there's a word
        })
        addView(words, LayoutParams(paneW - (48f * d).toInt(), LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = shadowW + (24f * d).toInt()
        })

        setOnApplyWindowInsetsListener { _, insets ->
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            navH = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            if (ime != imeH) {
                imeH = ime
                // The words stay in the middle of what's left above the keyboard.
                words.animate().translationY(-ime / 2f).setStartDelay(0L).setDuration(Motion.ms(200L)).start()
            }
            invalidate()
            insets
        }
    }

    companion object {
        private val PILLS = arrayOf("Eraser", "Clear page", "Pin to home")
        private const val COLOURS = 8
        /** How far around your finger the eraser reaches, in dp. */
        private const val RUB = 14f
        /** The pen's thicknesses, in dp. */
        private val SIZES = floatArrayOf(1.8f, 3.2f, 6f, 11f)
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
