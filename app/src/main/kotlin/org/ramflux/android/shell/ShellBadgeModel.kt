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
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ConversationDirectoryRepository
import org.ramflux.data.ConversationSummary
import org.ramflux.data.MlsGroupListState
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.appLockCovers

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
 * Computes shell tab unread counts from the first directory page and live MLS group list state.
 * When [mlsGroups] is loaded, its live group counts supersede the directory snapshot's group rows so
 * reading a group updates both tabs immediately.
 */
internal fun computeShellBadges(directoryRows: List<ConversationSummary>, mlsGroups: MlsGroupListState?): ShellBadges {
    val groupsUnread = if (mlsGroups != null && mlsGroups.loaded) {
        mlsGroups.rows.fold(0uL) { acc, row -> saturatingAdd(acc, row.unread.coerceAtLeast(0L).toULong()) }
    } else {
        directoryRows.asSequence()
            .filter { it.group && !it.archived && !it.muted }
            .fold(0uL) { acc, row -> saturatingAdd(acc, unreadContribution(row)) }
    }
    val directUnread = directoryRows.asSequence()
        .filter { !it.group && !it.archived && !it.muted }
        .fold(0uL) { acc, row -> saturatingAdd(acc, unreadContribution(row)) }
    return ShellBadges(
        messages = saturatingAdd(directUnread, groupsUnread),
        groups = groupsUnread
    )
}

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

    @OptIn(ExperimentalCoroutinesApi::class)
    val badges: StateFlow<ShellBadges> = session.status
        .map { (it.phase == ClientPhase.OPEN && !it.suspended && !it.appLockCovers()) to it.generation }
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
                combine(directoryRows(account), mlsGroups.groups(account)) { rows, groups ->
                    computeShellBadges(rows, groups)
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), ShellBadges())

    private suspend fun activeAccount(): String? {
        val catalog = (settledAccounts(accounts, session) as? ClientResult.Ready)?.value ?: return null
        return catalog.accounts.singleOrNull { it.id == catalog.activeId && it.unlocked }?.id
    }

    private fun directoryRows(account: String): Flow<List<ConversationSummary>> = flow {
        emit(emptyList())
        while (true) {
            merge(flowOf(Unit), conversations.changes(account).map { })
                .conflate()
                .collect {
                    val page = (conversations.page(account, null) as? ClientResult.Ready)?.value
                    if (page != null) emit(page.rows)
                }
            delay(RESUBSCRIBE_MS)
        }
    }
}

private const val MAX_TAB_BADGE = 99uL
private const val RESUBSCRIBE_MS = 2_000L
private const val STOP_MS = 5_000L
