// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.max
import kotlinx.coroutines.delay
import org.ramflux.data.VoiceNoteSpec

/**
 * Sniffs recognized voice-note audio containers (`.ogg` Opus, `.m4a`/MP4 AAC, raw ADTS `.aac`, WAV)
 * directly from leading magic bytes so extensionless hashed files in app-private storage play reliably
 * across Desktop (`cpal`/Opus `.ogg` or macOS `.m4a`), iOS (`.m4a`), and Android (`.m4a`).
 */
object AudioContainerSniffer {
    private const val HEADER_READ_BYTES = 64
    private val OGGS = byteArrayOf(0x4F, 0x67, 0x67, 0x53) // "OggS"
    private val FTYP = byteArrayOf(0x66, 0x74, 0x79, 0x70) // "ftyp"
    private val RIFF = byteArrayOf(0x52, 0x49, 0x46, 0x46) // "RIFF"
    private val WAVE = byteArrayOf(0x57, 0x41, 0x56, 0x45) // "WAVE"

    fun sniffMime(head: ByteArray, length: Int = head.size): String? {
        val len = length.coerceIn(0, head.size)
        if (len >= 4 && matchesAt(head, 0, OGGS)) {
            return "audio/ogg"
        }
        if (len >= 12 && matchesAt(head, 4, FTYP)) {
            val boxSize = uint32Be(head, 0)
            if (boxSize !in 2L..15L) return "audio/mp4"
        }
        if (len >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0) {
            return "audio/aac"
        }
        if (len >= 12 && matchesAt(head, 0, RIFF) && matchesAt(head, 8, WAVE)) {
            return "audio/wav"
        }
        return null
    }

    fun sniffFile(file: File): String? {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        return try {
            val buf = ByteArray(HEADER_READ_BYTES)
            val read = FileInputStream(file).use { it.read(buf) }
            if (read <= 0) null else sniffMime(buf, read)
        } catch (_: Exception) {
            null
        }
    }

    fun resolveMime(file: File, declaredMime: String?): String? {
        sniffFile(file)?.let { return it }
        val base = declaredMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        return when (base) {
            "audio/ogg", "audio/opus" -> "audio/ogg"
            "audio/mp4", "audio/m4a", "audio/x-m4a" -> "audio/mp4"
            "audio/aac" -> "audio/aac"
            else -> base?.takeIf { VoiceNoteSpec.isVoiceNoteMime(it) }
        }
    }

