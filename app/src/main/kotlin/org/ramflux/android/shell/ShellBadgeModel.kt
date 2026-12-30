// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.android.shell

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ConversationChange
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroupListState
import org.ramflux.data.MlsGroupLiveState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.NotepadSpec
import org.ramflux.data.appLockCovers
import org.ramflux.data.isLive

/** Unread counts rendered on the top-level shell navigation tabs. */
data class ShellBadges(
    val messages: ULong = 0uL,
    val groups: ULong = 0uL
)

/** Formats a tab unread count as a compact badge pill, returning null when zero. */
internal fun formatTabBadge(count: ULong, overflowLabel: String): String? = when {
    count == 0uL -> null
    count > MAX_TAB_BADGE -> overflowLabel
    else -> count.toString()
}

/**
 * Computes shell tab unread counts from the first directory page, live MLS group list state, and live
 * per-group MLS snapshots. When [mlsGroups] is loaded, its live group counts supersede the directory snapshot's
 * group rows; even before [mlsGroups] has loaded `group.list` (e.g., when a group is opened directly from Chats),
 * newer per-group entries in [mlsLiveStates] supersede stale directory group unread counts immediately.
 */
internal fun computeShellBadges(
    directoryRows: List<ConversationSummary>,
    mlsGroups: MlsGroupListState?,
    mlsLiveStates: Map<String, MlsGroupLiveState> = emptyMap(),
    directoryMlsRevision: Long = 0L
): ShellBadges {
    val groupsUnread = if (mlsGroups != null && mlsGroups.loaded) {
        mlsGroups.rows.asSequence()
            .fold(0uL) { acc, row ->
                val live = mlsLiveStates[row.groupId]
                val useLive = live != null && live.readLogSeq > row.readLogSeq && live.lastLogSeq >= row.lastLogSeq
                val archived = live?.archived ?: row.archived
                val hidden = live?.hidden ?: row.hidden
                val muted = live?.muted ?: (row.push == MlsGroupPush.NONE)
                if (archived || hidden || muted) {
                    acc
                } else {
                    val unread = if (useLive) live.unread else row.unread
                    saturatingAdd(acc, unread.coerceAtLeast(0L).toULong())
                }
            }
    } else {
        directoryRows.asSequence()
            .filter { it.group && !it.archived && !it.hidden }
            .fold(0uL) { acc, row ->
                val live = row.groupId?.let { mlsLiveStates[it] }
                val liveActivitySec = live?.lastActivityAt?.let(::normalizeEpochSeconds)
                val rowActivity = row.lastActivity
                val useLive = live != null && (
                    live.revision > directoryMlsRevision ||
                        (liveActivitySec != null && (rowActivity == null || liveActivitySec > rowActivity))
                    )
                if (useLive) {
                    val muted = live.muted ?: row.muted
                    if (live.archived || live.hidden || muted) acc else saturatingAdd(acc, live.unread.coerceAtLeast(0L).toULong())
                } else if (!row.muted) {
                    saturatingAdd(acc, unreadContribution(row))
                } else {
                    acc
                }
            }
    }
    val directUnread = directoryRows.asSequence()
        .filter { row ->
            !row.group && !row.archived && !row.hidden && !row.muted &&
                !row.isNotepad && !row.notificationSuppressed && !NotepadSpec.isNotepadId(row.id)
        }
        .fold(0uL) { acc, row -> saturatingAdd(acc, unreadContribution(row)) }
    return ShellBadges(
        messages = saturatingAdd(directUnread, groupsUnread),
        groups = groupsUnread
    )
}

private fun normalizeEpochSeconds(value: Long): Long =
    if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

private fun unreadContribution(row: ConversationSummary): ULong = when {
    row.unread > 0uL -> row.unread
    row.isUnread -> 1uL
    else -> 0uL
}

private fun saturatingAdd(a: ULong, b: ULong): ULong = if (ULong.MAX_VALUE - a < b) ULong.MAX_VALUE else a + b

/**
 * Observes unread counts for the active unlocked account to drive badges on [RamfluxShell].
 * Emits zeroed [ShellBadges] whenever the session is closed, suspended, or covered by the app lock.
 */
@HiltViewModel
class ShellBadgeModel @Inject constructor(
    private val session: ClientSessionRepository,
    private val accounts: AccountAccessRepository,
    private val conversations: ConversationDirectoryRepository,
    private val mlsGroups: MlsGroupSession
) : ViewModel() {

    private data class DirectorySnapshot(
        val rows: List<ConversationSummary> = emptyList(),
        val mlsRevision: Long = 0L
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    val badges: StateFlow<ShellBadges> = session.status
        .map { (it.isLive() && !it.appLockCovers()) to it.generation }
        .distinctUntilChanged()
        .flatMapLatest { (live, _) ->
            if (!live) {
                flowOf(null)
            } else {
                merge(flowOf(Unit), accounts.revisions.map { }).map { activeAccount() }
            }
        }
        .distinctUntilChanged()
        .flatMapLatest { account ->
            if (account == null) {
                flowOf(ShellBadges())
            } else {
                combine(directorySnapshots(account), mlsGroups.groups(account), mlsGroups.liveStates(account)) { snapshot, groups, live ->
                    computeShellBadges(snapshot.rows, groups, live, snapshot.mlsRevision)
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), ShellBadges())

    private suspend fun activeAccount(): String? {
        val catalog = (settledAccounts(accounts, session) as? ClientResult.Ready)?.value ?: return null
        return catalog.accounts.singleOrNull { it.id == catalog.activeId && it.unlocked }?.id
    }

    private fun directorySnapshots(account: String): Flow<DirectorySnapshot> = flow {
        var cached = emptyList<ConversationSummary>()
        var lastPageMlsRevision = 0L
        emit(DirectorySnapshot())
        while (true) {
            merge(
                flowOf<ConversationChange?>(null),
                conversations.changes(account).map { (it as? ClientResult.Ready)?.value }
            )
                .conflate()
                .collect { change ->
                    val revBeforePage = mlsGroups.revision(account)
                    val page = (conversations.page(account, null) as? ClientResult.Ready)?.value
                    if (page != null) {
                        cached = page.rows
                        lastPageMlsRevision = revBeforePage
                        emit(DirectorySnapshot(cached, lastPageMlsRevision))
                    } else if (change != null) {
                        val updated = applyDirectoryChange(cached, change)
                        if (updated != null) {
                            cached = updated
                            emit(DirectorySnapshot(cached, lastPageMlsRevision))
                        }
                    }
                }
            delay(RESUBSCRIBE_MS)
        }
    }

    private fun applyDirectoryChange(rows: List<ConversationSummary>, change: ConversationChange): List<ConversationSummary>? =
        when (change) {
            is ConversationChange.Upsert -> rows.filterNot { it.id == change.row.id } + change.row
            is ConversationChange.Remove -> rows.filterNot { it.id == change.id }
            ConversationChange.Requests, ConversationChange.Reload -> null
        }
}

private const val MAX_TAB_BADGE = 99uL
private const val RESUBSCRIBE_MS = 2_000L
private const val STOP_MS = 5_000L
private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L
