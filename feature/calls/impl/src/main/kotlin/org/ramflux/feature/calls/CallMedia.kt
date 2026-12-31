// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Process
import android.view.Surface
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ramflux.data.CallAecState
import org.ramflux.data.CallAudioRoute
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallMediaState
import org.ramflux.data.CallMediaUpdate
import org.ramflux.data.CallMicPermission
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult

/** Why the media engine cannot carry a call. */
enum class CallMediaRefusal {
    NO_ENGINE,
    PERMISSION_DENIED,
    AUDIO_UNAVAILABLE
}

sealed interface CallMediaResult {
    data object Started : CallMediaResult
    data class Refused(val reason: CallMediaRefusal) : CallMediaResult
}

/** Visual network quality tiers mapped from active call media state. */
enum class CallSignalQuality { GOOD, FAIR, POOR }

/** Physical audio output route categories surfaced in the call audio-output sheet. */
enum class CallAudioDeviceKind { EARPIECE, SPEAKER, WIRED_HEADSET, BLUETOOTH }

@Immutable
data class CallAudioDeviceOption(
    val id: Int?,
    val kind: CallAudioDeviceKind,
    val name: String = ""
) {
    override fun toString() = "CallAudioDeviceOption(<redacted>)"
}

/**
 * The audio and video engine boundary. An engine receives the live call and drives the core's
 * in-process `call.media.*` controls and SPSC PCM bridge, so relay credentials and media keys
 * never pass through UI state.
 */
interface CallMediaEngine {
    suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult
    fun setMuted(muted: Boolean)
    fun setSpeaker(on: Boolean)
    fun selectAudioRoute(option: CallAudioDeviceOption) = setSpeaker(option.kind == CallAudioDeviceKind.SPEAKER)
    fun setLocalVideo(enabled: Boolean, trackRevision: Int = 0): Boolean = false
    fun setPeerVideoEnabled(enabled: Boolean) = Unit
    fun switchCamera()
    fun setLocalPreviewSurface(surface: Surface?) = Unit
    fun setRemoteVideoSurface(surface: Surface?) = Unit
    val remoteRotation: StateFlow<Int> get() = MutableStateFlow(0)
    val remoteVideoActive: StateFlow<Boolean> get() = MutableStateFlow(false)
    val remoteVideoSize: StateFlow<Pair<Int, Int>>
        get() = MutableStateFlow(CallVideoController.VIDEO_WIDTH to CallVideoController.VIDEO_HEIGHT)
    val localVideoSize: StateFlow<Pair<Int, Int>>
        get() = MutableStateFlow(CallVideoController.VIDEO_HEIGHT to CallVideoController.VIDEO_WIDTH)
    val localPreviewMirrored: StateFlow<Boolean> get() = MutableStateFlow(true)
    val signalQuality: StateFlow<CallSignalQuality> get() = MutableStateFlow(CallSignalQuality.GOOD)
    val availableAudioRoutes: StateFlow<List<CallAudioDeviceOption>> get() = MutableStateFlow(emptyList())
    val activeAudioRoute: StateFlow<CallAudioDeviceOption?> get() = MutableStateFlow(null)
    val mediaFailed: StateFlow<Boolean> get() = MutableStateFlow(false)
    fun stop()
}

/** Test double engine that refuses media. */
class RefusingCallMediaEngine : CallMediaEngine {
    override suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult =
        CallMediaResult.Refused(CallMediaRefusal.NO_ENGINE)
    override fun setMuted(muted: Boolean) = Unit
    override fun setSpeaker(on: Boolean) = Unit
    override fun switchCamera() = Unit
    override fun stop() = Unit
}

/** Internal audio I/O seam so JVM tests can exercise mediaOpen/hold/resync/route/close logic without hardware codecs. */
internal interface CallMediaPlatformHooks {
    fun hasMicPermission(): Boolean
    fun acquireAudio(onRouteChanged: () -> Unit): Boolean
    fun setSpeaker(on: Boolean)
    fun selectDevice(option: CallAudioDeviceOption) = setSpeaker(option.kind == CallAudioDeviceKind.SPEAKER)
    fun availableRoutes(): List<CallAudioDeviceOption> = emptyList()
    fun activeRoute(speakerRequested: Boolean): CallAudioDeviceOption? = null
    fun currentRoute(speakerRequested: Boolean): CallAudioRoute
    fun releaseAudio()
    fun startAudioIo(token: ULong, ioGeneration: AtomicLong, running: AtomicBoolean): AudioIoHandle?
    fun startVideoSession(account: String, callId: String)
    fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean
    fun setPeerVideoEnabled(enabled: Boolean)
    fun switchCamera()
    fun setLocalPreviewSurface(surface: Surface?)
    fun setRemoteVideoSurface(surface: Surface?)
    val remoteRotation: StateFlow<Int>
    val remoteVideoActive: StateFlow<Boolean>
    val remoteVideoSize: StateFlow<Pair<Int, Int>>
        get() = MutableStateFlow(CallVideoController.VIDEO_WIDTH to CallVideoController.VIDEO_HEIGHT)
    val localVideoSize: StateFlow<Pair<Int, Int>>
        get() = MutableStateFlow(CallVideoController.VIDEO_HEIGHT to CallVideoController.VIDEO_WIDTH)
    val localPreviewMirrored: StateFlow<Boolean> get() = MutableStateFlow(true)
    fun stopVideo()
}

