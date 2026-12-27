// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.ramflux.data.VoiceNoteSpec

/** Finalized result of a voice note capture session. */
sealed interface VoiceRecordOutcome {
    data class Ready(
        val file: File,
        val fileName: String,
        val mime: String,
        val durationMs: Long,
        val waveform: List<Int>
    ) : VoiceRecordOutcome {
        override fun toString() = "VoiceRecordOutcome.Ready(<redacted>)"
    }

    data object TooShort : VoiceRecordOutcome
    data object Failed : VoiceRecordOutcome
}

/** Low-level audio capture engine abstraction so the gesture state machine is 100% deterministically unit-testable. */
interface VoiceRecorderEngine {
    /** Starts recording into a fresh app-private `.m4a` file; returns false on hardware/permission failure. */
    fun start(onInterruption: () -> Unit): Boolean

    /** Samples current peak microphone amplitude (`0..32767`). */
    fun pollMaxAmplitude(): Int

    /** Pauses active capture without closing the recording session. */
    fun pause(): Boolean

    /** Resumes a previously paused capture session. */
    fun resume(): Boolean

    /** Finalizes current segment(s) into a playable `.m4a` file so `PausedLocked` can scrub/preview before sending or resuming. */
    fun preparePreviewFile(): File?

    /** Stops capture, enforces `< 500 ms` accidental-tap discard (deleting temp files immediately), or produces [VoiceRecordOutcome.Ready]. */
    fun finalize(durationMs: Long, rawAmplitudes: List<Int>): VoiceRecordOutcome

    /** Stops capture immediately and deletes all temporary recording files with zero residue. */
    fun cancelAndDelete()
}

/**
 * Production Android [MediaRecorder] engine recording mono `.m4a` (`MPEG_4` + `AAC`, 48 kHz / 44.1 kHz fallback,
 * 64 kbps, `"audio/mp4"`) into app-private `cacheDir/voice-recordings`.
 *
 * Supports native `pause()`/`resume()`, transient exclusive audio focus with automatic interruption callback,
 * and lossless `MediaExtractor` + `MediaMuxer` AAC segment stitching when recording is resumed after preview playback.
 */
