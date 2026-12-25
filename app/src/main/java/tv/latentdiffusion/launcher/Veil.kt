package tv.latentdiffusion.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.view.View

/**
 * Home as it was a moment ago, laid over home while something big changes underneath (the next photo, another
 * set or profile), then faded away: one home melts into the other instead of jumping. Touches pass through.
 */
@SuppressLint("ViewConstructor")
class Veil(ctx: Context, private val drawHome: (Canvas) -> Unit) : View(ctx) {
    private val node = RenderNode("home-before")
    private var up = false
    private val giveUp = Runnable { lift() }

    init { visibility = GONE }

    /** Takes home as it looks now and holds it. */
    fun drop() {
        if (width <= 0 || height <= 0 || !Motion.on) return
        if (up) return // still melting from the last one: that one carries on
        node.setPosition(0, 0, width, height)
        val c = node.beginRecording(width, height)
        try { drawHome(c) } catch (e: Exception) { } finally { node.endRecording() }
        up = true
        Motion.stop(this)
        alpha = 1f
        visibility = VISIBLE
        invalidate()
        // If what it's waiting for never comes, it doesn't stay.
        removeCallbacks(giveUp)
        postDelayed(giveUp, 1800L)
    }

    /** What's underneath is ready: melts away. */
    fun lift() {
        removeCallbacks(giveUp)
        if (!up) return
        up = false
        Motion.glide(this, Motion.gentle(), alpha = 0f) {
            if (!up) { visibility = GONE; node.discardDisplayList() }
        }
    }

    override fun hasOverlappingRendering() = false

    override fun onDraw(c: Canvas) {
        if (c.isHardwareAccelerated && node.hasDisplayList()) c.drawRenderNode(node)
    }
}