internal interface AudioIoHandle {
    val aecActive: Boolean
    fun stopAndRelease()
}

/**
 * In-process 1:1 voice media engine driven by `call.media.*` and the real-time SPSC PCM bridge
 * (`ramflux_v2_media_capture` / `ramflux_v2_media_render`, 48 kHz mono s16 native-endian, 960 samples).
 */
class InProcessCallMediaEngine internal constructor(
    private val calls: CallDirectoryRepository,
    private val platform: CallMediaPlatformHooks,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val holdPollMs: Long = HOLD_POLL_MS
) : CallMediaEngine {
    constructor(context: Context, calls: CallDirectoryRepository) : this(
        calls = calls,
        platform = AndroidCallMediaPlatformHooks(context, calls)
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lifecycleMutex = Mutex()
    private val controlMutex = Mutex()
    private val resourceLock = Any()

    private val running = AtomicBoolean(false)
    private val audioActive = AtomicBoolean(false)
    private val mediaToken = AtomicLong(0L)
    private val ioGeneration = AtomicLong(0L)
    private val routeGeneration = AtomicLong(0L)

    private val _mediaFailed = MutableStateFlow(false)
    override val mediaFailed: StateFlow<Boolean> = _mediaFailed.asStateFlow()

    private val _signalQuality = MutableStateFlow(CallSignalQuality.GOOD)
    override val signalQuality: StateFlow<CallSignalQuality> = _signalQuality.asStateFlow()

    private val _availableAudioRoutes = MutableStateFlow<List<CallAudioDeviceOption>>(emptyList())
    override val availableAudioRoutes: StateFlow<List<CallAudioDeviceOption>> = _availableAudioRoutes.asStateFlow()

    private val _activeAudioRoute = MutableStateFlow<CallAudioDeviceOption?>(null)
    override val activeAudioRoute: StateFlow<CallAudioDeviceOption?> = _activeAudioRoute.asStateFlow()

    @Volatile private var activeAccount: String? = null

    @Volatile private var currentSpeaker: Boolean = false

    @Volatile private var lastReportedRoute: CallAudioRoute? = null

    @Volatile private var aecActive: Boolean = false

    @Volatile private var pendingStopJob: Job? = null

    private var audioHandle: AudioIoHandle? = null
    private var updatesJob: Job? = null
    private var statusPollJob: Job? = null

    override suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult = withContext(ioDispatcher) {
        // Serialize mediaOpen strictly after any in-flight asynchronous mediaClose/teardown.
        pendingStopJob?.join()
        lifecycleMutex.withLock {
            if (running.get()) return@withContext CallMediaResult.Started
            _mediaFailed.value = false
            _signalQuality.value = CallSignalQuality.GOOD
            audioActive.set(false)
            lastReportedRoute = null

            if (!platform.hasMicPermission()) {
                return@withContext CallMediaResult.Refused(CallMediaRefusal.PERMISSION_DENIED)
            }

            val opened = openWithEditConflictRetry(account, call)
                ?: return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
            if (opened.mediaToken == 0uL) return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)

            if (!platform.acquireAudio { onAudioRouteChanged() }) {
                calls.mediaClose(account, opened.mediaToken)
                return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
            }

            mediaToken.set(opened.mediaToken.toLong())
            ioGeneration.set(opened.ioGeneration.toLong())
            routeGeneration.set(opened.routeGeneration.toLong())
            audioActive.set(opened.audioActive)
            running.set(true)

            val handle = platform.startAudioIo(opened.mediaToken, ioGeneration, running)
            if (handle == null) {
                running.set(false)
                mediaToken.set(0L)
                platform.releaseAudio()
                calls.mediaClose(account, opened.mediaToken)
                return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
            }

            aecActive = handle.aecActive
            synchronized(resourceLock) {
                audioHandle = handle
                activeAccount = account
                currentSpeaker = false
            }

            val route = platform.currentRoute(speakerRequested = false)
            refreshAudioRoutesSnapshot(speakerRequested = false)
            val aecState = aecFor(route, aecActive)
            val routed = controlMutex.withLock {
                executeWithStaleIoRetryLocked(account, opened.mediaToken) { ioGen ->
                    val nextRouteGen = routeGeneration.incrementAndGet().toULong()
                    calls.mediaAudioRoute(
                        account = account,
                        mediaToken = opened.mediaToken,
                        ioGeneration = ioGen,
                        routeGeneration = nextRouteGen,
                        route = route,
                        aec = aecState,
                        microphonePermission = CallMicPermission.GRANTED
                    )
                }
            }
            if (routed !is ClientResult.Ready || routed.value.phase == "closed" || routed.value.phase == "failed") {
                teardownResourcesLocked(
                    snapshotResources(clearRunning = true),
                    closeInCore = true
                )
                return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
            }
            lastReportedRoute = route

            // Subscribe to `call.media.changed` (and terminal resync signals) before attempting activation so
            // gateway_hold -> authorized transitions and io_generation rotations are never missed.
            val newUpdatesJob = scope.launch {
                calls.mediaUpdates(account).collect { update ->
                    if (!running.get()) return@collect
                    when (update) {
                        is CallMediaUpdate.Row -> handleMediaRow(account, update.state)
                        CallMediaUpdate.Resync -> syncMediaStatus(account, opened.mediaToken)
                    }
                }
            }
            val newPollJob = scope.launch {
                // Immediately read status right after subscribing to close any gap between route and subscribe.
                syncMediaStatus(account, opened.mediaToken)
                while (isActive && running.get()) {
                    delay(holdPollMs)
                    if (running.get() && !audioActive.get()) {
                        syncMediaStatus(account, opened.mediaToken)
                    }
                }
            }
            synchronized(resourceLock) {
                updatesJob?.cancel()
                statusPollJob?.cancel()
                updatesJob = newUpdatesJob
                statusPollJob = newPollJob
            }

            // Core holds media (`authorized == false`, e.g. `gateway_hold`) until gateway CallResolved lands.
            // Never tear down the session on a transient hold; `updatesJob` and `statusPollJob` re-arm
            // audio_active as soon as Core publishes `authorized == true`.
            if (routed.value.authorized && !routed.value.audioActive) {
                val activeReply = controlMutex.withLock {
                    executeWithStaleIoRetryLocked(account, opened.mediaToken) { ioGen ->
                        calls.mediaAudioActive(
                            account = account,
                            mediaToken = opened.mediaToken,
                            ioGeneration = ioGen,
                            active = true
                        )
                    }
                }
                if (activeReply !is ClientResult.Ready) {
                    val status = calls.mediaStatus(account, opened.mediaToken)
                    if (status !is ClientResult.Ready || status.value.phase == "closed" || status.value.phase == "failed") {
                        teardownResourcesLocked(
                            snapshotResources(clearRunning = true),
                            closeInCore = true
                        )
                        return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
                    }
                    syncGenerationsFrom(status.value)
                }
            }

            // Start remote video receive/decode loop; local camera stays OFF until explicit local user opt-in.
            platform.startVideoSession(account, call.id)
            CallMediaResult.Started
        }
    }

    private suspend fun openWithEditConflictRetry(account: String, call: CallRecord): CallMediaState? {
        val first = calls.mediaOpen(account, call.id, call.sequence)
        if (first is ClientResult.Ready) return first.value
        val problem = (first as? ClientResult.Failed)?.problem
        if (problem == null || !problem.isEditConflict()) return null
        val listed = (calls.list(account) as? ClientResult.Ready)?.value ?: return null
        val fresh = listed.firstOrNull { it.id == call.id } ?: return null
        if (fresh.phase == CallPhase.ENDED) return null
        return (calls.mediaOpen(account, fresh.id, fresh.sequence) as? ClientResult.Ready)?.value
    }

    private suspend fun syncMediaStatus(account: String, token: ULong) {
        if (!running.get() || mediaToken.get().toULong() != token) return
        val status = calls.mediaStatus(account, token)
        if (status is ClientResult.Ready) {
            handleMediaRow(account, status.value)
        }
    }

    private suspend fun handleMediaRow(account: String, row: CallMediaState) {
        if (row.mediaToken.toLong() != mediaToken.get()) return
        syncGenerationsFrom(row)
        if (row.phase == "closed" || row.phase == "failed") {
            if (running.get()) {
                _mediaFailed.value = true
                _signalQuality.value = CallSignalQuality.POOR
                stop()
            }
            return
        }
        _signalQuality.value = if (row.authorized) CallSignalQuality.GOOD else CallSignalQuality.FAIR
        if (row.phase == "ready" && row.authorized && !row.audioActive && running.get()) {
            tryActivateAudio(account, row.mediaToken)
        }
    }

    private fun syncGenerationsFrom(row: CallMediaState) {
        ioGeneration.updateAndGet { current -> maxOf(current.toULong(), row.ioGeneration).toLong() }
        routeGeneration.updateAndGet { current -> maxOf(current.toULong(), row.routeGeneration).toLong() }
        audioActive.set(row.audioActive)
    }

    private suspend fun tryActivateAudio(account: String, token: ULong) {
        controlMutex.withLock {
            if (!running.get() || mediaToken.get().toULong() != token || audioActive.get()) return
            executeWithStaleIoRetryLocked(account, token) { ioGen ->
                calls.mediaAudioActive(
                    account = account,
                    mediaToken = token,
                    ioGeneration = ioGen,
                    active = true
                )
            }
        }
    }

    private suspend fun executeWithStaleIoRetryLocked(
        account: String,
        token: ULong,
        call: suspend (ULong) -> ClientResult<CallMediaState>
    ): ClientResult<CallMediaState> {
        val triedIo = ioGeneration.get().toULong()
        val first = call(triedIo)
        if (first is ClientResult.Ready) {
            syncGenerationsFrom(first.value)
            return first
        }
        if (first is ClientResult.Failed) {
            val status = calls.mediaStatus(account, token)
            if (status is ClientResult.Ready) {
                syncGenerationsFrom(status.value)
                if (status.value.phase == "closed" || status.value.phase == "failed") {
                    if (running.get()) {
                        _mediaFailed.value = true
                        stop()
                    }
                    return first
                }
                if (status.value.ioGeneration != triedIo) {
                    val retried = call(status.value.ioGeneration)
                    if (retried is ClientResult.Ready) {
                        syncGenerationsFrom(retried.value)
                    }
                    return retried
                }
            }
        }
        return first
    }

    override fun setMuted(muted: Boolean) {
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        scope.launch {
            controlMutex.withLock {
                if (!running.get() || mediaToken.get().toULong() != token) return@withLock
                executeWithStaleIoRetryLocked(account, token) { ioGen ->
                    calls.mediaSetMuted(account, token, ioGen, muted)
                }
            }
        }
    }

    override fun setSpeaker(on: Boolean) {
        currentSpeaker = on
        platform.setSpeaker(on)
        refreshAudioRoutesSnapshot(speakerRequested = on)
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        scope.launch {
            applyAudioRoute(account, token, speakerRequested = on, forceReport = true)
        }
    }

    override fun selectAudioRoute(option: CallAudioDeviceOption) {
        val speakerOn = option.kind == CallAudioDeviceKind.SPEAKER
        currentSpeaker = speakerOn
        platform.selectDevice(option)
        refreshAudioRoutesSnapshot(speakerRequested = speakerOn)
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        scope.launch {
            applyAudioRoute(account, token, speakerRequested = speakerOn, forceReport = true)
        }
    }

    private fun refreshAudioRoutesSnapshot(speakerRequested: Boolean) {
        _availableAudioRoutes.value = platform.availableRoutes()
        _activeAudioRoute.value = platform.activeRoute(speakerRequested)
    }

    private fun onAudioRouteChanged() {
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        val speakerOn = currentSpeaker
        if (!speakerOn) {
            // Re-evaluate BT/wired preference when a headset connects or disconnects while speaker is off.
            platform.setSpeaker(false)
        }
        refreshAudioRoutesSnapshot(speakerRequested = speakerOn)
        scope.launch {
            applyAudioRoute(account, token, speakerRequested = speakerOn, forceReport = false)
        }
    }

    private suspend fun applyAudioRoute(account: String, token: ULong, speakerRequested: Boolean, forceReport: Boolean) {
        controlMutex.withLock {
            if (!running.get() || mediaToken.get().toULong() != token) return@withLock
            val route = platform.currentRoute(speakerRequested = speakerRequested)
            if (!forceReport && route == lastReportedRoute) return@withLock
            val aecState = aecFor(route, aecActive)
            val routed = executeWithStaleIoRetryLocked(account, token) { ioGen ->
                val nextRouteGen = routeGeneration.incrementAndGet().toULong()
                calls.mediaAudioRoute(
                    account = account,
                    mediaToken = token,
                    ioGeneration = ioGen,
                    routeGeneration = nextRouteGen,
                    route = route,
                    aec = aecState,
                    microphonePermission = CallMicPermission.GRANTED
                )
            }
            if (routed is ClientResult.Ready) {
                lastReportedRoute = route
                if (routed.value.phase == "closed" || routed.value.phase == "failed") {
                    if (running.get()) {
                        _mediaFailed.value = true
                        stop()
                    }
                    return@withLock
                }
                // Check `authorized` before re-activating audio; if held (`gateway_hold`), updatesJob/poll activates later.
                if (routed.value.authorized && running.get()) {
                    executeWithStaleIoRetryLocked(account, token) { ioGen ->
                        calls.mediaAudioActive(account, token, ioGen, active = true)
                    }
                }
            }
        }
    }

    override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean {
        if (enabled && !running.get()) return false
        return platform.setLocalVideo(enabled, trackRevision)
    }

    override fun setPeerVideoEnabled(enabled: Boolean) {
        platform.setPeerVideoEnabled(enabled)
    }

    override fun switchCamera() {
        if (!running.get()) return
        platform.switchCamera()
    }

    override fun setLocalPreviewSurface(surface: Surface?) {
        platform.setLocalPreviewSurface(surface)
    }

    override fun setRemoteVideoSurface(surface: Surface?) {
        platform.setRemoteVideoSurface(surface)
    }

    override val remoteRotation: StateFlow<Int>
        get() = platform.remoteRotation

    override val remoteVideoActive: StateFlow<Boolean>
        get() = platform.remoteVideoActive

    override val remoteVideoSize: StateFlow<Pair<Int, Int>>
        get() = platform.remoteVideoSize

    override val localVideoSize: StateFlow<Pair<Int, Int>>
        get() = platform.localVideoSize

    override val localPreviewMirrored: StateFlow<Boolean>
        get() = platform.localPreviewMirrored

    override fun stop() {
        val snapshot = snapshotResources(clearRunning = true)
        if (!snapshot.hasWork()) return
        // Non-blocking on Main Thread: thread joins, codec release, and mediaClose run serialized on Dispatchers.IO.
        val previousStop = pendingStopJob
        pendingStopJob = scope.launch {
            previousStop?.join()
            lifecycleMutex.withLock {
                teardownResourcesLocked(snapshot, closeInCore = true)
            }
        }
    }

    private data class TeardownSnapshot(
        val wasRunning: Boolean,
        val handle: AudioIoHandle?,
        val account: String?,
        val token: ULong
    ) {
        fun hasWork(): Boolean = wasRunning ||
            handle != null ||
            (account != null && token != 0uL)
    }

    private fun snapshotResources(clearRunning: Boolean): TeardownSnapshot {
        val wasRunning = if (clearRunning) running.getAndSet(false) else running.get()
        audioActive.set(false)
        lastReportedRoute = null
        return synchronized(resourceLock) {
            updatesJob?.cancel()
            updatesJob = null
            statusPollJob?.cancel()
            statusPollJob = null
            val snap = TeardownSnapshot(
                wasRunning = wasRunning,
                handle = audioHandle,
                account = activeAccount,
                token = mediaToken.getAndSet(0L).toULong()
            )
            audioHandle = null
            activeAccount = null
            ioGeneration.set(0L)
            snap
        }
    }

    private suspend fun teardownResourcesLocked(snapshot: TeardownSnapshot, closeInCore: Boolean) {
        platform.stopVideo()
        snapshot.handle?.stopAndRelease()
        if (snapshot.wasRunning || snapshot.handle != null) {
            platform.releaseAudio()
        }
        _availableAudioRoutes.value = emptyList()
        _activeAudioRoute.value = null
        if (closeInCore && snapshot.account != null && snapshot.token != 0uL) {
            calls.mediaClose(snapshot.account, snapshot.token)
        }
    }

    private companion object {
        const val HOLD_POLL_MS = 2_000L
        const val EDIT_CONFLICT_CODE = 7

        fun ClientProblem.isEditConflict(): Boolean =
            code == EDIT_CONFLICT_CODE || statusName == "edit_conflict" || check == "edit_conflict"

        fun aecFor(route: CallAudioRoute, aecEnabled: Boolean): CallAecState = when (route) {
            CallAudioRoute.WIRED -> CallAecState.BYPASSED
            CallAudioRoute.RECEIVER, CallAudioRoute.SPEAKER -> if (aecEnabled) CallAecState.ENABLED else CallAecState.UNAVAILABLE
            CallAudioRoute.UNAVAILABLE -> CallAecState.UNAVAILABLE
        }
    }
}

