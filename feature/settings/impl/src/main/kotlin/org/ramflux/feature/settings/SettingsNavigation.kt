// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.data.clientDebugEvent
import org.ramflux.designsystem.rememberAppLockCheckedResult

@Composable
fun SettingsNavigation(
    onBack: () -> Unit,
    onAccount: () -> Unit,
    onConnections: () -> Unit,
    modifier: Modifier = Modifier,
    onPermissions: () -> Unit = {},
    onDelivery: () -> Unit = {},
    onBackup: () -> Unit = {},
    onStorage: (account: String) -> Unit = {},
    onRecover: (account: String) -> Unit = {},
    onScanContact: (() -> Unit)? = null,
    vm: SettingsViewModel = hiltViewModel(),
    cardVm: MyContactCardViewModel = hiltViewModel()
) {
    var myCard by rememberSaveable { mutableStateOf(false) }
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val account by rememberUpdatedState(onAccount)
    val connections by rememberUpdatedState(onConnections)
    val permissions by rememberUpdatedState(onPermissions)
    val delivery by rememberUpdatedState(onDelivery)
    val backup by rememberUpdatedState(onBackup)
    val storage by rememberUpdatedState(onStorage)
    val recover by rememberUpdatedState(onRecover)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
        rememberAppLockCheckedResult { uri: android.net.Uri? ->
            if (uri != null) {
                scope.launch {
                    val bytes = withContext(Dispatchers.IO) {
                        runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                    }
                    if (bytes != null && bytes.isNotEmpty()) {
                        vm.onAction(SettingsAction.UploadAvatar(bytes))
                    } else {
                        vm.onAction(SettingsAction.AvatarReadFailed)
                    }
                }
            }
        }
    )
    val diagnosticsSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
        rememberAppLockCheckedResult(
            onRefused = { vm.onAction(SettingsAction.DiagnosticsExportCancelled) }
        ) { uri: android.net.Uri? ->
            if (uri == null) {
                vm.onAction(SettingsAction.DiagnosticsExportCancelled)
            } else {
                val payload = vm.takePendingDiagnosticsExport()
                if (payload == null) {
                    vm.onAction(SettingsAction.DiagnosticsExportFailed)
                } else {
                    scope.launch {
                        val wrote = withContext(Dispatchers.IO) {
                            runCatching {
                                context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                                    out.write(payload)
                                    out.flush()
                                    true
                                } ?: false
                            }.getOrDefault(false)
                        }
                        vm.onAction(
                            if (wrote) {
                                SettingsAction.DiagnosticsExportSaved
                            } else {
                                SettingsAction.DiagnosticsExportFailed
                            }
                        )
                    }
                }
            }
        }
    )
    BackHandler { vm.onAction(SettingsAction.Back) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onAction(SettingsAction.Refresh) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                SettingsEvent.Back -> back()
                SettingsEvent.OpenAccount -> {
                    clientDebugEvent("settings.event.open-account")
                    account()
                }
                SettingsEvent.Connections -> connections()
                SettingsEvent.Permissions -> permissions()
                SettingsEvent.Delivery -> delivery()
                SettingsEvent.Backup -> backup()
                is SettingsEvent.Storage -> storage(event.accountId)
                is SettingsEvent.Recover -> recover(event.accountId)
                SettingsEvent.MyCard -> {
                    myCard = true
                    cardVm.load()
                }
                SettingsEvent.PickAvatar -> avatarPicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
                is SettingsEvent.SaveDiagnosticsExport -> try {
                    diagnosticsSaver.launch(event.suggestedName)
                } catch (_: android.content.ActivityNotFoundException) {
                    vm.takePendingDiagnosticsExport()
                    vm.onAction(SettingsAction.DiagnosticsExportFailed)
                } catch (_: SecurityException) {
                    vm.takePendingDiagnosticsExport()
                    vm.onAction(SettingsAction.DiagnosticsExportFailed)
                }
            }
        }
    }
    Box(modifier) {
        SettingsScreen(state, vm::onAction, drawInvitation = vm::drawInvitation, drawInvitationQr = vm::drawInvitationQr)
        if (myCard) {
            val card by cardVm.state.collectAsStateWithLifecycle()
            MyContactCard(
                card,
                cardVm::lendQr,
                onRetry = cardVm::load,
                onScan = onScanContact?.let { scan ->
                    {
                        myCard = false
                        cardVm.close()
                        scan()
                    }
                }
            ) {
                myCard = false
                cardVm.close()
            }
        }
    }
}
