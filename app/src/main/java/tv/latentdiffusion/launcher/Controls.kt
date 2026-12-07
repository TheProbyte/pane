package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Small shared controls for the glass panels: section labels, pill rows, sliders and swatches. */
object Controls {

    fun dp(ctx: Context, v: Float) = (v * ctx.resources.displayMetrics.density).roundToInt()

    /** A small spaced-out caption above a control. */
    fun label(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text.uppercase()
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        letterSpacing = 0.16f
        setTextColor(Retro.DIM)
    }

    /** A pill-shaped choice, of the buttons' glass; the chosen one ([on]) is tinted mustard. */
    fun paintPill(t: TextView, on: Boolean, accent: Int = Retro.RING[1]) {
        val d = t.resources.displayMetrics.density
        t.typeface = if (on) Fonts.bodyMedium else Fonts.body
        t.setTextColor(if (on) Lens.on(accent) else Retro.INK)
        // The same glass each time it's repainted: only its tint changes.
        val lens = t.background as? Lens ?: Lens(d).also { it.tint = 0.32f; t.background = it; Press.attach(t, 0.96f) }
        lens.accent = if (on) accent else null
    }

    /** A row of pills, one chosen; scrolls sideways when it doesn't fit. */
    fun pills(ctx: Context, options: List<String>, current: Int, tick: () -> Unit, onPick: (Int) -> Unit): HorizontalScrollView {
        val hs = HorizontalScrollView(ctx)
        hs.isHorizontalScrollBarEnabled = false
        hs.overScrollMode = View.OVER_SCROLL_NEVER
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        var cur = current
        fun paint() {
            for (i in 0 until row.childCount) paintPill(row.getChildAt(i) as TextView, i == cur)
        }
        options.forEachIndexed { i, o ->
            val t = TextView(ctx)
            t.text = o
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            t.setPadding(dp(ctx, 14f), dp(ctx, 7f), dp(ctx, 14f), dp(ctx, 7f))
            t.setOnClickListener {
                if (cur == i) return@setOnClickListener
                tick()
                cur = i
                paint()
                onPick(i)
            }
            row.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(ctx, 8f) })
        }
        paint()
        hs.addView(row)
        return hs
    }

    /** Captioned pills. */
    fun pillsRow(ctx: Context, name: String, options: List<String>, current: Int, tick: () -> Unit, onPick: (Int) -> Unit): View {
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(ctx, 12f), 0, 0)
        box.addView(label(ctx, name))
        box.addView(pills(ctx, options, current, tick, onPick), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(ctx, 8f) })
        return box
    }

    /** Captioned slider with its value shown on the right. */
    fun sliderRow(ctx: Context, name: String, min: Int, max: Int, current: Int, format: (Int) -> String, tick: () -> Unit,
                  adjusting: (Boolean) -> Unit = {}, onChange: (Int, Boolean) -> Unit): View {
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(ctx, 12f), 0, 0)
        val head = LinearLayout(ctx)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(label(ctx, name), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(ctx).apply {
            text = format(current)
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Retro.INK)
            fontFeatureSettings = "tnum"
        }
        head.addView(value)
        box.addView(head)
        box.addView(GlassSlider(ctx, min, max, current, tick, adjusting) { v, final ->
            value.text = format(v)
            onChange(v, final)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 36f)))
        return box
    }

    /** A row of round color swatches; [colors][0] is drawn as "default" (a ring with a slash). */
    fun swatches(ctx: Context, colors: IntArray, current: Int, tick: () -> Unit, onPick: (Int) -> Unit): View {
        val hs = HorizontalScrollView(ctx)
        hs.isHorizontalScrollBarEnabled = false
        hs.overScrollMode = View.OVER_SCROLL_NEVER
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(ctx, 6f), 0, dp(ctx, 2f))
        var cur = current
        val views = ArrayList<Swatch>()
        colors.forEachIndexed { i, col ->
            val s = Swatch(ctx, col, i == 0)
            s.on = i == cur
            s.setOnClickListener {
                if (cur == i) return@setOnClickListener
                tick()
                cur = i
                for ((k, v) in views.withIndex()) v.on = k == cur
                onPick(i)
            }
            views.add(s)
            row.addView(s, LinearLayout.LayoutParams(dp(ctx, 38f), dp(ctx, 38f)).apply { rightMargin = dp(ctx, 6f) })
        }
        hs.addView(row)
        return hs
    }

    private class Swatch(ctx: Context, val color: Int, val isDefault: Boolean) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shown = 0f
        private val ring = Motion.pop(0f)
        private var run: Motion.Runner? = null
        var on = false
            set(v) {
                field = v
                ring.to(if (v) 1f else 0f)
                run?.cancel()
                run = Motion.run(this, ring, { shown = it; invalidate() })
            }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = 12f * d
            if (isDefault) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 1.5f * d
                p.color = Retro.withAlpha(Retro.INK, 0.6f)
                c.drawCircle(cx, cy, r, p)
                c.drawLine(cx - r * 0.6f, cy + r * 0.6f, cx + r * 0.6f, cy - r * 0.6f, p)
            } else {
                p.style = Paint.Style.FILL
                p.color = color
                c.drawCircle(cx, cy, r, p)
            }
            if (shown > 0.01f) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * d
                p.color = Retro.withAlpha(Retro.INK, shown.coerceIn(0f, 1f))
                c.drawCircle(cx, cy, r + 4f * d * shown, p)
            }
        }
    }
}

