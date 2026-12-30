// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.data.MediaAttachment
import org.ramflux.designsystem.LocalRFDark
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.rememberAppLockCheckedResult
import org.ramflux.feature.chat.impl.R

/** The MLS group chat destination, binding [MlsGroupChatViewModel] to the shared [ChatScreen]. */
@Composable
fun MlsGroupChatNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    onDetails: () -> Unit,
    onInvite: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsGroupChatViewModel = hiltViewModel(),
    title: String? = null,
    rooted: Boolean = false,
    onCameraPermission: (() -> Unit)? = null,
    onMicrophonePermission: (() -> Unit)? = null,
    bottomInset: WindowInsets = WindowInsets(0)
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val details by rememberUpdatedState(onDetails)
    val invite by rememberUpdatedState(onInvite)
    val cameraPermission by rememberUpdatedState(onCameraPermission)
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<Int?>(null) }

    fun sendUris(uris: List<Uri>, discardCameraAfter: Boolean = false) {
        if (uris.isEmpty()) return
        vm.onAction(ChatAction.Load(accountId, groupId, groupId, title))
        scope.launch {
            for (uri in uris.take(MediaAttachment.MAX_PER_MESSAGE)) {
                when (val loaded = withContext(Dispatchers.IO) { readPickedUri(context, uri) }) {
                    is PickedRead.Ok -> vm.sendPickedAttachmentAwait(loaded.name, loaded.mime, loaded.bytes)
                    PickedRead.TooLarge -> vm.reportAttachmentTooLarge()
                    PickedRead.Failed -> vm.reportAttachmentReadFailed()
                }
            }
            if (discardCameraAfter) ChatFileHandover.discardCapture(context)
        }
    }

    val pickMany = ActivityResultContracts.PickMultipleVisualMedia(MediaAttachment.MAX_PER_MESSAGE)
    val photoPicker = rememberLauncherForActivityResult(
        pickMany,
        rememberAppLockCheckedResult { uris: List<Uri> -> sendUris(uris) }
    )
    val docPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
        rememberAppLockCheckedResult { uris: List<Uri> -> sendUris(uris) }
    )
    var capture by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
        rememberAppLockCheckedResult(
            onRefused = {
                capture = null
                scope.launch { ChatFileHandover.discardCapture(context) }
            }
        ) { saved: Boolean ->
            val target = capture
            capture = null
            if (saved && target != null) {
                sendUris(listOf(target.toUri()), discardCameraAfter = true)
            } else {
                scope.launch { ChatFileHandover.discardCapture(context) }
            }
        }
    )
    val hasCamera = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    fun cameraGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    fun takePhoto() {
        if (!cameraGranted()) {
            cameraPermission?.invoke()
            return
        }
        scope.launch {
            val target = ChatFileHandover.captureTarget(context) ?: return@launch
            capture = target.toString()
            camera.launch(target)
        }
    }

    BackHandler(enabled = state.selectedId != null) { vm.onAction(ChatAction.Dismiss) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onForeground() }
    LaunchedEffect(vm, accountId, groupId, title) { vm.onAction(ChatAction.Load(accountId, groupId, groupId, title)) }
    val cardLocale = LocalConfiguration.current.locales[0].toLanguageTag()
    val cardDark = LocalRFDark.current
    LaunchedEffect(vm, cardLocale, cardDark) { vm.onAction(ChatAction.CardAppearance(cardLocale, cardDark)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                ChatEvent.Back -> back()
                ChatEvent.Details, ChatEvent.MlsAlerts -> details()
                ChatEvent.MlsInvite -> invite()
                is ChatEvent.Copy -> {
                    clipboard.setText(AnnotatedString(event.text))
                    notice = R.string.chat_copied
                }
                ChatEvent.SavedToNotepad -> {
                    notice = R.string.notepad_saved_toast
                }
                is ChatEvent.OpenUrl -> runCatching {
                    // Only web links leave the app; any other scheme in a card link is dropped.
                    val uri = event.url.toUri()
                    if (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) {
                        // In the browser's own task, so it never sits above the app-lock cover in this one.
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                uri
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
                is ChatEvent.Pick -> when (event.source) {
                    PickSource.PHOTO -> photoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                    )
                    PickSource.CAMERA -> takePhoto()
                    PickSource.FILE -> docPicker.launch(ANY_DOCUMENT)
                }
                is ChatEvent.File -> scope.launch {
                    val resolvedMime = withContext(Dispatchers.IO) {
                        ChatFileHandover.resolveMime(event.path, event.mime, event.name)
                    }
                    val done = when (event.use) {
                        FileUse.OPEN -> ChatFileHandover.open(context, event.path, resolvedMime, event.name)
                        FileUse.SHARE -> ChatFileHandover.share(context, event.path, resolvedMime, event.name)
                        FileUse.SAVE -> ChatFileHandover.save(context, event.path, resolvedMime, event.name)
                    }
                    notice = when {
                        !done -> R.string.chat_media_no_app
                        event.use == FileUse.SAVE && (
                            resolvedMime.startsWith("image/") ||
                                (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && resolvedMime.startsWith("video/"))
                            ) -> R.string.chat_media_saved
                        else -> null
                    }
                }
                else -> Unit
            }
        }
    }
    Box(modifier) {
        ChatScreen(
            state,
            vm::onAction,
            Modifier,
            rooted = rooted,
            showDetails = true,
            showCamera = hasCamera && (onCameraPermission != null || cameraGranted()),
            bottomInset = bottomInset,
            onMicrophonePermission = onMicrophonePermission
        )
        notice?.let { text ->
            val isCheckNotice = text == R.string.chat_copied || text == R.string.notepad_saved_toast
            val noticeTag = when (text) {
                R.string.chat_copied -> "chat-copied-toast"
                R.string.notepad_saved_toast -> "notepad-saved-toast"
                else -> null
            }
            KitTipBar(
                stringResource(text),
                if (isCheckNotice) "check" else "info",
                Modifier.align(Alignment.TopCenter).padding(LocalRFTheme.current.gap.dp),
                tag = noticeTag
            )
            LaunchedEffect(text) {
                delay(MLS_NOTICE_MS)
                notice = null
            }
        }
    }
}

