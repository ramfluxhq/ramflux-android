// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsAdminRules
import org.ramflux.data.MlsAdminState
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupWarning
import org.ramflux.data.MlsInfoState
import org.ramflux.data.MlsReadOnly
import org.ramflux.data.MlsRequestsState
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.MlsTimelineState
import org.ramflux.data.admin
import org.ramflux.data.clearAvatar
import org.ramflux.data.dissolveGroup
import org.ramflux.data.loadAvatar
import org.ramflux.data.loadRequests
import org.ramflux.data.setPush
import org.ramflux.data.uploadAvatar

/**
 * The info page: counts, the host row, approval, the per-device push picker, the requests and settings entries for an owner or
 * admin, the quota, privacy-delay and warning rows, the entries and Leave. A read-only group shows none of the admin rows (A16).
 * Opening it as an owner or admin of an approval group reads the first page of requests once. W: a `@HiltViewModel` constructor.
 */
@HiltViewModel
class MlsInfoViewModel @Inject constructor(private val session: MlsGroupSession) : ViewModel() {
    private class Ids(val account: String, val group: String)

    private data class Dialogs(
        val confirmLeave: Boolean = false,
        val ownerLeaveSheet: Boolean = false,
        val dissolveDialog: Boolean = false,
        val dissolving: Boolean = false,
        val dissolveFailure: MlsFailure? = null,
        val avatarPath: String? = null,
        val avatarSaving: Boolean = false,
        val avatarInvalid: Boolean = false,
        val avatarFailure: MlsFailure? = null
    )

    private val dialogs = MutableStateFlow(Dialogs())
    private val channel = MlsScreenEvents<MlsInfoEvent>()
    val events = channel.flow
    private var current: Ids? = null
    private var requestedFirst = false
    private var loadedAvatarId: String? = null
    private var collector: Job? = null
    private var lockWatch: Job? = null

    private val remote = MutableStateFlow(MlsInfoUi())
    val state: StateFlow<MlsInfoUi> = combine(remote, dialogs) { info, dlg ->
        info.copy(
            confirmLeave = dlg.confirmLeave,
            ownerLeaveSheet = dlg.ownerLeaveSheet || info.leaveFailure?.code == "owner_must_transfer",
            dissolveDialog = dlg.dissolveDialog,
            dissolving = dlg.dissolving,
            dissolveFailure = dlg.dissolveFailure,
            avatarPath = dlg.avatarPath,
            avatarSaving = dlg.avatarSaving,
            avatarInvalid = dlg.avatarInvalid,
            avatarFailure = dlg.avatarFailure
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), MlsInfoUi())

