package tv.latentdiffusion.launcher

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Swipe left on the home screen: one frosted-glass scratchpad for a quick thought, a list or a number.
 * Close it (Done, Back, or swipe it away to the right) and what you typed goes into Notes as a new note,
 * and the pad is clear for next time. Without Notes it simply keeps your words here.
 */
class ScratchPad(
    ctx: Context,
    private val store: Store,
    private val glassSource: () -> Pair<Bitmap, Bitmap>?,
    /** "Saved to Notes" and the like, on the home screen's pill. */
    private val say: (String) -> Unit,
) : FrameLayout(ctx) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    var isOpen = false
        private set

    private val scrim = View(ctx)
    private val card = LinearLayout(ctx)
    private val sub = TextView(ctx)
    private val field = EditText(ctx)

    init {
        visibility = GONE
        isClickable = true
        scrim.setBackgroundColor(Retro.withAlpha(Retro.BG, 0.35f))
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(24), dp(22), dp(18), dp(10))

        card.addView(TextView(ctx).apply {
            text = "Scratchpad"
            typeface = Fonts.display
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setTextColor(Retro.INK)
        })
        sub.typeface = Fonts.body
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        sub.setTextColor(Retro.FAINT)
        card.addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })

        field.background = null
        field.typeface = Fonts.body
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        field.setTextColor(Retro.INK)
        field.setHintTextColor(Retro.withAlpha(Retro.INK, 0.35f))
        field.hint = "Jot something down…"
        field.gravity = Gravity.TOP or Gravity.START
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        field.setLineSpacing(0f, 1.2f)
        field.setPadding(0, dp(16), dp(6), dp(16))
        field.textCursorDrawable = GradientDrawable().apply { setColor(Retro.RING[1]); setSize(dp(2), dp(22)) }
        card.addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(button("Clear", Retro.DIM) { clear() })
        bar.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(button("Done", Retro.RING[1]) { close() })
        card.addView(bar)

        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun button(label: String, color: Int, onTap: () -> Unit) = TextView(context).apply {
        text = label
        typeface = Fonts.bodyMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(color)
        setPadding(dp(8), dp(14), dp(8), dp(14))
        setOnClickListener {
            if (store.haptics != 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onTap()
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val bars = insets.getInsets(WindowInsets.Type.systemBars())
        val ime = insets.getInsets(WindowInsets.Type.ime())
        val lp = card.layoutParams as LayoutParams
        lp.setMargins(dp(12), bars.top + dp(12), dp(12), maxOf(bars.bottom, ime.bottom) + dp(12))
        card.layoutParams = lp
        return insets
    }

    private val notesThere: Boolean
        get() = try { context.packageManager.getPackageInfo(NOTES, 0); true } catch (e: Exception) { false }

    fun open() {
        if (isOpen) return
        isOpen = true
        visibility = VISIBLE
        applyLook()
        sub.text = if (notesThere) "Goes into Notes when you close it" else "Stays here until you clear it"
        field.setText(store.scratch)
        field.setSelection(field.text.length)
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setStartDelay(0L).setDuration(Motion.ms(240L)).start()
        // Slides in from the right, the way your finger went.
        card.alpha = 0.6f
        card.translationX = width.toFloat().takeIf { it > 0f } ?: (400f * d)
        card.animate().translationX(0f).alpha(1f).setStartDelay(0L)
            .setDuration(Motion.ms(340L)).setInterpolator(DecelerateInterpolator(2.2f))
            .withEndAction { if (isOpen) showKeyboard() }.start()
    }

    private fun showKeyboard() {
        field.requestFocus()
        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    fun hide() = close()

    /** Closing: the words go to Notes (and the pad clears), or stay here when there's no Notes. */
    fun close() {
        if (!isOpen) return
        isOpen = false
        hideKeyboard()
        val text = field.text.toString().trim()
        if (text.isNotEmpty() && notesThere && sendToNotes(text)) {
            store.scratch = ""
            say("Saved to Notes")
        } else {
            store.scratch = field.text.toString()
        }
        scrim.animate().alpha(0f).setStartDelay(0L).setDuration(Motion.ms(220L)).start()
        card.animate().translationX(width.toFloat()).alpha(0.6f).setStartDelay(0L)
            .setDuration(Motion.ms(260L)).setInterpolator(DecelerateInterpolator(1.5f))
            .withEndAction { if (!isOpen) visibility = GONE }.start()
    }

    private fun clear() {
        val was = field.text.toString()
        if (was.isBlank()) return
        field.setText("")
        store.scratch = ""
        say("Cleared")
    }

    /** Hands the words to Notes quietly; Notes checks it really came from Pane. */
    private fun sendToNotes(text: String): Boolean = try {
        val i = Intent(NOTES_ACTION).setPackage(NOTES).putExtra(Intent.EXTRA_TEXT, text)
        if (Build.VERSION.SDK_INT >= 34) {
            val opts = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }
            context.sendBroadcast(i, null, opts.toBundle())
            true
        } else false
    } catch (e: Exception) { false }

    private fun applyLook() {
        val src = glassSource()
        card.background = if (src != null) {
            GlassDrawable(card, src.first, src.second, 30f * d, d).also { it.allCorners = true }
        } else {
            GradientDrawable().apply {
                setColor(Retro.withAlpha(Retro.SHEET, 0.98f))
                cornerRadius = 30f * d
                setStroke(dp(1).coerceAtLeast(1), Retro.withAlpha(Retro.INK, 0.12f))
            }
        }
    }

    // Swipe the pad away to the right to close it.
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false }
            MotionEvent.ACTION_MOVE -> if (e.x - downX > 28f * d && abs(e.x - downX) > abs(e.y - downY) * 1.6f) { dragging = true; return true }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            MotionEvent.ACTION_MOVE -> if (dragging) card.translationX = (e.x - downX).coerceAtLeast(0f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                if (card.translationX > width * 0.28f) close()
                else card.animate().translationX(0f).setStartDelay(0L).setDuration(Motion.ms(220L)).start()
            }
        }
        return true
    }

    companion object {
        const val NOTES = "com.theprobyte.notes"
        const val NOTES_ACTION = "com.theprobyte.notes.FROM_PANE"
    }
}
