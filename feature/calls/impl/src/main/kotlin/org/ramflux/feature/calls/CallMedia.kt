// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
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
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.ramflux.data.CallAecState
import org.ramflux.data.CallAudioRoute
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallMicPermission
import org.ramflux.data.CallRecord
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

/**
 * The audio and video engine boundary. An engine receives the live call and drives the core's
 * in-process `call.media.*` controls and SPSC PCM bridge, so relay credentials and media keys
 * never pass through UI state.
 */
interface CallMediaEngine {
    suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult
    fun setMuted(muted: Boolean)
    fun setSpeaker(on: Boolean)
    fun setLocalVideo(enabled: Boolean): Boolean = false
    fun switchCamera()
    fun setLocalPreviewSurface(surface: Surface?) = Unit
    fun setRemoteVideoSurface(surface: Surface?) = Unit
    val remoteRotation: StateFlow<Int> get() = MutableStateFlow(0)
    val remoteVideoActive: StateFlow<Boolean> get() = MutableStateFlow(false)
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

/**
 * In-process 1:1 voice media engine driven by `call.media.*` and the real-time SPSC PCM bridge
 * (`ramflux_v2_media_capture` / `ramflux_v2_media_render`, 48 kHz mono s16 native-endian, 960 samples).
 */
class InProcessCallMediaEngine(
    private val context: Context,
    private val calls: CallDirectoryRepository
) : CallMediaEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callAudio = CallAudio(context)
    private val videoController = CallVideoController(context, calls)
    private val running = AtomicBoolean(false)
    private val activating = AtomicBoolean(false)
    private val mediaToken = AtomicLong(0L)
    private val ioGeneration = AtomicLong(0L)
    private val routeGeneration = AtomicLong(0L)

    @Volatile private var activeAccount: String? = null

    @Volatile private var currentSpeaker: Boolean = false

    @Volatile private var aecActive: Boolean = false

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private var renderThread: Thread? = null
    private var updatesJob: Job? = null

    @SuppressLint("MissingPermission")
    override suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult = withContext(Dispatchers.IO) {
        if (running.get()) return@withContext CallMediaResult.Started
        val micGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) return@withContext CallMediaResult.Refused(CallMediaRefusal.PERMISSION_DENIED)