/** A plain slider: cream knob on a thin track, mustard fill. Ticks lightly every tenth of the way. */
@SuppressLint("ViewConstructor")
class GlassSlider(
    ctx: Context,
    private val min: Int,
    private val max: Int,
    start: Int,
    private val tick: () -> Unit,
    private val adjusting: (Boolean) -> Unit,
    private val onChange: (Int, Boolean) -> Unit,
) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var v = start.coerceIn(min, max)
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 4f * d }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastTick = v
    private var pressed = 0f

    private val pad get() = 12f * d
    private fun frac() = (v - min) / (max - min).toFloat()

    fun set(value: Int) {
        v = value.coerceIn(min, max)
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cy = height / 2f
        val x0 = pad
        val x1 = width - pad
        val xv = x0 + (x1 - x0) * frac()
        track.color = Retro.withAlpha(Retro.INK, 0.18f)
        c.drawLine(x0, cy, x1, cy, track)
        track.color = Retro.RING[1]
        c.drawLine(x0, cy, xv, cy, track)
        knob.color = Retro.INK
        c.drawCircle(xv, cy, (10f + 2f * pressed) * d, knob)
    }

    private val pressS = Motion.press(0f)
    private var pressRun: Motion.Runner? = null

    private fun press(on: Boolean) {
        pressS.to(if (on) 1f else 0f)
        pressRun?.cancel()
        pressRun = Motion.run(this, pressS, { pressed = it; invalidate() })
    }

    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    /** Sitting in something that scrolls up and down right now (so a swipe up shouldn't grab the knob). */
    private fun inScroller(): Boolean {
        var v = parent
        while (v is View) {
            if (v is ScrollView && (v.canScrollVertically(1) || v.canScrollVertically(-1))) return true
            v = v.parent
        }
        return false
    }

    private fun startDrag(x: Float) {
        dragging = true
        parent?.requestDisallowInterceptTouchEvent(true)
        adjusting(true)
        press(true)
        move(x, false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                dragging = false
                // In a scrolling list it waits to see which way you're going; otherwise it's yours at once.
                if (!inScroller()) startDrag(e.x)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val dx = abs(e.x - downX)
                    val dy = abs(e.y - downY)
                    if (dx > slop && dx > dy) startDrag(e.x) else return true
                }
                move(e.x, false)
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) startDrag(e.x) // a tap puts the knob there
                move(e.x, true)
                press(false)
                adjusting(false)
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    move(e.x, true)
                    press(false)
                    adjusting(false)
                }
                dragging = false
            }
        }
        return true
    }

    private fun move(x: Float, final: Boolean) {
        val f = ((x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
        val nv = (min + f * (max - min)).roundToInt()
        if (nv != v || final) {
            v = nv
            val step = (max - min) / 10
            if (step > 0 && nv / step != lastTick / step) { tick(); lastTick = nv }
            invalidate()
            onChange(v, final)
        }
    }
}
