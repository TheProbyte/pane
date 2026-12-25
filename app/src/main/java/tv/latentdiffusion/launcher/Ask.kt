package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * Pane asking or telling you something: a frosted card that springs up low on the screen, by your thumb, with
 * what it's about, anything to type or pick, and its buttons along the bottom (the main one in mustard). Tap
 * beside it, or Back, to leave it. One at a time; a new one takes over from the last.
 */
@SuppressLint("ViewConstructor")
class Ask(
    ctx: Context,
    private val haptics: () -> Boolean,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
) : FrameLayout(ctx) {

    /** One button: its word, whether it's the main one, and what it does (false from [act] keeps the card up). */
    class Button(val label: String, val main: Boolean = false, val act: () -> Boolean = { true })

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val scrim = View(ctx)
    private val card = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val scroll = Limited(ctx)
    private val body = LinearLayout(ctx)
    private val bar = LinearLayout(ctx)
    private var onClosed: (() -> Unit)? = null
    private var barsH = 0
    private var imeH = 0

    var isOpen = false
        private set

    /** Scrolls when there's more than fits, and otherwise is only as tall as what's in it. */
    private class Limited(ctx: Context) : ScrollView(ctx) {
        var limit = Int.MAX_VALUE
        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }

    init {
        visibility = GONE
        scrim.setOnClickListener { hide() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(22), dp(20), dp(22), dp(16))
        card.isClickable = true // taps on the card don't close it
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        title.setTextColor(Retro.INK)
        title.maxLines = 2
        title.ellipsize = TextUtils.TruncateAt.END
        card.addView(title)
        body.orientation = LinearLayout.VERTICAL
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        bar.orientation = LinearLayout.HORIZONTAL
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, insets ->
            barsH = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            imeH = insets.getInsets(WindowInsets.Type.ime()).bottom
            place()
            insets
        }
    }

    /** Clear of the gesture bar, and above the keyboard while it's up. */
    private fun place() {
        val lp = card.layoutParams as LayoutParams
        lp.setMargins(dp(12), dp(12), dp(12), max(imeH, barsH) + dp(12))
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        scroll.limit = min((h * 0.56f).toInt(), h - max(imeH, barsH) - dp(230)).coerceAtLeast(dp(120))
        card.requestLayout()
    }

    /** How much of the bottom of the screen it takes (the pill sits above it). */
    fun coverBottom(): Int = if (card.height > 0) card.height + (card.layoutParams as LayoutParams).bottomMargin else 0

    /** The card, with [message] under [heading], then whatever [fill] adds, then [buttons]. */
    fun show(heading: String, message: String = "", buttons: List<Button>, onClose: (() -> Unit)? = null, fill: (LinearLayout) -> Unit = {}) {
        onClosed?.invoke()
        onClosed = onClose
        title.text = heading
        body.removeAllViews()
        if (message.isNotEmpty()) body.addView(words(message))
        fill(body)
        scroll.scrollTo(0, 0)
        bar.removeAllViews()
        for ((i, b) in buttons.withIndex()) {
            val t = TextView(context)
            t.text = b.label
            t.gravity = Gravity.CENTER
            t.typeface = Fonts.bodyMedium
            t.isSingleLine = true
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            t.setPadding(dp(10), 0, dp(10), 0)
            if (b.main) Lens.main(t) else Lens.plain(t)
            t.setOnClickListener {
                tick()
                if (b.act()) hide()
            }
            bar.addView(t, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        bar.visibility = if (buttons.isEmpty()) GONE else VISIBLE
        applyLook()
        place()
        val fresh = !isOpen
        isOpen = true
        visibility = VISIBLE
        if (fresh) {
            scrim.alpha = 0f
            card.alpha = 0f
            card.translationY = 40f * d
            card.scaleX = 0.95f
            card.scaleY = 0.95f
        }
        Motion.glide(scrim, Motion.text(), alpha = 1f)
        Motion.glide(card, Motion.sheet(), y = 0f, alpha = 1f, scale = 1f)
    }

    /** A list to pick one from ([subs]: a quieter second line each; [picked]: the one in use, lit). */
    fun pick(heading: String, message: String, items: List<String>, subs: List<String?> = emptyList(), picked: Int = -1, onPick: (Int) -> Unit) {
        show(heading, message, listOf(Button("Cancel"))) { box ->
            for ((i, label) in items.withIndex()) {
                val row = LinearLayout(context)
                row.orientation = LinearLayout.VERTICAL
                row.setPadding(dp(14), dp(12), dp(14), dp(12))
                row.background = Glass(16f * d, d).apply { if (i == picked) fill = Retro.withAlpha(Retro.RING[1], 0.22f) }
                row.addView(TextView(context).apply {
                    text = label
                    typeface = Fonts.bodyMedium
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(if (i == picked) Lens.on(Retro.RING[1]) else Retro.INK)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                })
                subs.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { s ->
                    row.addView(TextView(context).apply {
                        text = s
                        typeface = Fonts.body
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Retro.DIM)
                        setPadding(0, dp(2), 0, 0)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    })
                }
                Press.attach(row, 0.97f)
                row.setOnClickListener { tick(); hide(); onPick(i) }
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            }
        }
    }

    fun words(s: CharSequence) = TextView(context).apply {
        text = s
        typeface = Fonts.body
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        setTextColor(Retro.DIM)
        setLineSpacing(0f, 1.2f)
    }

    /** A field to type in, sunk into the card. */
    fun field(hintText: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, lines: Int = 1) =
        EditText(context).apply {
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Retro.INK)
            setHintTextColor(Retro.FAINT)
            hint = hintText
            inputType = type
            if (lines <= 1) { isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_DONE } else maxLines = lines
            typeface = Fonts.body // a password field takes its own typeface when its type is set
            highlightColor = Retro.withAlpha(Retro.RING[1], 0.35f)
            textCursorDrawable = GradientDrawable().apply { setColor(Retro.INK); setSize(dp(2).coerceAtLeast(2), dp(22)) }
            background = Glass(16f * d, d, Glass.Depth.WELL)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setText(value)
            setSelection(text.length)
        }

    /** Adds [v] to a card being filled, with room above it. */
    fun add(box: LinearLayout, v: View, top: Int = 12) =
        box.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

    /** Puts the cursor in [f] and brings the keyboard up with the card. */
    fun type(f: EditText) {
        f.requestFocus()
        f.post { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(f, 0) }
    }

    fun hide() {
        if (!isOpen) return
        isOpen = false
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        card.findFocus()?.clearFocus()
        val cb = onClosed
        onClosed = null
        cb?.invoke()
        if (isOpen) return // closing it opened another
        Motion.glide(scrim, Motion.leave(), alpha = 0f)
        Motion.glide(card, Motion.leave(), y = 26f * d, alpha = 0f, scale = 0.97f) { if (!isOpen) { visibility = GONE; body.removeAllViews() } }
    }

    private fun tick() { if (haptics()) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }

    /** Frosted glass over the photo, like the icon menu and the tour (a solid pane when there's no photo). */
    private fun applyLook() {
        val src = glassSource()
        card.background = Glass.over(card, src, 28f * d, d, Glass.Depth.FLOAT)
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, if (src != null) 0.38f else 0.55f))
        card.clipToOutline = true
        card.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, 28f * d)
        }
    }
}
