// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
@Composable
fun ContactsNavigation(
    onBack: () -> Unit,
    onSetupAccount: () -> Unit,
    modifier: Modifier = Modifier,
    onChat: (account: String, conversation: String) -> Unit = { _, _ -> },
    onCall: ((accountId: String, conversationId: String) -> Unit)? = null,
    initialStrangers: Boolean = false,
    initialScan: Boolean = false,
    vm: ContactsViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val setup by rememberUpdatedState(onSetupAccount)
    val chat by rememberUpdatedState(onChat)
    val call by rememberUpdatedState(onCall)
    LaunchedEffect(initialStrangers) {
        if (initialStrangers) vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
    }
    val inSubTab = state.page == ContactsPage.LIST && state.tab != ContactsTab.CONTACTS && !initialStrangers
    BackHandler(enabled = state.page != ContactsPage.LIST || inSubTab) {
        if (inSubTab) vm.onAction(ContactsAction.Tab(ContactsTab.CONTACTS)) else vm.onAction(ContactsAction.Back)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onAction(ContactsAction.Refresh) }
    LifecycleStartEffect(vm) {
        vm.onAction(ContactsAction.Visible(true))
        onStopOrDispose { vm.onAction(ContactsAction.Visible(false)) }
    }
    LaunchedEffect(vm) {
        vm.events.collect {
            when (it) {
                ContactsEvent.Back -> back()
                ContactsEvent.SetupAccount -> setup()
                is ContactsEvent.OpenChat -> chat(it.account, it.conversation)
                is ContactsEvent.OpenCall -> call?.invoke(it.account, it.conversation)
            }
        }
    }
    ContactsScreen(
        state,
        vm::onAction,
        modifier = modifier,
        rootStrangers = initialStrangers,
        initialScan = initialScan,
        onCall = onCall,
        lendMyCardQr = vm::lendMyCardQr
    )
}
