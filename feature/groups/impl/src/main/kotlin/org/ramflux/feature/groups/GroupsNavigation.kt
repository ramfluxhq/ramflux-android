// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.groups
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
@Composable
fun GroupsNavigation(
    onBack: () -> Unit,
    onSetupAccount: () -> Unit,
    onChat: (String, String, String) -> Unit,
    modifier: Modifier = Modifier,
    vm: GroupsViewModel = hiltViewModel(),
    rooted: Boolean = false,
    onAtRoot: (Boolean) -> Unit = {},
    openGroup: String? = null
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val setup by rememberUpdatedState(onSetupAccount)
    val chat by rememberUpdatedState(onChat)
    SideEffect { onAtRoot(!rooted || state.page == GroupsPage.LIST) }
    BackHandler(enabled = !rooted || state.page != GroupsPage.LIST) { vm.onAction(GroupsAction.Back) }
    DisposableEffect(vm) {
        vm.onAction(GroupsAction.Visible(true))
        openGroup?.let { vm.onAction(GroupsAction.Enter(it)) }
        onDispose { vm.onAction(GroupsAction.Visible(false)) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onAction(GroupsAction.Refresh) }
    LaunchedEffect(vm) {
        vm.events.collect {
            when (it) {
                GroupsEvent.Back -> back()
                GroupsEvent.SetupAccount -> setup()
                is GroupsEvent.OpenChat -> chat(it.account, it.conversation, it.group)
            }
        }
    }
    GroupsScreen(state, vm::onAction, modifier = modifier, rooted = rooted)
}