        val opened = when (val result = calls.mediaOpen(account, call.id, call.sequence)) {
            is ClientResult.Ready -> result.value
            else -> return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
        }
        if (opened.mediaToken == 0uL) return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)

        if (!callAudio.acquire()) {
            calls.mediaClose(account, opened.mediaToken)
            return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
        }

        val audioRecord = createAudioRecord()
        val audioTrack = createAudioTrack()
        if (audioRecord == null || audioTrack == null) {
            audioRecord?.release()
            audioTrack?.release()
            callAudio.release()
            calls.mediaClose(account, opened.mediaToken)
            return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
        }

        val echoCanceler = if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else {
            null
        }
        // VOICE_COMMUNICATION applies platform AEC on Android even when explicit AcousticEchoCanceler is null.
        aecActive = echoCanceler?.enabled ?: true
        record = audioRecord
        aec = echoCanceler
        track = audioTrack
        activeAccount = account
        currentSpeaker = false
        mediaToken.set(opened.mediaToken.toLong())
        ioGeneration.set(opened.ioGeneration.toLong())
        routeGeneration.set(opened.routeGeneration.toLong())

        val route = callAudio.currentRoute(speakerRequested = false)
        val aecState = aecFor(route, aecActive)
        val nextRouteGen = routeGeneration.incrementAndGet().toULong()
        val routed = when (
            val r = calls.mediaAudioRoute(
                account = account,
                mediaToken = opened.mediaToken,
                ioGeneration = ioGeneration.get().toULong(),
                routeGeneration = nextRouteGen,
                route = route,
                aec = aecState,
                microphonePermission = CallMicPermission.GRANTED
            )
        ) {
            is ClientResult.Ready -> r.value
            else -> {
                stop()
                return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
            }
        }
        if (routed.phase == "closed" || routed.phase == "failed") {
            stop()
            return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
        }
        // Core rotates io_generation on accepted audio_route: propagate before starting threads & activating!
        ioGeneration.set(routed.ioGeneration.toLong())

        running.set(true)
        startThreads(audioRecord, audioTrack)

        // Subscribe to `call.media.changed` before attempting activation so gateway_hold -> authorized
        // transitions and io_generation rotations are never missed.
        updatesJob?.cancel()
        updatesJob = scope.launch {
            calls.mediaUpdates(account).collect { row ->
                if (row.mediaToken.toLong() != mediaToken.get()) return@collect
                ioGeneration.updateAndGet { current -> maxOf(current.toULong(), row.ioGeneration).toLong() }
                if (row.phase == "closed" || row.phase == "failed") {
                    stop()
                    return@collect
                }
                if (row.phase == "ready" && row.authorized && !row.audioActive && running.get()) {
                    tryActivateAudio(account, row.mediaToken)
                }
            }
        }

        // Core holds media (`authorized == false`, e.g. `gateway_hold`) until gateway CallResolved lands.
        // Never tear down the session on a transient hold; `updatesJob` re-arms audio_active as soon as
        // Core publishes `authorized == true`.
        if (routed.authorized) {
            val activeReply = calls.mediaAudioActive(
                account = account,
                mediaToken = opened.mediaToken,
                ioGeneration = ioGeneration.get().toULong(),
                active = true
            )
            when (activeReply) {
                is ClientResult.Ready -> ioGeneration.set(activeReply.value.ioGeneration.toLong())
                else -> {
                    val status = calls.mediaStatus(account, opened.mediaToken)
                    if (status !is ClientResult.Ready || status.value.phase == "closed" || status.value.phase == "failed") {
                        stop()
                        return@withContext CallMediaResult.Refused(CallMediaRefusal.AUDIO_UNAVAILABLE)
                    }
                    ioGeneration.updateAndGet { current -> maxOf(current.toULong(), status.value.ioGeneration).toLong() }
                }
            }
        }

        // Start remote video receive/decode loop; local camera stays OFF until explicit local user opt-in.
        videoController.startSession(account, call.id)
        CallMediaResult.Started
    }

    private suspend fun tryActivateAudio(account: String, token: ULong) {
        if (!activating.compareAndSet(false, true)) return
        try {
            if (!running.get() || mediaToken.get().toULong() != token) return
            val activated = calls.mediaAudioActive(
                account = account,
                mediaToken = token,
                ioGeneration = ioGeneration.get().toULong(),
                active = true
            )
            if (activated is ClientResult.Ready) {
                ioGeneration.updateAndGet { current -> maxOf(current.toULong(), activated.value.ioGeneration).toLong() }
            }
        } finally {
            activating.set(false)
        }
    }

    override fun setMuted(muted: Boolean) {
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        scope.launch {
            val result = calls.mediaSetMuted(account, token, ioGeneration.get().toULong(), muted)
            if (result is ClientResult.Ready) {
                ioGeneration.set(result.value.ioGeneration.toLong())
            }
        }
    }

    override fun setSpeaker(on: Boolean) {
        currentSpeaker = on
        callAudio.speaker(on)
        val account = activeAccount ?: return
        val token = mediaToken.get().toULong()
        if (token == 0uL || !running.get()) return
        scope.launch {
            val route = callAudio.currentRoute(speakerRequested = on)
            val aecState = aecFor(route, aecActive)
            val nextRouteGen = routeGeneration.incrementAndGet().toULong()
            val routed = calls.mediaAudioRoute(
                account = account,
                mediaToken = token,
                ioGeneration = ioGeneration.get().toULong(),
                routeGeneration = nextRouteGen,
                route = route,
                aec = aecState,
                microphonePermission = CallMicPermission.GRANTED
            )
            if (routed is ClientResult.Ready) {
                val nextIo = routed.value.ioGeneration
                ioGeneration.set(nextIo.toLong())
                val activated = calls.mediaAudioActive(account, token, nextIo, active = true)
                if (activated is ClientResult.Ready) {
                    ioGeneration.set(activated.value.ioGeneration.toLong())
                }
            }
        }
    }

    override fun setLocalVideo(enabled: Boolean): Boolean {
        if (!running.get()) return false
        return videoController.setLocalVideo(enabled)
    }

    override fun switchCamera() {
        if (!running.get()) return
        videoController.switchCamera()
    }

    override fun setLocalPreviewSurface(surface: Surface?) {
        videoController.setLocalPreviewSurface(surface)
    }

    override fun setRemoteVideoSurface(surface: Surface?) {
        videoController.setRemoteVideoSurface(surface)
    }

    override val remoteRotation: StateFlow<Int>
        get() = videoController.remoteRotation

    override val remoteVideoActive: StateFlow<Boolean>
        get() = videoController.remoteVideoActive

    override fun stop() {
        val wasRunning = running.getAndSet(false)
        videoController.stop()
        updatesJob?.cancel()
        updatesJob = null

        val r = record
        record = null
        val t = track
        track = null
        val c = aec
        aec = null

        runCatching { r?.stop() }
        runCatching { t?.stop() }
        captureThread?.let { runCatching { it.join(THREAD_JOIN_MS) } }
        renderThread?.let { runCatching { it.join(THREAD_JOIN_MS) } }
        captureThread = null
        renderThread = null

        runCatching { c?.release() }
        runCatching { r?.release() }
        runCatching { t?.release() }
        if (wasRunning || r != null || t != null) {
            callAudio.release()
        }

        val account = activeAccount
        activeAccount = null
        val token = mediaToken.getAndSet(0L).toULong()
        ioGeneration.set(0L)
        if (account != null && token != 0uL) {
            scope.launch { calls.mediaClose(account, token) }
        }
    }

    private fun startThreads(audioRecord: AudioRecord, audioTrack: AudioTrack) {
        val token = mediaToken.get().toULong()
        captureThread = Thread(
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

        renderThread = Thread(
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
    }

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

        fun aecFor(route: CallAudioRoute, aecEnabled: Boolean): CallAecState = when (route) {
            CallAudioRoute.WIRED -> CallAecState.BYPASSED
            CallAudioRoute.RECEIVER, CallAudioRoute.SPEAKER -> if (aecEnabled) CallAecState.ENABLED else CallAecState.UNAVAILABLE
            CallAudioRoute.UNAVAILABLE -> CallAecState.UNAVAILABLE
        }
    }
}

