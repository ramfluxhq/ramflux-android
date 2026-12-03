// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
