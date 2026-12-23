// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.media.VideoContainerSniffer

/**
 * Hands one decrypted attachment to the system at the person's explicit request (media design 4.1, 4.4,
 * 5.7 (e)): a transient copy in the cache hand-over folder behind a FileProvider read grant, removed the
 * next time a hand-over starts. The stored original is never exposed. Names are sanitised for disk.
 */
object ChatFileHandover {
    private const val FOLDER = "media-handover"
    private const val CAPTURE = "media-capture"
    private const val OCTET_STREAM = "application/octet-stream"
    private val ANY_MIME = charArrayOf('*', '/', '*').concatToString()
    private val UNSAFE = setOf('/', '\\') + (0x202A..0x202E).map { it.toChar() } + (0x2066..0x2069).map { it.toChar() }

    @VisibleForTesting
    fun resolveMime(path: String, mime: String, name: String): String {
        val cleaned = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (cleaned.isNotEmpty() && cleaned != OCTET_STREAM && cleaned != ANY_MIME) return cleaned
        val ext = safeExtension(name)
        val byExt = when (ext) {
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "m4v" -> "video/x-m4v"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            null -> null
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.isNotBlank() && it != OCTET_STREAM }
        }
        if (byExt != null) return byExt
        return VideoContainerSniffer.sniffFile(File(path)) ?: OCTET_STREAM
    }

    @VisibleForTesting
    fun handoverFileName(name: String, resolvedMime: String): String {
        val base = safe(name)
        if (safeExtension(base) != null) return base
        val ext = VideoContainerSniffer.extensionForMime(resolvedMime) ?: return base
        return (base.take(120 - ext.length).ifEmpty { "attachment" }) + ext
    }

    @VisibleForTesting
    fun buildOpenIntent(uri: Uri, resolvedMime: String): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, resolvedMime)
        .apply { clipData = ClipData.newRawUri(null, uri) }
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    suspend fun open(context: Context, path: String, mime: String, name: String): Boolean {
        val resolvedMime = withContext(Dispatchers.IO) { resolveMime(path, mime, name) }
        val fileName = handoverFileName(name, resolvedMime)
        val uri = copy(context, path, fileName) ?: return false
        return start(context, buildOpenIntent(uri, resolvedMime))
    }

    suspend fun share(context: Context, path: String, mime: String, name: String): Boolean {
        val resolvedMime = withContext(Dispatchers.IO) { resolveMime(path, mime, name) }
        val fileName = handoverFileName(name, resolvedMime)
        val uri = copy(context, path, fileName) ?: return false
        val send = Intent(Intent.ACTION_SEND)
            .setType(resolvedMime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .apply { clipData = ClipData.newRawUri(null, uri) }
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** MediaStore on Android 10 and later needs no permission; Android 9 falls back to the share sheet. */
    suspend fun save(context: Context, path: String, mime: String, name: String): Boolean {
        val resolvedMime = withContext(Dispatchers.IO) { resolveMime(path, mime, name) }
        val isImage = resolvedMime.startsWith("image/")
        val isVideo = resolvedMime.startsWith("video/")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || (!isImage && !isVideo)) {
            return share(context, path, resolvedMime, name)
        }
        return withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val displayName = handoverFileName(name, resolvedMime)
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return@withContext false
            try {
                resolver.openOutputStream(uri)?.use { out -> File(path).inputStream().use { it.copyTo(out) } } ?: error("stream")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                true
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                false
            }
        }
    }

    /**
     * A new, empty file the system camera writes one photo into, behind a write grant. Earlier captures
     * are removed first; the stager deletes this one after re-encoding it without metadata.
     */
    suspend fun captureTarget(context: Context): Uri? = withContext(Dispatchers.IO) {
        try {
            val folder = File(context.cacheDir, CAPTURE)
            folder.deleteRecursively()
            folder.mkdirs()
            val file = File.createTempFile("capture", ".jpg", folder)
            FileProvider.getUriForFile(context, context.packageName + ".chatmedia", file)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Removes the transient hand-over and capture copies (sign-out, account removal). They are not kept per account, so
     * every copy goes; the next hand-over makes a new one.
     */
    suspend fun purge(context: Context) = withContext(Dispatchers.IO) {
        File(context.cacheDir, FOLDER).deleteRecursively()
        File(context.cacheDir, CAPTURE).deleteRecursively()
    }

    /** Removes a capture the camera did not complete. */
    suspend fun discardCapture(context: Context) = withContext(Dispatchers.IO) { File(context.cacheDir, CAPTURE).deleteRecursively() }

    private suspend fun copy(context: Context, path: String, name: String) = withContext(Dispatchers.IO) {
        try {
            val folder = File(context.cacheDir, FOLDER)
            folder.deleteRecursively()
            folder.mkdirs()
            val copy = File(folder, safe(name))
            File(path).copyTo(copy, overwrite = true)
            FileProvider.getUriForFile(context, context.packageName + ".chatmedia", copy)
        } catch (_: Exception) {
            null
        }
    }

    private fun start(context: Context, intent: Intent) = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun safeExtension(name: String): String? {
        val leaf = safe(name)
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot == leaf.lastIndex) return null
        return leaf.substring(dot + 1).lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }

    /** A disk-safe name: no separators, controls or bidi overrides; the real extension stays visible. */
    private fun safe(name: String): String {
        val cleaned = name.filter { !it.isISOControl() && it !in UNSAFE }.trim().take(120)
        return cleaned.ifEmpty { "attachment" }
    }
}
