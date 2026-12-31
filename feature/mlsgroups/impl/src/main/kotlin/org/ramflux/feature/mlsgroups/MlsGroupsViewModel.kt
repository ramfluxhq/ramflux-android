// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.MlsGroupDeepLink
import org.ramflux.data.MlsGroupListState
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsJoinOutcome
import org.ramflux.data.MlsJoinState
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.cancelPendingJoin
import org.ramflux.data.isLive
import org.ramflux.data.loadAvatar

/**
 * The groups list and its join sheet. It owns no call: every call runs in the process-wide [MlsGroupSession], so a result is
 * recorded when this screen is gone. The join field is plain view state: it is never saved, restored or logged (S1), and it is
 * cleared when the sheet closes and after a join.
 */
@HiltViewModel
class MlsGroupsViewModel(
    private val session: MlsGroupSession,
    private val clock: () -> Long = System::currentTimeMillis,
    private val accounts: AccountAccessRepository? = null,
    private val clientSession: ClientSessionRepository? = null
) : ViewModel() {
    @Inject constructor(
        session: MlsGroupSession,
        accounts: AccountAccessRepository,
        clientSession: ClientSessionRepository
    ) : this(session, System::currentTimeMillis, accounts, clientSession)

    private data class Sheet(
        val open: Boolean = false,
        val link: String = "",
        val cancelRequestId: String? = null,
        val menuGroupId: String? = null,
        val confirmDeleteGroupId: String? = null,
        val deletingGroup: Boolean = false
    )

    private val account = MutableStateFlow<String?>(null)
    val currentAccount: StateFlow<String?> = account
    private val sheet = MutableStateFlow(Sheet())
    private val avatarPaths = MutableStateFlow<Map<String, String>>(emptyMap())
    private val loadedAvatarIds = mutableMapOf<String, String>()
    private var lockWatch: Job? = null
    private var reopening: Job? = null
    private val channel = MlsScreenEvents<MlsGroupsEvent>()
    val events = channel.flow

    @OptIn(ExperimentalCoroutinesApi::class)
    private val remote = account.flatMapLatest { id ->
        if (id == null) {
            flowOf(Triple(MlsGroupListState(), MlsJoinState(), emptyMap()))
        } else {
            combine(session.groups(id), session.join(id), session.resolvedAvatars(id)) { l, j, av -> Triple(l, j, av) }
        }
    }

    val state: StateFlow<MlsGroupsState> = combine(remote, sheet, avatarPaths) { (list, join, sessionAvatars), sheet, avatars ->
        val mergedAvatars = LinkedHashMap<String, String>(avatars)
        for ((gid, resolved) in sessionAvatars) {
            mergedAvatars[gid] = resolved.path
        }
        build(list, join, sheet, mergedAvatars)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), MlsGroupsState())

    init {
        // A joined group clears the field (the result line stays); fetch local PNG paths for groups with avatars.
        viewModelScope.launch {
            remote.collect { (list, join, sessionAvatars) ->
                if (join.outcome is MlsJoinOutcome.Joined && sheet.value.link.isNotEmpty()) {
                    sheet.value = sheet.value.copy(link = "")
                }
                val acc = account.value ?: return@collect
                list.rows.forEach { row ->
                    val avatarId = row.avatar?.avatarId
                    val sessionResolved = sessionAvatars[row.groupId]
                    if (avatarId == null) {
                        if (loadedAvatarIds.remove(row.groupId) != null || row.groupId in avatarPaths.value) {
                            avatarPaths.value = avatarPaths.value - row.groupId
                        }
                    } else if (sessionResolved != null && sessionResolved.avatarId == avatarId) {
                        loadedAvatarIds[row.groupId] = avatarId
                        if (avatarPaths.value[row.groupId] != sessionResolved.path) {
                            avatarPaths.value = avatarPaths.value + (row.groupId to sessionResolved.path)
                        }
                    } else if (loadedAvatarIds[row.groupId] != avatarId) {
                        loadedAvatarIds[row.groupId] = avatarId
                        avatarPaths.value = avatarPaths.value - row.groupId
                        viewModelScope.launch {
                            val file = (session.loadAvatar(acc, row.groupId) as? ClientResult.Ready)?.value
                            val path = file?.path
                            if (account.value == acc && loadedAvatarIds[row.groupId] == avatarId) {
                                avatarPaths.value = if (path != null) {
                                    avatarPaths.value + (row.groupId to path)
                                } else {
                                    avatarPaths.value - row.groupId
                                }
                            }
                        }
                    }
                }
            }
        }
        if (accounts != null && clientSession != null) {
            suspend fun syncActiveAccount(forceReload: Boolean = false) {
                if (!clientSession.status.value.isLive()) return
                val active = (accounts.list() as? ClientResult.Ready)?.value?.let { catalog ->
                    catalog.accounts.firstOrNull { it.id == catalog.activeId && it.unlocked }?.id
                } ?: return
                if (!clientSession.status.value.isLive()) return
                if (forceReload || account.value != active || state.value.failure != null) {
                    onAction(MlsGroupsAction.Open(active))
                }
            }
            viewModelScope.launch {
                var wasPausedWhileOpen = false
                clientSession.status
                    .map { Triple(it.phase, it.generation, it.isLive()) }
                    .distinctUntilChanged()
                    .collect { (phase, _, live) ->
                        if (!live) {
                            wasPausedWhileOpen = phase == ClientPhase.OPEN
                            return@collect
                        }
                        val resumedFromSuspend = wasPausedWhileOpen
                        wasPausedWhileOpen = false
                        syncActiveAccount(forceReload = resumedFromSuspend)
                    }
            }
            viewModelScope.launch {
                accounts.revisions.collect {
                    syncActiveAccount()
                }
            }
        }
    }

    private fun build(list: MlsGroupListState, join: MlsJoinState, sheet: Sheet, avatars: Map<String, String>): MlsGroupsState {
        val now = clock()
        val mappedRows = list.rows
            .filter { !it.hidden && !it.archived }
            .map {
                val last = it.lastPost
                val isVoice = last?.voiceNote == true
                val voiceDuration = if (isVoice && last != null) {
                    org.ramflux.data.VoiceNoteSpec.resolvePreviewDuration(last.durationMs, last.durationText)
                } else {
                    null
                }
                val snippet = if (isVoice) {
                    null
                } else {
                    last?.snippet?.takeIf { text ->
                        text.isNotBlank() && !MlsGroupDeepLink.startsWithJoinLink(text)
                    }
                }
                MlsGroupRowUi(
                    it.groupId, it.name, it.members, it.agents, it.lastActivityAt, it.unread, it.unreadMentions,
                    snippet, it.catchUp != org.ramflux.data.MlsGroupCatchUp.IDLE,
                    avatarPath = if (it.avatar != null) avatars[it.groupId] else null,
                    avatarId = it.avatar?.avatarId,
                    syncing = it.isSyncing,
                    attachmentPreview = !isVoice && snippet == null && last?.kind == MlsGroupPostKind.ATTACHMENT,
                    voiceNotePreview = isVoice,
                    voiceNoteDuration = voiceDuration,
                    pinned = it.pinned
                )
            }.toImmutableList()
        return MlsGroupsState(
            rows = mappedRows,
            pending = join.pending.filter { (it.expiresAt ?: Long.MAX_VALUE) > now }
                .map { MlsPendingRowUi(it.requestId, it.reason, it.expiresAt) }.toImmutableList(),
            loading = list.loading,
            loadingMore = list.loadingMore,
            loaded = list.loaded,
            failure = list.failure,
            join = if (sheet.open) {
                MlsJoinSheetUi(sheet.link, join.inFlight, join.outcome?.let(::result))
            } else {
                null
            },
            confirmCancelRequestId = sheet.cancelRequestId,
            menuGroup = sheet.menuGroupId?.let { gid -> mappedRows.firstOrNull { it.id == gid } },
            confirmDeleteGroup = sheet.confirmDeleteGroupId?.let { gid -> mappedRows.firstOrNull { it.id == gid } },
            deletingGroup = sheet.deletingGroup
        )
    }

    private fun result(outcome: MlsJoinOutcome): MlsJoinResultUi = when (outcome) {
        is MlsJoinOutcome.Joined -> MlsJoinResultUi.Joined(outcome.groupId)
        is MlsJoinOutcome.Pending -> MlsJoinResultUi.Pending(outcome.record.reason, outcome.record.expiresAt)
        is MlsJoinOutcome.Refused -> MlsJoinResultUi.Refused(
            outcome.refusal.reason,
            outcome.refusal.expiredAt,
            outcome.refusal.retryAfterSecs,
            outcome.refusal.groupId
        )
        is MlsJoinOutcome.Failed -> MlsJoinResultUi.Failed(outcome.failure)
    }

    fun onAction(action: MlsGroupsAction) {
        val id = account.value
        when (action) {
            is MlsGroupsAction.Open -> {
                if (account.value != action.account) channel.reopened()
                account.value = action.account
                lockWatch?.cancel()
                // The join sheet and the typed link close and are dropped when the lock engages or the account goes away. A list on
                // screen reads again (the session drops the read while the account is purged), so once the account is admitted the
                // list comes back instead of staying empty; a list not on screen reads on its next open.
                lockWatch = dropOnLock(session, action.account) {
                    sheet.value = Sheet()
                    if (channel.attached && clientSession?.status?.value?.isLive() != false) {
                        session.watch(action.account)
                        session.loadGroups(action.account)
                    }
                }
                if (clientSession?.status?.value?.isLive() != false) {
                    session.watch(action.account)
                    session.loadGroups(action.account)
                }
            }
            MlsGroupsAction.Refresh -> {
                val cs = clientSession
                if (cs != null && cs.status.value.phase != ClientPhase.OPEN) {
                    if (cs.status.value.phase != ClientPhase.OPENING && reopening?.isActive != true) {
                        reopening = viewModelScope.launch {
                            cs.foreground()
                            if (cs.status.value.isLive()) {
                                account.value?.let(session::loadGroups)
                            }
                        }
                    }
                } else if (cs == null || cs.status.value.isLive()) {
                    id?.let(session::loadGroups)
                }
            }
            MlsGroupsAction.LoadMore -> id?.let(session::loadMoreGroups)
            is MlsGroupsAction.OpenGroup -> id?.let {
                val resolvedName = action.name ?: state.value.rows.firstOrNull { r -> r.id == action.groupId }?.name
                channel.send(MlsGroupsEvent.OpenGroup(it, action.groupId, resolvedName))
            }
            MlsGroupsAction.NewGroup -> channel.send(MlsGroupsEvent.NewGroup)
            MlsGroupsAction.OpenJoin -> {
                sheet.value = Sheet(open = true)
                id?.let(session::joinSheetChanged)
            }
            is MlsGroupsAction.OpenJoinWithLink -> {
                sheet.value = Sheet(open = true, link = action.link)
                id?.let(session::joinSheetChanged)
            }
            MlsGroupsAction.CloseJoin -> {
                sheet.value = Sheet()
                id?.let(session::joinSheetChanged)
            }
            is MlsGroupsAction.Link -> if (sheet.value.open) sheet.value = Sheet(true, action.text)
            is MlsGroupsAction.Paste -> if (sheet.value.open) sheet.value = Sheet(true, action.text)
            MlsGroupsAction.Submit -> {
                val current = sheet.value
                // The button is disabled in flight; the session ignores a second tap as well.
                if (current.open && id != null) session.submitJoin(id, current.link)
            }
            is MlsGroupsAction.OpenJoined -> {
                sheet.value = Sheet()
                id?.let(session::joinSheetChanged)
                if (id != null && action.groupId != null) {
                    val resolvedName = state.value.rows.firstOrNull { r -> r.id == action.groupId }?.name
                    channel.send(MlsGroupsEvent.OpenGroup(id, action.groupId, resolvedName))
                }
            }
            is MlsGroupsAction.AskCancelPending -> sheet.value = sheet.value.copy(cancelRequestId = action.requestId)
            MlsGroupsAction.DismissCancelPending -> sheet.value = sheet.value.copy(cancelRequestId = null)
            MlsGroupsAction.ConfirmCancelPending -> {
                val reqId = sheet.value.cancelRequestId
                sheet.value = sheet.value.copy(cancelRequestId = null)
                if (id != null && reqId != null) {
                    viewModelScope.launch { session.cancelPendingJoin(id, reqId) }
                }
            }
            is MlsGroupsAction.OpenRowMenu -> sheet.value = sheet.value.copy(menuGroupId = action.groupId)
            MlsGroupsAction.DismissRowMenu -> sheet.value = sheet.value.copy(menuGroupId = null)
            is MlsGroupsAction.PinGroup -> {
                sheet.value = sheet.value.copy(menuGroupId = null)
                if (id != null) {
                    viewModelScope.launch { session.pinGroup(id, action.groupId, action.pinned) }
                }
            }
            is MlsGroupsAction.ArchiveGroup -> {
                sheet.value = sheet.value.copy(menuGroupId = null)
                if (id != null) {
                    viewModelScope.launch { session.archiveGroup(id, action.groupId, archived = true) }
                }
            }
            is MlsGroupsAction.HideGroup -> {
                sheet.value = sheet.value.copy(menuGroupId = null)
                if (id != null) {
                    viewModelScope.launch { session.hideGroup(id, action.groupId, hidden = true) }
                }
            }
            is MlsGroupsAction.AskDeleteGroup -> {
                sheet.value = sheet.value.copy(menuGroupId = null, confirmDeleteGroupId = action.groupId)
            }
            MlsGroupsAction.DismissDeleteGroup -> if (!sheet.value.deletingGroup) {
                sheet.value = sheet.value.copy(confirmDeleteGroupId = null)
            }
            MlsGroupsAction.ConfirmDeleteGroup -> {
                val gid = sheet.value.confirmDeleteGroupId
                if (id != null && gid != null && !sheet.value.deletingGroup) {
                    sheet.value = sheet.value.copy(deletingGroup = true)
                    viewModelScope.launch {
                        try {
                            session.purgeGroup(id, gid)
                        } finally {
                            sheet.value = sheet.value.copy(confirmDeleteGroupId = null, deletingGroup = false)
                        }
                    }
                }
            }
            MlsGroupsAction.Back -> channel.send(MlsGroupsEvent.Back)
        }
    }

    private companion object {
        const val STOP_MS = 5_000L
    }
}