/**
 * Resolves whether voice-communication AEC is active for the open Android [AudioRecord].
 *
 * On ColorOS / MediaTek / Qualcomm HALs (such as OPPO `CPH2701` on Android 16), [MediaRecorder.AudioSource.VOICE_COMMUNICATION]
 * enforces hardware/HAL acoustic echo cancellation while [AcousticEchoCanceler.create] may return a non-null software
 * AudioEffect wrapper whose `enabled` property remains `false`. Platform AEC is active whenever the capture source is
 * [MediaRecorder.AudioSource.VOICE_COMMUNICATION] or an explicit software [AcousticEchoCanceler] is enabled.
 */
internal fun resolveVoiceCommunicationAecEnabled(audioSource: Int, echoCancelerEnabled: Boolean?): Boolean =
    audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION || echoCancelerEnabled == true

/**
 * Resolves whether voice-call audio focus is granted for in-process call media.
 *
 * When a self-managed [RamfluxConnectionService] Telecom [android.telecom.Connection] is active
 * (`PROPERTY_SELF_MANAGED`, `audioModeIsVoip = true`), Android's `com.android.server.telecom` acquires
 * `AudioFocus_For_Phone_Ring_And_Calls` with `AUDIOFOCUS_FLAG_LOCK` (`flags = 0x4`) on behalf of the call,
 * causing any redundant app-level [AudioManager.requestAudioFocus] to return [AudioManager.AUDIOFOCUS_REQUEST_FAILED].
 */
