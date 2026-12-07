package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Swipe right from home: this month on a pane of frosted glass that slides over the home screen,
 * which stays visible through it (heavily blurred) and stays put while the pane moves.
 * The month sits low, under your thumb; the selected day's plans sit above it.
 * Tap a day for what's on, hold one to add something, swipe up/down on the month to change it,
 * swipe left (or back) to return home.
 */
@SuppressLint("ViewConstructor")
class CalendarPage(
    ctx: Context,
    private val store: Store,
    /** Draws the home screen as it looks right now, in screen coordinates (wallpaper included). */
    private val drawHome: (Canvas) -> Unit,
    private val askPermission: () -> Unit,
) : FrameLayout(ctx) {

    class Ev(val id: Long, val title: String, val begin: Long, val end: Long, val allDay: Boolean, val where: String?, val color: Int)

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val main = Handler(Looper.getMainLooper())

    private val panel = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val year = TextView(ctx)
    private val todayBtn = TextView(ctx)
    private val weekRow = LinearLayout(ctx)
    private val month = MonthView(ctx)
    private val dayLabel = TextView(ctx)
    private val list = LinearLayout(ctx)
    private val scroll = ScrollView(ctx)
    // The card that comes up from the bottom (a day's plans in the full month, or which calendars show).
    private val cardLayer = object : FrameLayout(ctx) {
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        private var lastY = 0f
        private var lastT = 0L
        private var vy = 0f
        private var startTy = 0f
        private val at = IntArray(2)

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; dragging = false; lastY = e.rawY; lastT = e.eventTime; vy = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    val dx = e.rawX - downX
                    card.getLocationOnScreen(at)
                    val onCard = downY >= at[1]
                    val atTop = cardScroll?.canScrollVertically(-1) != true
                    if (!dragging && onCard && atTop && dy > 10f * d && dy > abs(dx) * 1.2f) {
                        dragging = true
                        startTy = card.translationY
                        cardSpring.stop()
                        return true
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!dragging) return super.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (e.eventTime > lastT) vy = (e.rawY - lastY) / ((e.eventTime - lastT) / 1000f) * 0.6f + vy * 0.4f
                    lastY = e.rawY
                    lastT = e.eventTime
                    val raw = startTy + (e.rawY - downY)
                    // A little resistance upward, free downward.
                    card.translationY = if (raw < 0f) raw * 0.25f else raw
                    card.invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    if (vy > 650f * d || card.translationY > card.height * 0.32f) hideCard(vy)
                    else cardSpring.start(card.translationY, vy, 0f) {}
                }
            }
            return true
        }
    }
    private var cardScroll: ScrollView? = null
    private val card = LinearLayout(ctx)
    private val cardTitle = TextView(ctx)
    private val cardBody = LinearLayout(ctx)
    /** The day the card shows, or null when it's the calendar list. */
    private var cardFor: LocalDate? = null
    private var cardShowing = false

    private var shown: YearMonth = YearMonth.now()
    private var selected: LocalDate = LocalDate.now()
    private var byDay: Map<LocalDate, List<Ev>> = emptyMap()
    /** How full each day is (timed plans by length; all-day ones count a little). */
    private var busy: Map<LocalDate, Float> = emptyMap()
    private var shadeBusy = false
    private var loadedFor: YearMonth? = null
    private var loadGen = 0
    private val weekStart = WeekFields.of(Locale.getDefault()).firstDayOfWeek

    var isOpen = false
        private set
    /** A countdown was pinned or unpinned (the home screen redraws its line). */
    var onPinsChanged: (() -> Unit)? = null

    /** The pane's width (the screen), its clear bevelled edge, and the soft shadow it casts past that. */
    private val paneW get() = resources.displayMetrics.widthPixels
    private val bevel = 0
    private val shadowW = (26f * d).toInt()
    /** How far in from the pane's edge the frost thins out into clear glass. */
    private val clearW = 34f * d
    private val fullW get() = (paneW + bevel + shadowW).toFloat()

    init {
        visibility = INVISIBLE
        translationX = -(resources.displayMetrics.widthPixels + 40f * d)

        panel.orientation = LinearLayout.VERTICAL
        panel.isClickable = true
        addView(panel, LayoutParams(resources.displayMetrics.widthPixels, LayoutParams.MATCH_PARENT, Gravity.START))
        setWillNotDraw(false)
        clipChildren = true

        // Top: the selected day's plans, settled toward the month below so they're close to your thumb.
        list.orientation = LinearLayout.VERTICAL
        list.gravity = Gravity.BOTTOM
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.isFillViewport = true
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Month and year, and a way back to today.
        // Month and year share a baseline; the buttons sit centred on that line. (The row itself isn't
        // baseline-aligned: lining "Today" up by baseline pushed it up out of the row and clipped it.)
        val head = LinearLayout(ctx)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.isBaselineAligned = false
        val name = LinearLayout(ctx)
        name.orientation = LinearLayout.HORIZONTAL
        name.isBaselineAligned = true
        title.typeface = Fonts.display
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
        title.setTextColor(Retro.INK)
        title.isSingleLine = true
        name.addView(title)
        year.typeface = Fonts.body
        year.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        year.setTextColor(Retro.DIM)
        year.setPadding(dp(10), 0, 0, 0)
        name.addView(year)
        head.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        todayBtn.text = "Today"
        todayBtn.typeface = Fonts.bodyMedium
        todayBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        todayBtn.setTextColor(Retro.INK)
        todayBtn.background = GradientDrawable().apply {
            cornerRadius = 40f * d
            setStroke(dp(1).coerceAtLeast(1), Retro.withAlpha(Retro.INK, 0.3f))
        }
        todayBtn.setPadding(dp(14), 0, dp(14), 0)
        todayBtn.gravity = Gravity.CENTER
        todayBtn.includeFontPadding = false
        todayBtn.setOnClickListener { goTo(YearMonth.now(), LocalDate.now(), 0) }
        head.addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        // Which calendars show here (separate from the Calendar app's own choices).
        val cals = CalDots(ctx)
        cals.setOnClickListener { showCalendars() }
        head.addView(cals, LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(10) })
        title.setOnLongClickListener {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showCalendars()
            true
        }
        panel.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        // S M T W T F S
        weekRow.orientation = LinearLayout.HORIZONTAL
        for (k in 0 until 7) {
            val t = TextView(ctx)
            t.text = weekStart.plus(k.toLong()).getDisplayName(TextStyle.NARROW, Locale.getDefault())
            t.typeface = Fonts.bodyMedium
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            t.letterSpacing = 0.12f
            t.setTextColor(Retro.DIM)
            t.gravity = Gravity.CENTER
            weekRow.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel.addView(weekRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18); bottomMargin = dp(6)
        })
        panel.addView(month, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        dayLabel.typeface = Fonts.bodyMedium
        dayLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        dayLabel.letterSpacing = 0.16f
        dayLabel.setTextColor(Retro.DIM)
        dayLabel.setPadding(0, 0, 0, dp(4))

        setOnApplyWindowInsetsListener { _, insets ->
            // Clear of the camera and the status bar even when it's hidden, and of the gesture bar.
            val top = max(
                insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top,
                insets.getInsets(WindowInsets.Type.displayCutout()).top,
            )
            val bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            panel.setPadding(dp(24), top + dp(20), dp(24), bottom + dp(18))
            card.setPadding(dp(22), dp(18), dp(22), bottom + dp(12))
            insets
        }
        buildCard()
        shadeBusy = store.calShade
        showMonth()
    }

    // ---------------------------------------------------------------- opening and closing

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Wider than the screen: the bevel and shadow sit just past the pane's edge (off screen once it's open).
        super.onMeasure(MeasureSpec.makeMeasureSpec(fullW.toInt(), MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // How much room the day's plans take when the month is compact (the month grows into it).
        if (expand == 0f && scroll.height > 0) agendaH = scroll.height.toFloat()
    }

    /** The pane follows a spring, so it keeps the speed you let go at and settles without a jolt. */
    private val slide = Spring(230f, 0.9f, 0.4f) { x -> setPane(x) }
    /** How far the pane has to move per finger movement, so it's fully out by the time your finger reaches the edge. */
    private var dragGain = 1f

    /** How far out the pane is, 0 (hidden) to 1 (covering the screen). */
    private val progress get() = (1f + translationX / fullW).coerceIn(0f, 1f)

    private fun setPane(x: Float) {
        translationX = x
        // The calendar drifts in a little behind the glass, and comes into view as it does.
        val p = progress
        panel.translationX = -(1f - p) * paneW * 0.07f
        panel.alpha = 0.3f + 0.7f * p
        invalidate()
    }

    /** The first move of a swipe right on home ([fromX]: where the finger is): get ready off-screen to the left. */
    fun beginDrag(fromX: Float) {
        slide.stop()
        refreshGlass()
        if (!isOpen) {
            loadedFor = null // fresh events each time it opens
            val now = YearMonth.now()
            if (shown != now || selected != LocalDate.now()) { shown = now; selected = LocalDate.now(); showMonth() }
            setPane(-fullW)
        }
        dragGain = (fullW / max(1f, paneW - fromX)).coerceIn(1f, 1.9f)
        visibility = VISIBLE
        load(shown)
    }

    /** Follows the finger: [dx] is how far it has moved right. */
    fun dragTo(dx: Float) {
        setPane(min(0f, -fullW + dx * dragGain))
    }

    /** Let go: open if it's mostly out or flicked open, otherwise slide back. */
    fun release(vx: Float) {
        val v = vx * dragGain
        if (vx > 500f * d || (progress > 0.42f && vx > -300f * d)) open(v) else close(v)
    }

    fun open(v: Float = 0f) {
        isOpen = true
        visibility = VISIBLE
        slide.start(translationX, v, 0f) {}
    }

    fun close(v: Float = 0f) {
        isOpen = false
        hideCard()
        slide.start(translationX, min(v, 0f), -fullW) { if (!isOpen) visibility = INVISIBLE }
    }

    /** Closes straight away (pressing Home). */
    fun closeNow() {
        isOpen = false
        hideCard()
        slide.stop()
        setPane(-fullW)
        visibility = INVISIBLE
    }

    /** A small spring (stiffness in 1/s², damping ratio), stepped each frame; never overshoots past fully open. */
    private inner class Spring(
        val k: Float,
        val zeta: Float,
        /** How close counts as there, and how slow counts as stopped, in this spring's own units. */
        val eps: Float,
        val apply: (Float) -> Unit,
    ) : android.view.Choreographer.FrameCallback {
        private var x = 0f
        private var v = 0f
        private var target = 0f
        private var last = 0L
        private var running = false
        private var done: () -> Unit = {}
        var maxX = 0f
        var minX = -Float.MAX_VALUE

        fun start(from: Float, velocity: Float, to: Float, onDone: () -> Unit) {
            x = from; v = velocity; target = to; done = onDone
            if (!running) {
                running = true
                last = 0L
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }

        /** Keeps going from wherever it is now (same speed), just toward a new target. */
        fun chase(to: Float, cur: Float) {
            target = to
            if (!running) {
                x = cur
                v = 0f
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
                if (x > maxX) { x = maxX; if (v > 0f) v = 0f }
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

    // ---------------------------------------------------------------- the glass

    /** The home screen as it was when the pane came out (sharp), and the same deeply blurred and smoked. */
    private val content = android.graphics.RenderNode("calendar-home")
    private val behind = android.graphics.RenderNode("calendar-glass")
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
        background = null
        invalidate()
    }

    // The season of the month shown, as a wash inside the frost: one gradient per season, made once per height.
    private val washA = Paint()
    private val washB = Paint()
    private val washShaders = arrayOfNulls<android.graphics.LinearGradient>(4)
    private var washH = -1
    private var washFrom = -1
    private var washTo = -1
    private var washT = 1f
    private var washRun: Motion.Runner? = null

    /** 0 winter, 1 spring, 2 summer, 3 autumn; the other way round south of the equator, when Bloom knows where it is. */
    private fun seasonOf(m: YearMonth): Int {
        val north = (m.monthValue % 12) / 3
        val lat = store.lastLat
        return if (!lat.isNaN() && lat < 0f) (north + 2) % 4 else north
    }

    private fun washShader(season: Int, h: Float): android.graphics.LinearGradient {
        if (washH != h.toInt()) { washH = h.toInt(); washShaders.fill(null) }
        washShaders[season]?.let { return it }
        val top = SEASON_TOP[season]
        val low = SEASON_LOW[season]
        return android.graphics.LinearGradient(0f, 0f, 0f, h,
            intArrayOf(Retro.withAlpha(top, 0.26f), Retro.withAlpha(top, 0.09f), Retro.withAlpha(low, 0.02f), Retro.withAlpha(low, 0.13f)),
            floatArrayOf(0f, 0.3f, 0.62f, 1f), android.graphics.Shader.TileMode.CLAMP).also { washShaders[season] = it }
    }

    /** The month shown changed: its season fades in over the last one, on the same spring as the month itself. */
    private fun settleSeason() {
        val s = seasonOf(shown)
        if (s == washTo) return
        washRun?.cancel()
        if (washTo < 0 || !isOpen) { washTo = s; washFrom = s; washT = 1f; invalidate(); return }
        washFrom = if (washT > 0.5f) washTo else washFrom
        washTo = s
        washT = 0f
        washRun = Motion.run(this, Motion.text().apply { to(1f) }, { washT = it.coerceIn(0f, 1f); invalidate() })
    }

    private fun drawWash(c: Canvas, w: Float, h: Float) {
        if (washTo < 0) { washTo = seasonOf(shown); washFrom = washTo }
        if (washT < 0.995f && washFrom != washTo) {
            washA.shader = washShader(washFrom, h)
            washA.alpha = (255 * (1f - washT)).toInt()
            c.drawRect(0f, 0f, w, h, washA)
        }
        washB.shader = washShader(washTo, h)
        washB.alpha = if (washFrom == washTo) 255 else (255 * washT).toInt()
        c.drawRect(0f, 0f, w, h, washB)
    }

    private fun edgeShaders(h: Int) {
        if (shadersFor == h) return
        shadersFor = h
        val x1 = paneW.toFloat()
        val x0 = x1 - clearW
        // The frost thins out smoothly toward the edge (no line where it changes).
        clearMask.shader = android.graphics.LinearGradient(x0, 0f, x1, 0f,
            intArrayOf(Color.TRANSPARENT, Retro.withAlpha(Color.BLACK, 0.14f), Retro.withAlpha(Color.BLACK, 0.5f), Retro.withAlpha(Color.BLACK, 0.78f)),
            floatArrayOf(0f, 0.4f, 0.78f, 1f), android.graphics.Shader.TileMode.CLAMP)
        clearMask.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        // A soft sheen gathering at the edge, where the glass catches the light.
        sheen.shader = android.graphics.LinearGradient(x0 + clearW * 0.5f, 0f, x1, 0f,
            Color.TRANSPARENT, Retro.withAlpha(Color.WHITE, 0.09f), android.graphics.Shader.TileMode.CLAMP)
        // A fine highlight that slides along the edge as the pane moves.
        spec.shader = android.graphics.LinearGradient(0f, -h * 0.5f, 0f, h * 0.5f,
            intArrayOf(Retro.withAlpha(Color.WHITE, 0.06f), Retro.withAlpha(Color.WHITE, 0.32f), Retro.withAlpha(Color.WHITE, 0.06f)),
            floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
        shade.shader = android.graphics.LinearGradient(x1, 0f, x1 + shadowW, 0f,
            intArrayOf(Retro.withAlpha(Retro.BG, 0.24f), Retro.withAlpha(Retro.BG, 0.08f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f), android.graphics.Shader.TileMode.CLAMP)
    }

    override fun dispatchDraw(c: Canvas) {
        val w = paneW.toFloat()
        val h = height.toFloat()
        val glass = behindOk && c.isHardwareAccelerated
        if (glass) {
            // Keep what's behind exactly where it is on screen while the pane slides.
            getLocationOnScreen(loc)
            c.save()
            c.clipRect(0f, 0f, w, h)
            c.translate(-loc[0].toFloat(), -loc[1].toFloat())
            c.drawRenderNode(behind)
            c.restore()
            veil.color = Retro.withAlpha(Retro.BG, 0.2f)
        } else {
            veil.color = Retro.withAlpha(Retro.SHEET, 0.97f)
        }
        c.drawRect(0f, 0f, w, h, veil)
        drawWash(c, w, h)
        c.drawRect(0f, 0f, w, h, frost)

        // The leading edge, while it's on screen: the frost thins into clear glass (the home screen shows
        // through sharper there, bent a touch), with a soft sheen and a fine highlight right at the edge.
        val edgeA = ((1f - progress) / 0.1f).coerceIn(0f, 1f)
        if (edgeA > 0.01f) {
            edgeShaders(height)
            if (glass) {
                val x0 = kotlin.math.floor(w - clearW)
                val sc = c.saveLayer(x0, 0f, w, h, null)
                c.save()
                c.translate(-loc[0].toFloat(), -loc[1].toFloat())
                c.scale(1.05f, 1f, loc[0] + w, 0f)
                c.drawRenderNode(content)
                c.restore()
                clearMask.alpha = (255 * edgeA).toInt()
                c.drawRect(x0 - 4f, 0f, w + 1f, h, clearMask) // covers the layer's every pixel
                c.restoreToCount(sc)
            }
            sheen.alpha = (255 * edgeA).toInt()
            c.drawRect(w - clearW, 0f, w, h, sheen)
            specM.setTranslate(0f, h * (0.25f + 0.5f * progress))
            spec.shader?.setLocalMatrix(specM)
            spec.alpha = (255 * edgeA).toInt()
            c.drawRect(w - 0.8f * d, 0f, w, h, spec)
            c.drawRect(w, 0f, w + shadowW, h, shade)
        }
        super.dispatchDraw(c)
    }

    // ---------------------------------------------------------------- touch: swipe left to close, pinch to expand

    private var downX = 0f
    private var downY = 0f
    private var closing = false
    private var lastX = 0f
    private var lastT = 0L
    private var vx = 0f
    private var pinchOwns = false

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (pinching || e.pointerCount > 1 || pinchOwns) {
            // Two fingers: the pinch owns this touch (what's under the fingers gets a cancel, once).
            if (!pinchOwns) {
                pinchOwns = true
                val cancel = MotionEvent.obtain(e)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                closing = false
            }
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) pinchOwns = false
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; closing = false; lastX = e.rawX; lastT = e.eventTime; vx = 0f
                slide.stop()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                val dy = e.y - downY
                if (!closing && dx < -16f * d && abs(dx) > abs(dy) * 1.3f) {
                    closing = true
                    downX = e.rawX - translationX
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!closing) {
            // A touch that started off the content (or after a pinch): don't leave the pane half-way.
            if ((e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) && isOpen && translationX != 0f) open()
            return super.onTouchEvent(e)
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (e.eventTime > lastT) vx = (e.rawX - lastX) / ((e.eventTime - lastT) / 1000f) * 0.6f + vx * 0.4f
                lastX = e.rawX
                lastT = e.eventTime
                setPane(min(0f, e.rawX - downX))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                closing = false
                if (vx < -450f * d || (progress < 0.6f && vx < 300f * d)) close(vx) else open(vx)
            }
        }
        return true
    }

    // ---------------------------------------------------------------- pinch: the month fills the page with every day's plans

    /** 0 compact month (plans for one day below it) … 1 the whole page, with what's on in every day. */
    private var expand = 0f
    private var agendaH = 0f
    private var pinching = false
    private var pinchFrom = 0f
    private var pinchAcc = 1f
    /** Where the pinch says the month should be (the spring glides there). */
    private var pinchGoal = 0f
    private val grow = Spring(150f, 0.92f, 0.002f) { e -> setExpand(e) }.apply { maxX = 1f; minX = 0f }

    private val scaler = android.view.ScaleGestureDetector(ctx, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(det: android.view.ScaleGestureDetector): Boolean {
            pinching = true
            pinchFrom = pinchGoal
            pinchAcc = 1f
            return true
        }

        override fun onScale(det: android.view.ScaleGestureDetector): Boolean {
            pinchAcc *= det.scaleFactor
            // The month follows the pinch through a spring: slow pinches track closely, quick ones still glide.
            pinchGoal = (pinchFrom + ln(pinchAcc) * 1.5f).coerceIn(0f, 1f)
            grow.chase(pinchGoal, expand)
            return true
        }

        override fun onScaleEnd(det: android.view.ScaleGestureDetector) {
            pinching = false
            val target = when {
                pinchAcc > 1.08f -> 1f
                pinchAcc < 0.93f -> 0f
                else -> if (expand > 0.5f) 1f else 0f
            }
            if (store.haptics != 0 && target != pinchFrom) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            pinchGoal = target
            grow.chase(target, expand) // carries on smoothly from where it is, whether or not you're still holding
        }
    }).apply { isQuickScaleEnabled = false }

    private fun setExpand(e: Float) {
        if (e == expand) return
        expand = e
        if (e < 0.5f && cardOpen && cardFor != null) hideCard()
        scroll.alpha = (1f - e * 1.6f).coerceIn(0f, 1f)
        month.requestLayout()
        month.invalidate()
    }

    /** From the full-page month, tapping a day brings back the compact month with that day's plans. */
    private fun collapse() {
        pinchGoal = 0f
        if (expand > 0f) grow.chase(0f, expand)
    }

    // ---------------------------------------------------------------- months

    private fun goTo(m: YearMonth, day: LocalDate, dir: Int) {
        if (m == shown && day == selected) return
        if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (m == shown) { selected = day; showDay(); month.invalidate(); return }
        shown = m
        selected = day
        if (cardFor != null) hideCard()
        // The new month slides in from the side you swiped toward.
        month.alpha = 0f
        month.translationY = dir * 28f * d
        Motion.glide(month, Motion.text(), y = 0f, alpha = 1f)
        showMonth()
        load(m)
    }

    private fun showMonth() {
        title.text = shown.month.getDisplayName(TextStyle.FULL, Locale.getDefault())
        year.text = shown.year.toString()
        todayBtn.visibility = if (shown == YearMonth.now() && selected == LocalDate.now()) INVISIBLE else VISIBLE
        settleSeason()
        month.invalidate()
        showDay()
    }

    /** The first day shown in the grid (a full week row before the 1st if needed). */
    private fun gridStart(m: YearMonth): LocalDate {
        val first = m.atDay(1)
        val back = (first.dayOfWeek.value - weekStart.value + 7) % 7
        return first.minusDays(back.toLong())
    }

    // ---------------------------------------------------------------- events

    private fun hasPermission() = demo != null || context.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Called after the calendar permission is granted (or anything changes). */
    fun reload() {
        loadedFor = null
        load(shown)
    }

    private fun load(m: YearMonth) {
        if (!hasPermission()) { byDay = emptyMap(); showDay(); month.invalidate(); return }
        demo?.let { byDay = it; busy = emptyMap(); loadedFor = m; month.invalidate(); showDay(); return }
        if (loadedFor == m) return
        val gen = ++loadGen
        val start = gridStart(m)
        val zone = ZoneId.systemDefault()
        val begin = start.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = start.plusDays(42).atStartOfDay(zone).toInstant().toEpochMilli()
        val cr = context.contentResolver
        WORKER.execute {
            val map = HashMap<LocalDate, ArrayList<Ev>>()
            val load = HashMap<LocalDate, Float>()
            try {
                val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                    .appendPath(begin.toString()).appendPath(end.toString()).build()
                val hidden = store.calHidden
                val shownCals = store.calShown
                cr.query(uri, PROJ, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cur ->
                    while (cur.moveToNext()) {
                        if (!calOn(cur.getLong(7).toString(), cur.getInt(8) != 0, hidden, shownCals)) continue
                        val allDay = cur.getInt(4) != 0
                        val col = cur.getInt(6).let { if (it == 0) Retro.RING[1] else it or 0xFF000000.toInt() }
                        val ev = Ev(cur.getLong(0), cur.getString(1)?.takeIf { it.isNotBlank() } ?: "(No title)",
                            cur.getLong(2), cur.getLong(3), allDay, cur.getString(5)?.takeIf { it.isNotBlank() }, col)
                        // All-day events are stored in UTC; timed ones in your time zone. Multi-day events mark each day.
                        val z = if (allDay) ZoneOffset.UTC else zone
                        var day = Instant.ofEpochMilli(ev.begin).atZone(z).toLocalDate()
                        val last = Instant.ofEpochMilli(max(ev.begin, ev.end - 1)).atZone(z).toLocalDate()
                        var n = 0
                        val weight = if (allDay) 0.3f else 1f + ((ev.end - ev.begin) / 3_600_000f / 4f).coerceAtMost(2f)
                        while (!day.isAfter(last) && n++ < 42) {
                            map.getOrPut(day) { ArrayList() }.add(ev)
                            load[day] = (load[day] ?: 0f) + weight
                            day = day.plusDays(1)
                        }
                    }
                }
            } catch (e: Exception) { }
            main.post {
                if (gen != loadGen) return@post
                byDay = map
                busy = load
                loadedFor = m
                Countdowns.refresh(store, map.values.flatten())
                month.invalidate()
                showDay()
            }
        }
    }

    private val timeFmt: DateTimeFormatter
        get() = DateTimeFormatter.ofPattern(if (android.text.format.DateFormat.is24HourFormat(context)) "H:mm" else "h:mm a")

    /** What's on the selected day, above the month (and in the day card, if it's open). */
    private fun showDay() {
        dayLabel.text = selected.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault())).uppercase()
        list.removeAllViews()
        list.addView(dayLabel)
        fillDay(list, selected)
        todayBtn.visibility = if (shown == YearMonth.now() && selected == LocalDate.now()) INVISIBLE else VISIBLE
        val cf = cardFor
        if (cardOpen && cf != null) {
            cardBody.removeAllViews()
            fillDay(cardBody, cf)
        }
    }

    private fun fillDay(into: LinearLayout, day: LocalDate) {
        if (!hasPermission()) {
            into.addView(row("Show your events here", "Tap to allow calendar access", Retro.RING[1]) { askPermission() })
            return
        }
        val evs = byDay[day].orEmpty()
        val zone = ZoneId.systemDefault()
        if (evs.isEmpty() && loadedFor != null) {
            val t = TextView(context)
            t.text = "Nothing planned."
            t.typeface = Fonts.body
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            t.setTextColor(Retro.FAINT)
            t.setPadding(0, dp(10), 0, dp(10))
            into.addView(t)
        }
        for (ev in evs) {
            val whenText = if (ev.allDay) "All day" else {
                val a = Instant.ofEpochMilli(ev.begin).atZone(zone)
                val b = Instant.ofEpochMilli(ev.end).atZone(zone)
                val from = if (a.toLocalDate() != day) "…" else a.format(timeFmt)
                val to = if (b.toLocalDate() != day) "…" else b.format(timeFmt)
                "$from – $to"
            }
            val sub = listOfNotNull(whenText, ev.where).joinToString("  ·  ")
            val pinned = Countdowns.isPinned(store, ev.id, ev.begin)
            val r = row(ev.title, sub, Retro.blend(ev.color, Retro.INK, 0.35f), pinned) { openEvent(ev) }
            if (pinned) (r.tag as? RowParts)?.ring?.show(Countdowns.progress(store, ev.id, ev.begin))
            if (ev.end > System.currentTimeMillis()) r.setOnLongClickListener {
                val now = Countdowns.toggle(store, ev)
                if (store.haptics != 0) performHapticFeedback(if (now) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK)
                animatePin(r, now, Countdowns.progress(store, ev.id, ev.begin))
                // The other list (behind the card, or the card) catches up without interrupting this one.
                if (into === cardBody) { list.removeAllViews(); list.addView(dayLabel); fillDay(list, selected) }
                else if (cardOpen && cardFor != null) { cardBody.removeAllViews(); fillDay(cardBody, cardFor!!) }
                onPinsChanged?.invoke()
                true
            }
            into.addView(r)
        }
        val add = TextView(context)
        add.text = "+  Add something"
        add.typeface = Fonts.bodyMedium
        add.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        add.setTextColor(Retro.RING[1])
        add.setPadding(0, dp(14), 0, dp(14))
        add.setOnClickListener { addEvent(day) }
        into.addView(add)
        // A quiet hint until you've used it once.
        if (Countdowns.list(store).isEmpty() && evs.any { it.end > System.currentTimeMillis() }) {
            val hint = TextView(context)
            hint.text = "Hold a plan to count down to it on your home screen."
            hint.typeface = Fonts.body
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            hint.setTextColor(Retro.FAINT)
            hint.setPadding(0, 0, 0, dp(8))
            into.addView(hint)
        }
    }

    // ---------------------------------------------------------------- cards: a day's plans (full month), which calendars

    val cardOpen get() = cardShowing

    private fun buildCard() {
        cardLayer.visibility = GONE
        cardLayer.setOnClickListener { hideCard() }
        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.background = CardGlass(card)
        // A light dim over the month while a card is up, so the card reads as the layer in front.
        cardLayer.setBackgroundColor(Retro.withAlpha(Retro.BG, 0.16f))
        val head = LinearLayout(context)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        cardTitle.typeface = Fonts.display
        cardTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        cardTitle.setTextColor(Retro.INK)
        cardTitle.isSingleLine = true
        cardTitle.ellipsize = TextUtils.TruncateAt.END
        head.addView(cardTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val done = TextView(context)
        done.text = "Done"
        done.typeface = Fonts.bodyMedium
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        done.setTextColor(Retro.RING[1])
        done.setPadding(dp(14), dp(6), 0, dp(6))
        done.setOnClickListener { hideCard() }
        head.addView(done)
        card.addView(head)
        cardBody.orientation = LinearLayout.VERTICAL
        val sc = object : ScrollView(context) {
            override fun onMeasure(w: Int, h: Int) =
                super.onMeasure(w, MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels * 0.5f).toInt(), MeasureSpec.AT_MOST))
        }
        sc.isVerticalScrollBarEnabled = false
        sc.overScrollMode = OVER_SCROLL_NEVER
        cardScroll = sc
        sc.addView(cardBody, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        cardLayer.addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        addView(cardLayer, LayoutParams(resources.displayMetrics.widthPixels, LayoutParams.MATCH_PARENT, Gravity.START))
    }

    /** The card rides a spring (it settles with a little give), like the pane. */
    private val cardSpring = Spring(300f, 0.84f, 0.5f) { y ->
        card.translationY = y
        card.invalidate() // its glass stays lined up with the screen as it moves
    }.apply { maxX = 1e6f; minX = -14f * d }

    private fun openCard() {
        cardLayer.animate().cancel()
        if (!cardShowing) {
            cardShowing = true
            cardLayer.visibility = VISIBLE
            cardLayer.alpha = 0f
            card.translationY = resources.displayMetrics.heightPixels * 0.55f
        }
        cardLayer.animate().alpha(1f).setStartDelay(0L).setDuration(Motion.ms(220L)).start()
        cardSpring.start(card.translationY, 0f, 0f) {}
    }

    private fun hideCard(v: Float = 0f) {
        if (!cardShowing) return
        cardShowing = false
        cardLayer.animate().cancel()
        cardLayer.animate().alpha(0f).setStartDelay(60L).setDuration(Motion.ms(220L)).start()
        val away = max(card.height.toFloat(), resources.displayMetrics.heightPixels * 0.5f) + 40f * d
        cardSpring.start(card.translationY, max(v, 0f), away) {
            if (!cardShowing) {
                cardLayer.visibility = GONE
                cardFor = null
            }
        }
    }

    /** The card's rows drift up into place one after another. */
    private fun staggerIn(box: LinearLayout) {
        for (i in 0 until box.childCount) {
            val v = box.getChildAt(i)
            v.animate().cancel()
            v.alpha = 0f
            v.translationY = 12f * d
            v.animate().alpha(1f).translationY(0f).setStartDelay(70L + i * 38L).setDuration(Motion.ms(300L))
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
    }

    /** The full month stays; this day's plans come up in a card. */
    private fun showDayCard(day: LocalDate) {
        cardFor = day
        cardTitle.text = day.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault()))
        cardBody.removeAllViews()
        fillDay(cardBody, day)
        openCard()
        staggerIn(cardBody)
    }

    /** Back: close a card first, then the full month, then the page. True if something was closed. */
    fun back(): Boolean {
        if (cardOpen) { hideCard(); return true }
        if (expand > 0.5f) { collapse(); return true }
        return false
    }

    private class Cal(val id: String, val name: String, val account: String, val color: Int, val visible: Boolean)

    private fun calOn(id: String, providerVisible: Boolean, hidden: Set<String>, shownCals: Set<String>) = when (id) {
        in hidden -> false
        in shownCals -> true
        else -> providerVisible
    }

    /** Which calendars show here: tap one to hide or show it (the month updates as you go). */
    private fun showCalendars() {
        cardFor = null
        cardTitle.text = "Calendars"
        cardBody.removeAllViews()
        openCard()
        if (!hasPermission()) {
            cardBody.addView(row("Show your events here", "Tap to allow calendar access", Retro.RING[1]) { askPermission() })
            return
        }
        val cr = context.contentResolver
        WORKER.execute {
            val cals = ArrayList<Cal>()
            try {
                cr.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(
                    CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.CALENDAR_COLOR, CalendarContract.Calendars.VISIBLE,
                ), null, null, "${CalendarContract.Calendars.ACCOUNT_NAME} ASC, ${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} ASC")?.use { cur ->
                    while (cur.moveToNext()) {
                        val col = cur.getInt(3).let { if (it == 0) Retro.RING[1] else it or 0xFF000000.toInt() }
                        cals.add(Cal(cur.getLong(0).toString(), cur.getString(1) ?: "Calendar", cur.getString(2) ?: "", col, cur.getInt(4) != 0))
                    }
                }
            } catch (e: Exception) { }
            main.post {
                if (!cardOpen || cardFor != null) return@post
                cardBody.removeAllViews()
                cardBody.addView(shadeRow())
                cardBody.addView(TextView(context).apply {
                    text = "SHOW PLANS FROM"
                    typeface = Fonts.bodyMedium
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    letterSpacing = 0.16f
                    setTextColor(Retro.DIM)
                    setPadding(0, dp(16), 0, dp(2))
                })
                if (cals.isEmpty()) {
                    val t = TextView(context)
                    t.text = "No calendars on this phone."
                    t.typeface = Fonts.body
                    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    t.setTextColor(Retro.FAINT)
                    t.setPadding(0, dp(10), 0, dp(10))
                    cardBody.addView(t)
                }
                for (cal in cals) cardBody.addView(calRow(cal))
                staggerIn(cardBody)
            }
        }
    }

    private fun calRow(cal: Cal): View {
        val r = LinearLayout(context)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(10), 0, dp(10))
        val dotV = View(context)
        r.addView(dotV, LinearLayout.LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(14) })
        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        val t = TextView(context)
        t.text = cal.name
        t.typeface = Fonts.bodyMedium
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        t.isSingleLine = true
        t.ellipsize = TextUtils.TruncateAt.END
        col.addView(t)
        if (cal.account.isNotEmpty() && cal.account != cal.name) {
            val a = TextView(context)
            a.text = cal.account
            a.typeface = Fonts.body
            a.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            a.setTextColor(Retro.DIM)
            a.isSingleLine = true
            a.ellipsize = TextUtils.TruncateAt.END
            col.addView(a)
        }
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val state = TextView(context)
        state.typeface = Fonts.bodyMedium
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        state.setPadding(dp(12), dp(5), dp(12), dp(5))
        r.addView(state)
        fun paint() {
            val on = calOn(cal.id, cal.visible, store.calHidden, store.calShown)
            val c = Retro.blend(cal.color, Retro.INK, 0.3f)
            dotV.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (on) setColor(c) else setStroke(dp(2), Retro.withAlpha(c, 0.7f))
            }
            t.setTextColor(if (on) Retro.INK else Retro.FAINT)
            state.text = if (on) "Shown" else "Hidden"
            state.setTextColor(if (on) Retro.BG else Retro.DIM)
            state.background = GradientDrawable().apply {
                cornerRadius = 40f * d
                if (on) setColor(Retro.INK) else setStroke(dp(1).coerceAtLeast(1), Retro.withAlpha(Retro.INK, 0.25f))
            }
        }
        paint()
        r.setOnClickListener {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val on = calOn(cal.id, cal.visible, store.calHidden, store.calShown)
            if (on) {
                store.calShown = store.calShown - cal.id
                store.calHidden = store.calHidden + cal.id
            } else {
                store.calHidden = store.calHidden - cal.id
                store.calShown = store.calShown + cal.id
            }
            paint()
            reload()
        }
        return r
    }

    /**
     * The card's frosted glass: the same blurred home screen as the pane (held still on screen), a
     * deeper veil so it reads as a layer in front, fine frost, and light catching its top edge.
     */
    private inner class CardGlass(private val v: View) : android.graphics.drawable.Drawable() {
        private val path = android.graphics.Path()
        private val rect = android.graphics.RectF()
        private val veilP = Paint()
        private val frostP = Paint().apply { shader = GlassDrawable.noise(); alpha = 28 }
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val at = IntArray(2)
        private var rimFor = -1

        override fun draw(c: Canvas) {
            val b = bounds
            val r = 26f * d
            rect.set(b)
            path.reset()
            path.addRoundRect(rect, floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), android.graphics.Path.Direction.CW)
            c.save()
            c.clipPath(path)
            if (behindOk && c.isHardwareAccelerated) {
                v.getLocationOnScreen(at)
                c.save()
                c.translate(-at[0].toFloat(), -at[1].toFloat())
                c.drawRenderNode(behind)
                c.restore()
                veilP.color = Retro.withAlpha(Retro.BG, 0.46f)
            } else {
                veilP.color = Retro.withAlpha(Retro.SHEET, 0.96f)
            }
            c.drawRect(rect, veilP)
            c.drawRect(rect, frostP)
            c.restore()
            if (rimFor != b.top) {
                rimFor = b.top
                rim.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.top + 80f * d,
                    intArrayOf(Retro.withAlpha(Color.WHITE, 0.4f), Color.TRANSPARENT), null, android.graphics.Shader.TileMode.CLAMP)
            }
            rim.strokeWidth = 1.2f * d
            c.drawPath(path, rim)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun shadeRow(): View {
        val r = LinearLayout(context)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(10), 0, dp(6))
        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        col.addView(TextView(context).apply {
            text = "Shade busy days"
            typeface = Fonts.bodyMedium
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Retro.INK)
        })
        col.addView(TextView(context).apply {
            text = "Fuller days look darker, so busy weeks stand out"
            typeface = Fonts.body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Retro.DIM)
        })
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val state = TextView(context)
        state.typeface = Fonts.bodyMedium
        state.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        state.setPadding(dp(12), dp(5), dp(12), dp(5))
        r.addView(state)
        fun paint() {
            val on = store.calShade
            state.text = if (on) "On" else "Off"
            state.setTextColor(if (on) Retro.BG else Retro.DIM)
            state.background = GradientDrawable().apply {
                cornerRadius = 40f * d
                if (on) setColor(Retro.INK) else setStroke(dp(1).coerceAtLeast(1), Retro.withAlpha(Retro.INK, 0.25f))
            }
        }
        paint()
        r.setOnClickListener {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            store.calShade = !store.calShade
            shadeBusy = store.calShade
            paint()
            month.invalidate()
        }
        return r
    }

    /** Opens straight to [day] (tapping the countdown on the home screen). */
    fun openTo(day: LocalDate) {
        slide.stop()
        refreshGlass()
        loadedFor = null
        val m = YearMonth.from(day)
        if (shown != m || selected != day) { shown = m; selected = day; showMonth() }
        if (!isOpen) setPane(-fullW)
        visibility = VISIBLE
        load(shown)
        open()
        if (expand > 0.5f) showDayCard(day)
    }

    /** The "which calendars" button: three small colored dots in a ring. */
    private inner class CalDots(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1f * d
            p.color = Retro.withAlpha(Retro.INK, 0.3f)
            c.drawCircle(cx, cy, min(cx, cy) - 1f * d, p)
            p.style = Paint.Style.FILL
            val g = 6.5f * d
            for (k in 0 until 3) {
                p.color = Retro.RING[k % Retro.RING.size]
                c.drawCircle(cx + (k - 1) * g, cy, 2.4f * d, p)
            }
        }
    }

    private fun row(titleText: String, sub: String, color: Int, pinned: Boolean = false, onTap: () -> Unit): View {
        val r = LinearLayout(context)
        r.orientation = LinearLayout.HORIZONTAL
        r.setPadding(0, dp(10), 0, dp(10))
        val bar = View(context)
        bar.background = GradientDrawable().apply { setColor(color); cornerRadius = 2f * d }
        r.addView(bar, LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(14) })
        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        val t = TextView(context)
        t.text = titleText
        t.typeface = Fonts.bodyMedium
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        t.setTextColor(Retro.INK)
        t.maxLines = 2
        t.ellipsize = TextUtils.TruncateAt.END
        col.addView(t)
        val s = TextView(context)
        s.text = subText(sub, pinned)
        s.typeface = Fonts.body
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        s.setTextColor(Retro.DIM)
        s.isSingleLine = true
        s.ellipsize = TextUtils.TruncateAt.END
        s.setPadding(0, dp(2), 0, 0)
        col.addView(s)
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val ring = PinRing(context)
        ring.visibility = if (pinned) VISIBLE else GONE
        r.addView(ring, LinearLayout.LayoutParams(dp(30), dp(30)).apply { leftMargin = dp(10); gravity = Gravity.CENTER_VERTICAL })
        r.tag = RowParts(s, ring, sub)
        r.setOnClickListener { onTap() }
        return r
    }

    private class RowParts(val sub: TextView, val ring: PinRing, val base: String)

    private fun subText(sub: String, pinned: Boolean): CharSequence = if (!pinned) sub else android.text.SpannableStringBuilder(sub).apply {
        val at = length
        append("  ·  counting down")
        setSpan(android.text.style.ForegroundColorSpan(Retro.RING[1]), at, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Pinning: the ring pops in and winds all the way round, then settles to where the countdown is; the row glows. */
    private fun animatePin(r: View, pinned: Boolean, progress: Float) {
        val parts = r.tag as? RowParts ?: return
        parts.sub.text = subText(parts.base, pinned)
        parts.sub.alpha = 0.25f
        parts.sub.animate().alpha(1f).setDuration(Motion.ms(320L)).start()
        val ring = parts.ring
        ring.animate().cancel()
        if (pinned) {
            ring.visibility = VISIBLE
            ring.scaleX = 0.2f; ring.scaleY = 0.2f; ring.alpha = 0f
            ring.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(Motion.ms(460L)).setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
            ring.wind(progress)
            val glow = GradientDrawable().apply { cornerRadius = 14f * d; setColor(Retro.withAlpha(Retro.RING[1], 0.18f)) }
            r.background = glow
            android.animation.ValueAnimator.ofInt(255, 0).apply {
                duration = 900L
                startDelay = 150L
                addUpdateListener { glow.alpha = it.animatedValue as Int }
                start()
            }
        } else {
            ring.animate().scaleX(0.3f).scaleY(0.3f).alpha(0f).setDuration(Motion.ms(220L)).withEndAction { ring.visibility = GONE }.start()
        }
    }

    /** A countdown's ring: a track, the part that's passed, and (when it's just set) a ripple outward. */
    private inner class PinRing(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val oval = android.graphics.RectF()
        private var sweep = 0f
        private var pulse = 0f
        private var anim: android.animation.ValueAnimator? = null

        fun show(progress: Float) {
            anim?.cancel()
            sweep = max(0.08f, progress)
            pulse = 0f
            invalidate()
        }

        fun wind(progress: Float) {
            anim?.cancel()
            val end = max(0.08f, progress)
            anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1100L
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    val t = it.animatedValue as Float
                    if (t < 0.55f) {
                        val k = t / 0.55f
                        sweep = 1f - (1f - k) * (1f - k) * (1f - k)
                    } else {
                        val k = (t - 0.55f) / 0.45f
                        val e = 1f - (1f - k) * (1f - k)
                        sweep = 1f + (end - 1f) * e
                    }
                    pulse = (t / 0.7f).coerceAtMost(1f)
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = min(cx, cy) - 4f * d
            if (pulse in 0.001f..0.999f) {
                p.strokeWidth = 1.5f * d
                p.color = Retro.withAlpha(Retro.RING[1], 0.5f * (1f - pulse))
                c.drawCircle(cx, cy, r * (1f + 0.7f * pulse), p)
            }
            p.strokeWidth = 2.2f * d
            p.color = Retro.withAlpha(Retro.INK, 0.18f)
            c.drawCircle(cx, cy, r, p)
            p.color = Retro.RING[1]
            oval.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(oval, -90f, 360f * sweep, false, p)
        }
    }

    private fun openEvent(ev: Ev) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW)
                .setData(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ev.id))
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, ev.begin)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, ev.end)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    }

    private fun addEvent(day: LocalDate) {
        val zone = ZoneId.systemDefault()
        val start = day.atTime(LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        try {
            context.startActivity(Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, start + 60 * 60 * 1000L)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- the month grid

    /**
     * Six weeks of days, drawn in one go. Compact: numbers with small dots for days with plans.
     * Pinched out: it grows to fill the page and each day lists what's on (all-day plans filled in,
     * timed ones with a dot), "+2" when there's more than fits. Tap a day, hold to add, swipe up/down
     * for the next/previous month.
     */
    private inner class MonthView(ctx: Context) : View(ctx) {
        private val num = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val chipText = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val circ = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val line = Paint()
        private val chip = Paint(Paint.ANTI_ALIAS_FLAG)
        private val chipRect = android.graphics.RectF()
        private val fitted = HashMap<String, String>()
        private val shadeP = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shadeR = android.graphics.RectF()
        private var compactH = 0f
        // Soft lights under the days: one unit glow per colour, kept, placed with a matrix.
        private val glowP = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowM = android.graphics.Matrix()
        private val glowColor = IntArray(16)
        private val glowShader = arrayOfNulls<android.graphics.RadialGradient>(16)
        private var glows = 0
        private var tone = 0
        private var toneAt = -1L

        private fun glowFor(color: Int): android.graphics.RadialGradient {
            for (k in 0 until glows) if (glowColor[k] == color) return glowShader[k]!!
            val sh = android.graphics.RadialGradient(0f, 0f, 1f, intArrayOf(color, Retro.withAlpha(color, 0.4f), Color.TRANSPARENT),
                floatArrayOf(0f, 0.45f, 1f), android.graphics.Shader.TileMode.CLAMP)
            val at = if (glows < glowColor.size) glows++ else 0
            glowColor[at] = color
            glowShader[at] = sh
            return sh
        }

        private fun glow(c: Canvas, color: Int, x: Float, y: Float, rad: Float, a: Float) {
            if (a < 0.01f) return
            val sh = glowFor(color or 0xFF000000.toInt())
            glowM.setScale(rad, rad)
            glowM.postTranslate(x, y)
            sh.setLocalMatrix(glowM)
            glowP.shader = sh
            glowP.alpha = (255 * a).toInt().coerceIn(0, 255)
            c.drawCircle(x, y, rad, glowP)
        }

        /** The colour of this hour's light (the sunburst's), looked up once a minute. */
        private fun hourTone(): Int {
            val min = System.currentTimeMillis() / 60_000L
            if (min != toneAt) { toneAt = min; tone = Sunburst.toneNow(store.lastLat, store.lastLon) }
            return tone
        }

        private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val day = dayAt(e.x, e.y) ?: return false
                val m = YearMonth.from(day)
                if (expand > 0.5f) {
                    if (m != shown) goTo(m, day, if (m.isAfter(shown)) 1 else -1)
                    else if (day != selected) { selected = day; showDay(); invalidate() }
                    if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showDayCard(day)
                } else {
                    goTo(m, day, if (m.isAfter(shown)) 1 else -1)
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                val day = dayAt(e.x, e.y) ?: return
                if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                addEvent(day)
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (abs(velocityY) < 500f * d || abs(velocityY) < abs(velocityX) * 1.2f) return false
                val next = velocityY < 0
                val m = if (next) shown.plusMonths(1) else shown.minusMonths(1)
                val today = LocalDate.now()
                goTo(m, if (YearMonth.from(today) == m) today else m.atDay(1), if (next) 1 else -1)
                return true
            }
        })

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            compactH = w / 7f * 0.9f * 6
            setMeasuredDimension(w, (compactH + expand * agendaH).toInt())
        }

        private fun dayAt(x: Float, y: Float): LocalDate? {
            if (width == 0 || height == 0) return null
            val col = (x / (width / 7f)).toInt().coerceIn(0, 6)
            val row = (y / (height / 6f)).toInt().coerceIn(0, 5)
            return gridStart(shown).plusDays((row * 7 + col).toLong())
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)

        private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

        /** [text] cut to fit [w] (kept, so pinching doesn't measure the same titles every frame). */
        private fun fit(text: String, w: Float): String {
            val key = "${w.toInt()}|$text"
            fitted[key]?.let { return it }
            if (fitted.size > 600) fitted.clear()
            val out = TextUtils.ellipsize(text, chipText, w, TextUtils.TruncateAt.END).toString()
            fitted[key] = out
            return out
        }

        override fun onDraw(c: Canvas) {
            val e = expand
            val cw = width / 7f
            val ch = height / 6f
            val start = gridStart(shown)
            val today = LocalDate.now()
            val compactCh = if (compactH > 0f) compactH / 6f else ch
            val r = lerp(min(cw, compactCh) * 0.36f, 11.5f * d, e)
            num.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, lerp(17f, 12.5f, e), resources.displayMetrics)
            val fm = num.fontMetrics
            val dotsA = (1f - e * 2f).coerceIn(0f, 1f)
            val chipsA = (e * 2f - 1f).coerceIn(0f, 1f)

            // Light lines between the days once it's a full page, like a wall calendar.
            if (e > 0.01f) {
                line.color = Retro.withAlpha(Retro.INK, 0.08f * e)
                for (row in 0 until 6) c.drawRect(0f, row * ch, width.toFloat(), row * ch + 1f, line)
                for (col in 1 until 7) c.drawRect(col * cw, 0f, col * cw + 1f, height.toFloat(), line)
            }
            chipText.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics)
            chipText.typeface = Fonts.bodyMedium
            val chipH = 15f * d
            val chipGap = 2f * d

            for (i in 0 until 42) {
                val day = start.plusDays(i.toLong())
                val rowTop = (i / 7) * ch
                val cx = (i % 7 + 0.5f) * cw
                if (shadeBusy) {
                    val b = busy[day] ?: 0f
                    if (b > 0.05f) {
                        // Busier days sit a little warmer and darker, like ink filling in.
                        val k = (b / 4f).coerceAtMost(1f)
                        shadeP.color = Retro.withAlpha(Retro.blend(Retro.INK, Retro.RING[1], 0.35f), (0.035f + 0.11f * k) * (if (YearMonth.from(day) == shown) 1f else 0.5f))
                        val inset = lerp(cw * 0.1f, 1.5f * d, e)
                        val top = lerp(rowTop + compactCh * 0.06f, rowTop + 1.5f * d, e)
                        val bot = lerp(rowTop + compactCh * 0.96f, rowTop + ch - 1.5f * d, e)
                        shadeR.set((i % 7) * cw + inset, top, (i % 7 + 1) * cw - inset, bot)
                        c.drawRoundRect(shadeR, lerp(12f * d, 5f * d, e), lerp(12f * d, 5f * d, e), shadeP)
                    }
                }
                val cy = lerp(rowTop + ch * 0.42f, rowTop + 14f * d, e)
                val inMonth = YearMonth.from(day) == shown
                val isToday = day == today
                val isSel = day == selected
                // Days with plans glow faintly in their calendar's colour; today sits in this hour's light.
                val plans = byDay[day]
                if (plans != null && plans.isNotEmpty() && !isToday) glow(c, plans[0].color, cx, cy, cw * 0.62f, if (inMonth) 0.17f else 0.07f)
                if (isToday) {
                    glow(c, hourTone(), cx, cy, cw * 0.95f, 0.42f)
                    circ.color = Retro.RING[1]
                    c.drawCircle(cx, cy, r, circ)
                } else if (isSel) {
                    ring.strokeWidth = 1.5f * d
                    ring.color = Retro.withAlpha(Retro.INK, 0.55f)
                    c.drawCircle(cx, cy, r, ring)
                }
                num.typeface = if (isToday || isSel) Fonts.bodyMedium else Fonts.body
                num.color = when {
                    isToday -> Retro.BG
                    inMonth -> Retro.INK
                    else -> Retro.FAINT
                }
                c.drawText(day.dayOfMonth.toString(), cx, cy - (fm.ascent + fm.descent) / 2f, num)
                val evs = byDay[day] ?: continue
                if (dotsA > 0.01f) {
                    // Compact: up to three dots for what's on that day.
                    val n = min(3, evs.size)
                    val gap = 7f * d
                    val y = rowTop + compactCh * 0.86f
                    for (k in 0 until n) {
                        dot.color = Retro.withAlpha(Retro.blend(evs[k].color, Retro.INK, 0.35f), (if (inMonth) 1f else 0.45f) * dotsA)
                        c.drawCircle(cx + (k - (n - 1) / 2f) * gap, y, 2.3f * d, dot)
                    }
                }
                if (chipsA > 0.01f) {
                    // Full page: what's on, by name.
                    val left = (i % 7) * cw + 2.5f * d
                    val right = (i % 7 + 1) * cw - 2.5f * d
                    var y = rowTop + 29f * d
                    val room = ((ch - 31f * d) / (chipH + chipGap)).toInt().coerceAtLeast(0)
                    val show = if (evs.size > room) (room - 1).coerceAtLeast(0) else evs.size
                    val fade = chipsA * (if (inMonth) 1f else 0.5f)
                    for (k in 0 until show) {
                        val ev = evs[k]
                        val col = Retro.blend(ev.color, Retro.INK, 0.3f)
                        chipRect.set(left, y, right, y + chipH)
                        var tx = left + 4f * d
                        if (ev.allDay) {
                            chip.color = Retro.withAlpha(Retro.blend(ev.color, Retro.BG, 0.35f), 0.9f * fade)
                            c.drawRoundRect(chipRect, 3f * d, 3f * d, chip)
                        } else {
                            dot.color = Retro.withAlpha(col, fade)
                            c.drawCircle(left + 3f * d, y + chipH / 2f, 2.4f * d, dot)
                            tx = left + 8f * d
                        }
                        chipText.color = Retro.withAlpha(Retro.INK, fade)
                        val t = fit(ev.title, right - tx - 2f * d)
                        c.drawText(t, tx, y + chipH / 2f - (chipText.ascent() + chipText.descent()) / 2f, chipText)
                        y += chipH + chipGap
                    }
                    if (show < evs.size) {
                        chipText.color = Retro.withAlpha(Retro.DIM, fade)
                        c.drawText("+${evs.size - show}", left + 4f * d, y + chipH / 2f - (chipText.ascent() + chipText.descent()) / 2f, chipText)
                    }
                }
            }
        }
    }

    /** Screenshots only: the month to look at. */
    internal fun debugMonth(m: YearMonth) = goTo(m, m.atDay(1), 1)

    companion object {
        /** Screenshots only: made-up plans, shown instead of asking for the phone's calendar. */
        @Volatile internal var demo: Map<LocalDate, List<Ev>>? = null
        // Winter's cold blue, spring's leaf over blossom, summer's gold over sea, autumn's rust.
        private val SEASON_TOP = intArrayOf(Color.parseColor("#7FA9CC"), Color.parseColor("#9CC46B"), Color.parseColor("#F0BC42"), Color.parseColor("#E2702F"))
        private val SEASON_LOW = intArrayOf(Color.parseColor("#B9C4DA"), Color.parseColor("#EFA3B0"), Color.parseColor("#3E9E94"), Color.parseColor("#8A4B2A"))
        private val WORKER = Executors.newSingleThreadExecutor()
        /** Smoked glass: a little less color and light than what's behind. */
        private val GLASS_TINT = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
            setSaturation(0.8f)
            postConcat(android.graphics.ColorMatrix(floatArrayOf(
                0.78f, 0f, 0f, 0f, 10f,
                0f, 0.78f, 0f, 0f, 9f,
                0f, 0f, 0.78f, 0f, 8f,
                0f, 0f, 0f, 1f, 0f,
            )))
        })
        private val PROJ = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DISPLAY_COLOR,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.VISIBLE,
        )
    }
}
