package tv.latentdiffusion.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The first-run tour: a few frosted cards over the home screen that walk through the gestures, once,
 * right after the rings are named. Settings → Gestures & feel → "Show the tour again" brings it back.
 * Swipe or tap Next to move on; Skip ends it.
 */
class Tour(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
) : FrameLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val steps = listOf(
        "Welcome to Pane." to "A calm home screen made of glass. Here's a quick look at how it works. You can see this again any time in Settings → Gestures & feel.",
        "The dot" to "Hold the dot and slide out to a ring, then onto an app, and let go to open it. The first time you land on an empty spot, you pick the app that lives there. Hold a filled spot to swap it.",
        "Find anything" to "Swipe up anywhere to search. Type to find apps, contacts and settings, do quick math like \"25% of 80\", or search the web.",
        "Swipes and taps" to "Swipe right for your calendar. Swipe down for notifications. Double-tap an empty spot to lock the phone (turn that on in Settings first).",
        "Hold for the menu" to "Hold anywhere on the home screen for the menu: change the look and photo, add or edit widgets, move the dot, turn on night mode or rain on the glass, and open Settings.",
        "Settings" to "Settings is split into sections, and each one explains itself the first time you open it. That's it. Enjoy Pane.",
    )

    var isOpen = false
        private set
    private var step = 0

    private val scrim = View(ctx)
    private val card = LinearLayout(ctx)
    private val count = TextView(ctx)
    private val title = TextView(ctx)
    private val body = TextView(ctx)
    private val dots = LinearLayout(ctx)
    private val skip = TextView(ctx)
    private val next = TextView(ctx)
    private val text = LinearLayout(ctx)

    init {
        visibility = GONE
        isClickable = true
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, 0.5f))
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(24), dp(22), dp(18), dp(14))

        text.orientation = LinearLayout.VERTICAL
        count.typeface = Fonts.bodyMedium
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        count.letterSpacing = 0.16f
        count.setTextColor(Retro.FAINT)
        text.addView(count)
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
        title.setTextColor(Retro.INK)
        text.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        body.typeface = Fonts.body
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        body.setTextColor(Retro.DIM)
        body.setLineSpacing(0f, 1.25f)
        text.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10); rightMargin = dp(6) })
        card.addView(text)

        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        skip.text = "Skip"
        skip.typeface = Fonts.bodyMedium
        skip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        skip.setTextColor(Retro.DIM)
        skip.setPadding(0, dp(12), dp(16), dp(12))
        skip.setOnClickListener { finish() }
        bar.addView(skip)
        dots.orientation = LinearLayout.HORIZONTAL
        dots.gravity = Gravity.CENTER
        bar.addView(dots, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        next.typeface = Fonts.bodyMedium
        next.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        next.setTextColor(Retro.RING[1])
        next.setPadding(dp(16), dp(12), dp(6), dp(12))
        next.setOnClickListener { go(step + 1) }
        bar.addView(next)
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })

        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val b = insets.getInsets(WindowInsets.Type.systemBars()).bottom
        (card.layoutParams as LayoutParams).setMargins(dp(14), 0, dp(14), b + dp(14))
        card.requestLayout()
        return insets
    }

    fun show() {
        if (isOpen) return
        isOpen = true
        step = 0
        visibility = VISIBLE
        applyLook()
        bind(false)
        scrim.alpha = 0f
        Motion.glide(scrim, Motion.text(), alpha = 1f)
        card.alpha = 0f
        card.translationY = 40f * d
        card.scaleX = 0.95f
        card.scaleY = 0.95f
        Motion.glide(card, Motion.sheet(), y = 0f, alpha = 1f, scale = 1f)
    }

    fun hide() = finish()

    private fun finish() {
        if (!isOpen) return
        isOpen = false
        store.tourDone = true
        Motion.glide(scrim, Motion.leave(), alpha = 0f)
        Motion.glide(card, Motion.leave(), y = 30f * d, alpha = 0f) { if (!isOpen) visibility = GONE }
    }

    private fun go(to: Int) {
        if (to >= steps.size) { finish(); return }
        if (to < 0 || to == step) return
        val forward = to > step
        step = to
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        // The words slide out the way you're going and the next ones slide in after them.
        val shift = 28f * d * (if (forward) 1f else -1f)
        Motion.glide(text, Motion.leave(), x = -shift, alpha = 0f) {
            bind(true)
            text.translationX = shift
            Motion.glide(text, Motion.text(), x = 0f, alpha = 1f)
        }
    }

    private fun bind(keepText: Boolean) {
        val (t, b) = steps[step]
        count.text = "${step + 1} OF ${steps.size}"
        title.text = t
        body.text = b
        if (!keepText) { text.alpha = 1f; text.translationX = 0f }
        next.text = if (step == steps.size - 1) "Let's go" else "Next  →"
        skip.visibility = if (step == steps.size - 1) INVISIBLE else VISIBLE
        dots.removeAllViews()
        for (i in steps.indices) {
            dots.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (i == step) Retro.INK else Retro.withAlpha(Retro.INK, 0.25f))
                }
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply { leftMargin = dp(4); rightMargin = dp(4) })
        }
    }

    private fun applyLook() {
        val src = glassSource()
        card.background = Glass.over(card, src, 28f * d, d, Glass.Depth.FLOAT)
    }

    // Swipe the card sideways to move between steps; taps outside the card do nothing (it's a tour).
    private var downX = 0f
    private var downY = 0f

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { downX = e.x; downY = e.y }
        if (e.actionMasked == MotionEvent.ACTION_MOVE && abs(e.x - downX) > 24f * d && abs(e.x - downX) > abs(e.y - downY) * 1.5f) return true
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { downX = e.x; downY = e.y }
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val dx = e.x - downX
            if (abs(dx) > 48f * d && abs(dx) > abs(e.y - downY)) go(if (dx < 0) step + 1 else step - 1)
        }
        return true
    }
}