    fun onAction(action: MlsInfoAction) {
        val target = current
        when (action) {
            is MlsInfoAction.Open -> open(action.account, action.groupId)
            MlsInfoAction.Refresh -> if (remote.value.removal == null) target?.let { session.loadInfo(it.account, it.group) }
            MlsInfoAction.AskLeave -> if (target != null) {
                if (remote.value.owner && remote.value.ownerTransfer) {
                    dialogs.value = dialogs.value.copy(ownerLeaveSheet = true)
                } else {
                    dialogs.value = dialogs.value.copy(confirmLeave = true)
                }
            }
            MlsInfoAction.CancelLeave -> dialogs.value = dialogs.value.copy(confirmLeave = false)
            MlsInfoAction.ConfirmLeave -> {
                dialogs.value = dialogs.value.copy(confirmLeave = false)
                if (remote.value.removal == null) target?.let { session.leaveGroup(it.account, it.group) }
            }
            MlsInfoAction.DismissOwnerLeave -> {
                dialogs.value = dialogs.value.copy(ownerLeaveSheet = false)
                target?.let { session.clearLeaveFailure(it.account, it.group) }
            }
            MlsInfoAction.Transfer -> {
                dialogs.value = dialogs.value.copy(ownerLeaveSheet = false)
                target?.let {
                    session.clearLeaveFailure(it.account, it.group)
                    channel.send(MlsInfoEvent.Transfer(it.account, it.group))
                }
            }
            MlsInfoAction.AskDissolve -> {
                dialogs.value = dialogs.value.copy(ownerLeaveSheet = false, dissolveDialog = true, dissolveFailure = null)
                target?.let { session.clearLeaveFailure(it.account, it.group) }
            }
            MlsInfoAction.CancelDissolve -> if (!dialogs.value.dissolving) {
                dialogs.value = dialogs.value.copy(dissolveDialog = false, dissolveFailure = null)
            }
            MlsInfoAction.ConfirmDissolve -> if (target != null && remote.value.owner && !dialogs.value.dissolving) {
                dialogs.value = dialogs.value.copy(dissolving = true, dissolveFailure = null)
                viewModelScope.launch {
                    when (val res = session.dissolveGroup(target.account, target.group)) {
                        is ClientResult.Ready -> {
                            dialogs.value = dialogs.value.copy(
                                dissolveDialog = false,
                                dissolving = false,
                                dissolveFailure = null
                            )
                        }
                        is ClientResult.Failed -> {
                            dialogs.value = dialogs.value.copy(
                                dissolving = false,
                                dissolveFailure = MlsFailure.of(res.problem)
                            )
                        }
                        is ClientResult.Unavailable -> {
                            dialogs.value = dialogs.value.copy(
                                dissolving = false,
                                dissolveFailure = MlsFailure.UNAVAILABLE
                            )
                        }
                    }
                }
            }
            MlsInfoAction.Bans -> target?.let { channel.send(MlsInfoEvent.Bans(it.account, it.group)) }
            MlsInfoAction.Invites -> target?.let { channel.send(MlsInfoEvent.Invites(it.account, it.group)) }
            MlsInfoAction.Members -> if (remote.value.removal == null) {
                target?.let { channel.send(MlsInfoEvent.Members(it.account, it.group)) }
            }
            MlsInfoAction.Requests -> target?.let { channel.send(MlsInfoEvent.Requests(it.account, it.group)) }
            MlsInfoAction.Settings -> target?.let { channel.send(MlsInfoEvent.Settings(it.account, it.group)) }
            is MlsInfoAction.Push -> target?.let { session.setPush(it.account, it.group, action.push) }
            MlsInfoAction.PickAvatar -> if (target != null && remote.value.admin.settingsEntry && !remote.value.readOnly) {
                dialogs.value = dialogs.value.copy(avatarInvalid = false, avatarFailure = null)
                channel.send(MlsInfoEvent.PickAvatar)
            }
            is MlsInfoAction.UploadAvatar -> if (target != null && remote.value.admin.settingsEntry && !remote.value.readOnly) {
                dialogs.value = dialogs.value.copy(avatarSaving = true, avatarInvalid = false, avatarFailure = null)
                viewModelScope.launch {
                    val png = withContext(Dispatchers.Default) { MlsGroupAvatarCodec.encodeSquarePng(action.bytes) }
                    if (png == null) {
                        dialogs.value = dialogs.value.copy(avatarSaving = false, avatarInvalid = true, avatarFailure = null)
                        return@launch
                    }
                    when (val res = session.uploadAvatar(target.account, target.group, png)) {
                        is ClientResult.Ready -> {
                            val file = (session.loadAvatar(target.account, target.group) as? ClientResult.Ready)?.value
                            loadedAvatarId = res.value.avatar?.avatarId
                            dialogs.value = dialogs.value.copy(
                                avatarPath = file?.path,
                                avatarSaving = false,
                                avatarInvalid = false,
                                avatarFailure = null
                            )
                        }
                        is ClientResult.Failed -> {
                            dialogs.value = dialogs.value.copy(avatarSaving = false, avatarFailure = MlsFailure.of(res.problem))
                        }
                        is ClientResult.Unavailable -> {
                            dialogs.value = dialogs.value.copy(avatarSaving = false, avatarFailure = MlsFailure.UNAVAILABLE)
                        }
                    }
                }
            }
            MlsInfoAction.ClearAvatar -> if (target != null && remote.value.admin.settingsEntry && !remote.value.readOnly) {
                dialogs.value = dialogs.value.copy(avatarSaving = true, avatarInvalid = false, avatarFailure = null)
                viewModelScope.launch {
                    when (val res = session.clearAvatar(target.account, target.group)) {
                        is ClientResult.Ready -> {
                            loadedAvatarId = null
                            dialogs.value = dialogs.value.copy(avatarPath = null, avatarSaving = false, avatarFailure = null)
                        }
                        is ClientResult.Failed -> {
                            dialogs.value = dialogs.value.copy(avatarSaving = false, avatarFailure = MlsFailure.of(res.problem))
                        }
                        is ClientResult.Unavailable -> {
                            dialogs.value = dialogs.value.copy(avatarSaving = false, avatarFailure = MlsFailure.UNAVAILABLE)
                        }
                    }
                }
            }
            MlsInfoAction.Back -> channel.send(MlsInfoEvent.Back)
        }
    }

