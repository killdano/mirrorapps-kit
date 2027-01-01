package com.mirrorapps.kit.feedback.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.util.Size
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Small previews of picked pictures and videos, for the chat: the composer
 * row and the sent message show what was attached. Read once, the moment
 * the user picks the file (the picker's read permission may not last), and
 * kept in memory only, like the rest of the chat.
 */
internal object Thumbnails {
    /** Longest side, in pixels. Enough for a 180 dp preview. */
    private const val MAX_PX = 480

    /** A preview of [uri], or null when there's none (voice, unreadable file). */
    fun load(context: Context, uri: Uri, kind: MediaKind): Bitmap? {
        if (kind == MediaKind.AUDIO) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.loadThumbnail(uri, Size(MAX_PX, MAX_PX), null)
            }.getOrNull()?.let { return it }
        }
        val resolver = context.contentResolver
        return if (kind == MediaKind.IMAGE) runCatching { decodeImage { resolver.openInputStream(uri) } }.getOrNull() else null
    }

    /** A preview of a picture in the app's own storage (one shared from another app). */
    fun loadFile(file: File): Bitmap? = runCatching { decodeImage { FileInputStream(file) } }.getOrNull()

    /** A preview of a video in the app's own storage (one the host made). */
    fun loadVideo(file: File): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ThumbnailUtils.createVideoThumbnail(file, Size(MAX_PX, MAX_PX), null)
        } else {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(file.path)
                reader.frameAtTime
            } finally {
                reader.release()
            }
        }
    }.getOrNull()

    /** Fallback for pictures: a sampled decode, turned the way the camera held it. */
    private fun decodeImage(open: () -> InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= MAX_PX) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null
        val degrees = runCatching {
            open()?.use { input ->
                when (ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        }.getOrNull() ?: 0f
        if (degrees == 0f) return bitmap
        val turn = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true)
    }
}
