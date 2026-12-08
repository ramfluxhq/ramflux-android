// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
@Composable
fun AgentsNavigation(
    onBack: () -> Unit,
    onSetupAccount: () -> Unit,
    modifier: Modifier = Modifier,
    onChat: (String, String) -> Unit = { _, _ -> },
    vm: AgentsViewModel = hiltViewModel(),
    rooted: Boolean = false,
    onAtRoot: (Boolean) -> Unit = {}
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val setup by rememberUpdatedState(onSetupAccount)
    val chat by rememberUpdatedState(onChat)
    SideEffect { onAtRoot(!rooted || state.page == AgentsPage.LIST) }
    BackHandler(enabled = !rooted || state.page != AgentsPage.LIST) { vm.onAction(AgentsAction.Back) }
    DisposableEffect(vm) {
        vm.onAction(AgentsAction.Visible(true))
        onDispose { vm.onAction(AgentsAction.Visible(false)) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onAction(AgentsAction.Refresh) }
    LaunchedEffect(vm) {
        vm.events.collect {
            when (it) {
                AgentsEvent.Back -> back()
                AgentsEvent.SetupAccount -> setup()
                is AgentsEvent.OpenChat -> chat(it.account, it.conversation)
            }
        }
    }
    AgentsScreen(state, vm::onAction, modifier = modifier, rooted = rooted)
}
