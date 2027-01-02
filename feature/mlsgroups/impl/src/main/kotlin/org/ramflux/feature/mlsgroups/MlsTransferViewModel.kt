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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ramflux.data.ClientResult
import org.ramflux.data.MlsFailure
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsScreenEvents
import org.ramflux.data.transferOwner

@Immutable
data class MlsTransferCandidateUi(
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean
) {
    override fun toString() = "MlsTransferCandidateUi(<redacted>)"
}

@Immutable
data class MlsTransferUi(
    val candidates: ImmutableList<MlsTransferCandidateUi> = persistentListOf(),
    val loading: Boolean = false,
    val transferring: Boolean = false,
    val selected: MlsTransferCandidateUi? = null,
    val failure: MlsFailure? = null
) {
    override fun toString() = "MlsTransferUi(<redacted>)"
}

sealed interface MlsTransferAction {
    data class Open(val account: String, val groupId: String) : MlsTransferAction
    data class Pick(val candidate: MlsTransferCandidateUi) : MlsTransferAction
    data object CancelConfirm : MlsTransferAction
    data object Confirm : MlsTransferAction
    data object Back : MlsTransferAction
}

sealed interface MlsTransferEvent {
    data object Transferred : MlsTransferEvent
    data object Back : MlsTransferEvent
}

/** 2-step ownership transfer (`group.owner.transfer`, owner only): pick active member, then confirm. */
@HiltViewModel
class MlsTransferViewModel @Inject constructor(private val session: MlsGroupSession) : ViewModel() {
    private var account: String? = null
    private var groupId: String? = null
    private var isOwner: Boolean = false
    private var collector: Job? = null
    private var lockWatch: Job? = null
    private var transferJob: Job? = null
    private val mutable = MutableStateFlow(MlsTransferUi())
    val state: StateFlow<MlsTransferUi> = mutable.asStateFlow()
    private val channel = MlsScreenEvents<MlsTransferEvent>()
    val events = channel.flow

    fun onAction(action: MlsTransferAction) {
        when (action) {
            is MlsTransferAction.Open -> open(action.account, action.groupId)
            is MlsTransferAction.Pick -> mutable.update { it.copy(selected = action.candidate, failure = null) }
            MlsTransferAction.CancelConfirm -> mutable.update { it.copy(selected = null) }
            MlsTransferAction.Confirm -> confirmTransfer()
            MlsTransferAction.Back -> channel.send(MlsTransferEvent.Back)
        }
    }

    private fun open(acc: String, group: String) {
        if (account == acc && groupId == group) return
        account = acc
        groupId = group
        val cachedInfo = session.infoSnapshot(acc, group)
        val cachedMembers = session.membersSnapshot(acc, group)
        isOwner = cachedInfo.group?.myRole == MlsGroupRole.OWNER
        if (cachedMembers.loaded) {
            mutable.value = MlsTransferUi(
                candidates = cachedMembers.rows.filterNot { m -> m.isMe }
                    .map { m -> MlsTransferCandidateUi(m.anchor, m.display, m.aiFlag) }
                    .toImmutableList(),
                loading = false
            )
        }
        channel.reopened()
        session.loadInfo(acc, group)
        session.loadMembers(acc, group)
        lockWatch?.cancel()
        lockWatch = dropOnLock(session, acc) {
            collector?.cancel()
            transferJob?.cancel()
            account = null
            groupId = null
            isOwner = false
            mutable.value = MlsTransferUi()
            channel.lockBack(MlsTransferEvent.Back)
        }
        collector?.cancel()
        collector = viewModelScope.launch {
            combine(session.members(acc, group), session.info(acc, group)) { members, info ->
                members to info
            }.collect { (members, info) ->
                isOwner = info.group?.myRole == MlsGroupRole.OWNER
                mutable.update {
                    it.copy(
                        candidates = members.rows.filterNot { m -> m.isMe }
                            .map { m -> MlsTransferCandidateUi(m.anchor, m.display, m.aiFlag) }
                            .toImmutableList(),
                        loading = members.loading
                    )
                }
            }
        }
    }

    private fun confirmTransfer() {
        val a = account ?: return
        val g = groupId ?: return
        val candidate = mutable.value.selected ?: return
        if (!isOwner) {
            mutable.update { it.copy(selected = null, failure = MlsFailure("not_owner")) }
            return
        }
        mutable.update { it.copy(transferring = true, failure = null) }
        transferJob?.cancel()
        transferJob = viewModelScope.launch {
            when (val res = session.transferOwner(a, g, candidate.anchor)) {
                is ClientResult.Ready -> {
                    mutable.update { it.copy(transferring = false, selected = null) }
                    channel.send(MlsTransferEvent.Transferred)
                }
                is ClientResult.Failed -> mutable.update {
                    it.copy(transferring = false, selected = null, failure = MlsFailure.of(res.problem))
                }
                is ClientResult.Unavailable -> mutable.update {
                    it.copy(transferring = false, selected = null, failure = MlsFailure.UNAVAILABLE)
                }
            }
        }
    }

    override fun onCleared() {
        mutable.value = MlsTransferUi()
    }
}