class AndroidVoiceRecorderEngine(
    context: Context,
    private val clockEpochSecs: () -> Long = { System.currentTimeMillis() / 1_000L }
) : VoiceRecorderEngine {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val recordingsDir = File(appContext.cacheDir, "voice-recordings")

    private var recorder: MediaRecorder? = null
    private var activeSegmentFile: File? = null
    private var recorderPaused = false
    private val finalizedSegments = ArrayList<File>()
    private var previewMergedFile: File? = null
    private var focusRequest: AudioFocusRequest? = null
    private var interruptionCallback: (() -> Unit)? = null

    override fun start(onInterruption: () -> Unit): Boolean {
        cancelAndDelete()
        interruptionCallback = onInterruption
        if (!recordingsDir.exists() && !recordingsDir.mkdirs()) return false
        requestAudioFocus()
        return startNewSegment()
    }

    override fun pollMaxAmplitude(): Int {
        val active = recorder ?: return 0
        if (recorderPaused) return 0
        return runCatching { active.maxAmplitude.coerceAtLeast(0) }.getOrDefault(0)
    }

    override fun pause(): Boolean {
        val active = recorder ?: return finalizedSegments.isNotEmpty()
        if (recorderPaused) return true
        return runCatching {
            active.pause()
            recorderPaused = true
            true
        }.getOrElse {
            // If OEM HAL refuses pause(), finalize current segment so draft audio is preserved intact.
            closeCurrentSegmentToFinalized()
        }
    }

    override fun resume(): Boolean {
        requestAudioFocus()
        val active = recorder
        if (active != null && recorderPaused) {
            val resumed = runCatching {
                active.resume()
                recorderPaused = false
                true
            }.getOrDefault(false)
            if (resumed) return true
            closeCurrentSegmentToFinalized()
        }
        return if (recorder == null) startNewSegment() else true
    }

    override fun preparePreviewFile(): File? {
        if (recorder != null) {
            closeCurrentSegmentToFinalized()
        }
        if (finalizedSegments.isEmpty()) return null
        if (finalizedSegments.size == 1) {
            return finalizedSegments[0].takeIf { it.isFile && it.length() > 0L }
        }
        val existingPreview = previewMergedFile
        if (existingPreview != null && existingPreview.isFile && existingPreview.length() > 0L) {
            return existingPreview
        }
        val merged = File(recordingsDir, "voice-preview-${UUID.randomUUID()}.m4a")
        return if (muxAacSegments(finalizedSegments, merged)) {
            previewMergedFile?.delete()
            previewMergedFile = merged
            merged
        } else {
            merged.delete()
            finalizedSegments.lastOrNull()?.takeIf { it.isFile && it.length() > 0L }
        }
    }

    override fun finalize(durationMs: Long, rawAmplitudes: List<Int>): VoiceRecordOutcome {
        if (durationMs < VoiceNoteSpec.MIN_DURATION_MS) {
            cancelAndDelete()
            return VoiceRecordOutcome.TooShort
        }
        if (recorder != null) {
            closeCurrentSegmentToFinalized()
        }
        abandonAudioFocus()
        interruptionCallback = null
        if (finalizedSegments.isEmpty()) {
            deleteTrackedFiles()
            return VoiceRecordOutcome.Failed
        }
        val outputFile: File? = when {
            finalizedSegments.size == 1 -> {
                val single = finalizedSegments.removeAt(0)
                previewMergedFile?.delete()
                previewMergedFile = null
                single.takeIf { it.isFile && it.length() > 0L }
            }
            previewMergedFile?.isFile == true && previewMergedFile!!.length() > 0L -> {
                val readyPreview = previewMergedFile!!
                previewMergedFile = null
                finalizedSegments.forEach { it.delete() }
                finalizedSegments.clear()
                readyPreview
            }
            else -> {
                val merged = File(recordingsDir, "voice-final-${UUID.randomUUID()}.m4a")
                val ok = muxAacSegments(finalizedSegments, merged)
                finalizedSegments.forEach { it.delete() }
                finalizedSegments.clear()
                previewMergedFile?.delete()
                previewMergedFile = null
                if (ok && merged.isFile && merged.length() > 0L) {
                    merged
                } else {
                    merged.delete()
                    null
                }
            }
        }
        if (outputFile == null || !outputFile.isFile || outputFile.length() <= 0L) {
            outputFile?.delete()
            deleteTrackedFiles()
            return VoiceRecordOutcome.Failed
        }
        val stamp = clockEpochSecs()
        val waveform = VoiceNoteSpec.normalizeAmplitudes(rawAmplitudes, VoiceNoteSpec.DEFAULT_WAVEFORM_BARS)
        return VoiceRecordOutcome.Ready(
            file = outputFile,
            fileName = "voice-$stamp${VoiceNoteSpec.RECORDING_EXTENSION}",
            mime = VoiceNoteSpec.RECORDING_MIME,
            durationMs = durationMs.coerceIn(VoiceNoteSpec.MIN_DURATION_MS, VoiceNoteSpec.MAX_WIRE_DURATION_MS),
            waveform = waveform
        )
    }

    override fun cancelAndDelete() {
        interruptionCallback = null
        releaseActiveRecorder(deleteActiveFile = true)
        abandonAudioFocus()
        deleteTrackedFiles()
    }

    private fun startNewSegment(): Boolean {
        previewMergedFile?.delete()
        previewMergedFile = null
        val target = File(recordingsDir, "voice-seg-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.m4a")
        val started = configureAndStartRecorder(target, PREFERRED_SAMPLE_RATE) ||
            configureAndStartRecorder(target, FALLBACK_SAMPLE_RATE)
        if (!started) {
            target.delete()
            if (finalizedSegments.isEmpty()) abandonAudioFocus()
            return false
        }
        activeSegmentFile = target
        recorderPaused = false
        return true
    }

    private fun configureAndStartRecorder(target: File, sampleRate: Int): Boolean {
        val instance = createMediaRecorder()
        return try {
            instance.setAudioSource(MediaRecorder.AudioSource.MIC)
            instance.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            instance.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            instance.setAudioChannels(1)
            instance.setAudioSamplingRate(sampleRate)
            instance.setAudioEncodingBitRate(BIT_RATE_BPS)
            instance.setOutputFile(target.absolutePath)
            instance.prepare()
            instance.start()
            recorder = instance
            true
        } catch (_: Exception) {
            runCatching { instance.reset() }
            runCatching { instance.release() }
            target.delete()
            false
        }
    }

    private fun createMediaRecorder(): MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(appContext)
    } else {
        @Suppress("DEPRECATION")
        MediaRecorder()
    }

    private fun closeCurrentSegmentToFinalized(): Boolean {
        val segFile = activeSegmentFile
        val stoppedCleanly = releaseActiveRecorder(deleteActiveFile = false)
        return if (stoppedCleanly && segFile != null && segFile.isFile && segFile.length() > 0L) {
            finalizedSegments += segFile
            true
        } else {
            segFile?.delete()
            finalizedSegments.isNotEmpty()
        }
    }

    private fun releaseActiveRecorder(deleteActiveFile: Boolean): Boolean {
        val active = recorder
        val file = activeSegmentFile
        recorder = null
        activeSegmentFile = null
        recorderPaused = false
        var stoppedOk = false
        if (active != null) {
            stoppedOk = runCatching {
                active.stop()
                true
            }.getOrDefault(false)
            runCatching { active.reset() }
            runCatching { active.release() }
        }
        if (deleteActiveFile || !stoppedOk) {
            file?.delete()
        }
        return stoppedOk
    }

    private fun deleteTrackedFiles() {
        activeSegmentFile?.delete()
        activeSegmentFile = null
        finalizedSegments.forEach { it.delete() }
        finalizedSegments.clear()
        previewMergedFile?.delete()
        previewMergedFile = null
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (focusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interruptionCallback?.invoke()
                }
            }
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    companion object {
        private const val PREFERRED_SAMPLE_RATE = 48_000
        private const val FALLBACK_SAMPLE_RATE = 44_100
        private const val BIT_RATE_BPS = 64_000
        private const val MUX_BUFFER_BYTES = 64 * 1024
        private const val FRAME_GAP_US = 21_333L

        /** Losslessly concatenates multiple finalized `.m4a` AAC segments into [output] without re-encoding. */
        internal fun muxAacSegments(segments: List<File>, output: File): Boolean {
            val valid = segments.filter { it.isFile && it.length() > 0L }
            if (valid.isEmpty()) return false
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            return try {
                var audioTrackIndex = -1
                val buffer = ByteBuffer.allocate(MUX_BUFFER_BYTES)
                val info = MediaCodec.BufferInfo()
                var ptsOffsetUs = 0L

                for (segment in valid) {
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(segment.absolutePath)
                        var srcTrack = -1
                        var srcFormat: MediaFormat? = null
                        for (i in 0 until extractor.trackCount) {
                            val fmt = extractor.getTrackFormat(i)
                            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                            if (mime.startsWith("audio/")) {
                                srcTrack = i
                                srcFormat = fmt
                                break
                            }
                        }
                        if (srcTrack < 0 || srcFormat == null) continue
                        extractor.selectTrack(srcTrack)
                        if (muxer == null) {
                            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            audioTrackIndex = muxer.addTrack(srcFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        var lastPtsInSegUs = 0L
                        while (true) {
                            buffer.clear()
                            val sampleSize = extractor.readSampleData(buffer, 0)
                            if (sampleSize < 0) break
                            val sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                            lastPtsInSegUs = maxOf(lastPtsInSegUs, sampleTimeUs)
                            val sampleFlags = extractor.sampleFlags
                            var bufferFlags = 0
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                bufferFlags = bufferFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                            }
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                                bufferFlags = bufferFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                            }
                            info.set(0, sampleSize, ptsOffsetUs + sampleTimeUs, bufferFlags)
                            muxer.writeSampleData(audioTrackIndex, buffer, info)
                            extractor.advance()
                        }
                        ptsOffsetUs += lastPtsInSegUs + FRAME_GAP_US
                    } finally {
                        runCatching { extractor.release() }
                    }
                }
                if (muxerStarted) {
                    muxer?.stop()
                    output.isFile && output.length() > 0L
                } else {
                    output.delete()
                    false
                }
            } catch (_: Exception) {
                output.delete()
                false
            } finally {
                runCatching { muxer?.release() }
            }
        }
    }
}

