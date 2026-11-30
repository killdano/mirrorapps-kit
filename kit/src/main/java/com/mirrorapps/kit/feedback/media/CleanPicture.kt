package com.mirrorapps.kit.feedback.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import com.mirrorapps.kit.MirrorAppsKit
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * A clean copy of a picture shared from another app: decoded and written
 * again, so none of the file's hidden details (EXIF location, camera and
 * time, XMP, comments) go with it, only the pixels. It's turned the way
 * the camera held it. Screenshots keep their full size; only a picture
 * over [CleanPictureRules.MAX_PIXELS] is scaled down, by halves.
 */
internal object CleanPicture {
    private const val TAG = "FeedbackMedia"

    class Result(val contentType: String, val bytes: Long, val width: Int, val height: Int)

    /** Writes [src]'s clean copy to [dst], on the calling (background) thread. Null when it can't. */
    fun write(src: File, dst: File): Result? {
        var mime: String? = null
        val bitmap = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(src)) { decoder, info, _ ->
                    mime = info.mimeType
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize(CleanPictureRules.sampleSize(info.size.width, info.size.height))
                }
            } else {
                decodeOld(src) { mime = it }
            }
        } catch (e: Throwable) {
            // OutOfMemoryError included: a picture too big to hold is one we can't clean.
            MirrorAppsKit.log.w(TAG, "shared picture: couldn't read it (${e.javaClass.simpleName})")
            null
        } ?: return null
        return try {
            encode(bitmap, CleanPictureRules.lossless(mime) || bitmap.hasAlpha(), dst)
        } catch (e: Throwable) {
            MirrorAppsKit.log.w(TAG, "shared picture: couldn't write the copy (${e.javaClass.simpleName})")
            dst.delete()
            null
        } finally {
            bitmap.recycle()
        }
    }

    /** Before Android 9: a sampled decode, turned by hand from its EXIF. */
    private fun decodeOld(src: File, onMime: (String?) -> Unit): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        onMime(bounds.outMimeType)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = CleanPictureRules.sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val b = BitmapFactory.decodeFile(src.path, opts) ?: return null
        val degrees = runCatching {
            when (ExifInterface(src.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (degrees == 0f) return b
        val turned = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees) }, true)
        if (turned !== b) b.recycle()
        return turned
    }

    /**
     * PNG for screenshots and drawings (lossless, so small text stays
     * readable), JPEG for photos. A copy over the backend's limit for
     * pictures goes again as a smaller JPEG.
     */
    private fun encode(b: Bitmap, lossless: Boolean, dst: File): Result? {
        val max = MediaKind.IMAGE.maxBytes
        val tries = (if (lossless) listOf(Bitmap.CompressFormat.PNG to 100) else emptyList()) +
            listOf(Bitmap.CompressFormat.JPEG to 92, Bitmap.CompressFormat.JPEG to 80)
        for ((format, quality) in tries) {
            FileOutputStream(dst).use { out -> if (!b.compress(format, quality, out)) return null }
            val bytes = dst.length()
            if (bytes in 1..max) {
                val type = if (format == Bitmap.CompressFormat.PNG) "image/png" else "image/jpeg"
                MirrorAppsKit.log.i(TAG, "shared picture: clean copy ${type.substringAfter('/')} ${b.width}x${b.height}, ${bytes / 1024} KB")
                return Result(type, bytes, b.width, b.height)
            }
        }
        dst.delete()
        MirrorAppsKit.log.w(TAG, "shared picture: over ${max / (1024 * 1024)} MB even as JPEG")
        return null
    }
}

/** [CleanPicture]'s choices, pure for tests. */
internal object CleanPictureRules {
    /** Above this many pixels a shared picture is halved until it fits (16 MP, a 64 MB bitmap). */
    const val MAX_PIXELS = 16_000_000L

    /** The power of two to divide each side by so [w] by [h] fits [MAX_PIXELS]. */
    fun sampleSize(w: Int, h: Int): Int {
        if (w <= 0 || h <= 0) return 1
        var s = 1
        while ((w.toLong() / s) * (h.toLong() / s) > MAX_PIXELS) s *= 2
        return s
    }

    /** Formats that hold screenshots and drawings: written again losslessly. */
    fun lossless(mime: String?): Boolean =
        mime?.lowercase(Locale.ROOT) in setOf("image/png", "image/gif", "image/bmp", "image/x-ms-bmp")
}
