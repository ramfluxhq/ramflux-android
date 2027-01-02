// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.mlsgroups

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsBanEntry
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.bansSnapshot
import org.ramflux.data.loadBans
import org.ramflux.data.unbanMember

@Immutable
data class MlsBanRowUi(
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val bannedAt: Long? = null,
    val unbanning: Boolean = false
) {
    override fun toString() = "MlsBanRowUi(<redacted>)"
}

@Immutable
data class MlsBansUi(
    val rows: ImmutableList<MlsBanRowUi> = persistentListOf(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val failure: MlsFailure? = null,
    val confirmUnban: MlsBanRowUi? = null,
    val notice: String? = null
) {
    override fun toString() = "MlsBansUi(<redacted>)"
}

sealed interface MlsBansAction {
    data class Open(val account: String, val groupId: String) : MlsBansAction
    data object Refresh : MlsBansAction
    data class AskUnban(val row: MlsBanRowUi) : MlsBansAction
    data object CancelUnban : MlsBansAction
    data object ConfirmUnban : MlsBansAction
    data object Back : MlsBansAction
}

sealed interface MlsBansEvent {
    data object Back : MlsBansEvent
}

/**
 * Banned members screen backed directly by Core `bd16a383d`'s `group.bans.list` and `group.member.unban`
 * (no 30-day history fallback needed).
 */
@HiltViewModel
class MlsBansViewModel @Inject constructor(private val session: MlsGroupSession) : ViewModel() {
    private var account: String? = null
    private var groupId: String? = null
    private var lockWatch: Job? = null
    private var loadJob: Job? = null
    private var unbanJob: Job? = null
    private val mutable = MutableStateFlow(MlsBansUi())
    val state: StateFlow<MlsBansUi> = mutable.asStateFlow()
    private val channel = MlsScreenEvents<MlsBansEvent>()
    val events = channel.flow

    fun onAction(action: MlsBansAction) {
        when (action) {
            is MlsBansAction.Open -> open(action.account, action.groupId)
            MlsBansAction.Refresh -> refresh()
            is MlsBansAction.AskUnban -> mutable.update { it.copy(confirmUnban = action.row) }
            MlsBansAction.CancelUnban -> mutable.update { it.copy(confirmUnban = null) }
            MlsBansAction.ConfirmUnban -> confirmUnban()
            MlsBansAction.Back -> channel.send(MlsBansEvent.Back)
        }
    }

    private fun open(acc: String, group: String) {
        if (account == acc && groupId == group) return
        account = acc
        groupId = group
        channel.reopened()
        val cached = session.bansSnapshot(acc, group)
        if (cached.loaded) {
            mutable.value = MlsBansUi(
                rows = cached.items.map { it.toRow() }.toImmutableList(),
                loading = true,
                loaded = true
            )
        }
        lockWatch?.cancel()
        lockWatch = dropOnLock(session, acc) {
            loadJob?.cancel()
            unbanJob?.cancel()
            account = null
            groupId = null
            mutable.value = MlsBansUi()
            channel.lockBack(MlsBansEvent.Back)
        }
        refresh()
    }

    private fun refresh() {
        val a = account ?: return
        val g = groupId ?: return
        mutable.update { it.copy(loading = true, failure = null) }
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            when (val res = session.loadBans(a, g)) {
                is ClientResult.Ready -> mutable.update {
                    it.copy(
                        rows = res.value.items.map { entry -> entry.toRow() }.toImmutableList(),
                        loading = false,
                        loaded = true,
                        failure = null
                    )
                }
                is ClientResult.Failed -> mutable.update {
                    it.copy(loading = false, loaded = true, failure = MlsFailure.of(res.problem))
                }
                is ClientResult.Unavailable -> mutable.update {
                    it.copy(loading = false, loaded = true, failure = MlsFailure.UNAVAILABLE)
                }
            }
        }
    }

    private fun confirmUnban() {
        val a = account ?: return
        val g = groupId ?: return
        val target = mutable.value.confirmUnban ?: return
        mutable.update { cur ->
            cur.copy(
                confirmUnban = null,
                rows = cur.rows.map { if (it.anchor == target.anchor) it.copy(unbanning = true) else it }.toImmutableList()
            )
        }
        unbanJob?.cancel()
        unbanJob = viewModelScope.launch {
            when (val res = session.unbanMember(a, g, target.anchor)) {
                is ClientResult.Ready -> mutable.update { cur ->
                    cur.copy(
                        rows = cur.rows.filterNot { it.anchor == target.anchor }.toImmutableList(),
                        notice = if (res.value.applied) target.display ?: "" else null
                    )
                }
                is ClientResult.Failed -> mutable.update { cur ->
                    cur.copy(
                        rows = cur.rows.map { if (it.anchor == target.anchor) it.copy(unbanning = false) else it }.toImmutableList(),
                        failure = MlsFailure.of(res.problem)
                    )
                }
                is ClientResult.Unavailable -> mutable.update { cur ->
                    cur.copy(
                        rows = cur.rows.map { if (it.anchor == target.anchor) it.copy(unbanning = false) else it }.toImmutableList(),
                        failure = MlsFailure.UNAVAILABLE
                    )
                }
            }
        }
    }

    private fun MlsBanEntry.toRow() = MlsBanRowUi(anchor = anchor, display = display, aiFlag = aiFlag, bannedAt = bannedAt)

    override fun onCleared() {
        mutable.value = MlsBansUi()
    }
}
