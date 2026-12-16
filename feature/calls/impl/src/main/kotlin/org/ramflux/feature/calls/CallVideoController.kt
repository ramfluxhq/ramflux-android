// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallVideoResult

/**
 * Hardware Camera2 + MediaCodec H.264 AVCC controller for 1:1 video calls.
 *
 * Security invariants:
 * - Local camera capture starts ONLY on explicit [setLocalVideo] (`true`) with `CAMERA` permission.
 * - Remote frame decoding runs independently and NEVER opens the local camera.
 * - Raw H.264 access units and camera frames are never logged.
 * - Camera and hardware codecs are released immediately on camera off, call end, or app lock.
 */
internal class CallVideoController internal constructor(
    private val calls: CallDirectoryRepository,
    private val hasCameraPermission: () -> Boolean,
    private val cameraManagerProvider: () -> CameraManager?
) {
    constructor(context: Context, calls: CallDirectoryRepository) : this(
        calls = calls,
        hasCameraPermission = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        },
        cameraManagerProvider = { context.getSystemService(CameraManager::class.java) }
    )

    private val cameraLock = Any()
    private val decoderLock = Any()
    private val decodeThreadLock = Any()
    private val statusLock = Any()
    private val running = AtomicBoolean(false)
    private val localVideoEnabled = AtomicBoolean(false)
    private val peerVideoEnabled = AtomicBoolean(false)
    private val facingFrontFlag = AtomicBoolean(true)
    private val frameId = AtomicLong(0L)
    private val lastSubmittedPtsUs = AtomicLong(-1L)
    private val lastAdmittedWallUs = AtomicLong(0L)

    /** Core-owned track revision from `CallRecord.video.localRevision`; never fabricated or incremented locally. */
    private val coreTrackRevision = AtomicInteger(0)
    private val configRevision = AtomicInteger(0)
    private val captureRotation = AtomicInteger(0)
    private val statusTracker = VideoStatusTracker()

    private val _remoteRotation = MutableStateFlow(0)
    val remoteRotation: StateFlow<Int> = _remoteRotation.asStateFlow()

    private val _remoteVideoActive = MutableStateFlow(false)
    val remoteVideoActive: StateFlow<Boolean> = _remoteVideoActive.asStateFlow()

    private val _remoteVideoSize = MutableStateFlow(VIDEO_WIDTH to VIDEO_HEIGHT)
    val remoteVideoSize: StateFlow<Pair<Int, Int>> = _remoteVideoSize.asStateFlow()

    private val _localVideoSize = MutableStateFlow(VIDEO_HEIGHT to VIDEO_WIDTH)
    val localVideoSize: StateFlow<Pair<Int, Int>> = _localVideoSize.asStateFlow()

    private val _facingFront = MutableStateFlow(true)
    val facingFront: StateFlow<Boolean> = _facingFront.asStateFlow()

    private val _localPreviewMirrored = MutableStateFlow(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    val localPreviewMirrored: StateFlow<Boolean> = _localPreviewMirrored.asStateFlow()

    @Volatile private var activeAccount: String? = null

    @Volatile private var activeCallId: String? = null

    @Volatile private var localPreviewSurface: Surface? = null

    @Volatile private var remoteVideoSurface: Surface? = null

    @Volatile private var cachedConfigNalus: List<ByteArray> = emptyList()

    @Volatile private var targetFpsRange: Range<Int> = Range(MIN_VIDEO_FPS, VIDEO_FPS)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var encodeThread: Thread? = null
    private var statusThread: Thread? = null

    private var decoder: MediaCodec? = null
    private var decoderConfiguredSurface: Surface? = null
    private var decoderConfigRevision: Int = -1
    private var decodeThread: Thread? = null

    /** Starts the remote receive/decode loop for an active call. Never opens the local camera. */
    fun startSession(account: String, callId: String) {
        activeAccount = account
        activeCallId = callId
        lastSubmittedPtsUs.set(-1L)
        lastAdmittedWallUs.set(0L)
        running.set(true)
        ensureDecodeLoopRunning()
    }

    /**
     * Updates remote peer video signaling state: enabling ensures the `ramflux_v2_video_take` loop is
     * polling (including mid-call voice-to-video upgrades) without touching local camera state, while
     * disabling flushes/releases the decoder and clears stale video.
     */
    fun setPeerVideoEnabled(enabled: Boolean) {
        val wasEnabled = peerVideoEnabled.getAndSet(enabled)
        if (enabled) {
            if (running.get()) {
                ensureDecodeLoopRunning()
            }
        } else if (wasEnabled || _remoteVideoActive.value) {
            _remoteVideoActive.value = false
            _remoteRotation.value = 0
            _remoteVideoSize.value = VIDEO_WIDTH to VIDEO_HEIGHT
            synchronized(decoderLock) {
                releaseDecoderLocked()
            }
        }
    }

    private fun ensureDecodeLoopRunning() {
        synchronized(decodeThreadLock) {
            if (!running.get()) return
            if (decodeThread?.isAlive == true) return
            decodeThread = Thread(::runDecodeLoop, "rf-video-decode").apply { start() }
        }
    }

    /** Explicit local user action to enable or disable local camera capture and encoding using Core's [trackRevision]. */
    fun setLocalVideo(enabled: Boolean, trackRevision: Int = coreTrackRevision.get()): Boolean {
        if (!enabled) {
            stopLocalCamera()
            return false
        }
        if (!running.get() || activeAccount == null || activeCallId == null) return false
        if (!hasCameraPermission()) return false
        coreTrackRevision.set(trackRevision)
        if (localVideoEnabled.get()) return true
        return startLocalCamera()
    }

    /** Switches between front and back cameras when local camera capture is active without changing Core's track revision. */
    fun switchCamera() {
        if (!localVideoEnabled.get()) return
        val nextFront = !facingFrontFlag.get()
        facingFrontFlag.set(nextFront)
        _facingFront.value = nextFront
        _localPreviewMirrored.value = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && nextFront
        configRevision.incrementAndGet()
        stopLocalCamera()
        startLocalCamera()
    }

    fun setLocalPreviewSurface(surface: Surface?) {
        val changed = localPreviewSurface !== surface
        localPreviewSurface = surface
        if (changed && localVideoEnabled.get()) {
            // Rebind the capture session so the preview surface is attached or detached cleanly.
            val device = synchronized(cameraLock) { cameraDevice }
            val input = synchronized(cameraLock) { encoderInputSurface }
            if (device != null && input != null) {
                createCaptureSession(device, input)
            }
        }
    }

    fun setRemoteVideoSurface(surface: Surface?) {
        synchronized(decoderLock) {
            if (remoteVideoSurface !== surface) {
                remoteVideoSurface = surface
                releaseDecoderLocked()
            }
        }
    }

    fun stop() {
        running.set(false)
        peerVideoEnabled.set(false)
        stopLocalCamera()
        val thread = synchronized(decodeThreadLock) {
            val current = decodeThread
            decodeThread = null
            current
        }
        thread?.let { runCatching { it.join(THREAD_JOIN_MS) } }
        synchronized(decoderLock) {
            releaseDecoderLocked()
        }
        _remoteVideoActive.value = false
        _remoteRotation.value = 0
        _remoteVideoSize.value = VIDEO_WIDTH to VIDEO_HEIGHT
        lastSubmittedPtsUs.set(-1L)
        lastAdmittedWallUs.set(0L)
        activeAccount = null
        activeCallId = null
    }

    @SuppressLint("MissingPermission")
    private fun startLocalCamera(): Boolean {
        synchronized(cameraLock) {
            val manager = cameraManagerProvider() ?: return false
            val selectedId = selectCameraId(manager, facingFrontFlag.get()) ?: return false
            val characteristics = runCatching { manager.getCameraCharacteristics(selectedId) }.getOrNull() ?: return false
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val quarterTurns = (((sensorOrientation % FULL_TURN_DEG) + FULL_TURN_DEG) % FULL_TURN_DEG) / QUARTER_TURN_DEG
            captureRotation.set(quarterTurns)
            _localVideoSize.value = if (quarterTurns % 2 == 1) VIDEO_HEIGHT to VIDEO_WIDTH else VIDEO_WIDTH to VIDEO_HEIGHT
            targetFpsRange = selectTargetFpsRange(characteristics)
            configRevision.incrementAndGet()
            cachedConfigNalus = emptyList()
            synchronized(statusLock) { statusTracker.reset() }

            val codec = createAvcEncoder() ?: return false
            val inputSurface = runCatching { codec.createInputSurface() }.getOrNull()
            if (inputSurface == null) {
                runCatching { codec.release() }
                return false
            }
            runCatching { codec.start() }.onFailure {
                runCatching { inputSurface.release() }
                runCatching { codec.release() }
                return false
            }

            val thread = HandlerThread("rf-video-camera").apply { start() }
            val handler = Handler(thread.looper)

            encoder = codec
            encoderInputSurface = inputSurface
            cameraThread = thread
            cameraHandler = handler
            localVideoEnabled.set(true)

            encodeThread = Thread({ runEncodeLoop(codec) }, "rf-video-encode").apply { start() }
            statusThread = Thread({ runStatusLoop(codec) }, "rf-video-status").apply { start() }

            val opened = runCatching {
                manager.openCamera(
                    selectedId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            synchronized(cameraLock) {
                                if (!localVideoEnabled.get()) {
                                    runCatching { camera.close() }
                                    return
                                }
                                cameraDevice = camera
                            }
                            createCaptureSession(camera, inputSurface)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            runCatching { camera.close() }
                            stopLocalCamera()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            stopLocalCamera()
                        }
                    },
                    handler
                )
            }.isSuccess

            if (!opened) {
                stopLocalCameraLocked()
                return false
            }
            return true
        }
    }

    private fun createCaptureSession(camera: CameraDevice, inputSurface: Surface) {
        val surfaces = buildList {
            if (inputSurface.isValid) add(inputSurface)
            val preview = localPreviewSurface
            if (preview != null && preview.isValid) add(preview)
        }
        if (surfaces.isEmpty()) return
        val handler = synchronized(cameraLock) { cameraHandler } ?: return
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                synchronized(cameraLock) {
                    if (!localVideoEnabled.get()) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession?.let { runCatching { it.close() } }
                    captureSession = session
                }
                runCatching {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
                    for (surface in surfaces) {
                        if (surface.isValid) builder.addTarget(surface)
                    }
                    session.setRepeatingRequest(builder.build(), null, handler)
                    requestEncoderSyncFrame()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
            }
        }
        val frontNow = facingFrontFlag.get()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val modernConfigured = runCatching {
                val configs = buildList {
                    if (inputSurface.isValid) add(OutputConfiguration(inputSurface))
                    val preview = localPreviewSurface
                    if (preview != null && preview.isValid) {
                        add(
                            OutputConfiguration(preview).apply {
                                mirrorMode = OutputConfiguration.MIRROR_MODE_NONE
                            }
                        )
                    }
                }
                if (configs.isNotEmpty()) {
                    val sessionConfig = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        configs,
                        Executor { runnable -> handler.post(runnable) },
                        callback
                    )
                    camera.createCaptureSession(sessionConfig)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (modernConfigured) {
                _localPreviewMirrored.value = frontNow
                return
            }
        }
        _localPreviewMirrored.value = false
        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(surfaces, callback, handler)
        }
    }

    private fun stopLocalCamera() {
        val encThread: Thread?
        val statThread: Thread?
        synchronized(cameraLock) {
            encThread = encodeThread
            statThread = statusThread
            stopLocalCameraLocked()
        }
        encThread?.let { runCatching { it.join(THREAD_JOIN_MS) } }
        statThread?.let { runCatching { it.join(THREAD_JOIN_MS) } }
    }

    private fun stopLocalCameraLocked() {
        localVideoEnabled.set(false)
        captureSession?.let { runCatching { it.close() } }
        captureSession = null
        cameraDevice?.let { runCatching { it.close() } }
        cameraDevice = null
        encoder?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        encoder = null
        encoderInputSurface?.let { runCatching { it.release() } }
        encoderInputSurface = null
        cameraThread?.let { runCatching { it.quitSafely() } }
        cameraThread = null
        cameraHandler = null
        encodeThread = null
        statusThread = null
        cachedConfigNalus = emptyList()
    }

    private fun runEncodeLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var submitPausedUntilMs = 0L
        while (running.get() && localVideoEnabled.get()) {
            val outIndex = runCatching { codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US) }.getOrElse { break }
            if (outIndex < 0) continue
            var stopPump = false
            try {
                val outBuf = codec.getOutputBuffer(outIndex) ?: continue
                if (info.size <= 0) continue
                val raw = ByteArray(info.size)
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                outBuf.get(raw)
                try {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        val configNalus = H264AvccCodec.splitAnnexBNalus(raw)
                        if (configNalus.isNotEmpty()) {
                            cachedConfigNalus = configNalus
                            configRevision.incrementAndGet()
                        }
                        continue
                    }
                    val avcc = H264AvccCodec.annexBToAvcc(
                        data = raw,
                        cachedConfigNalus = cachedConfigNalus,
                        prependConfigOnIdr = true
                    ) ?: continue
                    if (avcc.configNalus.isNotEmpty()) {
                        cachedConfigNalus = avcc.configNalus
                    }
                    if (submitPausedUntilMs > 0L) {
                        if (monotonicMs() < submitPausedUntilMs) {
                            avcc.bytes.fill(0)
                            continue
                        }
                        submitPausedUntilMs = 0L
                    }
                    val account = activeAccount
                    val callId = activeCallId
                    if (account == null || callId == null) {
                        avcc.bytes.fill(0)
                        continue
                    }
                    val nowWallUs = monotonicUs()
                    val lastWallUs = lastAdmittedWallUs.get()
                    if (lastWallUs > 0L) {
                        val deltaUs = nowWallUs - lastWallUs
                        if (deltaUs < MIN_PTS_STEP_US) {
                            val waitMs = ((MIN_PTS_STEP_US - deltaUs) + 999L) / 1_000L
                            if (waitMs > 0L) sleepQuietly(waitMs)
                        }
                    }
                    val rawPts = info.presentationTimeUs.coerceAtLeast(0L)
                    val prevPts = lastSubmittedPtsUs.get()
                    val pacedPts = if (prevPts < 0L) rawPts else maxOf(rawPts, prevPts + MIN_PTS_STEP_US)
                    lastSubmittedPtsUs.set(pacedPts)

                    val nextId = frameId.incrementAndGet()
                    val submitCode = calls.videoSubmit(
                        account = account,
                        callId = callId,
                        frameId = nextId,
                        ptsUs = pacedPts,
                        trackRevision = coreTrackRevision.get(),
                        configRevision = configRevision.get(),
                        rotation = captureRotation.get() and 3,
                        flags = avcc.flags,
                        au = avcc.bytes,
                        auLen = avcc.bytes.size
                    )
                    avcc.bytes.fill(0)
                    if (submitCode == CallVideoResult.ADMITTED.code) {
                        lastAdmittedWallUs.set(monotonicUs())
                    }
                    val reaction = synchronized(statusLock) { statusTracker.onSubmitResult(submitCode) }
                    if (reaction.stopPump) {
                        localVideoEnabled.set(false)
                        stopPump = true
                    } else {
                        if (reaction.pauseSubmit) {
                            submitPausedUntilMs = monotonicMs() + SUBMIT_PAUSE_MS
                        }
                        if (reaction.newBitrateBps != null) {
                            applyEncoderBitrate(codec, reaction.newBitrateBps)
                        }
                        if (reaction.requestSyncFrame) {
                            applyEncoderSyncFrame(codec)
                        }
                    }
                } finally {
                    raw.fill(0)
                }
            } finally {
                runCatching { codec.releaseOutputBuffer(outIndex, false) }
            }
            if (stopPump) break
        }
    }

    private fun runStatusLoop(codec: MediaCodec) {
        val statusOut = IntArray(3)
        while (running.get() && localVideoEnabled.get()) {
            val account = activeAccount
            val callId = activeCallId
            if (account != null && callId != null) {
                val code = calls.videoStatus(account, callId, statusOut)
                if (statusTracker.shouldStopPumpOnRead(code)) {
                    localVideoEnabled.set(false)
                    break
                }
                if (code == CallVideoResult.ADMITTED.code) {
                    val action = synchronized(statusLock) {
                        statusTracker.onStatus(
                            videoTargetBps = statusOut[0],
                            keyframeRequestRevision = statusOut[1]
                        )
                    }
                    if (action.newBitrateBps != null) {
                        applyEncoderBitrate(codec, action.newBitrateBps)
                    }
                    if (action.requestSyncFrame) {
                        applyEncoderSyncFrame(codec)
                    }
                }
            }
            try {
                Thread.sleep(STATUS_POLL_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun applyEncoderBitrate(codec: MediaCodec, bitrateBps: Int) {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
        }
        runCatching { codec.setParameters(params) }
    }

    private fun applyEncoderSyncFrame(codec: MediaCodec) {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching { codec.setParameters(params) }
    }

    private fun requestEncoderSyncFrame() {
        val codec = synchronized(cameraLock) { encoder } ?: return
        applyEncoderSyncFrame(codec)
    }

    private fun runDecodeLoop() {
        val metaOut = LongArray(7)
        val auBuf = ByteArray(H264AvccCodec.MAX_AU_BYTES)
        var info: MediaCodec.BufferInfo? = null
        try {
            while (running.get()) {
                val account = activeAccount
                val callId = activeCallId
                if (account == null || callId == null) {
                    sleepQuietly(IDLE_POLL_MS)
                    continue
                }
                val code = calls.videoTake(account, callId, metaOut, auBuf)
                if (statusTracker.shouldStopPumpOnRead(code)) {
                    break
                }
                val written = if (code == CallVideoResult.ADMITTED.code) metaOut[6].toInt() else 0
                if (code != CallVideoResult.ADMITTED.code || written <= 0 || written > auBuf.size) {
                    sleepQuietly(IDLE_POLL_MS)
                    continue
                }
                val ptsUs = metaOut[1].coerceAtLeast(0L)
                val remoteConfigRev = metaOut[3].toInt()
                val rotation = metaOut[4].toInt() and 3
                val flags = metaOut[5].toInt()
                _remoteRotation.value = rotation
                _remoteVideoActive.value = true

                val annexB = H264AvccCodec.avccToAnnexB(auBuf, written) ?: continue
                try {
                    if (remoteVideoSurface != null) {
                        val bufferInfo = info ?: MediaCodec.BufferInfo().also { info = it }
                        decodeAndRender(annexB, ptsUs, remoteConfigRev, flags, bufferInfo)
                    }
                } finally {
                    annexB.fill(0)
                }
            }
        } finally {
            auBuf.fill(0)
        }
    }

    private fun decodeAndRender(annexB: ByteArray, ptsUs: Long, remoteConfigRev: Int, flags: Int, info: MediaCodec.BufferInfo) {
        synchronized(decoderLock) {
            val surface = remoteVideoSurface
            if (surface == null || !surface.isValid) return
            val needsInit = decoder == null || decoderConfiguredSurface !== surface || decoderConfigRevision != remoteConfigRev
            if (needsInit) {
                val isConfigOrKey = (flags and (H264AvccCodec.FLAG_IDR or H264AvccCodec.FLAG_CONFIG)) != 0
                if (!isConfigOrKey) return
                releaseDecoderLocked()
                val created = createAvcDecoder(surface) ?: return
                decoder = created
                decoderConfiguredSurface = surface
                decoderConfigRevision = remoteConfigRev
            }
            val codec = decoder ?: return
            val inIdx = runCatching { codec.dequeueInputBuffer(CODEC_TIMEOUT_US) }.getOrElse { -1 }
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null && inBuf.capacity() >= annexB.size) {
                    inBuf.clear()
                    inBuf.put(annexB)
                    runCatching { codec.queueInputBuffer(inIdx, 0, annexB.size, ptsUs, 0) }
                }
            }
            while (true) {
                val outIdx = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrElse { break }
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmt = runCatching { codec.outputFormat }.getOrNull()
                    if (fmt != null) {
                        val width = extractDecodedWidth(fmt)
                        val height = extractDecodedHeight(fmt)
                        if (width > 0 && height > 0) {
                            _remoteVideoSize.value = width to height
                        }
                    }
                } else if (outIdx >= 0) {
                    runCatching { codec.releaseOutputBuffer(outIdx, true) }
                } else {
                    break
                }
            }
        }
    }

    private fun releaseDecoderLocked() {
        decoder?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        decoder = null
        decoderConfiguredSurface = null
        decoderConfigRevision = -1
    }

    private fun selectCameraId(manager: CameraManager, preferFront: Boolean): String? {
        val wanted = if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val ids = runCatching { manager.cameraIdList }.getOrNull() ?: return null
        val matched = ids.firstOrNull { id ->
            runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wanted }
                .getOrDefault(false)
        }
        return matched ?: ids.firstOrNull()
    }

    private fun selectTargetFpsRange(characteristics: CameraCharacteristics): Range<Int> {
        val preferred = Range(MIN_VIDEO_FPS, VIDEO_FPS)
        val ranges = runCatching {
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        }.getOrNull() ?: return preferred
        if (preferred in ranges) return preferred
        return ranges
            .filter { it.upper <= VIDEO_FPS && it.upper >= MIN_VIDEO_FPS }
            .maxByOrNull { it.upper * 100 + it.lower }
            ?: preferred
    }

    private fun createAvcEncoder(): MediaCodec? {
        fun buildFormat(profile: Int?): MediaFormat =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, INITIAL_BITRATE_BPS)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                if (profile != null) {
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
        val candidates = buildList {
            add(buildFormat(MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline))
            add(buildFormat(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline))
            add(buildFormat(null))
        }
        for (format in candidates) {
            val codec = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }.getOrNull()
            if (codec != null) return codec
        }
        return null
    }

    private fun createAvcDecoder(surface: Surface): MediaCodec? = runCatching {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }
    }.getOrNull()

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun monotonicUs(): Long = System.nanoTime() / 1_000L

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun extractDecodedWidth(format: MediaFormat): Int {
        if (format.containsKey(CROP_RIGHT) && format.containsKey(CROP_LEFT)) {
            val cropped = format.getInteger(CROP_RIGHT) - format.getInteger(CROP_LEFT) + 1
            if (cropped > 0) return cropped
        }
        return if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else VIDEO_WIDTH
    }

    private fun extractDecodedHeight(format: MediaFormat): Int {
        if (format.containsKey(CROP_BOTTOM) && format.containsKey(CROP_TOP)) {
            val cropped = format.getInteger(CROP_BOTTOM) - format.getInteger(CROP_TOP) + 1
            if (cropped > 0) return cropped
        }
        return if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else VIDEO_HEIGHT
    }

    internal companion object {
        const val VIDEO_WIDTH = 640
        const val VIDEO_HEIGHT = 480
        private const val FULL_TURN_DEG = 360
        private const val QUARTER_TURN_DEG = 90
        private const val CROP_LEFT = "crop-left"
        private const val CROP_RIGHT = "crop-right"
        private const val CROP_TOP = "crop-top"
        private const val CROP_BOTTOM = "crop-bottom"
        const val MIN_VIDEO_FPS = 15
        const val VIDEO_FPS = 30
        const val MIN_PTS_STEP_US = 25_000L
        const val INITIAL_BITRATE_BPS = 500_000
        const val I_FRAME_INTERVAL_SEC = 2
        const val CODEC_TIMEOUT_US = 20_000L
        const val STATUS_POLL_MS = 150L
        const val SUBMIT_PAUSE_MS = 100L
        const val IDLE_POLL_MS = 15L
        const val THREAD_JOIN_MS = 500L
    }
}
