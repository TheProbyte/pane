package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/**
 * Swipe left on the home screen and a blank page of frosted glass follows your finger in, the way the calendar
 * does from the other side. Draw on it with a finger (two fingers tapped: take back the last line). Swipe back
 * and, if you drew anything, it goes into Notes as a note with your drawing, and the page is blank again.
 * Without Notes it keeps your drawing here for next time.
 */
@SuppressLint("ViewConstructor")
class ScratchPad(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
    /** "Saved to Notes" and the like, on the home screen's pill. */
    private val say: (String) -> Unit,
) : View(ctx) {

    private val d = resources.displayMetrics.density

    var isOpen = false
        private set

    /** Each line as x, y pairs in pixels. */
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
    private var glass: GlassDrawable? = null

    init {
        visibility = GONE
    }

    // ---------------------------------------------------------------- sliding in and out

    private var gain = 1f

    /** 0 off to the right … 1 fully in. */
    private val progress: Float get() = if (width <= 0) 0f else (1f - translationX / width).coerceIn(0f, 1f)

    /** The first move of a swipe left on home ([fromX]: where the finger is): ready off-screen to the right. */
    fun beginDrag(fromX: Float) {
        animate().cancel()
        if (!isOpen) {
            restore()
            applyLook()
            translationX = width.toFloat().takeIf { it > 0f } ?: resources.displayMetrics.widthPixels.toFloat()
        }
        val w = max(1f, (if (width > 0) width else resources.displayMetrics.widthPixels).toFloat())
        gain = (w / max(1f, fromX)).coerceIn(1f, 1.9f)
        visibility = VISIBLE
    }

    /** Follows the finger: [dx] is how far it has moved left. */
    fun dragTo(dx: Float) {
        val w = (if (width > 0) width else resources.displayMetrics.widthPixels).toFloat()
        translationX = max(0f, w - dx * gain)
        alpha = 0.35f + 0.65f * progress
    }

    /** Let go: open if it's mostly in or flicked in (velocity leftward is negative), otherwise slide back out. */
    fun release(vx: Float) {
        if (vx < -500f * d || (progress > 0.42f && vx < 300f * d)) open() else slideOut()
    }

    fun open() {
        if (!isOpen) restore()
        isOpen = true
        visibility = VISIBLE
        if (glass == null) applyLook()
        animate().translationX(0f).alpha(1f).setStartDelay(0L).setDuration(Motion.ms(260L))
            .setInterpolator(DecelerateInterpolator(2f)).start()
    }

    private fun slideOut() {
        isOpen = false
        animate().translationX(width.toFloat()).alpha(0.35f).setStartDelay(0L).setDuration(Motion.ms(240L))
            .setInterpolator(DecelerateInterpolator(1.6f)).withEndAction { if (!isOpen) visibility = GONE }.start()
    }

    fun hide() = close()

    /** Back (or swiping back): what you drew goes into Notes, the page clears, and it slides away. */
    fun close() {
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
        slideOut()
    }

    // ---------------------------------------------------------------- drawing

    private var twoFingers = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isOpen) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                twoFingers = false
                live = arrayListOf(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger: this wasn't a line. Two fingers tapped take back the last one.
                live = null
                twoFingers = true
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val l = live ?: return true
                for (h in 0 until e.historySize) { l.add(e.getHistoricalX(h)); l.add(e.getHistoricalY(h)) }
                l.add(e.x); l.add(e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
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
            MotionEvent.ACTION_CANCEL -> { live = null; twoFingers = false; invalidate() }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        glass?.let { it.setBounds(0, 0, width, height); it.draw(c) }
        for (s in strokes) drawLine(c, s, s.size)
        live?.let { l -> drawLine(c, FloatArray(l.size) { l[it] }, l.size) }
        if (strokes.isEmpty() && live == null) {
            // A quiet word in the middle until you start.
            hint.typeface = Fonts.display
            hint.textSize = 30f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.28f)
            c.drawText("Draw anything", width / 2f, height * 0.45f, hint)
            hint.typeface = Fonts.body
            hint.textSize = 14f * d
            hint.color = Retro.withAlpha(Retro.INK, 0.22f)
            c.drawText(if (notesThere) "Swipe back to keep it in Notes" else "Swipe back to put it away", width / 2f, height * 0.45f + 30f * d, hint)
        }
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

    // ---------------------------------------------------------------- keeping and sending

    private val notesThere: Boolean
        get() = try { context.packageManager.getPackageInfo(NOTES, 0); true } catch (e: Exception) { false }

    /** Every length as a part of the page's width, the way Notes keeps drawings. */
    private fun inkJson(): String {
        val w = max(1f, width.toFloat())
        val k = JSONArray()
        for (s in strokes) {
            val p = JSONArray()
            for (v in s) p.put(Math.round(v / w * 10000f) / 10000.0)
            k.put(JSONObject().put("c", Retro.INK).put("w", Math.round(ink.strokeWidth / w * 10000f) / 10000.0).put("p", p))
        }
        return JSONObject().put("tall", Math.round(height / w * 1000f) / 1000.0).put("k", k).toString()
    }

    /** Brings back a drawing kept from before (Notes wasn't there to take it). */
    private fun restore() {
        strokes.clear()
        val j = store.scratch
        if (!j.startsWith("{")) return
        try {
            val w = (if (width > 0) width else resources.displayMetrics.widthPixels).toFloat()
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

    private fun applyLook() {
        val src = glassSource() ?: run { glass = null; setBackgroundColor(Retro.withAlpha(Retro.SHEET, 0.98f)); return }
        background = null
        glass = GlassDrawable(this, src.first, src.second, screenCorner(), d).also { it.allCorners = true }
    }

    private fun screenCorner(): Float {
        val r = rootWindowInsets?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        return if (r > 0) r.toFloat() else 40f * d
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (!isOpen && visibility != VISIBLE) translationX = w.toFloat()
    }

    companion object {
        const val NOTES = "com.theprobyte.notes"
        const val NOTES_ACTION = "com.theprobyte.notes.FROM_PANE"
        const val EXTRA_INK = "com.theprobyte.notes.extra.INK"
    }
}
