// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.ramflux.data.ImportReader

/** Whether animations may start by themselves (media design 4.2, 8). */
object MediaMotion {
    /** Removed animations (animator scale 0) or battery saver keep animated images on their first frame. */
    fun autoplay(animatorScale: Float, powerSave: Boolean): Boolean = animatorScale > 0f && !powerSave

    /** Animated images playing at once in the timeline. */
    const val MAX_PLAYING = 2

    /** The share of a bubble that must be on screen before it plays. */
    const val VISIBLE_SHARE = .5f
}

/** Reads the system animator scale and battery saver, and follows battery saver changes while shown. */
@Composable
fun rememberAutoplayAllowed(): Boolean {
    val context = LocalContext.current
    var powerSave by remember { mutableStateOf(context.powerSave()) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                powerSave = context.powerSave()
            }
        }
        context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        onDispose { context.unregisterReceiver(receiver) }
    }
    val scale = remember(context) { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) }
    return MediaMotion.autoplay(scale, powerSave)
}

private fun Context.powerSave() = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

/** At most [MediaMotion.MAX_PLAYING] animated images hold a slot; the rest show their first frame. */
@Stable
class AnimationSlots(private val limit: Int = MediaMotion.MAX_PLAYING) {
    private val active = mutableStateListOf<String>()

    fun holds(key: String, wanted: Boolean): Boolean {
        if (!wanted) {
            active.remove(key)
            return false
        }
        if (key in active) return true
        if (active.size >= limit) return false
        active.add(key)
        return true
    }

    fun release(key: String) {
        active.remove(key)
    }
}

val LocalAnimationSlots = staticCompositionLocalOf { AnimationSlots() }

/**
 * A decrypted GIF or animated WebP drawn through `AnimatedImageDrawable`, decoded to [targetPx] off the
 * main thread with the same header checks as still images. It runs only while [play] is true and a slot
 * is free; a still image or a decode failure draws the first frame or nothing.
 */
@Composable
fun MediaAnimatedImage(path: String?, key: String, targetPx: Int, play: Boolean, modifier: Modifier = Modifier) {
    val drawable = produceState<Drawable?>(null, path, targetPx) { value = path?.let { MediaAnimations.decode(File(it), targetPx) } }.value
    val slots = LocalAnimationSlots.current
    val running = slots.holds(key, play && drawable is AnimatedImageDrawable)
    var frame by remember { mutableIntStateOf(0) }
    DisposableEffect(drawable, running) {
        val animated = drawable as? AnimatedImageDrawable
        animated?.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                frame++
            }

            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = Unit
            override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
        }
        if (running) animated?.start() else animated?.stop()
        onDispose {
            animated?.stop()
            animated?.callback = null
            slots.release(key)
        }
    }
    Box(
        modifier.clipToBounds().drawBehind {
            // Reading the frame counter redraws the box on every animation frame.
            if (frame < 0) return@drawBehind
            val current = drawable ?: return@drawBehind
            val width = current.intrinsicWidth.coerceAtLeast(1)
            val height = current.intrinsicHeight.coerceAtLeast(1)
            // Fill the box from the centre, as the still images do.
            val scale = max(size.width / width, size.height / height)
            val drawnWidth = (width * scale).toInt()
            val drawnHeight = (height * scale).toInt()
            val left = ((size.width - drawnWidth) / 2).toInt()
            val top = ((size.height - drawnHeight) / 2).toInt()
            current.setBounds(left, top, left + drawnWidth, top + drawnHeight)
            drawIntoCanvas { current.draw(it.nativeCanvas) }
        }
    )
}

internal object MediaAnimations {
    private val decoders = Semaphore(1)

