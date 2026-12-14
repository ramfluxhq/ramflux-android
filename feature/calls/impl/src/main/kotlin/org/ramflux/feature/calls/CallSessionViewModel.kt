// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.view.Surface
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ramflux.data.AvatarRepository
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.NoOpAvatarRepository
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.failureSentence
import org.ramflux.designsystem.failureWords
import org.ramflux.designsystem.uiText
import org.ramflux.feature.calls.impl.R

/** Boards MOB-K01 to K05, K08 and K09. */
enum class CallStage { PERMISSION, STARTING, OUTGOING, INCOMING, CONNECTING, IN_CALL, CONNECTION_LOST, OFFLINE, FAILED, ENDED }

@Immutable data class CallSessionState(
    val stage: CallStage = CallStage.STARTING,
    /** Peer-controlled principal label from the call record. */
    val peer: String = "",
    val incoming: Boolean = false,
    /** The engine refused: the call is signalled, but no audio or video can flow on this phone. */
    val mediaUnavailable: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val videoNegotiated: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val peerVideoEnabled: Boolean = false,
    val remoteRotation: Int = 0,
    val cameraPermissionDenied: Boolean = false,
    val avatarPath: String? = null,
    val elapsedSeconds: Long? = null,
    val endNotice: UiText? = null,
    val busy: Boolean = false,
    val problem: UiText? = null
) {
    override fun toString() = "CallSessionState(<redacted>)"
}

sealed interface CallSessionAction {
    data class Load(
        val accountId: String,
        val conversationId: String?,
        val callId: String?,
        val microphoneGranted: Boolean,
        val cameraGranted: Boolean = false,
        val videoRequested: Boolean = false
    ) : CallSessionAction
    data object Answer : CallSessionAction
    data object AnswerWithVideo : CallSessionAction
    data object Decline : CallSessionAction
    data object HangUp : CallSessionAction
    data object ToggleMute : CallSessionAction
    data object ToggleSpeaker : CallSessionAction
    data object ToggleCamera : CallSessionAction
    data object SwitchCamera : CallSessionAction
    data object AppLocked : CallSessionAction
    data object OpenCameraPermission : CallSessionAction
    data object Retry : CallSessionAction
    data object AskPermission : CallSessionAction
    data object Close : CallSessionAction
}

sealed interface CallSessionEvent {
    data object Permission : CallSessionEvent
    data object CameraPermission : CallSessionEvent
    data object Close : CallSessionEvent
}

/**
 * One 1:1 voice/video call through the real signalling methods (`call.invite`, `call.answer`,
 * `call.reject`, `call.hangup`, `call.media.set_video`, read back with `call.list`).
 *
 * Security invariant: local camera is activated ONLY by explicit local user action (caller after
 * active on a video invite, callee via [CallSessionAction.AnswerWithVideo], or in-call
 * [CallSessionAction.ToggleCamera]). Peer signaling (`peerVideoEnabled`) NEVER activates the local
 * camera.
 */