internal fun resolveCallAudioFocusGranted(requestFocusResult: Int, telecomConnectionActive: Boolean): Boolean =
    telecomConnectionActive || requestFocusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

private class AndroidCallMediaPlatformHooks(
    private val context: Context,
    private val calls: CallDirectoryRepository
) : CallMediaPlatformHooks {
    private val callAudio = CallAudio(context)
    private val videoController = CallVideoController(context, calls)

    override fun hasMicPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    override fun acquireAudio(onRouteChanged: () -> Unit): Boolean = callAudio.acquire(onRouteChanged)

    override fun setSpeaker(on: Boolean) = callAudio.speaker(on)

    override fun selectDevice(option: CallAudioDeviceOption) = callAudio.selectDevice(option)

    override fun availableRoutes(): List<CallAudioDeviceOption> = callAudio.availableRoutes()

    override fun activeRoute(speakerRequested: Boolean): CallAudioDeviceOption? = callAudio.activeRoute(speakerRequested)

    override fun currentRoute(speakerRequested: Boolean): CallAudioRoute = callAudio.currentRoute(speakerRequested)

    override fun releaseAudio() = callAudio.release()

    override fun startAudioIo(token: ULong, ioGeneration: AtomicLong, running: AtomicBoolean): AudioIoHandle? {
        val audioRecord = createAudioRecord()
        val audioTrack = createAudioTrack()
        if (audioRecord == null || audioTrack == null) {
            audioRecord?.release()
            audioTrack?.release()
            return null
        }
        var echoCanceler = if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply {
                    runCatching { enabled = true }
                }
            }.getOrNull()
        } else {
            null
        }
        val softwareAecEnabled = echoCanceler?.let { runCatching { it.enabled }.getOrDefault(false) }
        if (echoCanceler != null && softwareAecEnabled != true) {
            runCatching { echoCanceler.release() }
            echoCanceler = null
        }
        // VOICE_COMMUNICATION mandates platform/HAL AEC on Android even when software AcousticEchoCanceler is null or disabled.
        val aecEnabled = resolveVoiceCommunicationAecEnabled(
            audioSource = runCatching { audioRecord.audioSource }.getOrDefault(MediaRecorder.AudioSource.VOICE_COMMUNICATION),
            echoCancelerEnabled = softwareAecEnabled
        )
        val captureThread = Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val pcm = ShortArray(FRAME_SAMPLES)
                runCatching { audioRecord.startRecording() }.onFailure { return@Thread }
                while (running.get()) {
                    val read = audioRecord.read(pcm, 0, FRAME_SAMPLES, AudioRecord.READ_BLOCKING)
                    if (read == FRAME_SAMPLES) {
                        val gen = ioGeneration.get().toULong()
                        calls.mediaCapture(token, gen, pcm, FRAME_SAMPLES)
                    } else if (read < 0) {
                        break
                    }
                }
            },
            "rf-voice-capture"
        ).apply { start() }

        val renderThread = Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val pcm = ShortArray(FRAME_SAMPLES)
                runCatching { audioTrack.play() }.onFailure { return@Thread }
                while (running.get()) {
                    val gen = ioGeneration.get().toULong()
                    if (calls.mediaRender(token, gen, pcm, FRAME_SAMPLES) != 0) {
                        pcm.fill(0)
                    }
                    val written = audioTrack.write(pcm, 0, FRAME_SAMPLES, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) break
                }
            },
            "rf-voice-render"
        ).apply { start() }

        return object : AudioIoHandle {
            override val aecActive: Boolean = aecEnabled
            override fun stopAndRelease() {
                runCatching { audioRecord.stop() }
                runCatching { audioTrack.stop() }
                runCatching { captureThread.join(THREAD_JOIN_MS) }
                runCatching { renderThread.join(THREAD_JOIN_MS) }
                runCatching { echoCanceler?.release() }
                runCatching { audioRecord.release() }
                runCatching { audioTrack.release() }
            }
        }
    }

    override fun startVideoSession(account: String, callId: String) = videoController.startSession(account, callId)

    override fun setLocalVideo(enabled: Boolean, trackRevision: Int): Boolean = videoController.setLocalVideo(enabled, trackRevision)

    override fun setPeerVideoEnabled(enabled: Boolean) = videoController.setPeerVideoEnabled(enabled)

    override fun switchCamera() = videoController.switchCamera()

    override fun setLocalPreviewSurface(surface: Surface?) = videoController.setLocalPreviewSurface(surface)

    override fun setRemoteVideoSurface(surface: Surface?) = videoController.setRemoteVideoSurface(surface)

    override val remoteRotation: StateFlow<Int> get() = videoController.remoteRotation

    override val remoteVideoActive: StateFlow<Boolean> get() = videoController.remoteVideoActive

    override val remoteVideoSize: StateFlow<Pair<Int, Int>> get() = videoController.remoteVideoSize

    override val localVideoSize: StateFlow<Pair<Int, Int>> get() = videoController.localVideoSize

    override val localPreviewMirrored: StateFlow<Boolean> get() = videoController.localPreviewMirrored

    override fun stopVideo() = videoController.stop()

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return null
        val bufferBytes = maxOf(minBytes, FRAME_BYTES * 4)
        return runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
    }

    private fun createAudioTrack(): AudioTrack? {
        val minBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return null
        val bufferBytes = maxOf(minBytes, FRAME_BYTES * 4)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        return runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .takeIf { it.state == AudioTrack.STATE_INITIALIZED }
        }.getOrNull()
    }

    private companion object {
        const val SAMPLE_RATE_HZ = 48_000
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val THREAD_JOIN_MS = 500L
    }
}

