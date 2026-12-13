package app.photopromptcodes.brain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/**
 * Sample pictures for brain-made codes, kept in the app's private files
 * next to the brain's memory. The backend makes each one by editing the
 * same base portrait the bundled samples use; here it is cropped and
 * shrunk to the bundled sample size (267x400) so brain codes sit in the
 * gallery exactly like the rest.
 */
object BrainSamples {
    private fun dir(context: Context): File =
        File(context.filesDir, "brain_samples").apply { mkdirs() }

    fun file(context: Context, code: String): File =
        File(dir(context), code.trimStart('/') + ".jpg")

    fun has(context: Context, code: String): Boolean =
        file(context, code).let { it.exists() && it.length() > 0 }

    /** Crops to portrait 2:3, scales to 267x400, saves as JPEG. */
    fun save(context: Context, code: String, bytes: ByteArray): Boolean {
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        val targetRatio = 267f / 400f
        val srcRatio = src.width.toFloat() / src.height.toFloat()
        val cropW: Int
        val cropH: Int
        if (srcRatio > targetRatio) {
            cropH = src.height
            cropW = (src.height * targetRatio).toInt()
        } else {
            cropW = src.width
            cropH = (src.width / targetRatio).toInt()
        }
        val cropped = Bitmap.createBitmap(
            src,
            (src.width - cropW) / 2,
            (src.height - cropH) / 2,
            cropW,
            cropH
        )
        val scaled = Bitmap.createScaledBitmap(cropped, 267, 400, true)
        return try {
            // Write beside the target, then rename over it: the gallery
            // and the background job can fetch the same picture at the
            // same time, and a half-written file must never be served.
            val target = file(context, code)
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            if (tmp.renameTo(target)) true else {
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            false
        }
    }
}