    private fun open(account: String, group: String) {
        if (current?.account == account && current?.group == group) return
        current = Ids(account, group)
        channel.reopened()
        requestedFirst = false
        loadedAvatarId = null
        dialogs.value = Dialogs()
        session.watch(account)
        session.loadInfo(account, group)
        lockWatch?.cancel()
        lockWatch = dropOnLock(session, account) {
            // The app lock engaged or the account went away: the leave confirmation closes, nothing is kept and the page closes.
            dialogs.value = Dialogs()
            remote.value = MlsInfoUi()
            collector?.cancel()
            current = null
            channel.lockBack(MlsInfoEvent.Back)
        }
        collector?.cancel()
        collector = viewModelScope.launch {
            combine(
                session.info(account, group),
                session.timeline(account, group),
                session.admin(account, group)
            ) { info, timeline, admin ->
                Triple(info, timeline, admin)
            }.collect { (info, timeline, admin) ->
                val eligible = MlsAdminRules.requestsEligible(info.group, timeline.readOnly)
                if (eligible && !requestedFirst && !admin.requests.loaded && !admin.requests.loading) {
                    requestedFirst = true
                    session.loadRequests(account, group)
                }
                val avatarId = info.group?.avatar?.avatarId
                if (avatarId == null) {
                    if (loadedAvatarId != null || dialogs.value.avatarPath != null) {
                        loadedAvatarId = null
                        dialogs.value = dialogs.value.copy(avatarPath = null)
                    }
                } else if (avatarId != loadedAvatarId) {
                    loadedAvatarId = avatarId
                    viewModelScope.launch {
                        val file = (session.loadAvatar(account, group) as? ClientResult.Ready)?.value
                        if (current?.account == account && current?.group == group) {
                            dialogs.value = dialogs.value.copy(avatarPath = file?.path)
                        }
                    }
                }
                remote.value = map(info, timeline, admin)
            }
        }
    }

    private fun map(info: MlsInfoState, timeline: MlsTimelineState, admin: MlsAdminState): MlsInfoUi {
        val readOnly = timeline.readOnly != null
        // Out of the group: the name and the notice only; nothing that describes the group or acts on it.
        if (readOnly) {
            return MlsInfoUi(
                known = info.group != null,
                name = info.group?.name,
                loading = info.loading,
                left = timeline.readOnly == MlsReadOnly.LEFT,
                readOnly = true,
                removal = timeline.readOnly,
                ownerTransfer = session.ownerTransfer
            )
        }
        val group = info.group
        val isAdmin = group != null && !readOnly && MlsAdminRules.isAdmin(group.myRole)
        val syncing = !readOnly && (group?.isSyncing == true || info.failure?.isSyncingRefusal == true)
        val requests: MlsRequestsState = admin.requests
        val requestsEligible = MlsAdminRules.requestsEligible(group, timeline.readOnly)
        val showRequestsEntry = requestsEligible && (
            !requests.loaded ||
                requests.loadFailure != null ||
                requests.rows.isNotEmpty() ||
                requests.cursor != null
            )
        val warnings = if (readOnly) emptyList<MlsGroupWarning>() else MlsAdminRules.visibleWarnings(admin.warnings, group?.myRole)
        return MlsInfoUi(
            known = group != null,
            name = group?.name,
            members = group?.members ?: 0,
            agents = group?.agents ?: 0,
            approval = group?.approval ?: false,
            push = group?.push ?: MlsGroupPush.UNKNOWN,
            hostNode = group?.hostNode,
            hostIpVisible = group?.hostIpVisible ?: false,
            canInvite = isAdmin,
            loading = info.loading,
            failure = info.failure?.takeUnless { it.isSyncingRefusal },
            leaving = info.leaving,
            leaveFailure = info.leaveFailure,
            left = timeline.readOnly == MlsReadOnly.LEFT,
            readOnly = readOnly,
            owner = group?.myRole == MlsGroupRole.OWNER,
            removal = null,
            ownerTransfer = session.ownerTransfer,
            syncing = syncing,
            admin = MlsInfoAdminUi(
                requestCount = if (requestsEligible) requests.rows.size.takeIf { it > 0 } else null,
                requestsEntry = showRequestsEntry,
                requestsMore = requests.cursor != null,
                settingsEntry = isAdmin,
                push = if (group != null && !readOnly) MlsPushUi(group.push, admin.pushSaving, admin.pushFailure) else null,
                commitQuota = group?.quotaCommit?.takeIf { !readOnly && MlsAdminRules.quotaLineVisible(it) }
                    ?.let { MlsQuotaLineUi(it.remaining, it.limit, it.firstDay, it.resetsAt) },
                privacyDelay = group != null && !readOnly && group.privacyDelayArmed,
                warnings = warnings.toImmutableList(),
                hintActions = group != null && !readOnly
            )
        )
    }

    private companion object {
        const val STOP_MS = 5_000L
    }
}
