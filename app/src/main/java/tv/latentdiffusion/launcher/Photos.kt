package tv.latentdiffusion.launcher

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Reading picked photos in at a size that stays sharp on this screen without filling the phone's memory. */
object Photos {
    /** Album photos keep enough to zoom in on (Place each photo): twice what fills the screen. */
    const val ROOM = 2f
    /** The backdrop itself: what fills the screen, and a little for the zoom as the rings bloom. */
    const val SNUG = 1.12f
    private const val MAX_PIXELS = 16_000_000.0
    private const val MAX_SIDE = 8000.0

    /** How much to shrink a [w]×[h] photo so it covers a [sw]×[sh] screen [times] over (never enlarged). */
    fun shrink(w: Int, h: Int, sw: Int, sh: Int, times: Float): Double {
        val cover = max(sw.toDouble() / w, sh.toDouble() / h) * times
        val byPixels = sqrt(MAX_PIXELS / (w.toDouble() * h))
        return minOf(1.0, cover, min(byPixels, MAX_SIDE / max(w, h)))
    }

    private fun read(src: ImageDecoder.Source, sw: Int, sh: Int, times: Float): Bitmap =
        ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val s = shrink(info.size.width, info.size.height, sw, sh, times)
            if (s < 0.999) decoder.setTargetSize(max(1, (info.size.width * s).toInt()), max(1, (info.size.height * s).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    /** A photo you picked, saved to [to] as a JPEG. */
    fun save(cr: ContentResolver, uri: Uri, to: File, sw: Int, sh: Int, times: Float): Boolean = try {
        val bmp = read(ImageDecoder.createSource(cr, uri), sw, sh, times)
        to.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        true
    } catch (e: Throwable) { false }

    /** An album photo made into the backdrop: copied as it is, or shrunk when it's bigger than home needs. */
    fun toBackdrop(from: File, to: File, sw: Int, sh: Int) {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(from.absolutePath, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw IllegalStateException("not a photo")
        if (shrink(o.outWidth, o.outHeight, sw, sh, SNUG) > 0.9) { from.copyTo(to, overwrite = true); return }
        val bmp = read(ImageDecoder.createSource(from), sw, sh, SNUG)
        to.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 93, it) }
    }
}
