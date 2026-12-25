package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * A small pill near the bottom for a few seconds after a layout change: "Removed    Undo". The same pill as
 * in Notes, Crate and Chime: it comes and goes on springs, a thin line drains while it waits, and it can be
 * flicked away sideways or down. Its glass is the photo's frost when there is a photo.
 */
@SuppressLint("ViewConstructor")
class UndoPill(
    ctx: Context,
    private val haptics: () -> Boolean,
    /** The home photo, sharp and blurred, for the frosted glass (null: solid dark glass). */
    private val glassSource: () -> Pair<android.graphics.Bitmap, android.graphics.Bitmap>? = { null },
) : TextView(ctx) {

    private val d = resources.displayMetrics.density
    private var onUndo: (() -> Unit)? = null
    private val hideLater = Runnable { dismiss() }
    // A thin line along the bottom drains away as the time to undo runs out.
    private var drainFrom = 0L
    private var drainMs = 0L
    private var drainHeld = false
    private val drainPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { strokeCap = android.graphics.Paint.Cap.ROUND }

    /** Goes in [ms], the line draining until then. */
    private fun hideIn(ms: Long) {
        removeCallbacks(hideLater)
        postDelayed(hideLater, ms)
        drainFrom = android.os.SystemClock.uptimeMillis()
        drainMs = ms
        drainHeld = false
        invalidate()
    }

    override fun onDraw(c: android.graphics.Canvas) {
        super.onDraw(c)
        if (onUndo == null || drainMs <= 0L) return
        val k = if (drainHeld) 1f else (1f - (android.os.SystemClock.uptimeMillis() - drainFrom).toFloat() / drainMs).coerceIn(0f, 1f)
        if (k <= 0f) return
        val inset = 22 * d
        val y = height - 3.5f * d
        val w = (width - 2 * inset) * k
        drainPaint.strokeWidth = 2f * d
        drainPaint.color = Retro.withAlpha(Retro.RING[1], 0.55f)
        c.drawLine(width / 2f - w / 2f, y, width / 2f + w / 2f, y, drainPaint)
        // The line moves less than a pixel a frame: about 30 redraws a second is plenty, and only while it shows.
        if (!drainHeld && visibility == VISIBLE) postInvalidateDelayed(32L)
    }

    init {
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(Retro.INK)
        gravity = Gravity.CENTER
        isSingleLine = true
        setPadding((22 * d).toInt(), (13 * d).toInt(), (22 * d).toInt(), (13 * d).toInt())
        background = Glass.over(this, null, 40f * d, d, Glass.Depth.FLOAT)
        elevation = 10f * d
        // A pill-shaped shadow, soft, whichever glass it has (glass alone would cast none).
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                o.setRoundRect(0, 0, v.width, v.height, minOf(v.height / 2f, 40f * d))
                o.alpha = 0.5f
            }
        }
        visibility = GONE
        setOnClickListener {
            val cb = onUndo ?: return@setOnClickListener
            onUndo = null
            if (haptics()) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            cb()
            dismiss()
        }
    }

    /** Something covering the bottom of the screen (the widget bar): sit above it. */
    var above: () -> Int = { 0 }

    /** Just a word, with nothing to press (it wraps if it's long; tap or flick it away). */
    fun say(message: String, forMs: Long = 2600L + message.length * 28L) {
        // Already saying something (a download counting up): the words change where they are.
        if (visibility == VISIBLE && onUndo == null && !isSingleLine && alpha > 0.5f) {
            text = message
            reposition()
            hideIn(forMs)
            return
        }
        onUndo = null
        isSingleLine = false
        maxLines = 4
        maxWidth = resources.displayMetrics.widthPixels - (32 * d).toInt()
        text = message
        come(forMs)
    }

    fun show(message: String, color: Int, action: String = "Undo", forMs: Long = HIDE_MS, undo: () -> Unit) {
        onUndo = undo
        isSingleLine = true
        val s = SpannableStringBuilder(message).append("    ")
        val start = s.length
        s.append(action)
        s.setSpan(ForegroundColorSpan(color), start, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text = s
        come(forMs)
    }

    private fun come(forMs: Long) {
        applyLook()
        reposition()
        removeCallbacks(hideLater)
        Motion.stop(this)
        translationX = 0f
        if (visibility != VISIBLE) {
            alpha = 0f
            translationY = 18f * d
            visibility = VISIBLE
        }
        // Up into place on a spring; a quick flash when it's already showing, so a second change still feels like it happened.
        Motion.squeeze(this, 1f, from = 0.94f)
        slide(1f)
        hideIn(forMs)
    }

    /** Frosted glass like the rest of Bloom (the home photo blurred through it, a light top edge). */
    private fun applyLook() {
        val src = try { glassSource() } catch (e: Exception) { null }
        if (src?.second === glassFor && (src != null) == (background is GlassDrawable)) return
        glassFor = src?.second
        background = Glass.over(this, src, 40f * d, d, Glass.Depth.FLOAT)
    }

    private var glassFor: android.graphics.Bitmap? = null

    /** Clear of the gesture bar, or above whatever covers the bottom (the widget bar, as it changes). */
    fun reposition() {
        val bottom = rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.bottom ?: (24 * d).toInt()
        (layoutParams as? FrameLayout.LayoutParams)?.let {
            val cover = above()
            val want = if (cover > 0) cover + (14 * d).toInt() else bottom + (28 * d).toInt()
            if (it.bottomMargin != want) { it.bottomMargin = want; layoutParams = it }
        }
    }

    /** Waiting for a tap on Undo. */
    val showing get() = visibility == VISIBLE && onUndo != null

    private var slider: Motion.Runner? = null

    /** 1 is in place, 0 is gone (a little lower, faded). */
    private fun slide(to: Float, done: () -> Unit = {}) {
        slider?.cancel()
        val from = if (to > 0f) (1f - translationY / (18f * d)).coerceIn(0f, 1f) * alpha else alpha
        val s = if (to > 0f) Motion.arrive(from) else Motion.leave(from)
        s.to(to)
        slider = Motion.run(this, s, { k ->
            alpha = k.coerceIn(0f, 1f)
            translationY = (1f - k) * (if (to > 0f) 18f else 14f) * d
        }, done = done)
    }

    // ---- Flicking it away: it follows your finger, and goes if you flick or drag it far enough ----

    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var vt: VelocityTracker? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; dragging = false
                vt?.recycle(); vt = VelocityTracker.obtain()
                // While your finger is on it, it stays.
                removeCallbacks(hideLater)
                drainHeld = true
                invalidate()
                slider?.cancel()
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!dragging && (abs(dx) > slop || dy > slop)) { dragging = true; parent?.requestDisallowInterceptTouchEvent(true) }
                if (dragging) {
                    translationX = dx
                    // Down it moves freely; up it barely gives.
                    translationY = if (dy > 0) dy else dy * 0.15f
                    alpha = (1f - maxOf(abs(dx) / (width * 0.9f), dy / (height * 2.2f))).coerceIn(0.15f, 1f)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt?.addMovement(e)
                vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                val vy = vt?.yVelocity ?: 0f
                vt?.recycle(); vt = null
                if (!dragging) {
                    if (onUndo == null) { dismiss(); return true }
                    if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
                    if (visibility == VISIBLE && onUndo != null) { slide(1f); hideIn(2500L) }
                    return true
                }
                dragging = false
                val fast = 900 * d
                val away = abs(translationX) > width * 0.33f || abs(vx) > fast || translationY > height * 0.9f || vy > fast
                if (away) flyOff(if (abs(translationX) > translationY || abs(vx) > vy) (if (translationX + vx * 0.1f >= 0f) 1 else -1) else 0, vx, vy)
                else settleBack()
            }
        }
        return true
    }

    /** Off the side it was flicked to ([dir] -1 or 1), or down (0), then gone; nothing is undone. */
    private fun flyOff(dir: Int, vx: Float, vy: Float) {
        onUndo = null
        removeCallbacks(hideLater)
        if (haptics()) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val x0 = translationX; val y0 = translationY; val a0 = alpha
        val x1 = if (dir == 0) x0 else dir * (width + 40 * d)
        val y1 = if (dir == 0) y0 + height * 2.5f else y0
        val s = Motion.leave(0f)
        // It carries on at the finger's speed the way it was flicked, rather than stopping and starting again.
        val far = if (dir == 0) y1 - y0 else x1 - x0
        val speed = if (dir == 0) vy else vx
        if (abs(far) > 1f) s.snap(0f, (speed / far).coerceIn(0f, 12f))
        s.to(1f)
        slider?.cancel()
        slider = Motion.run(this, s, { k ->
            translationX = x0 + (x1 - x0) * k
            translationY = y0 + (y1 - y0) * k
            alpha = (a0 * (1f - k)).coerceIn(0f, 1f)
        }) { visibility = GONE; translationX = 0f; translationY = 0f }
    }

    private fun settleBack() {
        val x0 = translationX; val y0 = translationY; val a0 = alpha
        val s = Motion.pop(0f)
        s.to(1f)
        slider?.cancel()
        slider = Motion.run(this, s, { k ->
            translationX = x0 * (1f - k)
            translationY = y0 * (1f - k)
            alpha = (a0 + (1f - a0) * k).coerceIn(0f, 1f)
        })
        hideIn(2500L)
    }

    fun dismiss() {
        removeCallbacks(hideLater)
        onUndo = null
        if (visibility != VISIBLE) return
        slide(0f) { visibility = GONE }
    }

    companion object {
        const val HIDE_MS = 5000L
    }
}
