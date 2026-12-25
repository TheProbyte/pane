package tv.latentdiffusion.launcher

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Everything Pane needs to be itself again, in one zip: the settings and layout (never the Dexcom login), the
 * backdrop, every photo in every set, icon pictures, web app icons and pinned drawings. Backups from before
 * this (a .json, with only the backdrop photo) still restore; they leave the photo sets on the phone alone.
 */
object Backup {
    /** What a backup file holds, read and checked but not yet put in place. */
    class Found(val prefs: JSONObject, val savedAt: Long, internal val oldPhoto: String, internal val dir: File?) {
        /** How many photos are in it (0 for the old kind). */
        val photos: Int get() = if (dir == null) 0 else File(dir, "album").count() + (File(dir, "sets").listFiles()?.sumOf { it.count() } ?: 0)
        private fun File.count() = listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0
    }

    private const val INFO = "pane.json"
    private const val BACKDROP = "backdrop.jpg"
    /** The folders of files that travel along, each with its files directly inside (sets has one folder per set). */
    private val FOLDERS = listOf("album", "sets", "icons", "webicons", "doodles", "profiles")
    /** What may be in the zip: nothing that climbs out of its folder. */
    private val OK = Regex("(album|icons|webicons|doodles|profiles)/[A-Za-z0-9._-]+|sets/[A-Za-z0-9_-]+/[A-Za-z0-9._-]+|backdrop\\.jpg|pane\\.json")

    /** Writes it all to [out]; returns how many photos went in. */
    fun write(ctx: Context, prefs: JSONObject, out: OutputStream): Int {
        var photos = 0
        ZipOutputStream(out.buffered()).use { z ->
            // Photos are packed already: squeezing them again only takes time.
            z.setLevel(Deflater.NO_COMPRESSION)
            z.putNextEntry(ZipEntry(INFO))
            z.write(JSONObject().put("app", "pane").put("format", 2).put("savedAt", System.currentTimeMillis()).put("prefs", prefs).toString().toByteArray())
            z.closeEntry()
            fun put(f: File, name: String) {
                if (!OK.matches(name)) return
                z.putNextEntry(ZipEntry(name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
            File(ctx.filesDir, BACKDROP).takeIf { it.exists() }?.let { put(it, BACKDROP) }
            for (folder in FOLDERS) {
                val dir = File(ctx.filesDir, folder)
                for (f in dir.listFiles().orEmpty().sortedBy { it.name }) {
                    if (f.isFile) { put(f, "$folder/${f.name}"); if (folder == "album") photos++ }
                    else if (folder == "sets") for (p in f.listFiles().orEmpty().sortedBy { it.name }) {
                        if (p.isFile) { put(p, "sets/${f.name}/${p.name}"); photos++ }
                    }
                }
            }
        }
        return photos
    }

    /** Reads a backup, new or old; null if it isn't one. Nothing changes until [apply]. */
    fun read(ctx: Context, input: InputStream): Found? {
        val b = BufferedInputStream(input)
        b.mark(8)
        val zip = b.read() == 'P'.code && b.read() == 'K'.code
        b.reset()
        if (!zip) {
            val root = try { JSONObject(b.readBytes().toString(Charsets.UTF_8)) } catch (e: Exception) { return null }
            val prefs = root.optJSONObject("prefs") ?: return null
            if (root.optString("app") !in setOf("pane", "kade-launcher")) return null
            return Found(prefs, root.optLong("savedAt"), root.optString("backdrop", ""), null)
        }
        val dir = File(ctx.cacheDir, "restore")
        dir.deleteRecursively()
        dir.mkdirs()
        ZipInputStream(b).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory || !OK.matches(e.name) || ".." in e.name) continue
                val f = File(dir, e.name)
                f.parentFile?.mkdirs()
                f.outputStream().use { z.copyTo(it) }
            }
        }
        val root = try { JSONObject(File(dir, INFO).readText()) } catch (e: Exception) { dir.deleteRecursively(); return null }
        val prefs = root.optJSONObject("prefs")
        if (prefs == null || root.optString("app") != "pane") { dir.deleteRecursively(); return null }
        return Found(prefs, root.optLong("savedAt"), "", dir)
    }

    /**
     * Puts [found] in place (off the main thread); returns how many settings came back. A set of photos on the
     * phone that isn't in the backup stays: Pane lists it again when it starts ([MainActivity]'s mendPhotoSets).
     */
    fun apply(ctx: Context, store: Store, found: Found): Int {
        val files = ctx.filesDir
        val dir = found.dir
        if (dir == null) {
            if (found.oldPhoto.isNotEmpty()) {
                try { File(files, BACKDROP).writeBytes(Base64.decode(found.oldPhoto, Base64.DEFAULT)) } catch (e: Exception) { }
            }
            return store.importJson(found.prefs, keepPhotos = true)
        }
        File(dir, BACKDROP).takeIf { it.exists() }?.copyTo(File(files, BACKDROP), overwrite = true)
        for (folder in FOLDERS) {
            val from = File(dir, folder)
            if (folder == "sets") {
                for (set in from.listFiles().orEmpty()) swapIn(set, File(files, "sets/${set.name}"))
            } else swapIn(from, File(files, folder))
        }
        val n = store.importJson(found.prefs, keepPhotos = false)
        dir.deleteRecursively()
        return n
    }

    /** [to] becomes a copy of [from] (all of it, or, if a copy fails, just as it was). */
    private fun swapIn(from: File, to: File) {
        if (!from.exists()) return
        val fresh = File(to.parentFile, to.name + ".new")
        fresh.deleteRecursively()
        if (!from.copyRecursively(fresh, overwrite = true)) { fresh.deleteRecursively(); return }
        to.deleteRecursively()
        fresh.renameTo(to)
    }
}