/** Every document type; the picker itself is the user's choice. */
private val ANY_MIME = charArrayOf('*', '/', '*').concatToString()
private val ANY_DOCUMENT = arrayOf(ANY_MIME)

private const val MAX_GROUP_ATTACHMENT_BYTES = 16L * 1024L * 1024L
private const val STREAM_BUFFER_BYTES = 8 * 1024
private const val MAX_PICKED_NAME = 200
private const val MLS_NOTICE_MS = 2_000L

@VisibleForTesting
sealed interface PickedRead {
    class Ok(val name: String, val mime: String, val bytes: ByteArray) : PickedRead
    data object TooLarge : PickedRead
    data object Failed : PickedRead
}

@VisibleForTesting
fun readPickedUri(context: Context, uri: Uri): PickedRead {
    val resolver = context.contentResolver
    var rawName: String? = null
    var declaredSize: Long? = null
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { rawName = it }
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) declaredSize = cursor.getLong(sizeIdx)
            }
        }
    }
    if ((declaredSize ?: -1L) > MAX_GROUP_ATTACHMENT_BYTES) return PickedRead.TooLarge
    val name = (rawName ?: uri.lastPathSegment?.substringAfterLast('/'))
        ?.filterNot { it.isISOControl() }
        ?.trim()
        ?.take(MAX_PICKED_NAME)
        ?.takeIf { it.isNotEmpty() }
        ?: "attachment"
    val out = ByteArrayOutputStream()
    var tooLarge = false
    val readOk = runCatching {
        val stream = openPickedStream(resolver, uri) ?: return PickedRead.Failed
        stream.use { input ->
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_GROUP_ATTACHMENT_BYTES) {
                    tooLarge = true
                    break
                }
                out.write(buf, 0, read)
            }
        }
        true
    }.getOrDefault(false)
    if (tooLarge) return PickedRead.TooLarge
    if (!readOk || out.size() <= 0) return PickedRead.Failed
    val bytes = out.toByteArray()
    val mime = resolvePickedMime(resolver, uri, name, bytes)
    return PickedRead.Ok(name, mime, bytes)
}

private fun openPickedStream(resolver: ContentResolver, uri: Uri): InputStream? {
    runCatching { resolver.openInputStream(uri) }.getOrNull()?.let { return it }
    runCatching { resolver.openAssetFileDescriptor(uri, "r")?.createInputStream() }.getOrNull()?.let { return it }
    return runCatching { resolver.openTypedAssetFileDescriptor(uri, ANY_MIME, null)?.createInputStream() }.getOrNull()
}

private fun resolvePickedMime(resolver: ContentResolver, uri: Uri, name: String, bytes: ByteArray): String {
    val providerMime = runCatching { resolver.getType(uri) }.getOrNull()
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotEmpty() && it != ANY_MIME && it != OCTET_STREAM }
    if (providerMime != null) return providerMime
    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() && it != name }
    val byExt = ext?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != OCTET_STREAM }
    if (byExt != null) return byExt
    return org.ramflux.media.VideoContainerSniffer.sniffMime(bytes)
        ?: sniffImageMime(bytes)
        ?: OCTET_STREAM
}

private const val OCTET_STREAM = "application/octet-stream"

private fun sniffImageMime(bytes: ByteArray): String? = when {
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
    bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() && bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> "image/png"
    bytes.size >= 6 &&
        bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte() &&
        (bytes[4] == 0x37.toByte() || bytes[4] == 0x39.toByte()) && bytes[5] == 0x61.toByte() -> "image/gif"
    bytes.size >= 12 &&
        bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
        bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() && bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte() -> "image/webp"
    else -> null
}
