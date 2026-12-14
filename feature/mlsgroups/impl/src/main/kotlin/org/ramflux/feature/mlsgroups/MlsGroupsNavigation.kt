// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.rememberAppLockCheckedResult

/** The MLS groups tab root: lists the active account's groups and opens create or group chat. */
@Composable
fun MlsGroupsNavigation(
    onBack: () -> Unit,
    onOpenGroup: (String, String) -> Unit,
    onNewGroup: (String) -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsGroupsViewModel = hiltViewModel(),
    rooted: Boolean = false,
    initialJoinLink: String? = null,
    onInitialJoinLinkConsumed: () -> Unit = {},
    onOpenGroupTitled: ((String, String, String?) -> Unit)? = null
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val account by vm.currentAccount.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val openGroup by rememberUpdatedState(onOpenGroup)
    val openGroupTitled by rememberUpdatedState(onOpenGroupTitled)
    val newGroup by rememberUpdatedState(onNewGroup)
    val consumed by rememberUpdatedState(onInitialJoinLinkConsumed)
    val links = rememberMlsLinkActions()
    LaunchedEffect(vm, initialJoinLink) {
        if (!initialJoinLink.isNullOrBlank()) {
            vm.onAction(MlsGroupsAction.OpenJoinWithLink(initialJoinLink))
            consumed()
        }
    }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is MlsGroupsEvent.OpenGroup -> account?.let {
                    openGroupTitled?.invoke(it, event.groupId, event.name) ?: openGroup(it, event.groupId)
                }
                MlsGroupsEvent.NewGroup -> account?.let { newGroup(it) }
                MlsGroupsEvent.Back -> if (!rooted) back()
            }
        }
    }
    MlsGroupsScreen(state, vm::onAction, links, modifier, rooted = rooted)
}

/** The create-group form destination. */
@Composable
fun MlsGroupCreateNavigation(
    accountId: String,
    onBack: () -> Unit,
    onCreated: (String) -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsCreateViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val created by rememberUpdatedState(onCreated)
    LaunchedEffect(vm, accountId) { vm.onAction(MlsCreateAction.Open(accountId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is MlsCreateEvent.Created -> created(event.groupId)
                MlsCreateEvent.Back -> back()
            }
        }
    }
    MlsCreateScreen(state, vm::onAction, modifier)
}

/** The invite panel destination for one MLS group. */
@Composable
fun MlsGroupInviteNavigation(
    accountId: String,
    groupId: String,
    fromCreate: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsInviteViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val links = rememberMlsLinkActions()
    LaunchedEffect(vm, accountId, groupId, fromCreate) { vm.onAction(MlsInviteAction.Open(accountId, groupId, fromCreate)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event == MlsInviteEvent.Back) back()
        }
    }
    MlsInviteScreen(state, vm::onAction, links, vm::drawQr, modifier)
}

/** The group info destination for one MLS group. */
@Composable
fun MlsGroupInfoNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    onInvites: () -> Unit,
    onMembers: () -> Unit,
    onRequests: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onBans: () -> Unit = {},
    onTransfer: () -> Unit = {},
    vm: MlsInfoViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val invites by rememberUpdatedState(onInvites)
    val members by rememberUpdatedState(onMembers)
    val requests by rememberUpdatedState(onRequests)
    val settings by rememberUpdatedState(onSettings)
    val bans by rememberUpdatedState(onBans)
    val transfer by rememberUpdatedState(onTransfer)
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
                    if (bytes != null) vm.onAction(MlsInfoAction.UploadAvatar(bytes))
                }
            }
        }
    )
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsInfoAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is MlsInfoEvent.Invites -> invites()
                is MlsInfoEvent.Members -> members()
                is MlsInfoEvent.Requests -> requests()
                is MlsInfoEvent.Settings -> settings()
                is MlsInfoEvent.Bans -> bans()
                is MlsInfoEvent.Transfer -> transfer()
                MlsInfoEvent.PickAvatar -> avatarPicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
                MlsInfoEvent.Back -> back()
            }
        }
    }
    MlsInfoScreen(state, vm::onAction, modifier)
}

/** The member list destination for one MLS group. */
@Composable
fun MlsGroupMembersNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsMembersViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsMembersAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event == MlsMembersEvent.Back) back()
        }
    }
    MlsMembersScreen(state, vm::onAction, modifier)
}

/** The join requests destination for one approval MLS group. */
@Composable
fun MlsGroupRequestsNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsRequestsViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsRequestsAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event == MlsRequestsEvent.Back) back()
        }
    }
    MlsRequestsScreen(state, vm::onAction, modifier)
}

/** The settings destination for one MLS group. */
@Composable
fun MlsGroupSettingsNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsSettingsViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsSettingsAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event == MlsSettingsEvent.Back) back()
        }
    }
    MlsSettingsScreen(state, vm::onAction, modifier)
}

/** The banned members destination (`group.bans.list` + `group.member.unban`). */
@Composable
fun MlsGroupBansNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsBansViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsBansAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            if (event == MlsBansEvent.Back) back()
        }
    }
    MlsBansScreen(state, vm::onAction, modifier)
}

/** The 2-step ownership transfer destination (`group.owner.transfer`). */
@Composable
fun MlsGroupTransferNavigation(
    accountId: String,
    groupId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MlsTransferViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(vm, accountId, groupId) { vm.onAction(MlsTransferAction.Open(accountId, groupId)) }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                MlsTransferEvent.Transferred, MlsTransferEvent.Back -> back()
            }
        }
    }
    MlsTransferScreen(state, vm::onAction, modifier)
}
