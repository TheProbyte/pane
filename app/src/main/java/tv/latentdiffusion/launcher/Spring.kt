package tv.latentdiffusion.launcher

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** A small damped spring. Slightly under-damped so things overshoot and settle, like the mockup. */
class Spring(
    initial: Float = 0f,
    private val stiffness: Float = 420f,
    private val dampingRatio: Float = 0.62f,
) {
    var value = initial
        private set
    var target = initial
        private set
    private var velocity = 0f
    /** How fast it's moving right now (per second), to carry on from when it's handed to another spring. */
    val speed: Float get() = velocity
    private var pending = Float.NaN
    private var startAt = 0L

    fun to(t: Float, delayMs: Long = 0L, now: Long = 0L) {
        if (delayMs <= 0L) {
            target = t
            pending = Float.NaN
        } else {
            pending = t
            startAt = now + delayMs
        }
    }

    /** Puts it at [v] (moving at [speed] per second, which it then settles from). */
    fun snap(v: Float, speed: Float = 0f) {
        value = v
        target = v
        velocity = speed
        pending = Float.NaN
    }

    /** Advances the spring. Returns true while it is still moving (or waiting on a delayed start). */
    fun step(dt: Float, now: Long): Boolean {
        if (!pending.isNaN() && now >= startAt) {
            target = pending
            pending = Float.NaN
        }
        val damping = 2f * dampingRatio * sqrt(stiffness)
        var remaining = dt
        while (remaining > 0f) {
            val h = min(remaining, 1f / 240f)
            val accel = stiffness * (target - value) - damping * velocity
            velocity += accel * h
            value += velocity * h
            remaining -= h
        }
        val settled = pending.isNaN() && abs(target - value) < 0.0015f && abs(velocity) < 0.02f
        if (settled) {
            value = target
            velocity = 0f
        }
        return !settled
    }
}
