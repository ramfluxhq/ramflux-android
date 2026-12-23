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
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.media.VideoContainerSniffer

/**
 * Hands one decrypted attachment to the system at the person's explicit request (media design 4.1, 4.4,
 * 5.7 (e)): a transient copy in the cache hand-over ring behind a FileProvider read grant, retaining the
 * newest [MAX_HANDOVER_FILES] hand-overs so opening a second file never deletes a file still open in an
 * external viewer. The stored original is never exposed. Names and extensions are sanitised for disk.
 */
object ChatFileHandover {
    private const val FOLDER = "media-handover"
    private const val CAPTURE = "media-capture"
    private const val OCTET_STREAM = "application/octet-stream"
    private const val ANDROID_PACKAGE_MIME = "application/vnd.android.package-archive"
    private const val DEFAULT_NAME = "attachment"
    private const val MAX_NAME_LENGTH = 120
    private const val MAX_EXTENSION_LENGTH = 10
    internal const val MAX_HANDOVER_FILES = 8
    private val ANY_MIME = charArrayOf('*', '/', '*').concatToString()
    private val UNSAFE_CHARS = setOf('/', '\\', ':', '*', '?', '\u0022', '<', '>', '|') +
        (0x202A..0x202E).map { it.toChar() } +
        (0x2066..0x2069).map { it.toChar() } +
        setOf('\u200E', '\u200F', '\u061C')
    private val BLOCKED_EXTENSIONS = setOf(
        "apk", "aab", "apks", "xapk", "dex", "odex", "vdex", "so",
        "sh", "bash", "zsh", "bat", "cmd", "com", "exe", "msi", "scr", "vbs", "js", "jar", "pif", "ps1"
    )
    private val EXTENSION_TO_MIME = mapOf(
        "mp4" to "video/mp4",
        "mov" to "video/quicktime",
        "m4v" to "video/x-m4v",
        "webm" to "video/webm",
        "mkv" to "video/x-matroska",
        "3gp" to "video/3gpp",
        "avi" to "video/x-msvideo",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "bmp" to "image/bmp",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/opus",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "csv" to "text/csv",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "zip" to "application/zip",
        "gz" to "application/gzip",
        "tar" to "application/x-tar",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "rtf" to "application/rtf"
    )
    private val MIME_TO_EXTENSION = mapOf(
        "audio/mpeg" to ".mp3",
        "audio/mp4" to ".m4a",
        "audio/x-m4a" to ".m4a",
        "audio/aac" to ".aac",
        "audio/ogg" to ".ogg",
        "audio/opus" to ".opus",
        "audio/wav" to ".wav",
        "audio/x-wav" to ".wav",
        "audio/flac" to ".flac",
        "image/bmp" to ".bmp",
        "application/pdf" to ".pdf",
        "text/plain" to ".txt",
        "text/markdown" to ".md",
        "text/csv" to ".csv",
        "application/json" to ".json",
        "application/xml" to ".xml",
        "text/xml" to ".xml",
        "text/html" to ".html",
        "application/zip" to ".zip",
        "application/gzip" to ".gz",
        "application/x-tar" to ".tar",
        "application/msword" to ".doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to ".docx",
        "application/vnd.ms-excel" to ".xls",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to ".xlsx",
        "application/vnd.ms-powerpoint" to ".ppt",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to ".pptx",
        "application/rtf" to ".rtf"
    )
    private val handoverLock = Any()
    private val slotSeq = AtomicLong(0L)
    private val random = SecureRandom()

    fun resolveMime(path: String, mime: String, name: String): String {
        val cleaned = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (cleaned == ANDROID_PACKAGE_MIME) return OCTET_STREAM
        if (cleaned.isNotEmpty() && cleaned != OCTET_STREAM && cleaned != ANY_MIME) return cleaned
        val ext = safeExtension(name)
        val byExt = if (ext != null) {
            EXTENSION_TO_MIME[ext] ?: runCatching {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }.getOrNull()?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf {
                it.isNotEmpty() && it != OCTET_STREAM && it != ANDROID_PACKAGE_MIME
            }
        } else {
            null
        }
        if (byExt != null) return byExt
        return VideoContainerSniffer.sniffFile(File(path)) ?: OCTET_STREAM
    }

    @VisibleForTesting
    fun handoverFileName(name: String, resolvedMime: String): String {
        val base = safe(name)
        if (safeExtension(base) != null) return base
        val ext = extensionForMime(resolvedMime) ?: return base
        return (base.take(MAX_NAME_LENGTH - ext.length).ifEmpty { DEFAULT_NAME }) + ext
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
        synchronized(handoverLock) {
            File(context.cacheDir, FOLDER).deleteRecursively()
        }
        File(context.cacheDir, CAPTURE).deleteRecursively()
    }

    /** Removes a capture the camera did not complete. */
    suspend fun discardCapture(context: Context) = withContext(Dispatchers.IO) { File(context.cacheDir, CAPTURE).deleteRecursively() }

