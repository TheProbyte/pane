package tv.latentdiffusion.launcher

import android.content.Context
import android.net.Uri
import java.security.MessageDigest

/**
 * Bug Tile (the ladybug watch face's phone app) already asks Dexcom for the same readings every 5 minutes. When
 * it's installed Pane reads them from there, so only one app signs in to the account. Bug Tile answers Pane alone.
 */
object BugTile {
    private const val AUTHORITY = "com.theprobyte.bugtile.pane"
    val URI: Uri = Uri.parse("content://$AUTHORITY/readings")

    class Reading(val time: Long, val value: Int, val trend: String)
    /** [who]: whose account it follows (a fingerprint of the login, never the login). Newest first. */
    class Readings(val who: String, val all: List<Reading>)

    fun there(ctx: Context) = try { ctx.packageManager.resolveContentProvider(AUTHORITY, 0) != null } catch (e: Exception) { false }

    /** Its readings since [since], or null when it isn't there or isn't signed in. Not on the main thread. */
    fun read(ctx: Context, since: Long): Readings? = try {
        ctx.contentResolver.query(URI, null, null, arrayOf(since.toString()), null)?.use { c ->
            val out = ArrayList<Reading>()
            var who = ""
            while (c.moveToNext()) {
                val v = c.getInt(1)
                if (v > 0) out.add(Reading(c.getLong(0), v, c.getString(2) ?: ""))
                who = c.getString(3) ?: ""
            }
            if (out.isEmpty()) null else Readings(who, out.sortedByDescending { it.time })
        }
    } catch (e: Exception) { null }

    /** The same fingerprint Bug Tile makes of its login. */
    fun fingerprint(user: String): String =
        MessageDigest.getInstance("SHA-256").digest("pane:${user.trim().lowercase()}".toByteArray()).joinToString("") { "%02x".format(it) }
}
