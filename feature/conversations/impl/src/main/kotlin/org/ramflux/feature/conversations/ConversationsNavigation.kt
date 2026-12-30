// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.ramflux.designsystem.LocalAppLockCovered

@Composable
fun ConversationsNavigation(
    onBack: () -> Unit,
    onSetupAccount: () -> Unit,
    onOpenChat: (account: String, conversation: String, title: String, group: String?) -> Unit,
    modifier: Modifier = Modifier,
    permissionBanner: @Composable () -> Unit = {},
    vm: ConversationsViewModel = hiltViewModel(),
    rooted: Boolean = false,
    onAtRoot: (Boolean) -> Unit = {},
    onCompose: () -> Unit = {},
    onRequests: () -> Unit = {}
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val setup by rememberUpdatedState(onSetupAccount)
    val chat by rememberUpdatedState(onOpenChat)
    val compose by rememberUpdatedState(onCompose)
    val requests by rememberUpdatedState(onRequests)
    var composeSheetOpen by rememberSaveable { mutableStateOf(false) }
    val appLockCovered = LocalAppLockCovered.current
    LaunchedEffect(appLockCovered) {
        if (appLockCovered && composeSheetOpen) composeSheetOpen = false
    }
    SideEffect { onAtRoot(true) }
    BackHandler(enabled = !rooted) { vm.onAction(ConversationsAction.Back) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onAction(ConversationsAction.Resume) }
    LifecycleStartEffect(vm) {
        vm.onAction(ConversationsAction.Visible(true))
        onStopOrDispose { vm.onAction(ConversationsAction.Visible(false)) }
    }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                ConversationsEvent.Back -> back()
                ConversationsEvent.SetupAccount -> setup()
                is ConversationsEvent.OpenChat -> chat(event.accountId, event.conversationId, event.title, event.groupId)
                ConversationsEvent.Compose -> if (state.accountId != null) {
                    composeSheetOpen = true
                } else {
                    compose()
                }
                ConversationsEvent.Requests -> requests()
            }
        }
    }
    ConversationsScreen(state, vm::onAction, modifier, permissionBanner, rooted)
    if (composeSheetOpen) {
        ConversationsComposeSheet(
            onNotepad = {
                composeSheetOpen = false
                vm.onAction(ConversationsAction.OpenNotepad)
            },
            onNewMessage = {
                composeSheetOpen = false
                compose()
            },
            onDismiss = { composeSheetOpen = false }
        )
    }
}