/** UI state of the Telegram-style mobile voice recording composer. */
sealed interface VoiceRecordingState {
    data object Idle : VoiceRecordingState

    data class RecordingHeld(
        val elapsedMs: Long,
        val liveBars: List<Int>,
        val dragOffsetX: Float = 0f,
        val dragOffsetY: Float = 0f,
        val cancelProgress: Float = 0f,
        val lockProgress: Float = 0f
    ) : VoiceRecordingState

    data class RecordingLocked(
        val elapsedMs: Long,
        val liveBars: List<Int>
    ) : VoiceRecordingState

    data class PausedLocked(
        val elapsedMs: Long,
        val waveform: List<Int>,
        val previewFile: File? = null
    ) : VoiceRecordingState {
        override fun toString() = "PausedLocked(elapsedMs=$elapsedMs, hasPreview=${previewFile != null})"
    }
}

enum class VoiceStartDecision {
    STARTED,
    PERMISSION_REQUIRED,
    CALL_ACTIVE,
    ENGINE_FAILED
}

enum class VoiceDragOutcome {
    TRACKING,
    CANCELLED,
    LOCKED,
    IGNORED
}

sealed interface VoiceFinalizeDecision {
    data class Sent(val ready: VoiceRecordOutcome.Ready) : VoiceFinalizeDecision
    data object DiscardedTooShort : VoiceFinalizeDecision
    data object Failed : VoiceFinalizeDecision
    data object Ignored : VoiceFinalizeDecision
}

