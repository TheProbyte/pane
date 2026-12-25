package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The home screen's look, edited live: a short panel at the bottom while the real home screen
 * stays visible above it, so every change shows the moment you make it.
 */
@SuppressLint("ViewConstructor")
class LookEditor(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
    private val listener: Listener,
) : FrameLayout(ctx) {

    interface Listener {
        /** A photo look setting changed; [regrade] when the photo itself needs reworking (color, blur). */
        fun lookChanged(regrade: Boolean)
        /** Something else on the home screen changed (shade, weather, motion): just redraw. */
        fun homeChanged()
        fun clockBehindChanged()
        /** Weather to show while editing: -1 the real weather, 0 drizzle … 4 sunset. */
        fun previewWeather(mode: Int)
        /** A slider is being dragged (true) or was let go (false). */
        fun adjusting(on: Boolean)
        fun photoIsTall(): Boolean?
        /** The photo showing is one of several in a set (so it can have a look of its own). */
        fun photoInSet(): Boolean
        fun closed()
    }

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val panel = LinearLayout(ctx)
    private val tabs = LinearLayout(ctx)
    private val content = LinearLayout(ctx)
    private val scroll = ScrollView(ctx)
    private var tab = 0
    private var preview = -1

    var isOpen = false
        private set

    init {
        visibility = GONE
        // Taps above the panel land on nothing (the home screen there is just for looking).
        isClickable = true

        panel.orientation = LinearLayout.VERTICAL
        panel.isClickable = true
        panel.setPadding(dp(22), dp(16), dp(22), dp(10))

        val head = LinearLayout(ctx)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(ctx)
        title.text = "Look"
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        title.setTextColor(Retro.INK)
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val done = TextView(ctx)
        done.text = "Done"
        done.typeface = Fonts.bodyMedium
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        done.setTextColor(Retro.RING[1])
        done.setPadding(dp(14), dp(8), 0, dp(8))
        done.setOnClickListener { hide() }
        head.addView(done)
        panel.addView(head)

        tabs.orientation = LinearLayout.HORIZONTAL
        panel.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10); bottomMargin = dp(4)
        })

        content.orientation = LinearLayout.VERTICAL
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val h = (resources.displayMetrics.heightPixels * 0.46f).toInt()
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, h, Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, insets ->
            val bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            panel.setPadding(dp(22), dp(16), dp(22), bottom + dp(8))
            (panel.layoutParams as LayoutParams).height = h + bottom
            panel.requestLayout()
            insets
        }
    }

    fun show() {
        isOpen = true
        visibility = VISIBLE
        applyGlass()
        buildTabs()
        buildContent()
        panel.translationY = 60f * d
        panel.alpha = 0f
        Motion.glide(panel, Motion.sheet(), y = 0f, alpha = 1f)
    }

    fun hide() {
        if (!isOpen) return
        isOpen = false
        setPreview(-1)
        Motion.glide(panel, Motion.leave(), y = 60f * d, alpha = 0f) { if (!isOpen) visibility = GONE }
        listener.closed()
    }

    /** The backdrop photo changed (a new color or blur): redo the frosted glass. */
    fun backdropChanged() {
        if (isOpen) applyGlass()
    }

    private fun applyGlass() {
        val src = glassSource()
        panel.background = Glass.over(panel, src, 28f * d, d, corners = Glass.Corners.TOP)
    }

    private fun setPreview(mode: Int) {
        if (preview == mode) return
        preview = mode
        listener.previewWeather(mode)
    }

    // ---------------------------------------------------------------- tabs

    private val TABS = arrayOf("Photo", "Text", "Weather", "Motion")

    private fun buildTabs() {
        tabs.removeAllViews()
        for (i in TABS.indices) {
            val t = TextView(context)
            t.text = TABS[i]
            t.typeface = if (i == tab) Fonts.bodyMedium else Fonts.body
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            t.setTextColor(if (i == tab) Retro.INK else Retro.DIM)
            t.gravity = Gravity.CENTER
            t.setPadding(dp(4), dp(8), dp(4), dp(8))
            t.background = if (i == tab) Lens(d) else null
            t.setOnClickListener {
                if (tab == i) return@setOnClickListener
                tick()
                tab = i
                buildTabs()
                buildContent()
                scroll.scrollTo(0, 0)
            }
            tabs.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = if (i < TABS.size - 1) dp(6) else 0 })
        }
    }

    private fun buildContent() {
        content.removeAllViews()
        when (tab) {
            0 -> {
                if (listener.photoInSet()) content.addView(pills("Dim, blur and color change", listOf("This photo", "Every photo"), { if (store.lookPerPhoto) 0 else 1 }) {
                    // Every photo: the look showing now becomes everyone's.
                    store.lookPerPhoto = it == 0
                    if (it == 1) { store.clearPhotoLooks(); store.lookBase = store.lookNow }
                })
                content.addView(slider("Dim", 0, 80, { store.bdDim }, { if (it <= 0) "Off" else "$it%" }) { v, _ ->
                    store.bdDim = v
                    listener.lookChanged(false)
                })
                content.addView(pills("Blur", listOf("Off", "Soft", "Dreamy"), { store.bdBlur }) { store.bdBlur = it; listener.lookChanged(true) })
                content.addView(pills("Color", listOf("Natural", "Warm", "Cool", "Black & white", "Faded film", "Vivid"), { store.bdTone }) {
                    store.bdTone = it; listener.lookChanged(true)
                })
                content.addView(pills("Grain", listOf("Off", "Light", "Medium", "Heavy"), { store.bdGrain }) { store.bdGrain = it; listener.lookChanged(false) })
                content.addView(pills("Vignette", listOf("Off", "On"), { if (store.bdVignette) 1 else 0 }) { store.bdVignette = it == 1; listener.lookChanged(false) })
                val wide = listener.photoIsTall() == false
                content.addView(pills("Photo position", if (wide) listOf("Middle", "Left", "Right") else listOf("Middle", "Top", "Bottom"), { store.bdFocus }) {
                    store.bdFocus = it; listener.lookChanged(false)
                })
            }
            1 -> {
                content.addView(pills("Layout", listOf("Tidy", "Classic"), { store.homeLayout }) { store.homeLayout = it; listener.homeChanged() })
                // Auto works it out from the photo; Custom is yours to set.
                content.addView(pills("Shade behind text", listOf("Auto", "Custom", "Off"), {
                    when (store.textShade) { 0 -> 0; 3 -> 2; else -> 1 }
                }) {
                    store.textShade = when (it) { 0 -> 0; 2 -> 3; else -> 1 }
                    listener.homeChanged()
                    buildContent()
                })
                if (store.textShade == 1 || store.textShade == 2) {
                    if (store.textShade == 2) { store.textShade = 1; store.shadeOpacity = 48 }
                    content.addView(slider("Shade opacity", 5, 80, { store.shadeOpacity }, { "$it%" }) { v, _ ->
                        store.shadeOpacity = v
                        listener.homeChanged()
                    })
                }
                content.addView(pills("Clock behind the subject", listOf("Off", "On"), { if (store.clockBehind) 1 else 0 }) {
                    store.clockBehind = it == 1; listener.clockBehindChanged()
                })
            }
            2 -> {
                // Show some weather while you're here, even if it's dry outside.
                if (preview < 0) setPreview(1)
                content.addView(pills("Weather on the glass", listOf("Off", "On"), { if (store.weatherGlass) 1 else 0 }) {
                    store.weatherGlass = it == 1; listener.homeChanged()
                })
                content.addView(pills("Preview", listOf("Real weather", "Drizzle", "Rain", "Storm", "Fog", "Sunset"), { preview + 1 }) { setPreview(it - 1) })
                content.addView(slider("Drops", 0, 100, { store.rainAmount }, { amountWord(it) }) { v, _ -> store.rainAmount = v; listener.homeChanged() })
                content.addView(pills("Drop size", listOf("Small", "Medium", "Large"), { store.rainSize }) { store.rainSize = it; listener.homeChanged() })
                content.addView(pills("Drops run down", listOf("Rarely", "Sometimes", "Often"), { store.rainRuns }) { store.rainRuns = it; listener.homeChanged() })
                content.addView(pills("Trails", listOf("Off", "On"), { if (store.rainTrails) 1 else 0 }) { store.rainTrails = it == 1; listener.homeChanged() })
                content.addView(pills("Shine", listOf("Subtle", "Normal", "Bright"), { store.rainShine }) { store.rainShine = it; listener.homeChanged() })
                content.addView(pills("Fog", listOf("Light", "Medium", "Thick"), { store.fogLevel }) { store.fogLevel = it; listener.homeChanged() })
                content.addView(pills("Sunset glow", listOf("Off", "Soft", "Warm"), { store.sunsetGlow }) { store.sunsetGlow = it; listener.homeChanged() })
            }
            else -> {
                content.addView(pills("Blur while holding the dot", listOf("Off", "Soft", "Strong"), { store.holdBlur }) { store.holdBlur = it; listener.homeChanged() })
            }
        }
        if (tab != 2 && preview >= 0) setPreview(-1)
    }

    private fun amountWord(v: Int) = when {
        v < 20 -> "A few"
        v < 45 -> "Some"
        v < 70 -> "Plenty"
        else -> "Lots"
    }

    private fun tick() {
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun label(text: String): TextView = TextView(context).apply {
        this.text = text.uppercase()
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        letterSpacing = 0.16f
        setTextColor(Retro.DIM)
    }

    /** A row of choices; the chosen one is filled. Tapping applies it straight away. */
    private fun pills(name: String, options: List<String>, current: () -> Int, onPick: (Int) -> Unit): View {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(14), 0, 0)
        box.addView(label(name))
        val hs = HorizontalScrollView(context)
        hs.isHorizontalScrollBarEnabled = false
        hs.overScrollMode = OVER_SCROLL_NEVER
        val row = LinearLayout(context)
        row.orientation = LinearLayout.HORIZONTAL
        fun paint() {
            val cur = current()
            for (i in 0 until row.childCount) {
                val t = row.getChildAt(i) as TextView
                Controls.paintPill(t, i == cur)
            }
        }
        options.forEachIndexed { i, o ->
            val t = TextView(context)
            t.text = o
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            t.setPadding(dp(14), dp(7), dp(14), dp(7))
            t.setOnClickListener {
                if (current() == i) return@setOnClickListener
                tick()
                onPick(i)
                paint()
            }
            row.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        }
        paint()
        hs.addView(row)
        box.addView(hs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        return box
    }

    /** A slider that applies as you drag ([onChange] gets final = true when you let go). */
    private fun slider(name: String, min: Int, max: Int, current: () -> Int, format: (Int) -> String, onChange: (Int, Boolean) -> Unit): View {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(14), 0, 0)
        val top = LinearLayout(context)
        top.orientation = LinearLayout.HORIZONTAL
        top.addView(label(name), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(context)
        value.typeface = Fonts.bodyMedium
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        value.setTextColor(Retro.INK)
        value.text = format(current())
        top.addView(value)
        box.addView(top)
        val s = Slider(context, min, max, current()) { v, final ->
            value.text = format(v)
            onChange(v, final)
        }
        box.addView(s, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        return box
    }

    private inner class Slider(ctx: Context, val min: Int, val max: Int, start: Int, val onChange: (Int, Boolean) -> Unit) : View(ctx) {
        private var v = start.coerceIn(min, max)
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 4f * d }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG)
        private var lastTick = v

        private val pad get() = 12f * d
        private fun frac() = (v - min) / (max - min).toFloat()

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
            c.drawCircle(xv, cy, 10f * d, knob)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    listener.adjusting(true)
                    move(e.x, false)
                }
                MotionEvent.ACTION_MOVE -> move(e.x, false)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    move(e.x, true)
                    listener.adjusting(false)
                }
            }
            return true
        }

        private fun move(x: Float, final: Boolean) {
            val f = ((x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
            val nv = (min + f * (max - min)).roundToInt()
            if (nv != v || final) {
                v = nv
                // A light tick every tenth of the way.
                val step = (max - min) / 10
                if (step > 0 && nv / step != lastTick / step) { tick(); lastTick = nv }
                invalidate()
                onChange(v, final)
            }
        }
    }
}