@HiltViewModel
class CallSessionViewModel @Inject constructor(
    private val calls: CallDirectoryRepository,
    private val session: ClientSessionRepository,
    private val engine: CallMediaEngine,
    private val avatars: AvatarRepository
) : ViewModel() {
    constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine
    ) : this(calls, session, engine, NoOpAvatarRepository)

    private var account: String? = null
    private var conversation: String? = null
    private var callId: String? = null
    private var record: CallRecord? = null
    private var microphone = false
    private var cameraGranted = false
    private var videoRequested = false
    private var localVideoWanted = false
    private var pendingAnswerVideo: Boolean? = null
    private var pendingOutgoingVideoPermission = false
    private var watch: Job? = null
    private var avatarJob: Job? = null
    private var loadedAvatarPeer: Pair<String, String>? = null
    private val local = MutableStateFlow(CallSessionState())
    private val channel = Channel<CallSessionEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val elapsedFlow: Flow<Long?> = local
        .map { it.stage == CallStage.IN_CALL }
        .distinctUntilChanged()
        .flatMapLatest { inCall ->
            if (!inCall) {
                flowOf(null)
            } else {
                flow {
                    var elapsed = 0L
                    emit(elapsed)
                    while (true) {
                        delay(TIMER_TICK_MS)
                        elapsed += 1L
                        emit(elapsed)
                    }
                }
            }
        }
    val state = combine(
        local,
        session.status,
        engine.remoteRotation,
        engine.remoteVideoActive,
        elapsedFlow
    ) { screen, status, rotation, remoteActive, elapsed ->
        val withVideo = if (screen.stage == CallStage.IN_CALL && !screen.mediaUnavailable) {
            screen.copy(
                peerVideoEnabled = screen.peerVideoEnabled || remoteActive,
                remoteRotation = rotation and 3,
                elapsedSeconds = elapsed
            )
        } else {
            screen.copy(elapsedSeconds = if (screen.stage == CallStage.IN_CALL) elapsed else null)
        }
        // A closed session ends the signalling path; the call is not shown as connected.
        if (
            status.phase == ClientPhase.OPEN || withVideo.stage == CallStage.ENDED
        ) {
            withVideo
        } else {
            withVideo.copy(stage = CallStage.CONNECTION_LOST, localVideoEnabled = false, busy = false, elapsedSeconds = null)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), CallSessionState())

    fun bindLocalPreviewSurface(surface: Surface?) {
        engine.setLocalPreviewSurface(surface)
    }

    fun bindRemoteVideoSurface(surface: Surface?) {
        engine.setRemoteVideoSurface(surface)
    }

    fun onAction(action: CallSessionAction) {
        when (action) {
            is CallSessionAction.Load -> {
                val changed = account != action.accountId || conversation != action.conversationId || callId != action.callId
                microphone = action.microphoneGranted
                cameraGranted = action.cameraGranted
                if (cameraGranted && local.value.cameraPermissionDenied) {
                    local.update { it.copy(cameraPermissionDenied = false) }
                }
                if (changed) {
                    account = action.accountId
                    conversation = action.conversationId
                    callId = action.callId
                    videoRequested = action.videoRequested
                    localVideoWanted = action.videoRequested && action.callId == null
                    pendingAnswerVideo = null
                    pendingOutgoingVideoPermission = false
                    avatarJob?.cancel()
                    loadedAvatarPeer = null
                    start()
                } else if (local.value.stage == CallStage.PERMISSION && microphone) {
                    start()
                } else if (pendingOutgoingVideoPermission && cameraGranted && callId == null) {
                    pendingOutgoingVideoPermission = false
                    local.update { it.copy(cameraPermissionDenied = false) }
                    start()
                } else {
                    val pending = pendingAnswerVideo
                    if (pending != null && record?.phase == CallPhase.INCOMING_RINGING) {
                        if (microphone && (!pending || cameraGranted)) {
                            pendingAnswerVideo = null
                            answer(withVideo = pending)
                        } else if (microphone && pending && !cameraGranted) {
                            local.update { it.copy(cameraPermissionDenied = true) }
                            viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
                        }
                    }
                }
            }
            CallSessionAction.Retry -> if (
                local.value.stage in setOf(CallStage.FAILED, CallStage.OFFLINE, CallStage.CONNECTION_LOST)
            ) {
                start()
            }
            CallSessionAction.AskPermission -> viewModelScope.launch { channel.send(CallSessionEvent.Permission) }
            CallSessionAction.OpenCameraPermission -> viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            CallSessionAction.Answer -> answer(withVideo = false)
            CallSessionAction.AnswerWithVideo -> answer(withVideo = true)
            CallSessionAction.Decline -> end(decline = true)
            CallSessionAction.HangUp -> end(decline = false)
            CallSessionAction.ToggleMute -> {
                if (local.value.stage == CallStage.IN_CALL && !local.value.mediaUnavailable) {
                    val next = !local.value.muted
                    engine.setMuted(next)
                    local.update { it.copy(muted = next) }
                }
            }
            CallSessionAction.ToggleSpeaker -> {
                if (local.value.stage == CallStage.IN_CALL && !local.value.mediaUnavailable) {
                    val next = !local.value.speaker
                    engine.setSpeaker(next)
                    local.update { it.copy(speaker = next) }
                }
            }
            CallSessionAction.ToggleCamera -> toggleCamera()
            CallSessionAction.SwitchCamera -> {
                if (local.value.stage == CallStage.IN_CALL && local.value.localVideoEnabled && !local.value.mediaUnavailable) {
                    engine.switchCamera()
                }
            }
            CallSessionAction.AppLocked -> disableLocalCameraImmediately()
            CallSessionAction.Close -> {
                if (local.value.stage !in ACTIVE_CALL_STAGES) {
                    pendingAnswerVideo = null
                    pendingOutgoingVideoPermission = false
                    localVideoWanted = false
                    engine.stop()
                    viewModelScope.launch { channel.send(CallSessionEvent.Close) }
                }
            }
        }
    }

    private fun toggleCamera() {
        val current = local.value
        if (current.stage != CallStage.IN_CALL || current.mediaUnavailable) return
        val id = account ?: return
        val activeCallId = callId ?: record?.id ?: return
        if (current.localVideoEnabled) {
            localVideoWanted = false
            engine.setLocalVideo(false)
            local.update { it.copy(localVideoEnabled = false) }
            viewModelScope.launch { calls.setVideo(id, activeCallId, enabled = false) }
            return
        }
        if (!cameraGranted) {
            local.update { it.copy(cameraPermissionDenied = true) }
            viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            return
        }
        localVideoWanted = true
        val started = engine.setLocalVideo(true)
        local.update { it.copy(localVideoEnabled = started, cameraPermissionDenied = false) }
        if (started) {
            viewModelScope.launch { calls.setVideo(id, activeCallId, enabled = true) }
        }
    }

    private fun disableLocalCameraImmediately() {
        localVideoWanted = false
        val wasEnabled = local.value.localVideoEnabled
        engine.setLocalVideo(false)
        if (wasEnabled) {
            local.update { it.copy(localVideoEnabled = false) }
            val id = account
            val activeCallId = callId ?: record?.id
            if (id != null && activeCallId != null) {
                viewModelScope.launch { calls.setVideo(id, activeCallId, enabled = false) }
            }
        }
    }

    private fun start() {
        val id = account ?: return
        if (session.status.value.phase != ClientPhase.OPEN) return
        val existing = callId
        if (existing == null && !microphone) {
            // The microphone is asked through the permissions feature, which explains it first.
            local.value = CallSessionState(stage = CallStage.PERMISSION)
            return
        }
        if (existing == null && videoRequested && !cameraGranted) {
            pendingOutgoingVideoPermission = true
            local.value = CallSessionState(stage = CallStage.STARTING, cameraPermissionDenied = true, busy = false)
            viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            return
        }
        pendingOutgoingVideoPermission = false
        local.value = CallSessionState(stage = CallStage.STARTING, busy = true)
        viewModelScope.launch {
            if (existing != null) {
                refresh(id)
            } else {
                val target = conversation ?: return@launch
                when (val result = calls.invite(id, target, UUID.randomUUID().toString(), video = videoRequested)) {
                    is ClientResult.Ready -> apply(id, result.value)
                    is ClientResult.Failed -> local.value = CallSessionState(
                        stage = if (result.problem.kind == ClientFailureKind.UNAVAILABLE) CallStage.OFFLINE else CallStage.FAILED,
                        problem = failure(result.problem.code, result.problem.statusName, result.problem.check)
                    )
                    is ClientResult.Unavailable -> local.value = CallSessionState(
                        stage = CallStage.FAILED,
                        problem = uiText(R.string.call_unavailable)
                    )
                }
            }
            watch(id)
        }
    }

    private fun watch(id: String) {
        if (watch?.isActive == true) return
        watch = viewModelScope.launch {
            calls.updates(id).collect { if (record?.phase != CallPhase.ENDED) refresh(id) }
        }
    }

    private suspend fun refresh(id: String) {
        val wanted = callId ?: record?.id ?: return
        when (val result = calls.list(id)) {
            is ClientResult.Ready -> result.value.firstOrNull { it.id == wanted }?.let { apply(id, it) }
                ?: if (record == null) local.update { it.copy(stage = CallStage.ENDED, busy = false) } else Unit
            is ClientResult.Failed -> if (record == null) {
                local.value = CallSessionState(
                    stage = CallStage.FAILED,
                    problem = failure(result.problem.code, result.problem.statusName, result.problem.check)
                )
            }
            is ClientResult.Unavailable -> local.value = CallSessionState(
                stage = CallStage.FAILED,
                problem = uiText(R.string.call_unavailable)
            )
        }
    }

    private suspend fun apply(id: String, next: CallRecord) {
        val previous = record?.phase
        record = next
        callId = next.id
        val stage = when (next.phase) {
            CallPhase.OUTGOING_RINGING -> CallStage.OUTGOING
            CallPhase.INCOMING_RINGING -> CallStage.INCOMING
            CallPhase.CONNECTING -> CallStage.CONNECTING
            CallPhase.ACTIVE -> CallStage.IN_CALL
            CallPhase.ENDED -> CallStage.ENDED
            CallPhase.UNKNOWN -> CallStage.FAILED
        }
        var unavailable = local.value.mediaUnavailable
        val joining = stage == CallStage.CONNECTING || stage == CallStage.IN_CALL
        if (joining && previous != CallPhase.CONNECTING && previous != CallPhase.ACTIVE) {
            // Audio + remote decode start; local camera stays OFF until active + explicit local opt-in.
            unavailable = engine.start(id, next, video = false) is CallMediaResult.Refused
        }
        var localVideoOn = local.value.localVideoEnabled
        var camDenied = local.value.cameraPermissionDenied
        // Activate local camera ONLY after call is ACTIVE AND only when explicitly requested by local user.
        if (stage == CallStage.IN_CALL && !unavailable && localVideoWanted && !localVideoOn) {
            if (cameraGranted) {
                localVideoOn = engine.setLocalVideo(true)
                if (localVideoOn) {
                    calls.setVideo(id, next.id, enabled = true)
                }
            } else {
                // Stay on audio-only with an inline notice when camera permission is missing.
                localVideoWanted = false
                camDenied = true
            }
        }
        loadPeerAvatarIfNeeded(id, next.peer)
        if (stage == CallStage.ENDED) {
            pendingAnswerVideo = null
            pendingOutgoingVideoPermission = false
            localVideoWanted = false
            localVideoOn = false
            engine.stop()
            if (next.endReason == "answered_elsewhere") {
                local.value = CallSessionState(
                    stage = CallStage.ENDED,
                    peer = next.peer,
                    incoming = next.direction == CallDirection.INCOMING,
                    avatarPath = local.value.avatarPath,
                    elapsedSeconds = null,
                    endNotice = uiText(R.string.calls_answered_elsewhere)
                )
                channel.send(CallSessionEvent.Close)
                return
            }
        }
        val endNotice = if (stage == CallStage.ENDED) {
            (next.failure ?: next.endReason)?.let(::localizedCallReason)
        } else {
            null
        }
        local.value = CallSessionState(
            stage = stage,
            peer = next.peer,
            incoming = next.direction == CallDirection.INCOMING,
            mediaUnavailable = unavailable,
            muted = if (stage == CallStage.ENDED) false else local.value.muted,
            speaker = if (stage == CallStage.ENDED) false else local.value.speaker,
            videoNegotiated = next.videoNegotiated || videoRequested,
            localVideoEnabled = if (stage == CallStage.ENDED) false else localVideoOn,
            // Peer video state only affects remote rendering; never triggers local camera.
            peerVideoEnabled = if (stage == CallStage.ENDED) false else next.peerVideoEnabled,
            remoteRotation = local.value.remoteRotation,
            cameraPermissionDenied = if (stage == CallStage.ENDED) false else camDenied,
            avatarPath = local.value.avatarPath,
            endNotice = endNotice,
            problem = next.failure?.let(::localizedCallReason)
        )
    }

    private fun loadPeerAvatarIfNeeded(accountId: String, peer: String) {
        if (peer.isBlank()) return
        val key = accountId to peer
        if (loadedAvatarPeer == key) return
        loadedAvatarPeer = key
        avatarJob?.cancel()
        avatarJob = viewModelScope.launch {
            val result = avatars.getContact(accountId, peer, includeBytes = true)
            if (result is ClientResult.Ready && account == accountId && record?.peer == peer) {
                val path = result.value.localPath
                if (!path.isNullOrBlank()) {
                    local.update { it.copy(avatarPath = path) }
                }
            }
        }
    }

    private fun answer(withVideo: Boolean) {
        val id = account ?: return
        val current = record ?: return
        if (local.value.busy || current.phase != CallPhase.INCOMING_RINGING) return
        if (!microphone) {
            pendingAnswerVideo = withVideo
            viewModelScope.launch { channel.send(CallSessionEvent.Permission) }
            return
        }
        if (withVideo && !cameraGranted) {
            pendingAnswerVideo = true
            local.update { it.copy(cameraPermissionDenied = true) }
            viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            return
        }
        pendingAnswerVideo = null
        localVideoWanted = withVideo
        local.update { it.copy(busy = true, cameraPermissionDenied = false) }
        viewModelScope.launch {
            when (val result = calls.answer(id, current, UUID.randomUUID().toString(), video = withVideo)) {
                is ClientResult.Ready -> apply(id, result.value)
                is ClientResult.Failed -> local.update {
                    it.copy(
                        busy = false,
                        problem = failure(result.problem.code, result.problem.statusName, result.problem.check)
                    )
                }
                is ClientResult.Unavailable -> local.update { it.copy(busy = false, problem = uiText(R.string.call_unavailable)) }
            }
        }
    }

    private fun end(decline: Boolean) {
        val id = account ?: return
        val current = record ?: return
        if (local.value.busy || !current.canHangup || (decline && !current.canDecline)) return
        pendingAnswerVideo = null
        localVideoWanted = false
        engine.setLocalVideo(false)
        local.update { it.copy(busy = true, localVideoEnabled = false) }
        viewModelScope.launch {
            when (val result = calls.signal(id, CallSignal(UUID.randomUUID().toString(), current, decline))) {
                is ClientResult.Ready -> apply(id, result.value)
                is ClientResult.Failed -> local.update {
                    it.copy(
                        busy = false,
                        problem = failure(result.problem.code, result.problem.statusName, result.problem.check)
                    )
                }
                is ClientResult.Unavailable -> local.update { it.copy(busy = false, problem = uiText(R.string.call_unavailable)) }
            }
        }
    }

    override fun onCleared() {
        localVideoWanted = false
        avatarJob?.cancel()
        engine.stop()
    }
}