/**
 * Deterministic Telegram-style voice recording state machine driving [VoiceRecorderEngine]:
 * - Hold-to-record (`RecordingHeld`) with live 45 ms amplitude sampling;
 * - Release-to-send (`>= 500 ms` sends, `< 500 ms` discards & deletes temp file immediately);
 * - Slide-left-to-cancel (`<= -cancelThresholdPx` cancels & deletes temp file immediately);
 * - Slide-up-to-lock (`<= -lockThresholdPx` locks hands-free `RecordingLocked`);
 * - Locked hands-free `Pause` -> `PausedLocked` (with scrubbable preview file) -> `Resume` / `Delete` / `Send`;
 * - Interruption (`onInterruption`: call / audio-focus loss / `ON_STOP` / app lock) pauses safely into `PausedLocked` draft.
 */
class VoiceRecordingController(
    private val engine: VoiceRecorderEngine,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val pollIntervalMs: Long = DEFAULT_POLL_MS,
    private val onSend: (VoiceRecordOutcome.Ready) -> Unit = {},
    private val onTooShort: () -> Unit = {},
    private val onPermissionRequired: () -> Unit = {},
    private val onCallActive: () -> Unit = {},
    private val onEngineFailed: () -> Unit = {}
) {
    private val mutableState = MutableStateFlow<VoiceRecordingState>(VoiceRecordingState.Idle)
    val state: StateFlow<VoiceRecordingState> = mutableState.asStateFlow()

    private val rawSamples = ArrayList<Int>(512)
    private val rollingBars = ArrayDeque<Int>(LIVE_BAR_COUNT)
    private var accumulatedMs = 0L
    private var activeSegmentStartedAtMs: Long? = null
    private var pollJob: Job? = null

    fun onPressStart(hasMicPermission: Boolean, isCallActive: Boolean = false): VoiceStartDecision {
        if (mutableState.value !is VoiceRecordingState.Idle) return VoiceStartDecision.ENGINE_FAILED
        if (!hasMicPermission) {
            onPermissionRequired()
            return VoiceStartDecision.PERMISSION_REQUIRED
        }
        if (isCallActive) {
            onCallActive()
            return VoiceStartDecision.CALL_ACTIVE
        }
        rawSamples.clear()
        rollingBars.clear()
        repeat(LIVE_BAR_COUNT) { rollingBars.addLast(MIN_LIVE_BAR) }
        accumulatedMs = 0L
        val started = engine.start(onInterruption = ::onInterruption)
        if (!started) {
            onEngineFailed()
            return VoiceStartDecision.ENGINE_FAILED
        }
        activeSegmentStartedAtMs = clockMs()
        mutableState.value = VoiceRecordingState.RecordingHeld(
            elapsedMs = 0L,
            liveBars = rollingBars.toList()
        )
        startPolling()
        return VoiceStartDecision.STARTED
    }

    fun onDrag(totalDxPx: Float, totalDyPx: Float, cancelThresholdPx: Float, lockThresholdPx: Float): VoiceDragOutcome {
        val current = mutableState.value as? VoiceRecordingState.RecordingHeld ?: return VoiceDragOutcome.IGNORED
        if (!totalDxPx.isFinite() || !totalDyPx.isFinite()) return VoiceDragOutcome.TRACKING
        val safeCancel = if (cancelThresholdPx.isFinite() && cancelThresholdPx >= 1f) cancelThresholdPx else 1f
        val safeLock = if (lockThresholdPx.isFinite() && lockThresholdPx >= 1f) lockThresholdPx else 1f
        if (totalDxPx <= -safeCancel) {
            cancelInternal()
            return VoiceDragOutcome.CANCELLED
        }
        if (totalDyPx <= -safeLock) {
            val elapsed = currentElapsedMs()
            mutableState.value = VoiceRecordingState.RecordingLocked(
                elapsedMs = elapsed,
                liveBars = current.liveBars
            )
            return VoiceDragOutcome.LOCKED
        }
        val clampedX = totalDxPx.coerceAtMost(0f)
        val clampedY = totalDyPx.coerceAtMost(0f)
        val cancelProg = -clampedX / safeCancel
        val lockProg = -clampedY / safeLock
        mutableState.value = current.copy(
            elapsedMs = currentElapsedMs(),
            dragOffsetX = clampedX,
            dragOffsetY = clampedY,
            cancelProgress = if (cancelProg.isFinite()) cancelProg.coerceIn(0f, 1f) else 0f,
            lockProgress = if (lockProg.isFinite()) lockProg.coerceIn(0f, 1f) else 0f
        )
        return VoiceDragOutcome.TRACKING
    }

    fun onPressRelease(): VoiceFinalizeDecision {
        if (mutableState.value !is VoiceRecordingState.RecordingHeld) return VoiceFinalizeDecision.Ignored
        return finalizeAndDispatch()
    }

    fun cancelHeldOrLocked() {
        if (mutableState.value is VoiceRecordingState.Idle) return
        cancelInternal()
    }

    fun pauseLocked(): Boolean {
        if (mutableState.value !is VoiceRecordingState.RecordingLocked) return false
        return transitionToPausedLocked()
    }

    fun resumeLocked(): Boolean {
        val current = mutableState.value as? VoiceRecordingState.PausedLocked ?: return false
        if (!engine.resume()) return false
        activeSegmentStartedAtMs = clockMs()
        if (rollingBars.isEmpty()) {
            current.waveform.takeLast(LIVE_BAR_COUNT).forEach { rollingBars.addLast(it) }
        }
        mutableState.value = VoiceRecordingState.RecordingLocked(
            elapsedMs = accumulatedMs,
            liveBars = rollingBars.toList()
        )
        startPolling()
        return true
    }

    fun preparePreviewFile(): File? {
        val current = mutableState.value as? VoiceRecordingState.PausedLocked ?: return null
        val existing = current.previewFile?.takeIf { it.isFile && it.length() > 0L }
        if (existing != null) return existing
        val prepared = engine.preparePreviewFile()
        if (prepared != null) {
            mutableState.value = current.copy(previewFile = prepared)
        }
        return prepared
    }

    fun sendLocked(): VoiceFinalizeDecision {
        val cur = mutableState.value
        if (cur !is VoiceRecordingState.RecordingLocked && cur !is VoiceRecordingState.PausedLocked) {
            return VoiceFinalizeDecision.Ignored
        }
        return finalizeAndDispatch()
    }

    /**
     * Incoming call, OS audio focus loss, screen lock, or app backgrounding (`ON_STOP`):
     * pauses active recording immediately into [VoiceRecordingState.PausedLocked] draft state
     * so audio is never lost and a truncated clip is never auto-sent.
     */
    fun onInterruption() {
        when (mutableState.value) {
            is VoiceRecordingState.RecordingHeld, is VoiceRecordingState.RecordingLocked -> {
                transitionToPausedLocked()
            }
            is VoiceRecordingState.PausedLocked, VoiceRecordingState.Idle -> Unit
        }
    }

    /** Cleans up any unsubmitted recording session when leaving the conversation or disposing the screen. */
    fun dispose() {
        cancelInternal()
    }

    private fun transitionToPausedLocked(): Boolean {
        stopPollingAndFreezeElapsed()
        val pausedOk = engine.pause()
        if (!pausedOk) {
            cancelInternal()
            return false
        }
        val preview = engine.preparePreviewFile()
        val waveform = if (rawSamples.isEmpty()) {
            List(VoiceNoteSpec.DEFAULT_WAVEFORM_BARS) { MIN_LIVE_BAR }
        } else {
            VoiceNoteSpec.normalizeAmplitudes(rawSamples, VoiceNoteSpec.DEFAULT_WAVEFORM_BARS)
        }
        mutableState.value = VoiceRecordingState.PausedLocked(
            elapsedMs = accumulatedMs,
            waveform = waveform,
            previewFile = preview
        )
        return true
    }

    private fun finalizeAndDispatch(): VoiceFinalizeDecision {
        stopPollingAndFreezeElapsed()
        val totalMs = accumulatedMs
        val samplesSnapshot = rawSamples.toList()
        rawSamples.clear()
        rollingBars.clear()
        accumulatedMs = 0L
        mutableState.value = VoiceRecordingState.Idle
        if (totalMs < VoiceNoteSpec.MIN_DURATION_MS) {
            engine.cancelAndDelete()
            onTooShort()
            return VoiceFinalizeDecision.DiscardedTooShort
        }
        return when (val outcome = engine.finalize(totalMs, samplesSnapshot)) {
            is VoiceRecordOutcome.Ready -> {
                onSend(outcome)
                VoiceFinalizeDecision.Sent(outcome)
            }
            VoiceRecordOutcome.TooShort -> {
                onTooShort()
                VoiceFinalizeDecision.DiscardedTooShort
            }
            VoiceRecordOutcome.Failed -> {
                onEngineFailed()
                VoiceFinalizeDecision.Failed
            }
        }
    }

    private fun cancelInternal() {
        pollJob?.cancel()
        pollJob = null
        activeSegmentStartedAtMs = null
        accumulatedMs = 0L
        rawSamples.clear()
        rollingBars.clear()
        engine.cancelAndDelete()
        mutableState.value = VoiceRecordingState.Idle
    }

    private fun stopPollingAndFreezeElapsed() {
        pollJob?.cancel()
        pollJob = null
        val started = activeSegmentStartedAtMs
        if (started != null) {
            accumulatedMs += (clockMs() - started).coerceAtLeast(0L)
            activeSegmentStartedAtMs = null
        }
    }

    private fun currentElapsedMs(): Long {
        val started = activeSegmentStartedAtMs ?: return accumulatedMs
        return accumulatedMs + (clockMs() - started).coerceAtLeast(0L)
    }

    private fun startPolling() {
        pollJob?.cancel()
        if (pollIntervalMs <= 0L) return
        pollJob = scope.launch {
            while (isActive) {
                sampleOnce()
                delay(pollIntervalMs)
            }
        }
    }

    /** Samples one amplitude reading manually (also exposed for deterministic step-by-step unit tests). */
    fun sampleOnce() {
        val cur = mutableState.value
        if (cur !is VoiceRecordingState.RecordingHeld && cur !is VoiceRecordingState.RecordingLocked) return
        val amp = engine.pollMaxAmplitude().coerceAtLeast(0)
        rawSamples += amp
        val liveNormalized = ((amp.coerceAtMost(MAX_16BIT_AMP).toDouble() / MAX_16BIT_AMP.toDouble()) * 100.0)
            .toInt()
            .coerceIn(MIN_LIVE_BAR, 100)
        if (rollingBars.size >= LIVE_BAR_COUNT) rollingBars.removeFirst()
        rollingBars.addLast(liveNormalized)
        val elapsed = currentElapsedMs()
        val snapshot = rollingBars.toList()
        mutableState.value = when (cur) {
            is VoiceRecordingState.RecordingHeld -> cur.copy(elapsedMs = elapsed, liveBars = snapshot)
            is VoiceRecordingState.RecordingLocked -> cur.copy(elapsedMs = elapsed, liveBars = snapshot)
            else -> cur
        }
    }

    companion object {
        const val DEFAULT_POLL_MS = 45L
        const val LIVE_BAR_COUNT = 36
        const val SLIDE_CANCEL_THRESHOLD_DP = 104f
        const val SLIDE_LOCK_THRESHOLD_DP = 78f
        private const val MAX_16BIT_AMP = 24_000
        private const val MIN_LIVE_BAR = 6
    }
}