    private fun matchesAt(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset + expected.size > data.size) return false
        for (i in expected.indices) {
            if (data[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun uint32Be(data: ByteArray, offset: Int): Long = ((data[offset].toLong() and 0xFF) shl 24) or
        ((data[offset + 1].toLong() and 0xFF) shl 16) or
        ((data[offset + 2].toLong() and 0xFF) shl 8) or
        (data[offset + 3].toLong() and 0xFF)
}

/** Supported global voice playback speeds (`1x -> 1.5x -> 2x -> 1x`). */
object VoicePlaybackSpeed {
    const val ONE_X = 1.0f
    const val ONE_HALF_X = 1.5f
    const val TWO_X = 2.0f

    val STEPS = floatArrayOf(ONE_X, ONE_HALF_X, TWO_X)

    fun next(current: Float): Float = when {
        !current.isFinite() || current < 1.25f -> ONE_HALF_X
        current < 1.75f -> TWO_X
        else -> ONE_X
    }

    fun label(speed: Float): String = when {
        !speed.isFinite() || speed < 1.25f -> "1x"
        speed < 1.75f -> "1.5x"
        else -> "2x"
    }
}

/** Prepared local progressive audio source using [FileDataSource] + content-sniffing Media3 extractors. */
@OptIn(UnstableApi::class)
object LocalVoiceSource {
    fun prepare(file: File, declaredMime: String? = null): ProgressiveMediaSource? {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        val resolvedMime = AudioContainerSniffer.resolveMime(file, declaredMime)
        val uri = Uri.fromFile(file)
        val item = MediaItem.Builder()
            .setUri(uri)
            .apply { resolvedMime?.let { setMimeType(it) } }
            .build()
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        return ProgressiveMediaSource.Factory(FileDataSource.Factory(), extractors).createMediaSource(item)
    }

    /** Verifies whether Media3's extractors recognize [file] (both `.m4a`/AAC and `.ogg`/Opus, even extensionless). */
    fun canExtract(file: File): Boolean {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return false
        val uri = Uri.fromFile(file)
        val dataSource = FileDataSource()
        return try {
            val length = dataSource.open(DataSpec(uri))
            val input = DefaultExtractorInput(dataSource, 0L, length)
            val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true).createExtractors(uri, emptyMap())
            for (extractor in extractors) {
                try {
                    if (extractor.sniff(input)) return true
                } catch (_: Exception) {
                    // Try remaining extractors.
                } finally {
                    input.resetPeekPosition()
                }
            }
            false
        } catch (_: Exception) {
            false
        } finally {
            runCatching { dataSource.close() }
        }
    }
}

/**
 * Dual-codec (`AAC/.m4a` + `Opus/.ogg`) voice note player backed by AndroidX Media3 [ExoPlayer]
 * with `1x / 1.5x / 2x` speed control, waveform scrubbing, audio-focus management, and natural
 * completion callback for sequential auto-play.
 */
@Stable
@OptIn(UnstableApi::class)
class VoiceNotePlayerController internal constructor(
    private val playerFactory: () -> ExoPlayer
) {
    private var exoPlayer: ExoPlayer? = null
    private var loadedPath: String? = null
    private var listener: Player.Listener? = null

    var activeKey by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var speed by mutableFloatStateOf(VoicePlaybackSpeed.ONE_X)
        private set
    var failedKey by mutableStateOf<String?>(null)
        private set

    internal var onNaturalEnded: ((String) -> Unit)? = null

    val speedLabel: String get() = VoicePlaybackSpeed.label(speed)

    fun progressFor(key: String, fallbackDurationMs: Long?): Float {
        if (activeKey != key) return 0f
        val total = durationMs.takeIf { it > 0L } ?: fallbackDurationMs?.takeIf { it > 0L } ?: return 0f
        if (positionMs <= 0L) return 0f
        val raw = positionMs.toFloat() / total.toFloat()
        return if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
    }

    fun elapsedFor(key: String): Long = if (activeKey == key) positionMs else 0L

    fun isPlayingKey(key: String): Boolean = activeKey == key && playing

    fun isActiveKey(key: String): Boolean = activeKey == key

    /**
     * Toggles play/pause for [key] at [path]. Returns `true` when playback is started or resumed,
     * `false` when paused or when [path] is unreadable/corrupt.
     */
    fun toggle(key: String, path: String, declaredMime: String? = null, fallbackDurationMs: Long? = null): Boolean {
        if (activeKey == key && loadedPath == path && exoPlayer != null && failedKey != key) {
            val p = exoPlayer!!
            return if (p.isPlaying) {
                p.playWhenReady = false
                p.pause()
                playing = false
                positionMs = p.currentPosition.coerceAtLeast(0L)
                false
            } else {
                if (p.playbackState == Player.STATE_ENDED) {
                    p.seekTo(0L)
                    positionMs = 0L
                }
                p.playbackParameters = PlaybackParameters(speed)
                p.playWhenReady = true
                p.play()
                playing = true
                true
            }
        }
        return play(key, path, declaredMime, fallbackDurationMs)
    }

    /** Starts playing [key] from [startFraction] (`0f..1f`), pausing any previously active voice note. */
    fun play(
        key: String,
        path: String,
        declaredMime: String? = null,
        fallbackDurationMs: Long? = null,
        startFraction: Float = 0f
    ): Boolean {
        val file = File(path)
        val source = LocalVoiceSource.prepare(file, declaredMime)
        if (source == null) {
            pause()
            activeKey = null
            loadedPath = null
            failedKey = key
            return false
        }
        val p = ensurePlayer()
        p.stop()
        failedKey = null
        activeKey = key
        loadedPath = path
        val initialDuration = (fallbackDurationMs ?: 0L).coerceAtLeast(0L)
        durationMs = initialDuration
        val safeStart = if (startFraction.isFinite()) startFraction.coerceIn(0f, 1f) else 0f
        val initialPos = if (safeStart > 0f && initialDuration > 0L) {
            (initialDuration * safeStart).toLong()
        } else {
            0L
        }
        positionMs = initialPos
        p.setMediaSource(source)
        p.playbackParameters = PlaybackParameters(speed)
        p.prepare()
        if (initialPos > 0L) {
            p.seekTo(initialPos)
        }
        p.playWhenReady = true
        p.play()
        playing = true
        return true
    }

    /** Seeks [key] to [fraction] (`0f..1f`). If [key] is not loaded yet and [path] exists, loads it paused at [fraction]. */
    fun seekToFraction(key: String, fraction: Float, path: String? = null, declaredMime: String? = null, fallbackDurationMs: Long? = null) {
        val clamped = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        if (activeKey == key && exoPlayer != null) {
            val p = exoPlayer!!
            val total = durationMs.takeIf { it > 0L } ?: fallbackDurationMs?.takeIf { it > 0L } ?: 0L
            val targetMs = (total * clamped).toLong().coerceIn(0L, max(0L, total))
            p.seekTo(targetMs)
            positionMs = targetMs
            return
        }
        if (path != null) {
            val file = File(path)
            val source = LocalVoiceSource.prepare(file, declaredMime) ?: return
            val p = ensurePlayer()
            p.stop()
            failedKey = null
            activeKey = key
            loadedPath = path
            val total = (fallbackDurationMs ?: 0L).coerceAtLeast(0L)
            durationMs = total
            val targetMs = (total * clamped).toLong()
            positionMs = targetMs
            p.setMediaSource(source)
            p.playbackParameters = PlaybackParameters(speed)
            p.playWhenReady = false
            p.prepare()
            if (targetMs > 0L) p.seekTo(targetMs)
            playing = false
        }
    }

    /** Cycles global playback rate `1x -> 1.5x -> 2x -> 1x` and applies it immediately to any active player. */
    fun cycleSpeed(): Float {
        val next = VoicePlaybackSpeed.next(speed)
        speed = next
        exoPlayer?.playbackParameters = PlaybackParameters(next)
        return next
    }

    fun pause() {
        exoPlayer?.let { p ->
            p.playWhenReady = false
            p.pause()
            positionMs = p.currentPosition.coerceAtLeast(0L)
        }
        playing = false
    }

    fun stopAndReset() {
        exoPlayer?.stop()
        playing = false
        activeKey = null
        loadedPath = null
        positionMs = 0L
        durationMs = 0L
    }

    fun syncPosition() {
        val p = exoPlayer ?: return
        positionMs = p.currentPosition.coerceAtLeast(0L)
        val d = p.duration
        if (d != C.TIME_UNSET && d > 0L) {
            durationMs = d
        }
    }

    fun release() {
        val p = exoPlayer
        listener?.let { l -> p?.removeListener(l) }
        listener = null
        p?.release()
        exoPlayer = null
        playing = false
        activeKey = null
        loadedPath = null
        positionMs = 0L
        durationMs = 0L
    }

    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val created = playerFactory()
        val l = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                positionMs = created.currentPosition.coerceAtLeast(0L)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val d = created.duration
                if (d != C.TIME_UNSET && d > 0L) {
                    durationMs = d
                }
                if (playbackState == Player.STATE_ENDED) {
                    val finished = activeKey
                    playing = false
                    positionMs = 0L
                    created.playWhenReady = false
                    if (finished != null) {
                        onNaturalEnded?.invoke(finished)
                    }
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val d = created.duration
                if (d != C.TIME_UNSET && d > 0L) {
                    durationMs = d
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                playing = false
                failedKey = activeKey
            }
        }
        created.addListener(l)
        listener = l
        exoPlayer = created
        return created
    }
}

/** Remembers a lifecycle-safe [VoiceNotePlayerController] configured with speech audio focus. */
@OptIn(UnstableApi::class)
@Composable
fun rememberVoiceNotePlayerController(onEnded: (String) -> Unit = {}): VoiceNotePlayerController {
    val context = LocalContext.current
    val latestOnEnded by rememberUpdatedState(onEnded)
    val controller = remember(context.applicationContext) {
        VoiceNotePlayerController {
            val attrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build()
            ExoPlayer.Builder(context.applicationContext)
                .setAudioAttributes(attrs, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
        }
    }
    controller.onNaturalEnded = { finishedKey -> latestOnEnded(finishedKey) }
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }
    LaunchedEffect(controller, controller.playing) {
        while (controller.playing) {
            controller.syncPosition()
            delay(PROGRESS_POLL_MS)
        }
        controller.syncPosition()
    }
    return controller
}

private const val PROGRESS_POLL_MS = 32L
