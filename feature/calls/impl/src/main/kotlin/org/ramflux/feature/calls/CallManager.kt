// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.IdentityDirectoryRepository
import org.ramflux.data.MessageHistoryRepository

/** Process-wide snapshot of the currently live 1:1 call, surviving ViewModel destruction and back navigation. */
data class ActiveCallSnapshot(
    val accountId: String,
    val callId: String,
    val conversationId: String? = null,
    val peer: String = "",
    val stage: CallStage,
    val videoOffered: Boolean = false,
    val videoNegotiated: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val mediaStarted: Boolean = false,
    val answeredAtMonotonicMs: Long? = null,
    val peerAi: Boolean = false,
    val rawPeer: String = ""
) {
    val showReturnBar: Boolean
        get() = stage in RETURN_TO_CALL_STAGES

    override fun toString(): String = "ActiveCallSnapshot(<redacted>)"
}

internal val RETURN_TO_CALL_STAGES = setOf(
    CallStage.OUTGOING,
    CallStage.CONNECTING,
    CallStage.IN_CALL,
    CallStage.CONNECTION_LOST
)

/**
 * Process-scoped lifecycle owner for an active 1:1 voice/video call. Keeps [CallMediaEngine] and
 * [CallSystemController] alive across [CallSessionViewModel.onCleared] / navigation pops, shows an
 * in-app "Return to call" bar via [activeCall], drives lockscreen [IncomingCallActivity] actions,
 * and cleans up automatically when the remote peer ends the call while the call screen is closed.
 */
