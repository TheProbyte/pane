package tv.latentdiffusion.launcher

import android.content.Intent

/** Release builds: nothing (the screenshot hooks live only in debug builds). */
object DebugHooks {
    @Suppress("UNUSED_PARAMETER")
    fun handle(a: MainActivity, i: Intent?): Boolean = false
}
