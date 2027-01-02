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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ramflux.data.AgentDirectoryRepository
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
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.IdentityDirectoryRepository
import org.ramflux.data.MessageHistoryRepository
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
    /** The engine refused or media failed mid-call: no audio or video can flow on this phone. */
    val mediaUnavailable: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    /** True when video was offered on this call (gates ringing UI and detects explicit video decline). */
    val videoOffered: Boolean = false,
    /** True strictly when Core negotiated video (`video.negotiated == true`). */
    val videoNegotiated: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val peerVideoEnabled: Boolean = false,
    val remoteRotation: Int = 0,
    val cameraPermissionDenied: Boolean = false,
    val avatarPath: String? = null,
    val elapsedSeconds: Long? = null,
    val endNotice: UiText? = null,
    val busy: Boolean = false,
    val problem: UiText? = null,
    val remoteVideoSize: Pair<Int, Int> = CallVideoController.VIDEO_WIDTH to CallVideoController.VIDEO_HEIGHT,
    val localVideoSize: Pair<Int, Int> = CallVideoController.VIDEO_HEIGHT to CallVideoController.VIDEO_WIDTH,
    val localPreviewMirrored: Boolean = true,
    val signalQuality: CallSignalQuality = CallSignalQuality.GOOD,
    val availableAudioRoutes: List<CallAudioDeviceOption> = emptyList(),
    val activeAudioRoute: CallAudioDeviceOption? = null,
    val endedDurationSeconds: Long? = null,
    /** True when the remote call peer is a verified AI agent (audio-only call; camera controls are hidden and refused). */
    val peerAi: Boolean = false
) {
    /** True when video was offered on the invite but explicitly declined (e.g., audio-only answer). */
    val isVideoDeclined: Boolean
        get() = videoOffered && !videoNegotiated

    /** True when toggling local video is allowed in an active call (supports mid-call voice-to-video upgrade for human peers). */
    val canToggleVideo: Boolean
        get() = stage == CallStage.IN_CALL && !mediaUnavailable && !isVideoDeclined && !peerAi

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
    data class SelectAudioRoute(val option: CallAudioDeviceOption) : CallSessionAction
    data object ToggleCamera : CallSessionAction
    data object SwitchCamera : CallSessionAction
    data object Minimize : CallSessionAction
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
 * [CallSessionAction.ToggleCamera]), AFTER `call.media.set_video(true)` succeeds and Core reports
 * `phase == ACTIVE && video.negotiated && video.localEnabled && video.peerReceiveEnabled`.
 * Peer signaling (`peerVideoEnabled`) NEVER activates the local camera.
 */