@Singleton
class CallManager internal constructor(
    private val calls: org.ramflux.data.CallDirectoryRepository,
    private val engine: CallMediaEngine,
    private val system: CallSystemController,
    private val scope: CoroutineScope,
    private val monotonicMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val peerLookup: CallPeerLookup = CallPeerLookup()
) {
    @Inject constructor(
        calls: org.ramflux.data.CallDirectoryRepository,
        engine: CallMediaEngine,
        system: CallSystemController,
        contacts: ContactDirectoryRepository,
        agents: AgentDirectoryRepository,
        identities: IdentityDirectoryRepository,
        history: MessageHistoryRepository
    ) : this(
        calls,
        engine,
        system,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        peerLookup = CallPeerLookup(contacts, agents, identities, history)
    )

    constructor(
        calls: org.ramflux.data.CallDirectoryRepository,
        engine: CallMediaEngine,
        system: CallSystemController
    ) : this(calls, engine, system, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    private val _activeCall = MutableStateFlow<ActiveCallSnapshot?>(null)
    val activeCall: StateFlow<ActiveCallSnapshot?> = _activeCall.asStateFlow()

    @Volatile private var uiAttached = false
    private var detachedWatchJob: Job? = null
    private var detachedPollJob: Job? = null

    init {
        ActiveCallGuard.registerEndCallHandler { hangUpAndTeardown() }
        scope.launch {
            CallNotificationBus.actions.collect { action ->
                if (uiAttached) return@collect
                when (action.command) {
                    CallNotificationCommand.DECLINE -> declineIncoming(action.accountId, action.callId)
                    CallNotificationCommand.HANGUP -> hangUp(action.accountId, action.callId)
                    CallNotificationCommand.ANSWER, CallNotificationCommand.ANSWER_VIDEO -> Unit
                }
            }
        }
    }

    /** Called when [CallSessionViewModel] attaches to the active call UI. */
    fun attachUi() {
        uiAttached = true
        stopDetachedWatch()
    }

    /** Updates the process-wide snapshot from [CallSessionViewModel]. */
    fun syncFromSession(snapshot: ActiveCallSnapshot?) {
        if (snapshot == null || snapshot.stage !in ACTIVE_CALL_STAGES) {
            _activeCall.value = null
            stopDetachedWatch()
            return
        }
        val previous = _activeCall.value?.takeIf { it.accountId == snapshot.accountId && it.callId == snapshot.callId }
        val anchor = when {
            snapshot.stage != CallStage.IN_CALL -> null
            else -> snapshot.answeredAtMonotonicMs ?: previous?.answeredAtMonotonicMs ?: monotonicMs()
        }
        _activeCall.value = snapshot.copy(answeredAtMonotonicMs = anchor)
    }

    /**
     * Called when [CallSessionViewModel.onCleared] runs while a call is still active: detaches video
     * surfaces, ensures local camera is released for privacy, and keeps audio, [CallForegroundService],
     * and remote-end monitoring alive in the application scope until the call ends or the user returns.
     */
    fun detachUiKeepAlive(snapshot: ActiveCallSnapshot, hadLocalVideo: Boolean = false) {
        uiAttached = false
        engine.setLocalPreviewSurface(null)
        engine.setRemoteVideoSurface(null)
        if (hadLocalVideo) {
            engine.setLocalVideo(false)
            scope.launch {
                calls.setVideo(snapshot.accountId, snapshot.callId, enabled = false)
            }
        }
        if (snapshot.stage !in ACTIVE_CALL_STAGES) {
            teardown()
            return
        }
        val previous = _activeCall.value?.takeIf { it.accountId == snapshot.accountId && it.callId == snapshot.callId }
        val anchor = if (snapshot.stage == CallStage.IN_CALL) {
            snapshot.answeredAtMonotonicMs ?: previous?.answeredAtMonotonicMs ?: monotonicMs()
        } else {
            null
        }
        _activeCall.value = snapshot.copy(localVideoEnabled = false, answeredAtMonotonicMs = anchor)
        startDetachedWatch(snapshot.accountId, snapshot.callId)
    }

    /** Toggles mute on the active call while the call screen is minimized. */
    fun toggleMute() {
        val current = _activeCall.value ?: return
        if (current.stage != CallStage.IN_CALL) return
        val next = !current.muted
        engine.setMuted(next)
        _activeCall.value = current.copy(muted = next)
    }

    /** Ends the currently active call from the persistent return-to-call bar. */
    fun hangUpActive() {
        val current = _activeCall.value ?: return
        hangUp(current.accountId, current.callId)
    }

    /** Reports an incoming ringing call detected during a background push wake before any Activity opens. */
    fun onIncomingCallDetected(accountId: String, record: CallRecord) {
        if (record.phase != CallPhase.INCOMING_RINGING) return
        val snapshot = ActiveCallSnapshot(
            accountId = accountId,
            callId = record.id,
            conversationId = record.conversation,
            peer = record.peer,
            stage = CallStage.INCOMING,
            videoOffered = record.video.offered,
            videoNegotiated = record.video.negotiated,
            rawPeer = record.peer
        )
        _activeCall.value = snapshot
        if (peerLookup.hasSources) {
            scope.launch {
                val resolved = peerLookup.resolve(accountId, record.peer, record.conversation)
                val current = _activeCall.value ?: return@launch
                if (current.accountId == accountId && current.callId == record.id) {
                    _activeCall.value = current.copy(
                        peer = resolved.displayName ?: current.peer,
                        peerAi = current.peerAi || resolved.isAi
                    )
                }
            }
        }
        system.onCallState(
            accountId = accountId,
            callId = record.id,
            stage = CallStage.INCOMING,
            localVideoActive = false,
            videoOffered = record.video.offered
        )
        if (!uiAttached) {
            startDetachedWatch(accountId, record.id)
        }
    }

    /** Declines an incoming ringing call directly (e.g., from lockscreen [IncomingCallActivity] or notification). */
    fun declineIncoming(accountId: String, callId: String) {
        val current = _activeCall.value
        val resolvedAccount = accountId.ifBlank { current?.accountId.orEmpty() }
        val resolvedCallId = callId.ifBlank { current?.callId.orEmpty() }
        if (resolvedAccount.isBlank() || resolvedCallId.isBlank()) {
            teardown()
            return
        }
        scope.launch {
            val list = (calls.list(resolvedAccount) as? ClientResult.Ready)?.value
            val row = list?.firstOrNull { it.id == resolvedCallId }
            if (row != null && row.phase == CallPhase.INCOMING_RINGING && row.canDecline) {
                calls.signal(resolvedAccount, CallSignal(UUID.randomUUID().toString(), row, decline = true))
            }
            teardown()
        }
    }

    /** Hangs up an active call directly when no [CallSessionViewModel] is attached. */
    fun hangUp(accountId: String, callId: String) {
        val current = _activeCall.value
        val resolvedAccount = accountId.ifBlank { current?.accountId.orEmpty() }
        val resolvedCallId = callId.ifBlank { current?.callId.orEmpty() }
        if (resolvedAccount.isBlank() || resolvedCallId.isBlank()) {
            teardown()
            return
        }
        scope.launch {
            val list = (calls.list(resolvedAccount) as? ClientResult.Ready)?.value
            val row = list?.firstOrNull { it.id == resolvedCallId }
            if (row != null && row.canHangup && row.phase != CallPhase.ENDED) {
                calls.signal(resolvedAccount, CallSignal(UUID.randomUUID().toString(), row, decline = false))
            }
            teardown()
        }
    }

    /** Suspends until any active call is hung up / declined and torn down cleanly. */
    suspend fun hangUpAndTeardown() {
        val current = _activeCall.value
        if (current != null) {
            val list = (calls.list(current.accountId) as? ClientResult.Ready)?.value
            val row = list?.firstOrNull { it.id == current.callId }
            if (row != null && row.phase != CallPhase.ENDED) {
                if (row.phase == CallPhase.INCOMING_RINGING && row.canDecline) {
                    calls.signal(current.accountId, CallSignal(UUID.randomUUID().toString(), row, decline = true))
                } else if (row.canHangup) {
                    calls.signal(current.accountId, CallSignal(UUID.randomUUID().toString(), row, decline = false))
                }
            }
        }
        if (current != null || ActiveCallGuard.isActive) {
            teardown()
        }
    }

    /** Stops media engine, foreground service, Telecom connection, and clears active call state. */
    fun teardown() {
        stopDetachedWatch()
        _activeCall.value = null
        ActiveCallGuard.setActive(false)
        engine.setPeerVideoEnabled(false)
        engine.stop()
        system.stop()
    }

    private fun startDetachedWatch(accountId: String, callId: String) {
        stopDetachedWatch()
        detachedWatchJob = scope.launch {
            calls.updates(accountId).collect {
                pollDetachedCall(accountId, callId)
            }
        }
        detachedPollJob = scope.launch {
            while (isActive && !uiAttached && _activeCall.value?.callId == callId) {
                delay(DETACHED_POLL_MS)
                if (!uiAttached && _activeCall.value?.callId == callId) {
                    pollDetachedCall(accountId, callId)
                }
            }
        }
    }

    private suspend fun pollDetachedCall(accountId: String, callId: String) {
        val list = (calls.list(accountId) as? ClientResult.Ready)?.value ?: return
        val row = list.firstOrNull { it.id == callId }
        if (row == null || row.phase == CallPhase.ENDED) {
            teardown()
            return
        }
        val nextStage = when (row.phase) {
            CallPhase.OUTGOING_RINGING -> CallStage.OUTGOING
            CallPhase.INCOMING_RINGING -> CallStage.INCOMING
            CallPhase.CONNECTING -> CallStage.CONNECTING
            CallPhase.ACTIVE -> CallStage.IN_CALL
            CallPhase.ENDED -> CallStage.ENDED
            CallPhase.UNKNOWN -> CallStage.FAILED
        }
        if (nextStage !in ACTIVE_CALL_STAGES) {
            teardown()
        } else {
            val previous = _activeCall.value
            val anchor = if (nextStage == CallStage.IN_CALL) {
                previous?.answeredAtMonotonicMs ?: monotonicMs()
            } else {
                null
            }
            val remoteVideoActive = nextStage == CallStage.IN_CALL && row.video.negotiated && row.video.peerEnabled
            engine.setPeerVideoEnabled(remoteVideoActive)
            val resolved = if (peerLookup.hasSources &&
                (previous == null || previous.peer.isBlank() || CallPeerLookup.isRawCallIdentifier(previous.peer))
            ) {
                peerLookup.resolve(accountId, row.peer, row.conversation ?: previous?.conversationId)
            } else {
                ResolvedCallPeer()
            }
            val nextPeer = resolved.displayName
                ?: previous?.peer?.takeIf { it.isNotBlank() && !CallPeerLookup.isRawCallIdentifier(it) }
                ?: row.peer.ifBlank { previous?.peer.orEmpty() }
            _activeCall.value = previous?.copy(
                stage = nextStage,
                peer = nextPeer,
                videoOffered = row.video.offered,
                videoNegotiated = row.video.negotiated,
                answeredAtMonotonicMs = anchor,
                peerAi = previous.peerAi || resolved.isAi,
                rawPeer = row.peer.ifBlank { previous.rawPeer }
            )
            system.onCallState(
                accountId = accountId,
                callId = callId,
                stage = nextStage,
                localVideoActive = false,
                videoOffered = row.video.offered
            )
        }
    }

    private fun stopDetachedWatch() {
        detachedWatchJob?.cancel()
        detachedWatchJob = null
        detachedPollJob?.cancel()
        detachedPollJob = null
    }

    private companion object {
        const val DETACHED_POLL_MS = 2_000L
        const val NANOS_PER_MS = 1_000_000L
    }
}