/**
 * Audio focus and routing for a call: voice-communication focus, communication mode, and speaker
 * or earpiece through the communication-device API (Android 12+) or the speakerphone flag before it.
 */
class CallAudio(context: Context) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { }
        .build()

    fun acquire(): Boolean {
        val granted = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) audio.mode = AudioManager.MODE_IN_COMMUNICATION
        return granted
    }

    fun speaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wanted = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            audio.availableCommunicationDevices.firstOrNull { it.type == wanted }?.let { audio.setCommunicationDevice(it) }
        } else {
            // The communication-device API exists from Android 12; earlier versions only have this flag.
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        }
    }

    fun currentRoute(speakerRequested: Boolean): CallAudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audio.communicationDevice
            if (device != null) {
                return when (device.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioRoute.SPEAKER
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallAudioRoute.RECEIVER
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> CallAudioRoute.WIRED
                    else -> if (speakerRequested) CallAudioRoute.SPEAKER else CallAudioRoute.RECEIVER
                }
            }
        }
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        if (!speakerRequested && outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        ) {
            return CallAudioRoute.WIRED
        }
        return if (speakerRequested) CallAudioRoute.SPEAKER else CallAudioRoute.RECEIVER
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
        audio.abandonAudioFocusRequest(focus)
    }
}