private const val TIMER_TICK_MS = 1_000L

internal val ACTIVE_CALL_STAGES = setOf(
    CallStage.IN_CALL,
    CallStage.CONNECTING,
    CallStage.OUTGOING,
    CallStage.INCOMING
)

private fun failure(code: Int, status: String?, reason: String?): UiText = when (reason) {
    "relay_unavailable" -> uiText(R.string.calls_relay_unavailable)
    else -> failureWords(reason) ?: if (status.isNullOrEmpty()) failureSentence(code, null, reason) else uiText(R.string.call_failed_reason)
}

private fun localizedCallReason(code: String): UiText = uiText(
    when (code) {
        "authority_unavailable" -> R.string.calls_authority_unavailable
        "authority_refused" -> R.string.calls_authority_refused
        "relay_unavailable" -> R.string.calls_relay_unavailable
        "media_lease_expired" -> R.string.calls_lease_expired
        "daemon_restarted" -> R.string.calls_restarted
        "signaling_unavailable" -> R.string.calls_signaling_unavailable
        "completed" -> R.string.calls_completed
        "cancelled" -> R.string.calls_cancelled
        "busy" -> R.string.calls_busy
        "timeout" -> R.string.calls_timeout
        "answered_elsewhere" -> R.string.calls_answered_elsewhere
        "failed" -> R.string.calls_failed
        "missed" -> R.string.calls_missed
        "declined", "rejected" -> R.string.calls_declined
        "hangup", "ended" -> R.string.calls_ended
        else -> R.string.calls_unknown_reason
    }
)