/**
 * Audio focus and routing for a call: voice-communication focus, communication mode, Bluetooth and
 * wired headset priority when speaker is off, and hot-plug route observation.
 */
class CallAudio(context: Context) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val callbackLock = Any()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { }
        .build()

    private var deviceCallback: AudioDeviceCallback? = null
    private var commDeviceListener: Any? = null

    @Volatile private var ownsDirectFocus = false

    fun acquire(onRouteChanged: () -> Unit = {}): Boolean {
        val telecomBefore = RamfluxConnectionService.hasActiveConnection()
        val focusResult = if (telecomBefore) {
            RamfluxConnectionService.markActive()
            ownsDirectFocus = false
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            val res = audio.requestAudioFocus(focus)
            ownsDirectFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            res
        }
        val telecomActive = telecomBefore || RamfluxConnectionService.hasActiveConnection()
        if (telecomActive && !telecomBefore) {
            RamfluxConnectionService.markActive()
        }
        val granted = resolveCallAudioFocusGranted(
            requestFocusResult = focusResult,
            telecomConnectionActive = telecomActive
        )
        if (granted) {
            runCatching { audio.mode = AudioManager.MODE_IN_COMMUNICATION }
            // Prefer connected Bluetooth or wired headset before earpiece on initial call setup.
            speaker(false)
            registerRouteListeners(onRouteChanged)
        }
        return granted
    }

    fun speaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audio.availableCommunicationDevices
            val chosen = if (on) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                selectPreferredNonSpeakerDevice(devices)
            }
            if (chosen != null) {
                runCatching { audio.setCommunicationDevice(chosen) }
            } else if (!on) {
                runCatching { audio.clearCommunicationDevice() }
            }
        } else {
            // The communication-device API exists from Android 12; earlier versions only have this flag.
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        }
    }

    fun selectDevice(option: CallAudioDeviceOption) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audio.availableCommunicationDevices
            val exact = option.id?.let { id -> devices.firstOrNull { it.id == id } }
            val byKind = devices.firstOrNull { kindForDeviceType(it.type) == option.kind }
            val target = exact ?: byKind
            if (target != null) {
                runCatching { audio.setCommunicationDevice(target) }
                return
            }
        }
        speaker(option.kind == CallAudioDeviceKind.SPEAKER)
    }

    fun availableRoutes(): List<CallAudioDeviceOption> {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.availableCommunicationDevices
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        val mapped = mutableListOf<CallAudioDeviceOption>()
        var hasEarpiece = false
        var hasSpeaker = false
        for (device in raw) {
            val kind = kindForDeviceType(device.type) ?: continue
            when (kind) {
                CallAudioDeviceKind.EARPIECE -> if (!hasEarpiece) {
                    hasEarpiece = true
                    mapped += CallAudioDeviceOption(device.id, kind)
                }
                CallAudioDeviceKind.SPEAKER -> if (!hasSpeaker) {
                    hasSpeaker = true
                    mapped += CallAudioDeviceOption(device.id, kind)
                }
                CallAudioDeviceKind.BLUETOOTH, CallAudioDeviceKind.WIRED_HEADSET -> {
                    val label = device.productName?.toString()?.trim().orEmpty()
                    if (mapped.none { it.kind == kind && it.name == label }) {
                        mapped += CallAudioDeviceOption(device.id, kind, label)
                    }
                }
            }
        }
        if (!hasEarpiece) mapped += CallAudioDeviceOption(null, CallAudioDeviceKind.EARPIECE)
        if (!hasSpeaker) mapped += CallAudioDeviceOption(null, CallAudioDeviceKind.SPEAKER)
        return mapped.sortedBy { routeSortOrder(it.kind) }
    }

    fun activeRoute(speakerRequested: Boolean): CallAudioDeviceOption? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audio.communicationDevice
            if (device != null) {
                val kind = kindForDeviceType(device.type)
                if (kind != null) {
                    val label = if (kind == CallAudioDeviceKind.BLUETOOTH || kind == CallAudioDeviceKind.WIRED_HEADSET) {
                        device.productName?.toString()?.trim().orEmpty()
                    } else {
                        ""
                    }
                    return CallAudioDeviceOption(device.id, kind, label)
                }
            }
        }
        val routes = availableRoutes()
        return when (currentRoute(speakerRequested)) {
            CallAudioRoute.SPEAKER -> routes.firstOrNull { it.kind == CallAudioDeviceKind.SPEAKER }
            CallAudioRoute.WIRED -> routes.firstOrNull { it.kind == CallAudioDeviceKind.BLUETOOTH }
                ?: routes.firstOrNull { it.kind == CallAudioDeviceKind.WIRED_HEADSET }
            CallAudioRoute.RECEIVER -> routes.firstOrNull { it.kind == CallAudioDeviceKind.EARPIECE }
            CallAudioRoute.UNAVAILABLE -> null
        }
    }

    fun currentRoute(speakerRequested: Boolean): CallAudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audio.communicationDevice
            if (device != null) {
                return routeForDeviceType(device.type, speakerRequested)
            }
        }
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (!speakerRequested && outputs.any { isHeadsetOrBluetooth(it.type) }) {
            return CallAudioRoute.WIRED
        }
        return if (speakerRequested) CallAudioRoute.SPEAKER else CallAudioRoute.RECEIVER
    }

    fun release() {
        unregisterRouteListeners()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audio.clearCommunicationDevice() }
        }
        if (!RamfluxConnectionService.hasActiveConnection()) {
            runCatching { audio.mode = AudioManager.MODE_NORMAL }
        }
        if (ownsDirectFocus) {
            ownsDirectFocus = false
            runCatching { audio.abandonAudioFocusRequest(focus) }
        }
    }

    private fun registerRouteListeners(onRouteChanged: () -> Unit) {
        synchronized(callbackLock) {
            unregisterRouteListenersLocked()
            val devCb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    onRouteChanged()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    onRouteChanged()
                }
            }
            deviceCallback = devCb
            runCatching { audio.registerAudioDeviceCallback(devCb, null) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = AudioManager.OnCommunicationDeviceChangedListener {
                    onRouteChanged()
                }
                commDeviceListener = listener
                val direct = Executor { command -> command.run() }
                runCatching { audio.addOnCommunicationDeviceChangedListener(direct, listener) }
            }
        }
    }

    private fun unregisterRouteListeners() {
        synchronized(callbackLock) {
            unregisterRouteListenersLocked()
        }
    }

    private fun unregisterRouteListenersLocked() {
        deviceCallback?.let { runCatching { audio.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                runCatching { audio.removeOnCommunicationDeviceChangedListener(it) }
            }
        }
        commDeviceListener = null
    }

    internal companion object {
        fun selectPreferredNonSpeakerDevice(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
            for (priorityType in NON_SPEAKER_PRIORITY) {
                devices.firstOrNull { it.type == priorityType }?.let { return it }
            }
            return null
        }

        fun isHeadsetOrBluetooth(type: Int): Boolean = type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

        fun routeForDeviceType(type: Int, speakerRequested: Boolean): CallAudioRoute = when {
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioRoute.SPEAKER
            type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallAudioRoute.RECEIVER
            isHeadsetOrBluetooth(type) -> CallAudioRoute.WIRED
            else -> if (speakerRequested) CallAudioRoute.SPEAKER else CallAudioRoute.RECEIVER
        }

        private fun kindForDeviceType(type: Int): CallAudioDeviceKind? = when {
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioDeviceKind.SPEAKER
            type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallAudioDeviceKind.EARPIECE
            isBluetoothDeviceType(type) -> CallAudioDeviceKind.BLUETOOTH
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE ->
                CallAudioDeviceKind.WIRED_HEADSET
            else -> null
        }

        private fun isBluetoothDeviceType(type: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_HEARING_AID)
        }

        private fun routeSortOrder(kind: CallAudioDeviceKind): Int = when (kind) {
            CallAudioDeviceKind.BLUETOOTH -> 0
            CallAudioDeviceKind.WIRED_HEADSET -> 1
            CallAudioDeviceKind.EARPIECE -> 2
            CallAudioDeviceKind.SPEAKER -> 3
        }

        private val NON_SPEAKER_PRIORITY: List<Int> = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_USB_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            add(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        }
    }
}