    /**
     * Copies [source] into a unique slot directory under [folder] and prunes only the oldest entries beyond [maxFiles],
     * keeping concurrently open external viewer files intact.
     */
    @VisibleForTesting
    fun stageCopy(folder: File, source: File, fileName: String, maxFiles: Int = MAX_HANDOVER_FILES): File? {
        if (!source.isFile || maxFiles < 1) return null
        return synchronized(handoverLock) {
            try {
                if (!folder.exists() && !folder.mkdirs()) return@synchronized null
                val safeName = safe(fileName)
                val slotName = nextSlotName()
                val slotDir = File(folder, slotName)
                if (!slotDir.mkdirs()) return@synchronized null
                val folderCanonical = folder.canonicalFile
                val slotCanonical = slotDir.canonicalFile
                if (slotCanonical.parentFile != folderCanonical) {
                    slotDir.deleteRecursively()
                    return@synchronized null
                }
                val target = File(slotDir, safeName)
                if (target.canonicalFile.parentFile != slotCanonical) {
                    slotDir.deleteRecursively()
                    return@synchronized null
                }
                source.copyTo(target, overwrite = true)
                pruneStaleEntries(folder, keep = slotDir, maxEntries = maxFiles)
                target
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun copy(context: Context, path: String, name: String) = withContext(Dispatchers.IO) {
        try {
            val staged = stageCopy(File(context.cacheDir, FOLDER), File(path), name) ?: return@withContext null
            FileProvider.getUriForFile(context, context.packageName + ".chatmedia", staged)
        } catch (_: Exception) {
            null
        }
    }

    private fun nextSlotName(): String {
        val now = System.currentTimeMillis().coerceAtLeast(0L).toString(16).padStart(12, '0')
        val seq = slotSeq.incrementAndGet().toString(16).padStart(8, '0')
        val nonce = (random.nextInt() and 0x7FFFFFFF).toString(16).padStart(8, '0')
        return "h" + now + "-" + seq + "-" + nonce
    }

    private fun pruneStaleEntries(folder: File, keep: File, maxEntries: Int) {
        val entries = folder.listFiles()?.toList().orEmpty()
        if (entries.size <= maxEntries) return
        val removable = entries
            .filter { it.name != keep.name }
            .sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))
        val toDelete = (entries.size - maxEntries).coerceAtLeast(0)
        for (entry in removable.take(toDelete)) {
            entry.deleteRecursively()
        }
    }

    private fun start(context: Context, intent: Intent) = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun extensionForMime(mime: String): String? {
        val normalized = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized == OCTET_STREAM || normalized == ANY_MIME || normalized == ANDROID_PACKAGE_MIME) {
            return null
        }
        VideoContainerSniffer.extensionForMime(normalized)?.let { return it }
        MIME_TO_EXTENSION[normalized]?.let { return it }
        val platformExt = runCatching {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(normalized)
        }.getOrNull()?.lowercase(Locale.ROOT)
        return platformExt?.takeIf(::isSafeExtension)?.let { "." + it }
    }

    private fun isSafeExtension(ext: String): Boolean = ext.length in 1..MAX_EXTENSION_LENGTH &&
        ext.all { it in 'a'..'z' || it in '0'..'9' } &&
        ext !in BLOCKED_EXTENSIONS

    private fun safeExtension(name: String): String? {
        val leaf = safeBaseLeaf(name)
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot == leaf.lastIndex) return null
        val ext = leaf.substring(dot + 1).lowercase(Locale.ROOT)
        return ext.takeIf(::isSafeExtension)
    }

    private fun safeBaseLeaf(name: String): String {
        val leaf = name.substringAfterLast('/').substringAfterLast('\\')
        return leaf.filter { !it.isISOControl() && it !in UNSAFE_CHARS }.trim().trimStart('.').trim()
    }

    /**
     * A disk-safe name: only the basename after any path separator, no controls/bidi/dot-traversal,
     * and any blocked or non-alphanumeric extension neutralized so external handlers never see an unsafe suffix.
     */
    private fun safe(name: String): String {
        val cleaned = safeBaseLeaf(name).take(MAX_NAME_LENGTH)
        if (cleaned.isEmpty()) return DEFAULT_NAME
        val dot = cleaned.lastIndexOf('.')
        if (dot <= 0) return cleaned.trimEnd('.').ifEmpty { DEFAULT_NAME }
        val stem = cleaned.substring(0, dot).trimEnd('.')
        val rawExt = cleaned.substring(dot + 1)
        val loweredExt = rawExt.lowercase(Locale.ROOT)
        if (isSafeExtension(loweredExt)) {
            return if (stem.isEmpty()) DEFAULT_NAME else stem + "." + rawExt
        }
        val neutralizedExt = rawExt.map { ch ->
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("").trim('_')
        val joined = if (neutralizedExt.isEmpty()) stem else stem.ifEmpty { DEFAULT_NAME } + "_" + neutralizedExt
        return joined.take(MAX_NAME_LENGTH).trimEnd('.').ifEmpty { DEFAULT_NAME }
    }
}
