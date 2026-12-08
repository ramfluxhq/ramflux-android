// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.rememberAppLockCheckedResult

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
    bottomInset: WindowInsets = WindowInsets(0)
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val details by rememberUpdatedState(onDetails)
    val invite by rememberUpdatedState(onInvite)
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun sendUri(uri: Uri) {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { readPickedUri(context, uri) }
            if (loaded != null) vm.sendPickedAttachment(loaded.first, loaded.second, loaded.third)
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
        rememberAppLockCheckedResult { uri: Uri? -> if (uri != null) sendUri(uri) }
    )
    val docPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
        rememberAppLockCheckedResult { uri: Uri? -> if (uri != null) sendUri(uri) }
    )

    BackHandler(enabled = state.selectedId != null) { vm.onAction(ChatAction.Dismiss) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onForeground() }
    LaunchedEffect(vm, accountId, groupId, title) { vm.onAction(ChatAction.Load(accountId, groupId, groupId, title)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                ChatEvent.Back -> back()
                ChatEvent.Details, ChatEvent.MlsAlerts -> details()
                ChatEvent.MlsInvite -> invite()
                is ChatEvent.Copy -> clipboard.setText(AnnotatedString(event.text))
                is ChatEvent.Pick -> when (event.source) {
                    PickSource.PHOTO -> photoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                    )
                    PickSource.FILE, PickSource.CAMERA -> docPicker.launch(ANY_DOCUMENT)
                }
                is ChatEvent.File -> scope.launch {
                    when (event.use) {
                        FileUse.OPEN -> ChatFileHandover.open(context, event.path, event.mime, event.name)
                        FileUse.SHARE -> ChatFileHandover.share(context, event.path, event.mime, event.name)
                        FileUse.SAVE -> ChatFileHandover.save(context, event.path, event.mime, event.name)
                    }
                }
                else -> Unit
            }
        }
    }
    ChatScreen(
        state,
        vm::onAction,
        modifier,
        rooted = rooted,
        showDetails = true,
        bottomInset = bottomInset
    )
}

/** Every document type; the picker itself is the user's choice. */
private val ANY_DOCUMENT = arrayOf(charArrayOf('*', '/', '*').concatToString())

private fun readPickedUri(context: Context, uri: Uri): Triple<String, String, ByteArray>? {
    val resolver = context.contentResolver
    val bytes = runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull() ?: return null
    val mime = resolver.getType(uri) ?: "application/octet-stream"
    var name = "attachment"
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { name = it }
            }
        }
    }
    return Triple(name, mime, bytes)
}