    suspend fun decode(file: File, targetPx: Int): Drawable? = decoders.withPermit {
        withContext(Dispatchers.IO) {
            try {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    require(width > 0 && height > 0 && width.toLong() * height <= MediaImages.MAX_PIXELS)
                    val scale = targetPx.toFloat() / max(width, height)
                    if (scale < 1f) decoder.setTargetSize(max(1, (width * scale).toInt()), max(1, (height * scale).toInt()))
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Sniffs recognized video container headers from raw bytes so extensionless cache files (hashed paths in
 * app-private storage) and generic `application/octet-stream` attachments resolve a concrete container MIME
 * without ever trusting an absent or misleading filename extension.
 */
object VideoContainerSniffer {
    private const val HEADER_READ_BYTES = 64
    private val FTYP = byteArrayOf(0x66, 0x74, 0x79, 0x70)
    private val EBML = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val RIFF = byteArrayOf(0x52, 0x49, 0x46, 0x46)
    private val AVI = byteArrayOf(0x41, 0x56, 0x49, 0x20)

    private val NON_VIDEO_FTYP_BRANDS = setOf(
        "heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis", "M4A ", "M4B ", "M4P "
    )

    private val MP4_VIDEO_BRANDS = setOf(
        "isom", "iso2", "iso3", "iso4", "iso5", "iso6",
        "mp41", "mp42", "mp71", "mp4 ",
        "avc1", "hvc1", "hev1", "f4v ", "dash", "msdh", "msix"
    )

    private val M4V_BRANDS = setOf("M4V ", "M4VH", "M4VP", "m4v ")

    /** Returns a video MIME type when [head] begins with a recognized video container signature, else null. */
    fun sniffMime(head: ByteArray, length: Int = head.size): String? {
        val len = length.coerceIn(0, head.size)
        if (len >= 12 && matchesAt(head, 4, FTYP)) {
            val boxSize = uint32Be(head, 0)
            if (boxSize in 2L..15L) return null
            val major = String(head, 8, 4, Charsets.ISO_8859_1)
            if (major in NON_VIDEO_FTYP_BRANDS) return null
            mimeForFtypBrand(major)?.let { return it }
            val limit = if (boxSize >= 16L) minOf(len.toLong(), boxSize).toInt() else len
            var offset = 16
            while (offset + 4 <= limit) {
                val compat = String(head, offset, 4, Charsets.ISO_8859_1)
                mimeForFtypBrand(compat)?.let { return it }
                offset += 4
            }
            return null
        }
        if (len >= 4 && matchesAt(head, 0, EBML)) {
            val header = String(head, 0, minOf(len, HEADER_READ_BYTES), Charsets.ISO_8859_1)
            return if (header.contains("webm", ignoreCase = true)) "video/webm" else "video/x-matroska"
        }
        if (len >= 12 && matchesAt(head, 0, RIFF) && matchesAt(head, 8, AVI)) {
            return "video/x-msvideo"
        }
        return null
    }

    /** Reads the leading bytes of [file] and returns its sniffed video container MIME, or null if invalid/unrecognized. */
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

    /** Maps common video/image MIME types to a safe lowercase filename extension (including leading dot), or null. */
    fun extensionForMime(mime: String?): String? = when (mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
        "video/mp4" -> ".mp4"
        "video/quicktime" -> ".mov"
        "video/x-m4v" -> ".m4v"
        "video/webm" -> ".webm"
        "video/x-matroska" -> ".mkv"
        "video/3gpp", "video/3gpp2" -> ".3gp"
        "video/x-msvideo" -> ".avi"
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/png" -> ".png"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "image/heic" -> ".heic"
        "image/heif" -> ".heif"
        "image/avif" -> ".avif"
        else -> null
    }

    private fun mimeForFtypBrand(brand: String): String? = when {
        brand == "qt  " -> "video/quicktime"
        brand.startsWith("3gp") || brand.startsWith("3g2") -> "video/3gpp"
        brand in M4V_BRANDS -> "video/x-m4v"
        brand in MP4_VIDEO_BRANDS -> "video/mp4"
        else -> null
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

/** Prepared local progressive playback descriptor using [FileDataSource] and content-sniffing extractors. */
@OptIn(UnstableApi::class)
data class PreparedLocalVideo(
    val uri: Uri,
    val mimeType: String?,
    val source: ProgressiveMediaSource
)

/**
 * Builds local-only [ProgressiveMediaSource] instances backed by [FileDataSource] and [DefaultExtractorsFactory]
 * so extensionless cache files and `.bin` copies sniff their container directly from file bytes.
 */
@OptIn(UnstableApi::class)
object LocalVideoSource {
    /**
     * Prepares [file] for local progressive playback. Returns null (fail-closed) when [file] does not exist,
     * cannot be read, or is empty.
     */
    fun prepare(file: File, declaredMime: String? = null): PreparedLocalVideo? {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        val sniffed = VideoContainerSniffer.sniffFile(file)
        val declared = declaredMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.startsWith("video/") }
        val resolvedMime = sniffed ?: declared
        val uri = Uri.fromFile(file)
        val item = MediaItem.Builder()
            .setUri(uri)
            .apply { resolvedMime?.let { setMimeType(it) } }
            .build()
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val source = ProgressiveMediaSource.Factory(FileDataSource.Factory(), extractors).createMediaSource(item)
        return PreparedLocalVideo(uri = uri, mimeType = resolvedMime, source = source)
    }

    /**
     * Runs Media3's [FileDataSource] and [DefaultExtractorsFactory] sniffers over [file] to verify whether an
     * extractor recognizes its container bytes regardless of filename extension.
     */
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
                    // Try the remaining extractors on malformed/mismatched headers.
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

/** One local video player; the app shows at most one, in the viewer (media design 5.8). */
@Stable
class LocalVideoPlayer internal constructor(internal val player: ExoPlayer) {
    var playing by mutableStateOf(false)
        internal set
    var muted by mutableStateOf(false)
        internal set
    var positionMs by mutableLongStateOf(0L)
        internal set
    var durationMs by mutableLongStateOf(0L)
        internal set
    var ready by mutableStateOf(false)
        internal set
    var failed by mutableStateOf(false)
        internal set

    /** The player waits for data, as after a seek past the verified part of a download. */
    var buffering by mutableStateOf(false)
        internal set

    /** The contiguous verified share of a download being played (0-1); 1 for a complete file. */
    var buffered by mutableFloatStateOf(1f)
        internal set

    fun play() {
        if (failed) return
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.playWhenReady = true
        player.play()
    }

    fun toggle() {
        if (failed) return
        if (player.isPlaying) {
            player.pause()
        } else {
            play()
        }
    }

    /** Stops playback where it is, as when the app goes to the background under the lock cover. */
    fun pause() {
        player.playWhenReady = false
        player.pause()
    }

    fun toggleMute() {
        muted = !muted
        player.volume = if (muted) 0f else 1f
    }

    fun seekTo(positionMs: Long) {
        if (failed) return
        player.seekTo(positionMs.coerceIn(0L, max(0L, durationMs)))
        this.positionMs = player.currentPosition
    }
}

/**
 * A player for a decrypted app-private file, complete before it plays. Uses [FileDataSource] and content-sniffing
 * extractors so extensionless cache files play reliably, auto-plays when [autoPlay] is true (respecting ON_STOP pause),
 * and fails closed cleanly on missing/empty/corrupt files.
 */
@OptIn(UnstableApi::class)
@Composable
fun rememberLocalVideoPlayer(
    path: String,
    muted: Boolean = false,
    autoPlay: Boolean = true,
    declaredMime: String? = null
): LocalVideoPlayer {
    val context = LocalContext.current
    val holder = remember(path, declaredMime) {
        val player = ExoPlayer.Builder(context.applicationContext).build()
        val prepared = LocalVideoSource.prepare(File(path), declaredMime)
        LocalVideoPlayer(player).also {
            it.muted = muted
            player.volume = if (muted) 0f else 1f
            if (prepared == null) {
                it.failed = true
                player.playWhenReady = false
            } else {
                player.setMediaSource(prepared.source)
                player.playWhenReady = autoPlay
            }
        }
    }
    BindPlayer(holder)
    return holder
}

/**
 * A player over a download that is still running: the media source reads spans of the live
 * import through [ImportDataSource], with no cache data source and no file. It starts at once, and the buffered track
 * follows the contiguous verified prefix, polled at most once a second.
 */
@OptIn(UnstableApi::class)
@Composable
fun rememberRangeVideoPlayer(key: String, reader: ImportReader, muted: Boolean = false): LocalVideoPlayer {
    val context = LocalContext.current
    val holder = remember(key, reader) {
        val source = ProgressiveMediaSource.Factory(
            ImportDataSource.Factory(reader),
            DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        ).createMediaSource(MediaItem.fromUri(ImportDataSource.URI))
        val player = ExoPlayer.Builder(context.applicationContext).build()
        player.setMediaSource(source)
        player.playWhenReady = true
        player.volume = if (muted) 0f else 1f
        LocalVideoPlayer(player).also {
            it.muted = muted
            it.buffered = 0f
        }
    }
    LaunchedEffect(holder) {
        while (true) {
            val verified = reader.verified()
            if (verified != null && reader.length > 0) holder.buffered = (verified.toFloat() / reader.length).coerceIn(0f, 1f)
            if (holder.buffered >= 1f) break
            delay(VERIFIED_POLL_MS)
        }
    }
    BindPlayer(holder)
    return holder
}

private const val VERIFIED_POLL_MS = 1_000L

@Composable
private fun BindPlayer(holder: LocalVideoPlayer) {
    DisposableEffect(holder) {
        fun syncFromPlayer() {
            val p = holder.player
            holder.playing = p.isPlaying
            holder.buffering = p.playbackState == Player.STATE_BUFFERING
            if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED) {
                holder.ready = true
                val d = p.duration
                if (d != C.TIME_UNSET && d > 0L) holder.durationMs = d
            }
            if (p.playerError != null) holder.failed = true
        }
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                holder.playing = isPlaying
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
                    holder.ready = true
                    val d = holder.player.duration
                    if (d != C.TIME_UNSET && d > 0L) holder.durationMs = d
                }
                holder.buffering = state == Player.STATE_BUFFERING
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val d = holder.player.duration
                if (d != C.TIME_UNSET && d > 0L) holder.durationMs = d
            }

            override fun onPlayerError(error: PlaybackException) {
                holder.buffering = false
                holder.playing = false
                holder.failed = true
            }
        }
        holder.player.addListener(listener)
        if (!holder.failed && holder.player.playbackState == Player.STATE_IDLE) {
            holder.player.prepare()
        }
        syncFromPlayer()
        onDispose {
            holder.player.removeListener(listener)
            holder.player.release()
        }
    }
    LaunchedEffect(holder, holder.playing) {
        while (holder.playing) {
            holder.positionMs = holder.player.currentPosition
            delay(POSITION_MS)
        }
        holder.positionMs = holder.player.currentPosition
    }
}

private const val POSITION_MS = 500L

/** The picture of [player]; a SurfaceView inherits the window's secure flag and fits the video aspect ratio. */
@OptIn(UnstableApi::class)
@Composable
fun MediaVideoSurface(player: LocalVideoPlayer, modifier: Modifier = Modifier) {
    ContentFrame(
        player = player.player,
        modifier = modifier,
        surfaceType = SURFACE_TYPE_SURFACE_VIEW,
        contentScale = ContentScale.Fit
    )
}
