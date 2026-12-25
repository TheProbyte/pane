package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The first-run tour: a small frosted card at the top of the real home screen that asks you to try each gesture.
 * Everything under it works as always. Do what it says and it notices: the card ticks, says what you can do where
 * you've ended up, and once you're back on home asks for the next one. Once, right after the rings are named;
 * Settings, Gestures & feel, Show the tour again brings it back. Next moves on without trying; Skip ends it.
 */
@SuppressLint("ViewConstructor")
class Tour(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
    /** What's open over home right now: "" (nothing), "dot", "search", "calendar", "pad", "menu", or anything else. */
    private val where: () -> String,
) : FrameLayout(ctx) {

    /** [key]: what opens when it's done right; [inTitle], [inBody]: said while that's open; [move]: how the finger goes. */
    private class Step(val title: String, val body: String, val key: String = "", val inTitle: String = "", val inBody: String = "", val move: Int = Hint.NONE)

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private var steps: List<Step> = emptyList()

    private fun build(): List<Step> {
        val notes = NotesLink.there(context)
        return listOfNotNull(
            Step("Welcome to Pane", "A calm home screen made of glass. Try each thing as it comes up; it takes about a minute."),
            Step("Hold the dot", "It's the round one by your thumb. Keep holding, and slide out to a ring.", "dot",
                "Now onto an app", "Let go to open it. An empty spot lets you pick what lives there. Back on the dot, nothing opens.", Hint.HOLD),
            Step("Swipe up", "Anywhere on home, to find things.", "search",
                "Type anything", "Apps, people and settings, sums like 25% of 80, note buy milk, or dinner friday 7pm. Swipe down to close it.", Hint.UP),
            Step("Swipe right", "Your calendar is just off the edge.", "calendar",
                "Your month", "Tap a day for its plans, pinch out to fill the page, and add a plan the way you'd say it. Swipe left to go back.", Hint.RIGHT),
            if (!store.scratchOn) null else Step("Swipe left", "A blank page is on the other side.", "pad",
                "Draw something", "Back " + (if (notes) "keeps it in Notes" else "puts it away") + ". The pen button has colors, an eraser and Pin to home.", Hint.LEFT),
            Step("Hold an empty spot", "Anywhere on home there's nothing.", "menu",
                "The menu", "The look, your photo, widgets, moving the dot and Settings all start here. Tap beside it to close it.", Hint.PRESS),
            Step("That's Pane", "Swipe down for notifications. Hold the weather, battery or music to see more. Hold an app on a ring for its own shortcuts."),
        )
    }

    var isOpen = false
        private set
    private var step = 0
    /** This step's gesture was done; it moves on once home is clear again. */
    private var did = false
    private var held = 0
    /** The card is tucked away while something it has nothing to say about is open. */
    private var tucked = false

    private val card = LinearLayout(ctx)
    private val hint = Hint(ctx)
    private val title = TextView(ctx)
    private val body = TextView(ctx)
    private val count = TextView(ctx)
    private val skip = TextView(ctx)
    private val next = TextView(ctx)
    private val words = LinearLayout(ctx)

    init {
        visibility = GONE
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(18), dp(16), dp(18), dp(8))
        card.isClickable = true // touches on the card stay on it; everywhere else they go to home

        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(hint, LinearLayout.LayoutParams(dp(52), dp(52)).apply { topMargin = dp(2); rightMargin = dp(16) })
        words.orientation = LinearLayout.VERTICAL
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        title.setTextColor(Retro.INK)
        words.addView(title)
        body.typeface = Fonts.body
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        body.setTextColor(Retro.DIM)
        body.setLineSpacing(0f, 1.2f)
        body.minLines = 2
        words.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        top.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(top)

        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun word(t: TextView, color: Int) {
            t.typeface = Fonts.bodyMedium
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            t.setTextColor(color)
            t.setPadding(dp(4), dp(12), dp(4), dp(12))
        }
        word(skip, Retro.DIM)
        skip.text = "Skip the tour"
        skip.setOnClickListener { tick(); finish() }
        bar.addView(skip)
        count.typeface = Fonts.body
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        count.setTextColor(Retro.FAINT)
        count.gravity = Gravity.CENTER
        count.fontFeatureSettings = "tnum"
        bar.addView(count, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        word(next, Retro.RING[1])
        next.setOnClickListener { tick(); go(step + 1) }
        bar.addView(next)
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        setOnApplyWindowInsetsListener { _, insets ->
            val t = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
            (card.layoutParams as LayoutParams).setMargins(dp(12), t + dp(8), dp(12), 0)
            card.requestLayout()
            insets
        }
    }

    /** [at]: which step to begin on (screenshots). */
    fun show(at: Int = 0) {
        if (isOpen) return
        isOpen = true
        steps = build()
        step = at.coerceIn(0, steps.size - 1)
        did = false
        tucked = false
        visibility = VISIBLE
        card.background = Glass.over(card, glassSource(), 26f * d, d, Glass.Depth.FLOAT)
        fill()
        words.alpha = 1f
        words.translationX = 0f
        card.alpha = 0f
        card.translationY = -30f * d
        Motion.glide(card, Motion.sheet(), y = 0f, alpha = 1f)
        removeCallbacks(look)
        postDelayed(look, 400L)
    }

    fun hide() = finish()

    private fun finish() {
        if (!isOpen) return
        isOpen = false
        store.tourDone = true
        removeCallbacks(look)
        Motion.glide(card, Motion.leave(), y = -24f * d, alpha = 0f) { if (!isOpen) visibility = GONE }
    }

    /** A few times a second, while the tour is up, it looks at what's open and follows along. */
    private val look = object : Runnable {
        override fun run() {
            if (!isOpen) return
            val at = where()
            val s = steps[step]
            // The dot counts once it's held, not for a tap that happens to be caught.
            held = if (at == s.key) held + 1 else 0
            if (!did && s.key.isNotEmpty() && held >= (if (s.key == "dot") 2 else 1)) {
                did = true
                if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                swap { say(s.inTitle, s.inBody); hint.done() }
            } else if (did && at.isEmpty()) go(step + 1)
            // It has nothing to say about anything else, so it keeps out of the way.
            tuck(at.isNotEmpty() && at != steps[step].key)
            if (isOpen) postDelayed(this, 180L)
        }
    }

    private fun tuck(on: Boolean) {
        if (tucked == on) return
        tucked = on
        card.visibility = VISIBLE
        if (on) Motion.glide(card, Motion.leave(), y = -24f * d, alpha = 0f) { if (tucked) card.visibility = INVISIBLE }
        else Motion.glide(card, Motion.sheet(), y = 0f, alpha = 1f)
    }

    private fun go(to: Int) {
        if (to >= steps.size) { finish(); return }
        step = to
        did = false
        swap { fill() }
    }

    /** The words slide out to the left and the next ones slide in after them. */
    private fun swap(change: () -> Unit) {
        val shift = 22f * d
        Motion.glide(words, Motion.leave(), x = -shift, alpha = 0f) {
            change()
            words.translationX = shift
            Motion.glide(words, Motion.text(), x = 0f, alpha = 1f)
        }
    }

    private fun say(t: String, b: String) {
        title.text = t
        body.text = b
    }

    private fun fill() {
        val s = steps[step]
        val last = step == steps.size - 1
        say(s.title, s.body)
        hint.show(s.move)
        count.text = if (step == 0 || last) "" else "$step of ${steps.size - 2}"
        next.text = when { step == 0 -> "Start"; last -> "Done"; else -> "Next" }
        skip.visibility = if (last) INVISIBLE else VISIBLE
    }

    private fun tick() { if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }

    /** The card takes its own touches; everything else goes on to home underneath. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent) = false

    /**
     * The gesture, drawn small: a fingertip going the way yours should, over and over, until you've done it (then a
     * tick). Only while the tour is up; with the phone's animations off it's an arrow standing still.
     */
    private class Hint(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val mark = Path()
        private var move = NONE
        private val ok = Motion.arrive(0f)
        private val clock = Motion.Clock()
        private var t = 0f

        fun show(m: Int) { move = m; ok.snap(0f); t = 0f; clock.rest(); invalidate() }
        fun done() { ok.to(1f); clock.rest(); invalidate() }

        override fun onDraw(c: Canvas) {
            val dt = clock.dt()
            val moving = ok.step(dt, clock.nowMs)
            val cx = width / 2f
            val cy = height / 2f
            val r = min(cx, cy) - 1.5f * d
            val k = ok.value
            dot.color = Retro.withAlpha(Retro.INK, 0.07f)
            c.drawCircle(cx, cy, r, dot)
            ring.strokeWidth = 1.2f * d
            ring.color = Retro.withAlpha(Retro.INK, 0.2f)
            c.drawCircle(cx, cy, r, ring)
            if (k > 0.01f) {
                // Done: a tick, in the main button's mustard.
                dot.color = Retro.withAlpha(Retro.RING[1], k.coerceIn(0f, 1f))
                c.drawCircle(cx, cy, r * k, dot)
                line.strokeWidth = 3f * d
                line.color = Retro.withAlpha(Lens.on(Retro.RING[1]), k.coerceIn(0f, 1f))
                val u = r * 0.36f * k
                mark.reset()
                mark.moveTo(cx - u, cy + u * 0.08f)
                mark.lineTo(cx - u * 0.25f, cy + u * 0.8f)
                mark.lineTo(cx + u * 1.05f, cy - u * 0.7f)
                c.drawPath(mark, line)
                if (moving) postInvalidateOnAnimation()
                return
            }
            if (move == NONE) {
                // Pane's own mark: the dot, and rings opening round it.
                dot.color = Retro.RING[1]
                c.drawCircle(cx, cy, 5f * d, dot)
                for (i in 0 until 3) {
                    ring.strokeWidth = 2f * d
                    ring.color = Retro.withAlpha(Retro.RING[i], 0.8f - 0.2f * i)
                    c.drawCircle(cx, cy, (9f + 5f * i) * d, ring)
                }
                return
            }
            // One pass every 1.7 seconds: press, go, let go.
            if (Motion.on) t = (t + min(dt, 0.05f) / 1.7f) % 1f else t = 0.6f
            val go = ((t - 0.18f) / 0.5f).coerceIn(0f, 1f)
            val eased = 0.5f - 0.5f * cos(go * Math.PI).toFloat()
            val here = when { t < 0.12f -> t / 0.12f; t > 0.78f -> ((1f - t) / 0.22f).coerceIn(0f, 1f); else -> 1f }
            val far = r * 0.52f
            val (dx, dy) = when (move) {
                UP -> 0f to -1f
                LEFT -> -1f to 0f
                RIGHT -> 1f to 0f
                HOLD -> -sin(0.7f) to -cos(0.7f)
                else -> 0f to 0f
            }
            val fromK = if (move == HOLD) 0f else -1f
            val at = fromK + (1f - fromK) * eased
            val x = cx + dx * far * at
            val y = cy + dy * far * at
            if (move == HOLD || move == PRESS) {
                // Holding: a ring opens round the fingertip.
                val open = ((t - 0.12f) / 0.3f).coerceIn(0f, 1f)
                ring.strokeWidth = 2f * d
                ring.color = Retro.withAlpha(Retro.RING[1], 0.7f * here * open)
                c.drawCircle(cx, cy, (6f + 13f * open) * d, ring)
            }
            if (dx != 0f || dy != 0f) {
                line.strokeWidth = 5f * d
                line.color = Retro.withAlpha(Retro.INK, 0.16f * here)
                c.drawLine(cx + dx * far * fromK, cy + dy * far * fromK, x, y, line)
            }
            dot.color = Retro.withAlpha(Retro.INK, 0.9f * here)
            c.drawCircle(x, y, (6.5f - 1f * here) * d, dot)
            if (Motion.on && isShown) postInvalidateOnAnimation()
        }

        companion object {
            const val NONE = 0
            const val HOLD = 1
            const val UP = 2
            const val RIGHT = 3
            const val LEFT = 4
            const val PRESS = 5
        }
    }
}