@HiltViewModel
class CallSessionViewModel private constructor(
    private val calls: CallDirectoryRepository,
    private val session: ClientSessionRepository,
    private val engine: CallMediaEngine,
    private val avatars: AvatarRepository,
    private val system: CallSystemController,
    private val callManager: CallManager,
    private val peerLookup: CallPeerLookup
) : ViewModel() {
    @Inject constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine,
        avatars: AvatarRepository,
        system: CallSystemController,
        callManager: CallManager,
        contacts: ContactDirectoryRepository,
        agents: AgentDirectoryRepository,
        identities: IdentityDirectoryRepository,
        history: MessageHistoryRepository
    ) : this(
        calls = calls,
        session = session,
        engine = engine,
        avatars = avatars,
        system = system,
        callManager = callManager,
        peerLookup = CallPeerLookup(contacts, agents, identities, history)
    )

    constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine,
        avatars: AvatarRepository,
        system: CallSystemController,
        callManager: CallManager
    ) : this(calls, session, engine, avatars, system, callManager, CallPeerLookup())

    constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine
    ) : this(calls, session, engine, NoOpAvatarRepository, NoOpCallSystemController, CallManager(calls, engine, NoOpCallSystemController))

    constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine,
        avatars: AvatarRepository
    ) : this(calls, session, engine, avatars, NoOpCallSystemController, CallManager(calls, engine, NoOpCallSystemController))

    constructor(
        calls: CallDirectoryRepository,
        session: ClientSessionRepository,
        engine: CallMediaEngine,
        avatars: AvatarRepository,
        system: CallSystemController
    ) : this(calls, session, engine, avatars, system, CallManager(calls, engine, system))

    private val stateMutex = Mutex()
    private var account: String? = null
    private var conversation: String? = null
    private var callId: String? = null
    private var record: CallRecord? = null
    private var cachedPeerKey: Triple<String, String?, String?>? = null
    private var cachedPeerProfile: ResolvedCallPeer = ResolvedCallPeer()
    private var microphone = false
    private var cameraGranted = false
    private var videoRequested = false
    private var localVideoWanted = false
    private var pendingAnswerVideo: Boolean? = null
    private var pendingOutgoingVideoPermission = false
    private var watch: Job? = null
    private var avatarJob: Job? = null
    private var loadedAvatarPeer: Pair<String, String>? = null
    private var mediaStarted = false
    private var initialElapsedSeconds = 0L
    private var currentElapsedSeconds: Long? = null
    private var answeredAtMonotonicMs: Long? = null

    @Volatile private var teardownRequested = false

    private val local = MutableStateFlow(CallSessionState())
    private val channel = Channel<CallSessionEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()

    init {
        callManager.attachUi()
        viewModelScope.launch {
            CallNotificationBus.actions.collect { notificationAction ->
                val currentAccount = account ?: return@collect
                val currentCallId = callId ?: record?.id ?: return@collect
                if (notificationAction.accountId != currentAccount || notificationAction.callId != currentCallId) return@collect
                when (notificationAction.command) {
                    CallNotificationCommand.ANSWER -> onAction(CallSessionAction.Answer)
                    CallNotificationCommand.ANSWER_VIDEO -> onAction(CallSessionAction.AnswerWithVideo)
                    CallNotificationCommand.DECLINE -> onAction(CallSessionAction.Decline)
                    CallNotificationCommand.HANGUP -> onAction(CallSessionAction.HangUp)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val elapsedFlow: Flow<Long?> = local
        .map { it.stage == CallStage.IN_CALL }
        .distinctUntilChanged()
        .flatMapLatest { inCall ->
            if (!inCall) {
                currentElapsedSeconds = null
                flowOf(null)
            } else {
                flow {
                    var elapsed = initialElapsedSeconds
                    currentElapsedSeconds = elapsed
                    emit(elapsed)
                    while (true) {
                        delay(TIMER_TICK_MS)
                        elapsed += 1L
                        currentElapsedSeconds = elapsed
                        emit(elapsed)
                    }
                }
            }
        }

    private data class VideoEngineSnapshot(
        val remoteRotation: Int,
        val remoteVideoActive: Boolean,
        val mediaFailed: Boolean,
        val remoteVideoSize: Pair<Int, Int>,
        val localVideoSize: Pair<Int, Int>
    )

    private data class AudioEngineSnapshot(
        val localPreviewMirrored: Boolean,
        val signalQuality: CallSignalQuality,
        val availableAudioRoutes: List<CallAudioDeviceOption>,
        val activeAudioRoute: CallAudioDeviceOption?
    )

    private data class EngineSnapshot(
        val remoteRotation: Int,
        val remoteVideoActive: Boolean,
        val mediaFailed: Boolean,
        val remoteVideoSize: Pair<Int, Int>,
        val localVideoSize: Pair<Int, Int>,
        val localPreviewMirrored: Boolean,
        val signalQuality: CallSignalQuality,
        val availableAudioRoutes: List<CallAudioDeviceOption>,
        val activeAudioRoute: CallAudioDeviceOption?
    )

    private val videoEngineFlow: Flow<VideoEngineSnapshot> = combine(
        engine.remoteRotation,
        engine.remoteVideoActive,
        engine.mediaFailed,
        engine.remoteVideoSize,
        engine.localVideoSize,
        ::VideoEngineSnapshot
    )

    private val audioEngineFlow: Flow<AudioEngineSnapshot> = combine(
        engine.localPreviewMirrored,
        engine.signalQuality,
        engine.availableAudioRoutes,
        engine.activeAudioRoute,
        ::AudioEngineSnapshot
    )

    private val engineFlow: Flow<EngineSnapshot> = combine(videoEngineFlow, audioEngineFlow) { video, audio ->
        EngineSnapshot(
            remoteRotation = video.remoteRotation,
            remoteVideoActive = video.remoteVideoActive,
            mediaFailed = video.mediaFailed,
            remoteVideoSize = video.remoteVideoSize,
            localVideoSize = video.localVideoSize,
            localPreviewMirrored = audio.localPreviewMirrored,
            signalQuality = audio.signalQuality,
            availableAudioRoutes = audio.availableAudioRoutes,
            activeAudioRoute = audio.activeAudioRoute
        )
    }

    /** Bounded 2 s fallback poll active strictly while the call screen is subscribed and a call is live. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val activeFallbackPollFlow: Flow<Unit> = local
        .map { it.stage in ACTIVE_CALL_STAGES }
        .distinctUntilChanged()
        .flatMapLatest { active ->
            if (!active) {
                flowOf(Unit)
            } else {
                flow {
                    emit(Unit)
                    while (true) {
                        delay(ACTIVE_FALLBACK_POLL_MS)
                        val id = account
                        if (id != null && local.value.stage in ACTIVE_CALL_STAGES) {
                            refresh(id)
                        }
                    }
                }
            }
        }

    val state = combine(
        local,
        session.status,
        engineFlow,
        elapsedFlow,
        activeFallbackPollFlow
    ) { screen, status, eng, elapsed, _ ->
        val mediaDown = screen.mediaUnavailable ||
            (eng.mediaFailed && (screen.stage == CallStage.CONNECTING || screen.stage == CallStage.IN_CALL))
        val withMedia = if (mediaDown != screen.mediaUnavailable) {
            screen.copy(mediaUnavailable = mediaDown, localVideoEnabled = if (mediaDown) false else screen.localVideoEnabled)
        } else {
            screen
        }
        val withEngine = if (withMedia.stage == CallStage.IN_CALL && !withMedia.mediaUnavailable) {
            withMedia.copy(
                peerVideoEnabled = withMedia.peerVideoEnabled || (withMedia.videoNegotiated && eng.remoteVideoActive),
                remoteRotation = eng.remoteRotation and 3,
                remoteVideoSize = eng.remoteVideoSize,
                localVideoSize = eng.localVideoSize,
                localPreviewMirrored = eng.localPreviewMirrored,
                signalQuality = eng.signalQuality,
                availableAudioRoutes = eng.availableAudioRoutes,
                activeAudioRoute = eng.activeAudioRoute,
                elapsedSeconds = elapsed
            )
        } else {
            withMedia.copy(
                signalQuality = eng.signalQuality,
                availableAudioRoutes = eng.availableAudioRoutes,
                activeAudioRoute = eng.activeAudioRoute,
                elapsedSeconds = if (withMedia.stage == CallStage.IN_CALL) elapsed else null
            )
        }
        // A closed session ends the signalling path; the call is not shown as connected.
        if (
            status.phase == ClientPhase.OPEN || withEngine.stage == CallStage.ENDED
        ) {
            withEngine
        } else {
            withEngine.copy(
                stage = CallStage.CONNECTION_LOST,
                localVideoEnabled = false,
                busy = false,
                signalQuality = CallSignalQuality.POOR,
                elapsedSeconds = null
            )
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
                    teardownRequested = false
                    val existingLive = callManager.activeCall.value?.takeIf {
                        it.accountId == action.accountId &&
                            it.stage in ACTIVE_CALL_STAGES &&
                            (
                                (action.callId != null && it.callId == action.callId) ||
                                    (
                                        action.callId == null &&
                                            action.conversationId != null &&
                                            it.conversationId == action.conversationId
                                        )
                                )
                    }
                    mediaStarted = existingLive?.mediaStarted == true
                    account = action.accountId
                    conversation = action.conversationId ?: existingLive?.conversationId
                    callId = action.callId ?: existingLive?.callId
                    record = null
                    videoRequested = action.videoRequested
                    localVideoWanted = (action.videoRequested && action.callId == null) || existingLive?.localVideoEnabled == true
                    pendingAnswerVideo = null
                    pendingOutgoingVideoPermission = false
                    cachedPeerKey = null
                    cachedPeerProfile = ResolvedCallPeer()
                    avatarJob?.cancel()
                    loadedAvatarPeer = null
                    val anchor = existingLive?.answeredAtMonotonicMs
                    answeredAtMonotonicMs = anchor
                    initialElapsedSeconds = if (existingLive?.stage == CallStage.IN_CALL && anchor != null) {
                        ((monotonicMs() - anchor) / TIMER_TICK_MS).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    if (existingLive != null) {
                        local.value = CallSessionState(
                            stage = existingLive.stage,
                            peer = existingLive.peer,
                            muted = existingLive.muted,
                            speaker = existingLive.speaker,
                            videoOffered = existingLive.videoOffered && !existingLive.peerAi,
                            videoNegotiated = existingLive.videoNegotiated && !existingLive.peerAi,
                            localVideoEnabled = existingLive.localVideoEnabled && !existingLive.peerAi,
                            peerAi = existingLive.peerAi
                        )
                    }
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
                teardownRequested = false
                start()
            }
            CallSessionAction.AskPermission -> viewModelScope.launch { channel.send(CallSessionEvent.Permission) }
            CallSessionAction.OpenCameraPermission -> viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            CallSessionAction.Answer -> answer(withVideo = false)
            CallSessionAction.AnswerWithVideo -> if (!local.value.peerAi) answer(withVideo = true) else answer(withVideo = false)
            CallSessionAction.Decline -> end(decline = true)
            CallSessionAction.HangUp -> end(decline = false)
            CallSessionAction.ToggleMute -> {
                if (local.value.stage == CallStage.IN_CALL && !local.value.mediaUnavailable && !engine.mediaFailed.value) {
                    val next = !local.value.muted
                    engine.setMuted(next)
                    local.update { it.copy(muted = next) }
                }
            }
            CallSessionAction.ToggleSpeaker -> {
                if (local.value.stage == CallStage.IN_CALL && !local.value.mediaUnavailable && !engine.mediaFailed.value) {
                    val next = !local.value.speaker
                    engine.setSpeaker(next)
                    local.update { it.copy(speaker = next) }
                }
            }
            is CallSessionAction.SelectAudioRoute -> {
                if (local.value.stage == CallStage.IN_CALL && !local.value.mediaUnavailable && !engine.mediaFailed.value) {
                    engine.selectAudioRoute(action.option)
                    local.update { it.copy(speaker = action.option.kind == CallAudioDeviceKind.SPEAKER) }
                }
            }
            CallSessionAction.ToggleCamera -> toggleCamera()
            CallSessionAction.SwitchCamera -> {
                if (local.value.stage == CallStage.IN_CALL && local.value.localVideoEnabled && !local.value.mediaUnavailable) {
                    engine.switchCamera()
                }
            }
            CallSessionAction.Minimize -> {
                disableLocalCameraImmediately()
                viewModelScope.launch { channel.send(CallSessionEvent.Close) }
            }
            CallSessionAction.AppLocked -> disableLocalCameraImmediately()
            CallSessionAction.Close -> {
                if (local.value.stage !in ACTIVE_CALL_STAGES) {
                    teardownRequested = true
                    pendingAnswerVideo = null
                    pendingOutgoingVideoPermission = false
                    localVideoWanted = false
                    val currentCallId = callId ?: record?.id
                    val tracked = callManager.activeCall.value
                    if (tracked == null || (currentCallId != null && tracked.callId == currentCallId)) {
                        callManager.teardown()
                    }
                    viewModelScope.launch { channel.send(CallSessionEvent.Close) }
                }
            }
        }
    }

    private fun toggleCamera() {
        val current = local.value
        if (current.peerAi || current.stage != CallStage.IN_CALL || current.mediaUnavailable || engine.mediaFailed.value) return
        if (!current.localVideoEnabled && current.isVideoDeclined) return
        val id = account ?: return
        val activeCallId = callId ?: record?.id ?: return
        if (current.localVideoEnabled) {
            // Stop local camera first, then notify Core (`setVideo(false)`).
            localVideoWanted = false
            engine.setLocalVideo(false)
            local.update { it.copy(localVideoEnabled = false) }
            system.onCallState(id, activeCallId, current.stage, localVideoActive = false, videoOffered = current.videoOffered)
            viewModelScope.launch {
                stateMutex.withLock {
                    val updated = calls.setVideo(id, activeCallId, enabled = false)
                    if (updated is ClientResult.Ready) {
                        applyLocked(id, updated.value)
                    }
                }
            }
            return
        }
        if (!cameraGranted) {
            local.update { it.copy(cameraPermissionDenied = true) }
            viewModelScope.launch { channel.send(CallSessionEvent.CameraPermission) }
            return
        }
        // Consent ordering: call `calls.setVideo(true)` FIRST, read Core's `localRevision` and consent flags,
        // and open local camera ONLY when `phase == ACTIVE && video.negotiated && video.localEnabled && video.peerReceiveEnabled`.
        localVideoWanted = true
        local.update { it.copy(cameraPermissionDenied = false) }
        viewModelScope.launch {
            stateMutex.withLock {
                if (teardownRequested || !localVideoWanted || record?.phase != CallPhase.ACTIVE) return@withLock
                when (val updated = calls.setVideo(id, activeCallId, enabled = true)) {
                    is ClientResult.Ready -> applyLocked(id, updated.value)
                    else -> {
                        localVideoWanted = false
                        local.update { it.copy(localVideoEnabled = false) }
                    }
                }
            }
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
                system.onCallState(
                    id,
                    activeCallId,
                    local.value.stage,
                    localVideoActive = false,
                    videoOffered = local.value.videoOffered
                )
                viewModelScope.launch {
                    stateMutex.withLock {
                        calls.setVideo(id, activeCallId, enabled = false)
                    }
                }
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
        val previousPeer = local.value.peer
        val previousPeerAi = local.value.peerAi
        local.value = CallSessionState(
            stage = CallStage.STARTING,
            peer = previousPeer,
            peerAi = previousPeerAi,
            busy = true
        )
        viewModelScope.launch {
            if (existing == null && conversation != null && peerLookup.hasSources) {
                val preResolved = resolvePeerCached(id, rawPeer = null, conversationId = conversation)
                if (preResolved.displayName != null || preResolved.isAi) {
                    if (preResolved.isAi) {
                        videoRequested = false
                        localVideoWanted = false
                    }
                    local.update { state ->
                        state.copy(
                            peer = preResolved.displayName ?: state.peer,
                            peerAi = state.peerAi || preResolved.isAi
                        )
                    }
                }
            }
            if (existing != null) {
                watch(id)
                refresh(id)
            } else {
                val target = conversation ?: return@launch
                when (val result = calls.invite(id, target, UUID.randomUUID().toString(), video = videoRequested && !local.value.peerAi)) {
                    is ClientResult.Ready -> {
                        watch(id)
                        apply(id, result.value)
                    }
                    is ClientResult.Failed -> local.value = CallSessionState(
                        stage = if (result.problem.kind == ClientFailureKind.UNAVAILABLE) CallStage.OFFLINE else CallStage.FAILED,
                        peer = local.value.peer,
                        peerAi = local.value.peerAi,
                        problem = failure(result.problem.code, result.problem.statusName, result.problem.check)
                    )
                    is ClientResult.Unavailable -> local.value = CallSessionState(
                        stage = CallStage.FAILED,
                        peer = local.value.peer,
                        peerAi = local.value.peerAi,
                        problem = uiText(R.string.call_unavailable)
                    )
                }
            }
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
        stateMutex.withLock {
            applyLocked(id, next)
        }
    }

    private suspend fun applyLocked(id: String, next: CallRecord) {
        val currentRecord = record
        if (currentRecord != null && currentRecord.id == next.id) {
            if (currentRecord.phase == CallPhase.ENDED && next.phase != CallPhase.ENDED) return
            if (next.phase != CallPhase.ENDED && next.sequence < currentRecord.sequence) return
        }
        var effective = next
        val previous = currentRecord?.phase
        record = effective
        callId = effective.id
        val resolvedPeer = resolvePeerCached(id, effective.peer, effective.conversation ?: conversation)
        val isPeerAi = local.value.peerAi || resolvedPeer.isAi
        val shownPeer = resolvedPeer.displayName
            ?: local.value.peer.takeIf { it.isNotBlank() && !CallPeerLookup.isRawCallIdentifier(it) }
            ?: effective.peer
        if (isPeerAi) {
            videoRequested = false
            localVideoWanted = false
        }
        val stage = stageFor(effective.phase)
        var unavailable = local.value.mediaUnavailable || engine.mediaFailed.value
        val joining = stage == CallStage.CONNECTING || stage == CallStage.IN_CALL
        if (joining && !mediaStarted && previous != CallPhase.CONNECTING && previous != CallPhase.ACTIVE) {
            // Promote Telecom connection to ACTIVE and foreground service to microphone type before opening AudioRecord.
            val offeredPreStart = !isPeerAi &&
                (effective.video.offered || (stage in setOf(CallStage.STARTING, CallStage.OUTGOING) && videoRequested))
            system.onCallState(id, effective.id, stage, localVideoActive = false, videoOffered = offeredPreStart)
            // Audio + remote decode start; local camera stays OFF until active + Core consent + explicit local opt-in.
            val startResult = engine.start(id, effective, video = false)
            if (teardownRequested || record?.phase == CallPhase.ENDED) {
                // Terminal state arrived while engine.start() was in flight: tear down cleanly.
                mediaStarted = false
                engine.stop()
                system.stop()
                return
            }
            unavailable = startResult is CallMediaResult.Refused
            mediaStarted = !unavailable
        }

        // Sync remote peer video state whenever video is negotiated (including mid-call voice-to-video upgrades)
        // so the video receive loop polls `ramflux_v2_video_take` and flushes stale frames on disable.
        val remoteVideoActive = stage == CallStage.IN_CALL &&
            effective.video.negotiated &&
            effective.video.peerEnabled &&
            !unavailable
        engine.setPeerVideoEnabled(remoteVideoActive)

        var localVideoOn = local.value.localVideoEnabled
        var camDenied = local.value.cameraPermissionDenied

        // Activate local camera ONLY after call is ACTIVE, explicitly requested by local user,
        // `calls.setVideo(true)` succeeded, and Core grants `negotiated && localEnabled && peerReceiveEnabled`.
        if (stage == CallStage.IN_CALL && !unavailable && localVideoWanted && !localVideoOn) {
            if (!cameraGranted) {
                // Stay on audio-only with an inline notice when camera permission is missing.
                localVideoWanted = false
                camDenied = true
            } else if (effective.video.negotiated) {
                if (!effective.video.localEnabled) {
                    val setReply = calls.setVideo(id, effective.id, enabled = true)
                    if (setReply is ClientResult.Ready) {
                        effective = setReply.value
                        record = effective
                    } else {
                        localVideoWanted = false
                    }
                }
                if (canTransmitLocalVideo(effective) && localVideoWanted && !teardownRequested) {
                    localVideoOn = engine.setLocalVideo(true, effective.video.localRevision)
                    if (!localVideoOn) {
                        localVideoWanted = false
                        calls.setVideo(id, effective.id, enabled = false)
                    }
                }
            } else if (effective.video.offered) {
                // Video was offered on the invite but explicitly declined (audio-only answer).
                localVideoWanted = false
            }
        } else if (localVideoOn) {
            if (unavailable || !canTransmitLocalVideo(effective) || !localVideoWanted) {
                engine.setLocalVideo(false)
                localVideoOn = false
            } else {
                // Keep Core's authoritative track revision synced while camera is active.
                engine.setLocalVideo(true, effective.video.localRevision)
            }
        }

        val finalStage = stageFor(effective.phase)
        if (finalStage == CallStage.IN_CALL && answeredAtMonotonicMs == null) {
            answeredAtMonotonicMs = monotonicMs()
        }
        val endedDuration = if (finalStage == CallStage.ENDED) {
            currentElapsedSeconds ?: answeredAtMonotonicMs?.let { anchor ->
                ((monotonicMs() - anchor) / TIMER_TICK_MS).coerceAtLeast(0L)
            }
        } else {
            null
        }
        loadPeerAvatarIfNeeded(id, effective.peer)
        if (finalStage == CallStage.ENDED) {
            teardownRequested = true
            mediaStarted = false
            pendingAnswerVideo = null
            pendingOutgoingVideoPermission = false
            localVideoWanted = false
            localVideoOn = false
            answeredAtMonotonicMs = null
            initialElapsedSeconds = 0L
            callManager.teardown()
            if (effective.endReason == "answered_elsewhere") {
                local.value = CallSessionState(
                    stage = CallStage.ENDED,
                    peer = shownPeer,
                    peerAi = isPeerAi,
                    incoming = effective.direction == CallDirection.INCOMING,
                    avatarPath = local.value.avatarPath,
                    elapsedSeconds = null,
                    endNotice = uiText(R.string.calls_answered_elsewhere)
                )
                channel.send(CallSessionEvent.Close)
                return
            }
        } else {
            val offeredForSystem = !isPeerAi &&
                (effective.video.offered || (finalStage in setOf(CallStage.STARTING, CallStage.OUTGOING) && videoRequested))
            system.onCallState(id, effective.id, finalStage, localVideoActive = localVideoOn, videoOffered = offeredForSystem)
            callManager.syncFromSession(
                ActiveCallSnapshot(
                    accountId = id,
                    callId = effective.id,
                    conversationId = effective.conversation ?: conversation,
                    peer = shownPeer,
                    stage = finalStage,
                    videoOffered = offeredForSystem,
                    videoNegotiated = !isPeerAi && effective.video.negotiated,
                    muted = local.value.muted,
                    speaker = local.value.speaker,
                    localVideoEnabled = !isPeerAi && localVideoOn,
                    mediaStarted = mediaStarted,
                    answeredAtMonotonicMs = answeredAtMonotonicMs,
                    peerAi = isPeerAi,
                    rawPeer = effective.peer
                )
            )
        }
        val endNotice = if (finalStage == CallStage.ENDED) {
            (effective.failure ?: effective.endReason)?.let(::localizedCallReason)
        } else {
            null
        }
        val offered = !isPeerAi &&
            (effective.video.offered || (finalStage in setOf(CallStage.STARTING, CallStage.OUTGOING) && videoRequested))
        local.value = CallSessionState(
            stage = finalStage,
            peer = shownPeer,
            peerAi = isPeerAi,
            incoming = effective.direction == CallDirection.INCOMING,
            mediaUnavailable = unavailable,
            muted = if (finalStage == CallStage.ENDED) false else local.value.muted,
            speaker = if (finalStage == CallStage.ENDED) false else local.value.speaker,
            videoOffered = if (finalStage == CallStage.ENDED) false else offered,
            videoNegotiated = if (finalStage == CallStage.ENDED || isPeerAi) false else effective.video.negotiated,
            localVideoEnabled = if (finalStage == CallStage.ENDED || isPeerAi) false else localVideoOn,
            // Peer video state only affects remote rendering; never triggers local camera.
            peerVideoEnabled = if (finalStage == CallStage.ENDED || isPeerAi) {
                false
            } else {
                effective.video.negotiated && effective.video.peerEnabled
            },
            remoteRotation = local.value.remoteRotation,
            cameraPermissionDenied = if (finalStage == CallStage.ENDED || isPeerAi) false else camDenied,
            avatarPath = local.value.avatarPath,
            endNotice = endNotice,
            problem = effective.failure?.let(::localizedCallReason),
            endedDurationSeconds = endedDuration
        )
    }

    private fun stageFor(phase: CallPhase): CallStage = when (phase) {
        CallPhase.OUTGOING_RINGING -> CallStage.OUTGOING
        CallPhase.INCOMING_RINGING -> CallStage.INCOMING
        CallPhase.CONNECTING -> CallStage.CONNECTING
        CallPhase.ACTIVE -> CallStage.IN_CALL
        CallPhase.ENDED -> CallStage.ENDED
        CallPhase.UNKNOWN -> CallStage.FAILED
    }

    private fun canTransmitLocalVideo(call: CallRecord): Boolean = call.phase == CallPhase.ACTIVE &&
        call.video.negotiated &&
        call.video.localEnabled &&
        call.video.peerReceiveEnabled

    private suspend fun resolvePeerCached(accountId: String, rawPeer: String?, conversationId: String?): ResolvedCallPeer {
        if (!peerLookup.hasSources) return ResolvedCallPeer()
        val key = Triple(accountId, rawPeer?.takeIf { it.isNotBlank() }, conversationId?.takeIf { it.isNotBlank() })
        if (cachedPeerKey == key && (cachedPeerProfile.displayName != null || cachedPeerProfile.isAi)) {
            return cachedPeerProfile
        }
        val resolved = peerLookup.resolve(accountId, rawPeer, conversationId)
        cachedPeerKey = key
        cachedPeerProfile = resolved
        return resolved
    }

    private fun loadPeerAvatarIfNeeded(accountId: String, peer: String) {
        if (peer.isBlank()) return
        val key = accountId to peer
        if (loadedAvatarPeer == key) return
        loadedAvatarPeer = key
        avatars.cachedContactPath(accountId, peer)?.let { cachedPath ->
            if (cachedPath.isNotBlank() && account == accountId && record?.peer == peer) {
                local.update { it.copy(avatarPath = cachedPath) }
            }
        }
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
                is ClientResult.Ready -> {
                    if (result.value.phase == CallPhase.ENDED) teardownRequested = true
                    apply(id, result.value)
                }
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
        avatarJob?.cancel()
        watch?.cancel()
        val currentAccount = account
        val currentCallId = callId ?: record?.id
        val stateNow = local.value
        if (!teardownRequested && currentAccount != null && currentCallId != null && stateNow.stage in ACTIVE_CALL_STAGES) {
            // Active call survives ViewModel destruction / navigation pops via the process-wide CallManager.
            callManager.detachUiKeepAlive(
                ActiveCallSnapshot(
                    accountId = currentAccount,
                    callId = currentCallId,
                    conversationId = conversation ?: record?.conversation,
                    peer = stateNow.peer,
                    stage = stateNow.stage,
                    videoOffered = stateNow.videoOffered,
                    videoNegotiated = stateNow.videoNegotiated,
                    muted = stateNow.muted,
                    speaker = stateNow.speaker,
                    localVideoEnabled = false,
                    mediaStarted = mediaStarted,
                    answeredAtMonotonicMs = answeredAtMonotonicMs,
                    peerAi = stateNow.peerAi,
                    rawPeer = record?.peer.orEmpty()
                ),
                hadLocalVideo = stateNow.localVideoEnabled
            )
        } else {
            teardownRequested = true
            localVideoWanted = false
            val tracked = callManager.activeCall.value
            if (tracked == null || (currentCallId != null && tracked.callId == currentCallId)) {
                callManager.teardown()
            }
        }
    }
}

private const val TIMER_TICK_MS = 1_000L
private const val ACTIVE_FALLBACK_POLL_MS = 2_000L
private const val NANOS_PER_MS = 1_000_000L

private fun monotonicMs(): Long = System.nanoTime() / NANOS_PER_MS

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
