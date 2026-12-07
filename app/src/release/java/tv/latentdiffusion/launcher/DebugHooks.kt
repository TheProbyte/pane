package tv.latentdiffusion.launcher

import android.content.Intent

/** Release builds: nothing (the screenshot hooks live only in debug builds). */
object DebugHooks {
    /** Never in what's installed: every blur is drawn. */
    const val soft = false

    @Suppress("UNUSED_PARAMETER")
    fun handle(a: MainActivity, i: Intent?): Boolean = false
}
