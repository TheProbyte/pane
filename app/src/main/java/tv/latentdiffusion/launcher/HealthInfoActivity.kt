package tv.latentdiffusion.launcher

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/** What Pane does with Health Connect (Android shows this from the permission screen). */
class HealthInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val t = TextView(this)
        t.text = "Pane reads today's step count from Health Connect to show it on your home screen. " +
            "It doesn't write anything, keep a history, or send your steps anywhere.\n\nTap to close."
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        t.setTextColor(Retro.INK)
        t.setBackgroundColor(Retro.BG)
        t.gravity = Gravity.CENTER
        t.setPadding((32 * d).toInt(), 0, (32 * d).toInt(), 0)
        t.setOnClickListener { finish() }
        setContentView(t)
    }
}
