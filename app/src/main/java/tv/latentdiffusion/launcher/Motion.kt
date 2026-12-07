package tv.latentdiffusion.launcher

import android.view.View
import kotlin.math.max

/**
 * Bloom's motion. Every moving thing uses one of these springs (the same table Notes, Crate and Chime took
 * from here); views step them each frame and redraw only while one is still moving. Two speeds apply to all
 * of it: Bloom's own Animation setting ([speed]: Calm 0.72×, Normal 1×, Snappy 1.4×, Even snappier 2×) and
 * the phone's animation scale ([scale]: with animations off, things land at once).
 */
object Motion {
    @Volatile var speed = 1f

    /** [ms] at the chosen speed (for the few things still on a timer). */
    fun ms(ms: Long): Long = max(1L, (ms / speed).toLong())
    fun ms(ms: Int): Long = ms(ms.toLong())

    /** Things opening out (the rings blooming). */
    fun bloom(v: Float = 0f) = Spring(v, 300f, 0.7f)
    /** A press going down and coming back. */
    fun press(v: Float = 0f) = Spring(v, 500f, 0.5f)
    /** Following the finger. */
    fun follow(v: Float = 0f) = Spring(v, 650f, 0.78f)
    /** The bubble under your thumb lifting (bouncy). */
    fun hover(v: Float = 0f) = Spring(v, 420f, 0.38f)
    /** Something arriving and settling. */
    fun arrive(v: Float = 0f) = Spring(v, 430f, 0.52f)
    /** Text changing: no overshoot. */
    fun text(v: Float = 0f) = Spring(v, 260f, 1f)
    /** A sheet rising into place: quick, with only a breath of overshoot. */
    fun sheet(v: Float = 0f) = Spring(v, 340f, 0.84f)
    /** Things popping out under the thumb: quick, with a small bounce. */
    fun pop(v: Float = 0f) = Spring(v, 560f, 0.66f)
    /** Something going away: fast and straight, no bounce. */
    fun leave(v: Float = 0f) = Spring(v, 640f, 1f)
    /** Something landing back where it came from: smooth, no bounce. */
    fun settle(v: Float = 0f) = Spring(v, 380f, 1f)
    /** Things coming in as a page opens: slower and softer than a sheet, settling without a bounce. */
    fun gentle(v: Float = 0f) = Spring(v, 150f, 0.94f)

    /** The phone's animation speed (Developer options, or Remove animations in Accessibility): 0 means off. */
    val scale: Float get() = android.animation.ValueAnimator.getDurationScale()
    /** False when the phone asks for no animations: things then go straight to where they end up. */
    val on: Boolean get() = scale > 0f

    /** A spring being run frame by frame on a view; [cancel] stops it where it is. */
    class Runner { var cancelled = false; fun cancel() { cancelled = true } }

    /**
     * Moves [s] toward its target every frame, handing each value to [frame], then [done] once it settles.
     * [after] waits first (a staggered entrance); the wait follows both speeds too.
     */
    fun run(v: View, s: Spring, frame: (Float) -> Unit, after: Long = 0L, done: () -> Unit = {}): Runner {
        val r = Runner()
        val clock = Clock()
        val tick = object : Runnable {
            override fun run() {
                if (r.cancelled) return
                val moving = s.step(clock.dt(), clock.nowMs)
                frame(s.value)
                if (moving) v.postOnAnimation(this) else done()
            }
        }
        val wait = if (on) (after * scale / speed).toLong() else 0L
        if (wait > 0L) v.postOnAnimationDelayed(tick, wait) else v.postOnAnimation(tick)
        return r
    }

    /**
     * Frame timing for springs: seconds since the last frame, kept sane after a pause, at Bloom's Animation
     * speed and the phone's animation scale (off: one step lands it).
     */
    class Clock {
        private var last = 0L
        fun dt(): Float {
            val now = System.nanoTime()
            val dt = if (last == 0L) 1f / 60f else ((now - last) / 1e9f).coerceIn(0f, 0.05f)
            last = now
            val s = scale
            return if (s <= 0f) 1f else dt * speed / s
        }
        fun rest() { last = 0L }
        val nowMs get() = System.nanoTime() / 1_000_000
    }

    private class Moving(val s: Spring) { var run: Runner? = null }
    private val squeezes = java.util.WeakHashMap<View, Moving>()

    /**
     * Presses [v] in to [to] (or lets it go back to 1) on the press spring, carrying on from wherever it
     * is, so quick taps never restart it, and it bounces back a touch when let go. [from] starts it there
     * first (a flash for something that's already showing).
     */
    fun squeeze(v: View, to: Float, from: Float = Float.NaN) {
        val q = squeezes.getOrPut(v) { Moving(press(v.scaleX)) }
        if (!from.isNaN()) q.s.snap(from)
        q.s.to(to)
        q.run?.cancel()
        q.run = run(v, q.s, { k -> v.scaleX = k; v.scaleY = k })
    }

    private val rises = java.util.WeakHashMap<View, Moving>()

    /**
     * [v] comes in: fading up from [rise] dp below on the gentle spring, after [after] ms (one thing after
     * another as a page opens). Asked again before it lands, it starts over from where it is.
     */
    fun enter(v: View, after: Long = 0L, rise: Float = 18f) {
        val d = v.resources.displayMetrics.density
        val q = rises.getOrPut(v) { Moving(gentle(0f)) }
        q.run?.cancel()
        v.animate().cancel()
        if (!on) { q.s.snap(1f); v.alpha = 1f; v.translationY = 0f; return }
        q.s.snap(0f)
        q.s.to(1f)
        v.alpha = 0f
        v.translationY = rise * d
        q.run = run(v, q.s, { k ->
            v.alpha = (k * 1.25f).coerceIn(0f, 1f)
            v.translationY = rise * d * (1f - k)
        }, after) { q.run = null }
    }

    /** [v] as it rests, at once (whatever [enter] was doing with it). */
    fun landed(v: View) {
        rises[v]?.let { q -> q.run?.cancel(); q.run = null; q.s.snap(1f) }
        v.alpha = 1f
        v.translationY = 0f
    }

    private val glides = java.util.WeakHashMap<View, Runner>()

    /**
     * [v] moves from where it is to [x], [y], [alpha] and [scale] on the spring [s] (a fresh one from the
     * table above), then [done]. Asking again while it moves takes over from where it has got to, and the
     * earlier move's [done] never runs. With animations off it lands at once.
     */
    fun glide(v: View, s: Spring, x: Float = v.translationX, y: Float = v.translationY, alpha: Float = v.alpha,
              scale: Float = v.scaleX, after: Long = 0L, done: () -> Unit = {}): Runner {
        glides.remove(v)?.cancel()
        v.animate().cancel()
        val x0 = v.translationX
        val y0 = v.translationY
        val a0 = v.alpha
        val s0 = v.scaleX
        s.snap(0f)
        s.to(1f)
        val r = run(v, s, { k ->
            v.translationX = x0 + (x - x0) * k
            v.translationY = y0 + (y - y0) * k
            if (alpha != a0) v.alpha = (a0 + (alpha - a0) * k).coerceIn(0f, 1f)
            if (scale != s0) { val q = s0 + (scale - s0) * k; v.scaleX = q; v.scaleY = q }
        }, after) { glides.remove(v); done() }
        glides[v] = r
        return r
    }

    /** Stops [v] where it is (a finger has taken hold of it). */
    fun stop(v: View) {
        glides.remove(v)?.cancel()
        v.animate().cancel()
    }
}
