package tv.latentdiffusion.launcher

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Build

/** Handing something to Notes, quietly. Notes checks it really came from Pane, and makes it a new note. */
object NotesLink {
    const val APP = "com.theprobyte.notes"
    private const val ACTION = "com.theprobyte.notes.FROM_PANE"
    private const val EXTRA_INK = "com.theprobyte.notes.extra.INK"

    fun there(ctx: Context) = try { ctx.packageManager.getPackageInfo(APP, 0); true } catch (e: Exception) { false }

    /** [ink]: a drawing from the pad (see `ScratchPad.inkJson`). False when it couldn't be sent. */
    fun keep(ctx: Context, text: String, ink: String? = null): Boolean = try {
        val i = Intent(ACTION).setPackage(APP)
        if (ink != null) i.putExtra(EXTRA_INK, ink)
        if (text.isNotEmpty()) i.putExtra(Intent.EXTRA_TEXT, text)
        if (Build.VERSION.SDK_INT >= 34) {
            val opts = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }
            ctx.sendBroadcast(i, null, opts.toBundle())
            true
        } else false
    } catch (e: Exception) { false }
}
