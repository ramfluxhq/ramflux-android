// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.data.StageRefusal
import org.ramflux.data.StageResult
import org.ramflux.data.StagedMedia

/**
 * Turns a picker result into an outbox file (media design 4.1, 4.4, 6 rule 1). Images are re-encoded
 * from pixels only: orientation is applied by the decoder, EXIF, GPS, XMP and the original name are
 * dropped. Files are copied byte for byte.
 */
object MediaNormalizer {
    const val MAX_EDGE = 2_560
    const val JPEG_QUALITY = 82
    const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024

    /** Animated images go as animations up to this size; larger ones go as files, cleaned the same way. */
    const val MAX_ANIMATED_BYTES = 15L * 1024 * 1024
    private const val SNIFF_BYTES = 16

    /**
     * True when the source is an animated GIF or WebP within the pixel cap. Only the header is decoded:
     * the listener aborts before any frame is allocated.
     */
    suspend fun animated(resolver: ContentResolver, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val mime = resolver.getType(uri)
        if (mime != "image/gif" && mime != "image/webp") return@withContext false
        var animated = false
        try {
            ImageDecoder.decodeDrawable(ImageDecoder.createSource(resolver, uri)) { _, info, _ ->
                animated = info.isAnimated && info.size.width.toLong() * info.size.height <= MediaImages.MAX_PIXELS
                throw HeaderRead()
            }
        } catch (_: HeaderRead) {
        } catch (_: Exception) {
            animated = false
        }
        animated
    }

    /**
     * Stages an animated image cleaned of its metadata, file to file at any size ([MediaSanitizer]): every frame keeps its
     * bytes, location, profiles, comments and other blocks go. The name is always `IMG_<stamp>`, never the provider's.
     * Up to [MAX_ANIMATED_BYTES] it goes as an animation with its size and first-frame thumbnail; above that the cleaned
     * file goes as a file. An image that cannot be cleaned is never sent as it is.
     */
    suspend fun animatedCopy(resolver: ContentResolver, uri: Uri, outbox: File, now: Date = Date()): StageResult =
        withContext(Dispatchers.IO) {
            outbox.mkdirs()
            val target = File(outbox, "stage-" + java.util.UUID.randomUUID().toString())
            try {
                val format = resolver.openInputStream(uri)?.use { raw ->
                    val input = java.io.BufferedInputStream(raw, SNIFF_BYTES)
                    input.mark(SNIFF_BYTES)
                    val head = ByteArray(SNIFF_BYTES)
                    val read = input.read(head)
                    input.reset()
                    val found = if (read > 0) MediaSanitizer.format(head.copyOf(read)) else null
                    found?.takeIf { MediaSanitizer.strip(input, it, target) }
                } ?: return@withContext StageResult.Refused(StageRefusal.METADATA_NOT_REMOVED)
                val size = target.length()
                if (size <= 0 || size > MAX_FILE_BYTES) {
                    target.delete()
                    return@withContext StageResult.Refused(StageRefusal.UNREADABLE)
                }
                val (extension, mime) = when (format) {
                    MediaSanitizer.Format.GIF -> ".gif" to "image/gif"
                    MediaSanitizer.Format.PNG -> ".png" to "image/png"
                    MediaSanitizer.Format.WEBP -> ".webp" to "image/webp"
                }
                val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now) + extension
                if (size > MAX_ANIMATED_BYTES) return@withContext StageResult.Staged(StagedMedia(target, name, mime))
                val first = firstFrame(target)
                StageResult.Staged(StagedMedia(target, name, mime, first?.first, first?.second, animated = true, thumbnail = first?.third))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                target.delete()
                throw cancelled
            } catch (_: Exception) {
                target.delete()
                StageResult.Refused(StageRefusal.METADATA_NOT_REMOVED)
            }
        }

    /** The picture size of an animation and a thumbnail of its first frame, decoded from the staged copy. */
    private fun firstFrame(file: File): Triple<Int, Int, org.ramflux.data.MediaThumbnail?>? = try {
        var size: Pair<Int, Int>? = null
        val frame = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            require(width > 0 && height > 0 && width.toLong() * height <= MediaImages.MAX_PIXELS)
            size = width to height
            val scale = MediaThumbnails.EDGE.toFloat() / max(width, height)
            if (scale < 1f) decoder.setTargetSize(max(1, (width * scale).toInt()), max(1, (height * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val thumbnail = MediaThumbnails.of(frame)
        frame.recycle()
        size?.let { Triple(it.first, it.second, thumbnail) }
    } catch (_: Exception) {
        null
    }

    private class HeaderRead : RuntimeException()

    suspend fun image(resolver: ContentResolver, uri: Uri, outbox: File, now: Date = Date()): StagedMedia? = withContext(Dispatchers.IO) {
        try {
            var alpha = false
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                require(width > 0 && height > 0 && width.toLong() * height <= MediaImages.MAX_PIXELS)
                val scale = MAX_EDGE.toFloat() / max(width, height)
                if (scale < 1f) decoder.setTargetSize(max(1, (width * scale).toInt()), max(1, (height * scale).toInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                alpha = info.mimeType == "image/png"
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(now)
            val png = alpha && bitmap.hasAlpha()
            val name = "IMG_" + stamp + if (png) ".png" else ".jpg"
            outbox.mkdirs()
            val file = File.createTempFile("stage", if (png) ".png" else ".jpg", outbox)
            file.outputStream().use { out ->
                check(bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out))
            }
            // Size and thumbnail are those of the pixels that leave the device, made before the bitmap is released.
            val thumbnail = MediaThumbnails.of(bitmap)
            val width = bitmap.width
            val height = bitmap.height
            bitmap.recycle()
            StagedMedia(file, name, if (png) "image/png" else "image/jpeg", width, height, animated = false, thumbnail = thumbnail)
        } catch (_: Exception) {
            null
        }
    }

    /** Copies a document byte for byte; the name and type are the provider's, shown to recipients as untrusted text. */
    suspend fun file(resolver: ContentResolver, uri: Uri, outbox: File): StagedMedia? = withContext(Dispatchers.IO) {
        try {
            var name = "file"
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it.take(200) }
            }
            val mime = resolver.getType(uri)?.takeIf { it.length in 1..256 } ?: "application/octet-stream"
            outbox.mkdirs()
            val file = File.createTempFile("stage", ".bin", outbox)
            val copied = resolver.openInputStream(uri)?.use { input -> file.outputStream().use { input.copyTo(it) } } ?: -1L
            if (copied < 0 || copied > MAX_FILE_BYTES) {
                file.delete()
                return@withContext null
            }
            StagedMedia(file, name.filterNot { it.isISOControl() }.ifEmpty { "file" }, mime)
        } catch (_: Exception) {
            null
        }
    }
}
