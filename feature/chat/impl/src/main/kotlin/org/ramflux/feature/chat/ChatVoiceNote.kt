// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.VoiceNoteSpec
import org.ramflux.data.VoiceTranscriptRecord
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitComposer
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitLoaderMark
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.rememberAppLockCheckedResult
import org.ramflux.designsystem.render
import org.ramflux.feature.chat.impl.R
import org.ramflux.media.AndroidVoiceRecorderEngine
import org.ramflux.media.VoiceDragOutcome
import org.ramflux.media.VoiceNotePlayerController
import org.ramflux.media.VoiceRecordingController
import org.ramflux.media.VoiceRecordingState
import org.ramflux.media.rememberVoiceNotePlayerController

private const val TABULAR_FEATURE = "tnum"
private const val DARK_LUMINANCE_THRESHOLD = 0.5f
private const val CHROME_GLASS_LIGHT_ALPHA = 0.90f
private const val CHROME_GLASS_DARK_ALPHA = 0.92f
private const val COMPOSER_PAD = 8f
private const val COMPOSER_ROW_MIN = 44f
private const val CAPSULE_RADIUS = 20f
private const val CAPSULE_PAD_H = 12f
private const val CAPSULE_PAD_V = 6f
private const val ACTION_CIRCLE = 36f
private const val SEND_CIRCLE = 36f
private const val ACTION_ICON = 18f
private const val CHEVRON_ICON = 14f
private const val REC_DOT_SIZE = 9f
private const val REC_DOT_MIN_ALPHA = 0.28f
private const val REC_PULSE_MS = 650
private const val LOCK_PILL_WIDTH = 38f
private const val LOCK_PILL_HEIGHT = 62f
private const val LOCK_PILL_RADIUS = 19f
private const val LOCK_PILL_BASE_OFFSET_Y = -56f
private const val LOCK_PILL_TRAVEL_DP = 24f
private const val LOCK_PILL_END_PAD = 10f
private const val LIVE_WAVE_HEIGHT = 24f
private const val PREVIEW_WAVE_HEIGHT = 28f
private const val BUBBLE_WAVE_HEIGHT = 28f
private const val WAVE_CORNER_DP = 1.5f
private const val WAVE_MIN_BAR_FRACTION = 0.12f
private const val WAVE_BAR_DP = 2.5f
private const val WAVE_GAP_DP = 2f
private const val VOICE_BUBBLE_MIN_WIDTH = 256f
private const val VOICE_BUBBLE_TARGET_WIDTH = 304f
private const val VOICE_BUBBLE_PAD_H = 12f
private const val VOICE_BUBBLE_PAD_V = 10f
private const val VOICE_PLAY_DISC = 40f
private const val VOICE_PLAY_ICON = 18f
private const val VOICE_ROW_GAP = 10f
private const val VOICE_INNER_GAP = 6f
private const val VOICE_META_GAP = 5f
private const val VOICE_FOOTER_GAP = 4f
private const val VOICE_QUOTE_PAD_H = 8f
private const val VOICE_QUOTE_PAD_V = 4f
private const val VOICE_QUOTE_BAR_W = 3f
private const val VOICE_QUOTE_BAR_H = 24f
private const val VOICE_QUOTE_RADIUS = 2f
private const val SPEED_PILL_MIN_W = 32f
private const val SPEED_PILL_HEIGHT = 22f
private const val SPEED_PILL_PAD_H = 6f
private const val SPEED_PILL_RADIUS = 11f
private const val TRANSCRIBE_PILL_WIDTH = 30f
private const val TRANSCRIBE_PILL_HEIGHT = 22f
private const val TRANSCRIBE_SPINNER_SIZE = 12f
private const val TRANSCRIBE_SPINNER_STROKE = 1.8f
private const val TRANSCRIBE_GLYPH_WIDE_W = 16f
private const val TRANSCRIBE_GLYPH_CHEVRON_W = 11f
private const val TRANSCRIBE_GLYPH_H = 10f
private const val TRANSCRIBE_GLYPH_STROKE = 1.55f
private const val TRANSCRIPT_DIVIDER_DARK_ALPHA = 0.20f
private const val TRANSCRIPT_DIVIDER_DP = 0.75f
private const val VOICE_DARK_PILL_BG_ALPHA = 0.12f
private const val VOICE_DARK_PILL_BORDER_ALPHA = 0.22f
private const val TRANSCRIPT_BODY_LINE = 1.42f
private const val TRANSCRIPT_CAPTION_LINE = 1.3f
private const val TRANSCRIBE_RETRY_HEIGHT = 24f
private const val TRANSCRIBE_RETRY_HIT_W = 44f
private const val TRANSCRIBE_RETRY_HIT_H = 32f
private const val TRANSCRIBE_RETRY_PAD_H = 9f
private const val TRANSCRIBE_RETRY_RADIUS = 12f
private const val UNHEARD_DOT_SIZE = 6f
private const val RECEIPT_ICON_SIZE = 13f
private const val UNPLAYED_BAR_ALPHA = 0.28f
private const val OWN_UNPLAYED_BAR_ALPHA = 0.34f
private const val CANCEL_FADE_SCALE = 0.85f
private const val LIVE_WAVE_CANCEL_FADE_SCALE = 2.2f
private const val HINT_AUTO_DISMISS_MS = 2_600L
private const val HAIRLINE_STROKE = 0.5f
private const val BORDER_STROKE = 1f
private const val QUARTER = 0.25f
private const val HALF = 0.5f
private const val DEFAULT_BAR_LEVEL = 24

private val TERMINAL_UNPLAYABLE_STATUSES = setOf(
    AttachmentStatus.EXPIRED,
    AttachmentStatus.REVOKED,
    AttachmentStatus.NOT_ON_DEVICE,
    AttachmentStatus.DELETING,
    AttachmentStatus.DELETE_FAILED,
    AttachmentStatus.CANCELLED,
    AttachmentStatus.STOPPED
)

private val DOWNLOADABLE_VOICE_STATUSES = setOf(
    AttachmentStatus.AVAILABLE,
    AttachmentStatus.FAILED,
    AttachmentStatus.HIDDEN,
    AttachmentStatus.PAUSED
)

private val TRANSFERRING_VOICE_STATUSES = setOf(
    AttachmentStatus.LOADING,
    AttachmentStatus.WAITING,
    AttachmentStatus.PREPARING,
    AttachmentStatus.SENDING
)

private val OFFLINE_VOICE_ERROR_TOKENS = setOf(
    "networkingpending",
    "offline",
    "unavailable",
    "authorityunavailable",
    "notready",
    "streamclosed",
    "hostunreachable",
    "transport",
    "closed",
    "deadlineexceeded",
    "attachmentunavailableoffline"
)

private val EXPIRED_VOICE_ERROR_TOKENS = setOf(
    "expired",
    "attachmentexpired"
)

/** Returns the transcript hairline divider color: crisp 20% white on dark bubbles and line token on light bubbles. */
@VisibleForTesting
fun voiceTranscriptDividerColor(isDarkBubble: Boolean, lineColor: Color): Color =
    if (isDarkBubble) Color.White.copy(alpha = TRANSCRIPT_DIVIDER_DARK_ALPHA) else lineColor

internal fun isOfflineVoiceErrorCode(raw: String?): Boolean {
    val normalized = raw?.trim()?.lowercase(java.util.Locale.ROOT)?.replace("_", "") ?: return false
    return normalized in OFFLINE_VOICE_ERROR_TOKENS
}

internal fun isExpiredVoiceErrorCode(raw: String?): Boolean {
    val normalized = raw?.trim()?.lowercase(java.util.Locale.ROOT)?.replace("_", "") ?: return false
    return normalized in EXPIRED_VOICE_ERROR_TOKENS
}

internal fun voiceTranscriptFailureResId(errorCode: String?): Int = when {
    isExpiredVoiceErrorCode(errorCode) -> R.string.chat_voice_transcribe_expired
    isOfflineVoiceErrorCode(errorCode) -> R.string.chat_voice_transcribe_offline
    else -> R.string.voice_transcribe_failed
}

/**
 * Returns the next chronological playable voice-note attachment key after [finishedKey] in [rows]
 * (oldest-first order), skipping deleted/service/expired rows and stopping cleanly at the end.
 */
@VisibleForTesting
fun nextChronologicalVoiceNoteKey(rows: List<TimelineItem>, finishedKey: String): String? {
    var seenCurrent = false
    for (entry in rows) {
        val row = entry as? MessageItem ?: continue
        if (row.deleted || row.placeholder || row.service || row.line != null) continue
        for (att in row.attachments) {
            if (!att.voiceNote) continue
            if (att.key == finishedKey) {
                seenCurrent = true
                continue
            }
            if (seenCurrent && att.status !in TERMINAL_UNPLAYABLE_STATUSES) {
                return att.key
            }
        }
    }
    return null
}

/**
 * Sanitizes any waveform progress or gesture fraction into a finite `0f..1f` value.
 * Unlike Kotlin's [Float.coerceIn] (which preserves `Float.NaN`), non-finite inputs (`NaN`, `+/-Infinity`) map to `0f`
 * so accessibility range semantics, percentage formatting, and pixel rounding can never throw or emit `"nan"`.
 */
@VisibleForTesting
internal fun sanitizeUnitProgress(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

/** Formats finite accessibility percentage text (`0%..100%`), safely mapping `NaN` or `0 ms` duration to `0%`. */
@VisibleForTesting
internal fun formatScrubberAccessibilityPercent(progress: Float): String {
    val pct = (sanitizeUnitProgress(progress) * 100f).roundToInt()
    return buildString(4) {
        append(pct)
        append('%')
    }
}

/**
 * Computes the opacity (`0f..1f`) of [LiveAmplitudeStrip] while sliding left to cancel,
 * fading cleanly toward `0f` well before [slideOffsetPx] reaches the cancel threshold.
 */
@VisibleForTesting
internal fun computeLiveWaveSlideAlpha(cancelProgress: Float, slideOffsetPx: Int, cancelThresholdPx: Float = 0f): Float {
    val byProgress = 1f - sanitizeUnitProgress(cancelProgress) * LIVE_WAVE_CANCEL_FADE_SCALE
    val byOffset = if (slideOffsetPx < 0 && cancelThresholdPx.isFinite() && cancelThresholdPx > 0f) {
        1f - ((-slideOffsetPx.toFloat()) / cancelThresholdPx) * LIVE_WAVE_CANCEL_FADE_SCALE
    } else {
        1f
    }
    return sanitizeUnitProgress(minOf(byProgress, byOffset))
}

/**
 * Computes the right-edge horizontal clip boundary (`0f..stripWidthPx`) of [LiveAmplitudeStrip] so a leftward-sliding
 * `< Slide to cancel` label (`slideOffsetPx < 0`) never visually overlaps the live amplitude bars.
 */
@VisibleForTesting
internal fun computeLiveWaveClipRightPx(stripWidthPx: Float, slideOffsetPx: Int): Float {
    if (!stripWidthPx.isFinite() || stripWidthPx <= 0f) return 0f
    val intrudingPx = (-slideOffsetPx).coerceAtLeast(0).toFloat()
    return (stripWidthPx - intrudingPx).coerceIn(0f, stripWidthPx)
}

/** Formats elapsed or total milliseconds as `M:SS` (`0:00` for `<= 0 ms`, `1..999 ms -> 0:01` when [ceilSubSecond] is true). */
@VisibleForTesting
internal fun formatVoiceClock(durationMs: Long, ceilSubSecond: Boolean): String {
    if (durationMs <= 0L) {
        return buildString(4) {
            append('0')
            append(':')
            append('0')
            append('0')
        }
    }
    if (ceilSubSecond) {
        return VoiceNoteSpec.formatDurationText(durationMs)
    }
    val totalSeconds = durationMs / 1_000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return buildString(5) {
        append(minutes)
        append(':')
        if (seconds < 10L) append('0')
        append(seconds)
    }
}

@Stable
internal class VoiceNotePlaybackCoordinator(
    val player: VoiceNotePlayerController,
    private val rowsProvider: () -> List<TimelineItem>,
    private val onActionProvider: () -> (ChatAction) -> Unit,
    private val onBeforePlayProvider: () -> (() -> Unit)
) {
    var pendingAutoPlayKey by mutableStateOf<String?>(null)
        private set

    fun onTapPlayPause(item: AttachmentItem, own: Boolean) {
        onBeforePlayProvider().invoke()
        val path = item.localPath
        val localFileReady = !path.isNullOrEmpty() && java.io.File(path).isFile
        val locallyPlayable = item.status == AttachmentStatus.READY || (own && item.status == AttachmentStatus.UNSENT)
        if (locallyPlayable && localFileReady) {
            pendingAutoPlayKey = null
            val started = player.toggle(item.key, path, item.mime, item.durationMs)
            if (started && !own && !item.voicePlayed) {
                onActionProvider().invoke(ChatAction.MarkVoicePlayed(item.messageId))
            }
            return
        }
        val missingReadyFile = item.status == AttachmentStatus.READY && !localFileReady
        if (missingReadyFile || item.status in DOWNLOADABLE_VOICE_STATUSES || item.status == AttachmentStatus.WAITING) {
            player.pause()
            pendingAutoPlayKey = item.key
            onActionProvider().invoke(ChatAction.FetchVoiceNote(item.key))
            return
        }
        if (item.status in TRANSFERRING_VOICE_STATUSES) {
            pendingAutoPlayKey = if (pendingAutoPlayKey == item.key) null else item.key
        }
    }

    fun onScrub(item: AttachmentItem, fraction: Float) {
        val locallyPlayable = item.status == AttachmentStatus.READY || item.status == AttachmentStatus.UNSENT
        val path = item.localPath?.takeIf { locallyPlayable && it.isNotEmpty() }
        player.seekToFraction(
            key = item.key,
            fraction = sanitizeUnitProgress(fraction),
            path = path,
            declaredMime = item.mime,
            fallbackDurationMs = item.durationMs
        )
    }

    fun onNaturalEnded(finishedKey: String) {
        val rows = rowsProvider()
        val nextKey = nextChronologicalVoiceNoteKey(rows, finishedKey) ?: return
        val match = findVoiceNote(rows, nextKey) ?: return
        val (nextRow, nextItem) = match
        val path = nextItem.localPath
        if (nextItem.status == AttachmentStatus.READY && !path.isNullOrEmpty()) {
            pendingAutoPlayKey = null
            val started = player.play(nextItem.key, path, nextItem.mime, nextItem.durationMs)
            if (started && !nextRow.own && !nextItem.voicePlayed) {
                onActionProvider().invoke(ChatAction.MarkVoicePlayed(nextItem.messageId))
            }
        } else if (nextItem.status == AttachmentStatus.AVAILABLE) {
            pendingAutoPlayKey = nextItem.key
            onActionProvider().invoke(ChatAction.FetchVoiceNote(nextItem.key))
        }
    }

    fun reconcilePendingDownload(rows: List<TimelineItem>) {
        val wanted = pendingAutoPlayKey ?: return
        val match = findVoiceNote(rows, wanted) ?: return
        val (row, item) = match
        val path = item.localPath
        val localFileReady = !path.isNullOrEmpty() && java.io.File(path).isFile
        when {
            item.status == AttachmentStatus.READY && localFileReady -> {
                pendingAutoPlayKey = null
                val started = player.play(item.key, path, item.mime, item.durationMs)
                if (started && !row.own && !item.voicePlayed) {
                    onActionProvider().invoke(ChatAction.MarkVoicePlayed(item.messageId))
                }
            }
            item.status == AttachmentStatus.READY && !localFileReady -> {
                pendingAutoPlayKey = null
            }
            item.status in TERMINAL_UNPLAYABLE_STATUSES || item.status == AttachmentStatus.FAILED -> {
                pendingAutoPlayKey = null
            }
        }
    }

    fun pauseAll() {
        pendingAutoPlayKey = null
        player.pause()
    }

    private fun findVoiceNote(rows: List<TimelineItem>, key: String): Pair<MessageItem, AttachmentItem>? {
        for (entry in rows) {
            val row = entry as? MessageItem ?: continue
            val att = row.attachments.firstOrNull { it.key == key && it.voiceNote }
            if (att != null) return row to att
        }
        return null
    }
}

internal val LocalVoiceNotePlayback = staticCompositionLocalOf<VoiceNotePlaybackCoordinator?> { null }

/** Remembers a conversation-scoped [VoiceNotePlaybackCoordinator] that pauses automatically on call/lock/background. */
@Composable
internal fun rememberVoiceNotePlaybackCoordinator(
    conversationId: String,
    rows: List<TimelineItem>,
    onAction: (ChatAction) -> Unit,
    onBeforePlay: () -> Unit = {}
): VoiceNotePlaybackCoordinator {
    val latestRows by rememberUpdatedState(rows)
    val latestOnAction by rememberUpdatedState(onAction)
    val latestBeforePlay by rememberUpdatedState(onBeforePlay)
    var coordinatorRef by remember { mutableStateOf<VoiceNotePlaybackCoordinator?>(null) }
    val player = rememberVoiceNotePlayerController { finishedKey ->
        coordinatorRef?.onNaturalEnded(finishedKey)
    }
    val coordinator = remember(player) {
        VoiceNotePlaybackCoordinator(
            player = player,
            rowsProvider = { latestRows },
            onActionProvider = { latestOnAction },
            onBeforePlayProvider = { latestBeforePlay }
        )
    }
    coordinatorRef = coordinator

    val appLockCovered = LocalAppLockCovered.current
    val callActive by ActiveCallGuard.activeFlow.collectAsState()

    LaunchedEffect(conversationId) {
        coordinator.pauseAll()
        player.stopAndReset()
    }
    LaunchedEffect(appLockCovered, callActive) {
        if (appLockCovered || callActive) {
            coordinator.pauseAll()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        coordinator.pauseAll()
    }
    LaunchedEffect(coordinator.pendingAutoPlayKey, rows) {
        coordinator.reconcilePendingDownload(rows)
    }
    return coordinator
}

/**
 * Dedicated voice-note message bubble:
 * Play/Pause/Download disc + 64-bar interactive tap/drag waveform scrubber + `1x/1.5x/2x` speed pill +
 * tabular duration/elapsed + unheard accent dot on unplayed incoming voice notes.
 */
@Composable
internal fun VoiceNoteBubble(
    row: MessageItem,
    item: AttachmentItem,
    own: Boolean,
    group: Boolean,
    time: String?,
    cap: Dp,
    showFooterMeta: Boolean,
    modifier: Modifier = Modifier,
    provenance: String? = null,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onAction: (ChatAction) -> Unit = {}
) {
    val theme = LocalRFTheme.current
    val playback = LocalVoiceNotePlayback.current
    val player = playback?.player
    val isActive = player?.isActiveKey(item.key) == true
    val isPlaying = player?.isPlayingKey(item.key) == true
    val transferring = item.status in TRANSFERRING_VOICE_STATUSES || playback?.pendingAutoPlayKey == item.key
    val unplayable = item.status in TERMINAL_UNPLAYABLE_STATUSES

    val containerBg = if (own) theme.outgoing else theme.incoming
    val isDarkBubble = own || containerBg.luminance() < DARK_LUMINANCE_THRESHOLD
    val primaryInk = if (own) theme.outgoing_text else theme.text
    val metaInk = if (own) theme.outgoing_meta else theme.incoming_meta
    val discBg = if (own) theme.outgoing_text else theme.accent
    val discGlyphTint = if (own) theme.outgoing else theme.on_accent
    val unplayedBarColor = primaryInk.copy(alpha = if (own) OWN_UNPLAYED_BAR_ALPHA else UNPLAYED_BAR_ALPHA)
    val quoteBg = if (own) theme.outgoing_quote else theme.incoming_quote
    val speedBg = if (isDarkBubble) Color.White.copy(alpha = VOICE_DARK_PILL_BG_ALPHA) else theme.surface
    val speedBorder = if (isDarkBubble) Color.White.copy(alpha = VOICE_DARK_PILL_BORDER_ALPHA) else theme.line

    val progress = player?.progressFor(item.key, item.durationMs) ?: 0f
    val totalMs = (if (isActive) player.durationMs else null)?.takeIf { it > 0L }
        ?: item.durationMs?.takeIf { it > 0L }
        ?: 0L
    val elapsedMs = if (isActive) player.elapsedFor(item.key) else 0L
    val durationLabel = when {
        isActive && (isPlaying || elapsedMs > 0L) -> formatVoiceClock(elapsedMs, ceilSubSecond = false)
        totalMs > 0L -> formatVoiceClock(totalMs, ceilSubSecond = true)
        else -> formatVoiceClock(0L, ceilSubSecond = false)
    }

    val bars = remember(item.waveform) {
        if (item.waveform.isNotEmpty()) {
            // Wire bars are already on the shared 0..100 scale: re-normalising them to their own peak would stretch a
            // quiet clip into a full-height block.
            VoiceNoteSpec.sanitizeWireWaveform(item.waveform, VoiceNoteSpec.DEFAULT_WAVEFORM_BARS)
        } else {
            List(VoiceNoteSpec.DEFAULT_WAVEFORM_BARS) { DEFAULT_BAR_LEVEL }
        }
    }

    val maxBubbleWidth = minOf(cap, VOICE_BUBBLE_TARGET_WIDTH.dp)
    val minBubbleWidth = minOf(maxBubbleWidth, VOICE_BUBBLE_MIN_WIDTH.dp)
    val senderName = if (group && !own) {
        Bidi.sanitize(row.sender, UntrustedKind.Name).ifBlank { stringResource(R.string.chat_member_fallback) }
    } else {
        null
    }
    val quoteText = if (showFooterMeta) row.replyPreview?.render()?.takeIf { it.isNotBlank() } else null
    val playLabel = stringResource(if (isPlaying) R.string.chat_voice_pause else R.string.chat_voice_play)
    val scrubLabel = stringResource(R.string.chat_voice_scrub)
    val currentSpeedText = player?.speedLabel ?: org.ramflux.media.VoicePlaybackSpeed.label(1.0f)
    val speedLabel = stringResource(R.string.chat_voice_speed, currentSpeedText)
    val unheardLabel = stringResource(R.string.chat_voice_unheard)

    val longPressMod = if (onLongClick != null) {
        Modifier
            .pointerInput(row.id, item.key) { detectTapGestures(onLongPress = { onLongClick() }) }
            .semantics {
                if (longClickLabel != null) {
                    onLongClick(longClickLabel) {
                        onLongClick()
                        true
                    }
                }
            }
    } else {
        Modifier
    }

    Column(
        modifier
            .widthIn(min = minBubbleWidth, max = maxBubbleWidth)
            .clip(RoundedCornerShape(theme.radius_bubble.dp))
            .background(containerBg)
            .then(longPressMod)
            .padding(horizontal = VOICE_BUBBLE_PAD_H.dp, vertical = VOICE_BUBBLE_PAD_V.dp)
            .testTag("voice-bubble-" + item.key),
        verticalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
    ) {
        if (!provenance.isNullOrBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp),
                modifier = Modifier.testTag("bubble-provenance")
            ) {
                KitIcon("forward", RECEIPT_ICON_SIZE, metaInk)
                KitText(
                    provenance,
                    style = kitStyle(theme.size_meta, FontWeight.Medium, metaInk, line = 1.25f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (senderName != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy((theme.gap * QUARTER).dp)
            ) {
                KitText(
                    senderName,
                    style = kitStyle(theme.size_secondary, FontWeight.SemiBold, primaryInk, line = 1.25f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (row.senderAi) {
                    KitAiMarker()
                }
            }
        }
        if (quoteText != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(theme.radius_sm.dp))
                    .background(quoteBg)
                    .padding(horizontal = VOICE_QUOTE_PAD_H.dp, vertical = VOICE_QUOTE_PAD_V.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
            ) {
                Box(
                    Modifier
                        .size(VOICE_QUOTE_BAR_W.dp, VOICE_QUOTE_BAR_H.dp)
                        .clip(RoundedCornerShape(VOICE_QUOTE_RADIUS.dp))
                        .background(if (own) theme.outgoing_text else theme.accent)
                )
                KitText(
                    quoteText,
                    style = kitStyle(theme.size_secondary, FontWeight.Normal, metaInk, line = 1.3f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(VOICE_ROW_GAP.dp)
        ) {
            Box(
                Modifier
                    .size(VOICE_PLAY_DISC.dp)
                    .clip(CircleShape)
                    .background(if (unplayable) discBg.copy(alpha = UNPLAYED_BAR_ALPHA) else discBg)
                    .clickable(
                        enabled = !unplayable,
                        role = Role.Button,
                        onClick = {
                            if (playback != null) {
                                playback.onTapPlayPause(item, own)
                            } else {
                                onAction(ChatAction.FetchVoiceNote(item.key))
                            }
                        }
                    )
                    .semantics { contentDescription = playLabel }
                    .testTag("voice-play-" + item.key),
                contentAlignment = Alignment.Center
            ) {
                when {
                    transferring -> KitLoaderMark(VOICE_PLAY_ICON, discGlyphTint)
                    unplayable -> KitIcon("circle-alert", VOICE_PLAY_ICON, discGlyphTint)
                    isPlaying -> KitIcon("pause", VOICE_PLAY_ICON, discGlyphTint)
                    else -> KitIcon("play", VOICE_PLAY_ICON, discGlyphTint)
                }
            }
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
            ) {
                val scrubEnabled = (item.status == AttachmentStatus.READY || (own && item.status == AttachmentStatus.UNSENT)) &&
                    !item.localPath.isNullOrEmpty()
                VoiceWaveformScrubber(
                    bars = bars,
                    progress = progress,
                    playedColor = primaryInk,
                    unplayedColor = unplayedBarColor,
                    enabled = scrubEnabled,
                    label = scrubLabel,
                    onScrub = { fraction -> playback?.onScrub(item, fraction) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(BUBBLE_WAVE_HEIGHT.dp)
                        .testTag("voice-waveform-" + item.key)
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .testTag("voice-meta-row-" + item.key),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(VOICE_META_GAP.dp)
                ) {
                    KitText(
                        durationLabel,
                        modifier = Modifier.testTag("voice-duration-" + item.key),
                        style = kitStyle(theme.size_meta, FontWeight.Medium, metaInk, line = 1.2f)
                            .copy(fontFeatureSettings = TABULAR_FEATURE),
                        maxLines = 1
                    )
                    if (!own && !item.voicePlayed && !unplayable) {
                        Box(
                            Modifier
                                .size(UNHEARD_DOT_SIZE.dp)
                                .clip(CircleShape)
                                .background(theme.chart_1)
                                .semantics { contentDescription = unheardLabel }
                                .testTag("voice-unheard-" + item.key)
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier
                            .height(SPEED_PILL_HEIGHT.dp)
                            .widthIn(min = SPEED_PILL_MIN_W.dp)
                            .clip(RoundedCornerShape(SPEED_PILL_RADIUS.dp))
                            .background(speedBg)
                            .border(HAIRLINE_STROKE.dp, speedBorder, RoundedCornerShape(SPEED_PILL_RADIUS.dp))
                            .clickable(
                                enabled = player != null,
                                role = Role.Button,
                                onClick = { player?.cycleSpeed() }
                            )
                            .padding(horizontal = SPEED_PILL_PAD_H.dp)
                            .semantics { contentDescription = speedLabel }
                            .testTag("voice-speed-" + item.key),
                        contentAlignment = Alignment.Center
                    ) {
                        KitText(
                            currentSpeedText,
                            style = kitStyle(theme.size_caption, FontWeight.SemiBold, primaryInk, line = 1.1f)
                                .copy(fontFeatureSettings = TABULAR_FEATURE),
                            maxLines = 1
                        )
                    }
                    if (!row.deleted) {
                        val transcribeInteractive = (!unplayable || row.voiceTranscript is VoiceTranscriptUiState.Ready) &&
                            row.delivery == null &&
                            row.groupDelivery == null
                        VoiceTranscribeButton(
                            rowId = row.id,
                            transcriptState = row.voiceTranscript,
                            collapsed = row.voiceTranscriptCollapsed,
                            enabled = transcribeInteractive,
                            pillBg = speedBg,
                            pillBorder = speedBorder,
                            ink = primaryInk,
                            onAction = onAction
                        )
                    }
                    if (showFooterMeta) {
                        VoiceFooterStamp(
                            row = row,
                            own = own,
                            time = time,
                            primaryInk = primaryInk,
                            metaColor = metaInk,
                            modifier = Modifier.testTag("voice-stamp-" + item.key)
                        )
                    }
                }
            }
        }
        if (item.localPath.isNullOrEmpty() && item.status == AttachmentStatus.EXPIRED) {
            KitText(
                stringResource(R.string.chat_voice_expired_uncached),
                style = kitStyle(theme.size_caption, FontWeight.Normal, metaInk, line = TRANSCRIPT_CAPTION_LINE),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("voice-status-note-" + item.key)
            )
        } else if (item.localPath.isNullOrEmpty() && item.status == AttachmentStatus.FAILED) {
            val failedText = item.note?.render()?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_media_failed)
            KitText(
                failedText,
                style = kitStyle(
                    theme.size_caption,
                    FontWeight.Normal,
                    if (own) metaInk else theme.danger,
                    line = TRANSCRIPT_CAPTION_LINE
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("voice-status-note-" + item.key)
            )
        }
        if (!row.deleted) {
            VoiceTranscriptBodySection(
                rowId = row.id,
                own = own,
                isDarkBubble = isDarkBubble,
                transcriptState = row.voiceTranscript,
                collapsed = row.voiceTranscriptCollapsed,
                primaryInk = primaryInk,
                metaInk = metaInk,
                chipBg = speedBg,
                chipBorder = speedBorder,
                onAction = onAction
            )
        }
    }
}

private enum class TranscribeGlyphMode { ARROW_TO_A, EXPAND_LESS, EXPAND_MORE_A }

@Composable
private fun VoiceTranscribeButton(
    rowId: String,
    transcriptState: VoiceTranscriptUiState,
    collapsed: Boolean,
    enabled: Boolean,
    pillBg: Color,
    pillBorder: Color,
    ink: Color,
    onAction: (ChatAction) -> Unit
) {
    val label = when (transcriptState) {
        is VoiceTranscriptUiState.Loading -> stringResource(
            if (transcriptState.phase == VoiceTranscriptRecord.PHASE_DOWNLOADING_MODEL) {
                R.string.voice_transcribe_preparing_model
            } else {
                R.string.voice_transcribe_transcribing
            }
        )
        is VoiceTranscriptUiState.Ready -> stringResource(
            if (collapsed) R.string.voice_transcribe_show else R.string.voice_transcribe_hide
        )
        VoiceTranscriptUiState.Idle, VoiceTranscriptUiState.NoSpeech, is VoiceTranscriptUiState.Failed ->
            stringResource(R.string.voice_transcribe_action)
    }
    val clickableEnabled = enabled && transcriptState !is VoiceTranscriptUiState.Loading
    val glyphTint = if (enabled) ink else ink.copy(alpha = HALF)
    Box(
        Modifier
            .size(TRANSCRIBE_PILL_WIDTH.dp, TRANSCRIBE_PILL_HEIGHT.dp)
            .clip(RoundedCornerShape(SPEED_PILL_RADIUS.dp))
            .background(pillBg)
            .border(HAIRLINE_STROKE.dp, pillBorder, RoundedCornerShape(SPEED_PILL_RADIUS.dp))
            .clickable(
                enabled = clickableEnabled,
                role = Role.Button,
                onClick = {
                    when (transcriptState) {
                        is VoiceTranscriptUiState.Ready -> onAction(ChatAction.ToggleVoiceTranscript(rowId))
                        is VoiceTranscriptUiState.NoSpeech, is VoiceTranscriptUiState.Failed ->
                            onAction(ChatAction.TranscribeVoiceNote(rowId, force = true))
                        VoiceTranscriptUiState.Idle ->
                            onAction(ChatAction.TranscribeVoiceNote(rowId, force = false))
                        is VoiceTranscriptUiState.Loading -> Unit
                    }
                }
            )
            .semantics { contentDescription = label }
            .testTag("voice-transcribe-btn-" + rowId),
        contentAlignment = Alignment.Center
    ) {
        when (transcriptState) {
            is VoiceTranscriptUiState.Loading -> CircularProgressIndicator(
                modifier = Modifier.size(TRANSCRIBE_SPINNER_SIZE.dp),
                color = glyphTint,
                strokeWidth = TRANSCRIBE_SPINNER_STROKE.dp
            )
            is VoiceTranscriptUiState.Ready -> VoiceTranscribeGlyph(
                mode = if (collapsed) TranscribeGlyphMode.EXPAND_MORE_A else TranscribeGlyphMode.EXPAND_LESS,
                tint = glyphTint
            )
            VoiceTranscriptUiState.Idle, VoiceTranscriptUiState.NoSpeech, is VoiceTranscriptUiState.Failed ->
                VoiceTranscribeGlyph(
                    mode = TranscribeGlyphMode.ARROW_TO_A,
                    tint = glyphTint
                )
        }
    }
}

@Composable
private fun VoiceTranscribeGlyph(mode: TranscribeGlyphMode, tint: Color) {
    val widthDp = if (mode == TranscribeGlyphMode.EXPAND_LESS) TRANSCRIBE_GLYPH_CHEVRON_W else TRANSCRIBE_GLYPH_WIDE_W
    Canvas(Modifier.size(widthDp.dp, TRANSCRIBE_GLYPH_H.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(
            width = TRANSCRIBE_GLYPH_STROKE.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        when (mode) {
            TranscribeGlyphMode.EXPAND_LESS -> {
                val chevron = Path().apply {
                    moveTo(w * 0.18f, h * 0.68f)
                    lineTo(w * 0.50f, h * 0.30f)
                    lineTo(w * 0.82f, h * 0.68f)
                }
                drawPath(chevron, color = tint, style = stroke)
            }
            TranscribeGlyphMode.ARROW_TO_A -> {
                drawLine(
                    color = tint,
                    start = Offset(w * 0.05f, h * 0.52f),
                    end = Offset(w * 0.41f, h * 0.52f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
                val arrowHead = Path().apply {
                    moveTo(w * 0.27f, h * 0.26f)
                    lineTo(w * 0.43f, h * 0.52f)
                    lineTo(w * 0.27f, h * 0.78f)
                }
                drawPath(arrowHead, color = tint, style = stroke)
                val letterA = Path().apply {
                    moveTo(w * 0.55f, h * 0.84f)
                    lineTo(w * 0.74f, h * 0.16f)
                    lineTo(w * 0.93f, h * 0.84f)
                }
                drawPath(letterA, color = tint, style = stroke)
                drawLine(
                    color = tint,
                    start = Offset(w * 0.61f, h * 0.60f),
                    end = Offset(w * 0.87f, h * 0.60f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
            }
            TranscribeGlyphMode.EXPAND_MORE_A -> {
                val downChevron = Path().apply {
                    moveTo(w * 0.07f, h * 0.36f)
                    lineTo(w * 0.25f, h * 0.68f)
                    lineTo(w * 0.43f, h * 0.36f)
                }
                drawPath(downChevron, color = tint, style = stroke)
                val letterA = Path().apply {
                    moveTo(w * 0.56f, h * 0.84f)
                    lineTo(w * 0.75f, h * 0.16f)
                    lineTo(w * 0.94f, h * 0.84f)
                }
                drawPath(letterA, color = tint, style = stroke)
                drawLine(
                    color = tint,
                    start = Offset(w * 0.62f, h * 0.60f),
                    end = Offset(w * 0.88f, h * 0.60f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceTranscriptBodySection(
    rowId: String,
    own: Boolean,
    isDarkBubble: Boolean,
    transcriptState: VoiceTranscriptUiState,
    collapsed: Boolean,
    primaryInk: Color,
    metaInk: Color,
    chipBg: Color,
    chipBorder: Color,
    onAction: (ChatAction) -> Unit
) {
    val visible = when (transcriptState) {
        VoiceTranscriptUiState.Idle -> false
        is VoiceTranscriptUiState.Ready -> !collapsed
        is VoiceTranscriptUiState.Loading, VoiceTranscriptUiState.NoSpeech, is VoiceTranscriptUiState.Failed -> true
    }
    if (!visible) return
    val theme = LocalRFTheme.current
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
    ) {
        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("voice-transcript-divider-" + rowId),
            thickness = TRANSCRIPT_DIVIDER_DP.dp,
            color = voiceTranscriptDividerColor(isDarkBubble, theme.line)
        )
        when (transcriptState) {
            is VoiceTranscriptUiState.Loading -> {
                val statusLabel = stringResource(
                    if (transcriptState.phase == VoiceTranscriptRecord.PHASE_DOWNLOADING_MODEL) {
                        R.string.voice_transcribe_preparing_model
                    } else {
                        R.string.voice_transcribe_transcribing
                    }
                )
                KitText(
                    statusLabel,
                    style = kitStyle(theme.size_secondary, FontWeight.Normal, metaInk, line = TRANSCRIPT_CAPTION_LINE),
                    modifier = Modifier.testTag("voice-transcript-status-" + rowId)
                )
            }
            is VoiceTranscriptUiState.Ready -> {
                val safeText = Bidi.sanitize(transcriptState.text, UntrustedKind.Excerpt)
                KitText(
                    safeText,
                    style = kitStyle(theme.size_mobile_body, FontWeight.Normal, primaryInk, line = TRANSCRIPT_BODY_LINE)
                        .copy(textDirection = TextDirection.Content),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("voice-transcript-text-" + rowId)
                )
            }
            VoiceTranscriptUiState.NoSpeech -> VoiceTranscriptRetryRow(
                rowId = rowId,
                caption = stringResource(R.string.voice_transcribe_no_speech),
                captionColor = metaInk,
                primaryInk = primaryInk,
                chipBg = chipBg,
                chipBorder = chipBorder,
                showRetry = true,
                onRetry = { onAction(ChatAction.TranscribeVoiceNote(rowId, force = true)) }
            )
            is VoiceTranscriptUiState.Failed -> {
                val expiredFailure = isExpiredVoiceErrorCode(transcriptState.errorCode)
                VoiceTranscriptRetryRow(
                    rowId = rowId,
                    caption = stringResource(voiceTranscriptFailureResId(transcriptState.errorCode)),
                    captionColor = if (expiredFailure || own) metaInk else theme.danger,
                    primaryInk = primaryInk,
                    chipBg = chipBg,
                    chipBorder = chipBorder,
                    showRetry = !expiredFailure,
                    onRetry = { onAction(ChatAction.TranscribeVoiceNote(rowId, force = true)) }
                )
            }
            VoiceTranscriptUiState.Idle -> Unit
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceTranscriptRetryRow(
    rowId: String,
    caption: String,
    captionColor: Color,
    primaryInk: Color,
    chipBg: Color,
    chipBorder: Color,
    showRetry: Boolean = true,
    onRetry: () -> Unit
) {
    val theme = LocalRFTheme.current
    val retryLabel = stringResource(R.string.voice_transcribe_retry)
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(VOICE_ROW_GAP.dp),
        verticalArrangement = Arrangement.spacedBy(VOICE_FOOTER_GAP.dp, Alignment.CenterVertically)
    ) {
        KitText(
            caption,
            style = kitStyle(theme.size_secondary, FontWeight.Normal, captionColor, line = TRANSCRIPT_CAPTION_LINE),
            modifier = Modifier
                .align(Alignment.CenterVertically)
                .testTag("voice-transcript-status-" + rowId)
        )
        if (showRetry) {
            Box(
                Modifier
                    .align(Alignment.CenterVertically)
                    .sizeIn(minWidth = TRANSCRIBE_RETRY_HIT_W.dp, minHeight = TRANSCRIBE_RETRY_HIT_H.dp)
                    .clickable(role = Role.Button, onClick = onRetry)
                    .semantics { contentDescription = retryLabel }
                    .testTag("voice-transcript-retry-" + rowId),
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    Modifier
                        .height(TRANSCRIBE_RETRY_HEIGHT.dp)
                        .clip(RoundedCornerShape(TRANSCRIBE_RETRY_RADIUS.dp))
                        .background(chipBg)
                        .border(BORDER_STROKE.dp, chipBorder, RoundedCornerShape(TRANSCRIBE_RETRY_RADIUS.dp))
                        .padding(horizontal = TRANSCRIBE_RETRY_PAD_H.dp),
                    contentAlignment = Alignment.Center
                ) {
                    KitText(
                        retryLabel,
                        style = kitStyle(theme.size_caption, FontWeight.SemiBold, primaryInk, line = 1.1f),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceFooterStamp(
    row: MessageItem,
    own: Boolean,
    time: String?,
    primaryInk: Color,
    metaColor: Color,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    val pending = row.delivery == LocalDelivery.QUEUED || row.delivery == LocalDelivery.SENDING ||
        (row.groupDelivery != null && row.groupDelivery.kind != GroupDeliveryKind.NOT_SENT)
    val label = when {
        row.delivery == LocalDelivery.QUEUED -> stringResource(R.string.chat_queued)
        row.delivery == LocalDelivery.SENDING -> stringResource(R.string.chat_sending)
        else -> time
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VOICE_FOOTER_GAP.dp)
    ) {
        if (!label.isNullOrBlank()) {
            KitText(
                label,
                style = kitStyle(theme.size_caption, FontWeight.Normal, metaColor, line = 1.15f)
                    .copy(fontFeatureSettings = TABULAR_FEATURE),
                maxLines = 1
            )
        }
        if (own && !row.deleted) {
            when {
                pending -> KitIcon("clock-3", RECEIPT_ICON_SIZE, metaColor)
                row.receipt == Receipt.READ -> KitIcon("check-check", RECEIPT_ICON_SIZE, primaryInk)
                row.receipt == Receipt.DELIVERED -> KitIcon("check-check", RECEIPT_ICON_SIZE, metaColor)
                row.receipt == Receipt.SENT -> KitIcon("check", RECEIPT_ICON_SIZE, metaColor)
            }
        }
    }
}

/** Interactive 64-bar vertical waveform scrubber supporting both tap-to-seek and horizontal drag-to-scrub. */
@VisibleForTesting
@Composable
fun VoiceWaveformScrubber(
    bars: List<Int>,
    progress: Float,
    playedColor: Color,
    unplayedColor: Color,
    enabled: Boolean,
    label: String,
    onScrub: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnScrub by rememberUpdatedState(onScrub)
    var widthPx by remember { mutableFloatStateOf(0f) }
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val shownFraction = sanitizeUnitProgress(dragFraction ?: progress)
    val a11yPercent = formatScrubberAccessibilityPercent(shownFraction)

    val gestureMod = if (enabled) {
        Modifier
            .pointerInput(enabled) {
                detectTapGestures { offset ->
                    if (size.width > 0) {
                        val f = sanitizeUnitProgress(offset.x / size.width.toFloat())
                        latestOnScrub(f)
                    }
                }
            }
            .pointerInput(enabled) {
                detectHorizontalDragGestures(
                    onDragStart = { start ->
                        if (size.width > 0) {
                            val f = sanitizeUnitProgress(start.x / size.width.toFloat())
                            dragFraction = f
                            latestOnScrub(f)
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        if (size.width > 0) {
                            val f = sanitizeUnitProgress(change.position.x / size.width.toFloat())
                            dragFraction = f
                            latestOnScrub(f)
                        }
                    },
                    onDragEnd = { dragFraction = null },
                    onDragCancel = { dragFraction = null }
                )
            }
    } else {
        Modifier
    }

    Canvas(
        modifier
            .onSizeChanged { widthPx = it.width.toFloat() }
            .then(gestureMod)
            .semantics {
                if (label.isNotEmpty()) contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(current = shownFraction, range = 0f..1f)
                stateDescription = a11yPercent
            }
    ) {
        if (bars.isEmpty() || size.width <= 0f || size.height <= 0f) return@Canvas
        // Rule 2.4-5: 2.5 dp bars, 2 dp gaps, fully rounded; the 64 wire bars are resampled (peak per slot) to what fits, so
        // the bars keep their width at any bubble size. Silence draws as a row of dots.
        val barWidth = WAVE_BAR_DP.dp.toPx()
        val step = barWidth + WAVE_GAP_DP.dp.toPx()
        val count = ((size.width + WAVE_GAP_DP.dp.toPx()) / step).toInt().coerceIn(1, bars.size)
        val used = count * step - WAVE_GAP_DP.dp.toPx()
        val start = (size.width - used) * HALF
        val corner = CornerRadius(barWidth * HALF, barWidth * HALF)
        for (i in 0 until count) {
            val from = (i * bars.size) / count
            val to = (((i + 1) * bars.size) / count).coerceAtLeast(from + 1).coerceAtMost(bars.size)
            var peak = 0
            for (j in from until to) peak = maxOf(peak, bars[j].coerceIn(0, 100))
            val normalized = peak / 100f
            val barH = (size.height * normalized).coerceIn(barWidth, size.height)
            val x = start + i * step
            val y = (size.height - barH) * HALF
            val barCenterFraction = (i + HALF) / count.toFloat()
            val color = if (shownFraction > 0f && barCenterFraction <= shownFraction) playedColor else unplayedColor
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, barH),
                cornerRadius = corner
            )
        }
    }
}

/**
 * Telegram-style mobile voice composer wrapper:
 * - Empty text + no staged attachments -> right-hand Microphone button (`showMic = true`) with continuous
 *   press-drag-release tracking (`Hold -> Release` to send, `< 500 ms` discard + localized hint,
 *   `SlideLeft` to cancel, `SlideUp` to lock hands-free);
 * - `RecordingLocked` / `PausedLocked` hands-free bar with Trash Delete, Pause/Resume, scrubbable
 *   Preview Play when paused, and Send (`↑`).
 */
@Composable
internal fun ChatVoiceComposerSection(
    state: ChatState,
    onAction: (ChatAction) -> Unit,
    bottomInset: WindowInsets,
    expressionOpen: Boolean,
    onToggleExpression: () -> Unit,
    onInputFocused: () -> Unit,
    onAttach: () -> Unit,
    onPausePlayback: () -> Unit,
    onMicrophonePermission: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val appLockCovered = LocalAppLockCovered.current
    val callActive by ActiveCallGuard.activeFlow.collectAsState()
    val latestOnAction by rememberUpdatedState(onAction)
    val latestOnMicPerm by rememberUpdatedState(onMicrophonePermission)
    val latestPausePlayback by rememberUpdatedState(onPausePlayback)

    var transientHintRes by remember { mutableStateOf<Int?>(null) }
    val previewPlayer = rememberVoiceNotePlayerController()

    val requestMicLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
        rememberAppLockCheckedResult { granted: Boolean ->
            if (!granted) {
                transientHintRes = R.string.chat_voice_mic_permission_needed
            }
        }
    )

    val controller = remember(context.applicationContext) {
        val engine = AndroidVoiceRecorderEngine(context.applicationContext)
        VoiceRecordingController(
            engine = engine,
            scope = scope,
            onSend = { ready ->
                previewPlayer.stopAndReset()
                latestOnAction(
                    ChatAction.SendVoiceNote(
                        path = ready.file.absolutePath,
                        fileName = ready.fileName,
                        mime = ready.mime,
                        durationMs = ready.durationMs,
                        waveform = ready.waveform
                    )
                )
            },
            onTooShort = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                transientHintRes = R.string.chat_voice_hold_hint
            },
            onPermissionRequired = {
                transientHintRes = R.string.chat_voice_mic_permission_needed
                val hostHandler = latestOnMicPerm
                if (hostHandler != null) {
                    hostHandler()
                } else {
                    requestMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onCallActive = {
                transientHintRes = R.string.chat_voice_call_active
            },
            onEngineFailed = {
                transientHintRes = R.string.chat_voice_recorder_failed
            }
        )
    }

    val recState by controller.state.collectAsState()

    DisposableEffect(controller) {
        onDispose {
            previewPlayer.release()
            controller.dispose()
        }
    }
    LaunchedEffect(state.conversationId) {
        previewPlayer.stopAndReset()
        controller.cancelHeldOrLocked()
    }
    LaunchedEffect(appLockCovered, callActive) {
        if (appLockCovered || callActive) {
            previewPlayer.pause()
            controller.onInterruption()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        previewPlayer.pause()
        controller.onInterruption()
    }
    LaunchedEffect(transientHintRes) {
        if (transientHintRes != null) {
            delay(HINT_AUTO_DISMISS_MS)
            transientHintRes = null
        }
    }

    val cancelThresholdPx = with(density) { VoiceRecordingController.SLIDE_CANCEL_THRESHOLD_DP.dp.toPx() }
    val lockThresholdPx = with(density) { VoiceRecordingController.SLIDE_LOCK_THRESHOLD_DP.dp.toPx() }

    val showMic = state.canSend &&
        !state.sending &&
        state.draft.isBlank() &&
        state.composer != ComposerMode.EDIT &&
        state.preview == null

    val micGestureModifier = Modifier.pointerInput(showMic, cancelThresholdPx, lockThresholdPx) {
        if (!showMic) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            latestPausePlayback()
            previewPlayer.stopAndReset()
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val startDecision = controller.onPressStart(
                hasMicPermission = granted,
                isCallActive = ActiveCallGuard.isActive
            )
            if (startDecision != org.ramflux.media.VoiceStartDecision.STARTED) {
                return@awaitEachGesture
            }
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            val origin = down.position
            var pointerId = down.id
            var tracking = true
            while (tracking) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == pointerId } ?: event.changes.firstOrNull()
                if (change == null || !change.pressed) {
                    controller.onPressRelease()
                    tracking = false
                } else {
                    pointerId = change.id
                    change.consume()
                    val dx = change.position.x - origin.x
                    val dy = change.position.y - origin.y
                    when (controller.onDrag(dx, dy, cancelThresholdPx, lockThresholdPx)) {
                        VoiceDragOutcome.CANCELLED -> {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            tracking = false
                        }
                        VoiceDragOutcome.LOCKED -> {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            tracking = false
                        }
                        VoiceDragOutcome.TRACKING -> Unit
                        VoiceDragOutcome.IGNORED -> tracking = false
                    }
                }
            }
        }
    }

    val theme = LocalRFTheme.current
    Column(Modifier.fillMaxWidth()) {
        transientHintRes?.let { resId ->
            KitTipBar(
                stringResource(resId),
                "info",
                Modifier.padding(horizontal = theme.gap.dp, vertical = (theme.gap * QUARTER).dp),
                tag = "voice-composer-hint"
            )
        }
        when (val active = recState) {
            is VoiceRecordingState.RecordingLocked, is VoiceRecordingState.PausedLocked -> {
                VoiceLockedComposerBar(
                    recState = active,
                    controller = controller,
                    previewPlayer = previewPlayer,
                    bottomInset = bottomInset
                )
            }
            VoiceRecordingState.Idle, is VoiceRecordingState.RecordingHeld -> {
                Box(Modifier.fillMaxWidth()) {
                    StandardChatComposer(
                        state = state,
                        onAction = onAction,
                        bottomInset = bottomInset,
                        expressionOpen = expressionOpen,
                        onToggleExpression = onToggleExpression,
                        onInputFocused = onInputFocused,
                        onAttach = onAttach,
                        showMic = showMic,
                        micModifier = micGestureModifier
                    )
                    if (active is VoiceRecordingState.RecordingHeld) {
                        VoiceHeldOverlay(
                            held = active,
                            bottomInset = bottomInset,
                            modifier = Modifier.matchParentSize()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StandardChatComposer(
    state: ChatState,
    onAction: (ChatAction) -> Unit,
    bottomInset: WindowInsets,
    expressionOpen: Boolean,
    onToggleExpression: () -> Unit,
    onInputFocused: () -> Unit,
    onAttach: () -> Unit,
    showMic: Boolean,
    modifier: Modifier = Modifier,
    micModifier: Modifier = Modifier
) {
    val target = state.actionTarget?.let { id -> state.rows.firstOrNull { it.id == id } as? MessageItem }
    val author = when (state.composer) {
        ComposerMode.SEND -> null
        ComposerMode.EDIT -> stringResource(R.string.ui_editing)
        ComposerMode.REPLY -> target?.sender?.takeIf { it.isNotBlank() }?.let {
            org.ramflux.designsystem.uiText(
                R.string.chat_replying_to,
                org.ramflux.designsystem.UiText.Untrusted(it)
            ).render()
        } ?: stringResource(R.string.ui_replying)
    }
    val replyExcerpt = if (author == null) {
        null
    } else {
        target?.content?.render()?.takeIf { it.isNotBlank() }
            ?: target?.card?.state?.fallback?.takeIf { it.isNotBlank() }
            ?: target?.attachments?.firstOrNull { it.voiceNote }?.let { stringResource(R.string.chat_voice_message) }
    }
    KitComposer(
        state.draft,
        { onAction(ChatAction.Draft(it)) },
        stringResource(if (state.isNotepad) R.string.notepad_composer_placeholder else R.string.chat_composer_placeholder),
        { onAction(ChatAction.Send) },
        onAttach,
        modifier = modifier,
        sendActive = state.canSend && !state.sending && state.draft.isNotBlank(),
        attachEnabled = state.canSend && !state.sending && state.composer == ComposerMode.SEND,
        replyAuthor = author,
        replyExcerpt = replyExcerpt,
        onCloseReply = if (state.composer == ComposerMode.SEND) null else ({ onAction(ChatAction.CancelComposer) }),
        maxLines = MAX_COMPOSER_LINES,
        enabled = !state.sending,
        sendLabel = stringResource(R.string.ui_send),
        attachLabel = stringResource(R.string.ui_attach),
        closeLabel = stringResource(R.string.ui_cancel),
        tag = "composer",
        bottomInset = bottomInset,
        onExpression = onToggleExpression,
        expressionActive = expressionOpen,
        expressionEnabled = state.canSend && !state.sending,
        expressionLabel = stringResource(if (expressionOpen) R.string.chat_expression_close else R.string.chat_expression_open),
        onInputFocused = onInputFocused,
        cursor = state.draftCursor,
        onDraftChange = if (state.mls != null) ({ text, cursor -> onAction(ChatAction.Draft(text, cursor)) }) else null,
        showMic = showMic,
        micLabel = stringResource(R.string.chat_voice_record),
        micModifier = micModifier
    )
}

@Composable
private fun VoiceHeldOverlay(held: VoiceRecordingState.RecordingHeld, bottomInset: WindowInsets, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val dark = theme.bg.luminance() < DARK_LUMINANCE_THRESHOLD
    val glassSurface = if (dark) {
        theme.surface.copy(alpha = CHROME_GLASS_DARK_ALPHA)
    } else {
        theme.surface_white.copy(alpha = CHROME_GLASS_LIGHT_ALPHA)
    }
    val pulseAlpha by rememberInfiniteTransition(label = "voice-rec-pulse").animateFloat(
        initialValue = 1f,
        targetValue = REC_DOT_MIN_ALPHA,
        animationSpec = infiniteRepeatable(tween(REC_PULSE_MS), RepeatMode.Reverse),
        label = "voice-rec-dot-alpha"
    )
    val safeLockProgress = sanitizeUnitProgress(held.lockProgress)
    val safeCancelProgress = sanitizeUnitProgress(held.cancelProgress)
    val safeDragOffsetX = if (held.dragOffsetX.isFinite()) held.dragOffsetX else 0f
    val cancelThresholdPx = with(density) { VoiceRecordingController.SLIDE_CANCEL_THRESHOLD_DP.dp.toPx() }
    val lockTravelPx = with(density) { (-safeLockProgress * LOCK_PILL_TRAVEL_DP).dp.roundToPx() }
    val baseLockY = with(density) { LOCK_PILL_BASE_OFFSET_Y.dp.roundToPx() }
    val slideOffsetPx = (safeDragOffsetX * HALF).roundToInt()
    val slideAlpha = sanitizeUnitProgress(1f - safeCancelProgress * CANCEL_FADE_SCALE)
    val liveWaveAlpha = computeLiveWaveSlideAlpha(safeCancelProgress, slideOffsetPx, cancelThresholdPx)

    Box(
        modifier
            .background(glassSurface)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .padding(COMPOSER_PAD.dp)
            .testTag("voice-composer-held"),
        contentAlignment = Alignment.BottomCenter
    ) {
        // Floating upward Lock target pill above the right-hand Microphone button
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = LOCK_PILL_END_PAD.dp)
                .offset { IntOffset(0, baseLockY + lockTravelPx) }
                .width(LOCK_PILL_WIDTH.dp)
                .height(LOCK_PILL_HEIGHT.dp)
                .clip(RoundedCornerShape(LOCK_PILL_RADIUS.dp))
                .background(theme.surface_white)
                .border(BORDER_STROKE.dp, theme.line_strong, RoundedCornerShape(LOCK_PILL_RADIUS.dp))
                .semantics { contentDescription = "" }
                .testTag("voice-composer-lock-target"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly
        ) {
            KitIcon("arrow-up", CHEVRON_ICON, theme.secondary)
            KitIcon("lock", ACTION_ICON, theme.accent)
        }

        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = COMPOSER_ROW_MIN.dp)
                .clip(RoundedCornerShape(CAPSULE_RADIUS.dp))
                .background(theme.input)
                .border(BORDER_STROKE.dp, theme.input_border, RoundedCornerShape(CAPSULE_RADIUS.dp))
                .padding(horizontal = CAPSULE_PAD_H.dp, vertical = CAPSULE_PAD_V.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
        ) {
            Box(
                Modifier
                    .size(REC_DOT_SIZE.dp)
                    .alpha(pulseAlpha)
                    .clip(CircleShape)
                    .background(theme.danger)
            )
            KitText(
                formatVoiceClock(held.elapsedMs, ceilSubSecond = false),
                style = kitStyle(theme.size_body, FontWeight.SemiBold, theme.text, line = 1.2f)
                    .copy(fontFeatureSettings = TABULAR_FEATURE),
                maxLines = 1
            )
            LiveAmplitudeStrip(
                bars = held.liveBars,
                color = theme.accent,
                slideOffsetPx = slideOffsetPx,
                modifier = Modifier
                    .weight(1f)
                    .height(LIVE_WAVE_HEIGHT.dp)
                    .clipToBounds()
                    .graphicsLayer { alpha = liveWaveAlpha }
                    .testTag("voice-composer-live-wave")
            )
            Row(
                Modifier
                    .offset { IntOffset(slideOffsetPx, 0) }
                    .alpha(slideAlpha),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(VOICE_FOOTER_GAP.dp)
            ) {
                KitIcon("chevron-left", CHEVRON_ICON, theme.secondary)
                KitMeta(stringResource(R.string.chat_voice_slide_to_cancel))
            }
            Box(
                Modifier
                    .size(SEND_CIRCLE.dp)
                    .clip(CircleShape)
                    .background(theme.danger),
                contentAlignment = Alignment.Center
            ) {
                KitIcon("mic", ACTION_ICON, theme.on_danger)
            }
        }
    }
}

@Composable
private fun VoiceLockedComposerBar(
    recState: VoiceRecordingState,
    controller: VoiceRecordingController,
    previewPlayer: VoiceNotePlayerController,
    bottomInset: WindowInsets
) {
    val theme = LocalRFTheme.current
    val haptics = LocalHapticFeedback.current
    val dark = theme.bg.luminance() < DARK_LUMINANCE_THRESHOLD
    val glassSurface = if (dark) {
        theme.surface.copy(alpha = CHROME_GLASS_DARK_ALPHA)
    } else {
        theme.surface_white.copy(alpha = CHROME_GLASS_LIGHT_ALPHA)
    }
    val paused = recState as? VoiceRecordingState.PausedLocked
    val locked = recState as? VoiceRecordingState.RecordingLocked
    val elapsedMs = paused?.elapsedMs ?: locked?.elapsedMs ?: 0L
    val previewKey = "voice-locked-preview"
    val previewPlaying = previewPlayer.isPlayingKey(previewKey)
    val previewActive = previewPlayer.isActiveKey(previewKey)
    val previewProgress = if (paused != null) previewPlayer.progressFor(previewKey, elapsedMs) else 0f

    val deleteLabel = stringResource(R.string.chat_voice_delete_recording)
    val pauseResumeLabel = stringResource(
        if (paused != null) R.string.chat_voice_resume_recording else R.string.chat_voice_pause_recording
    )
    val previewPlayLabel = stringResource(
        if (previewPlaying) R.string.chat_voice_preview_pause else R.string.chat_voice_preview_play
    )
    val scrubLabel = stringResource(R.string.chat_voice_scrub)
    val sendLabel = stringResource(R.string.ui_send)

    val pulseAlpha by rememberInfiniteTransition(label = "voice-locked-pulse").animateFloat(
        initialValue = 1f,
        targetValue = REC_DOT_MIN_ALPHA,
        animationSpec = infiniteRepeatable(tween(REC_PULSE_MS), RepeatMode.Reverse),
        label = "voice-locked-dot-alpha"
    )

    Row(
        Modifier
            .fillMaxWidth()
            .background(glassSurface)
            .border(HAIRLINE_STROKE.dp, theme.line)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .padding(COMPOSER_PAD.dp)
            .heightIn(min = COMPOSER_ROW_MIN.dp)
            .testTag("voice-composer-locked"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
    ) {
        // Delete / Discard button (Trash)
        Box(
            Modifier
                .size(ACTION_CIRCLE.dp)
                .clip(CircleShape)
                .background(theme.danger_bg)
                .clickable(
                    role = Role.Button,
                    indication = ripple(bounded = true, color = theme.danger),
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        previewPlayer.stopAndReset()
                        controller.cancelHeldOrLocked()
                    }
                )
                .semantics { contentDescription = deleteLabel }
                .testTag("voice-composer-delete"),
            contentAlignment = Alignment.Center
        ) {
            KitIcon("trash-2", ACTION_ICON, theme.danger)
        }

        // Middle capsule: live recording waveform OR paused scrubbable preview waveform
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = COMPOSER_ROW_MIN.dp)
                .clip(RoundedCornerShape(CAPSULE_RADIUS.dp))
                .background(theme.input)
                .border(BORDER_STROKE.dp, theme.input_border, RoundedCornerShape(CAPSULE_RADIUS.dp))
                .padding(horizontal = CAPSULE_PAD_H.dp, vertical = CAPSULE_PAD_V.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(VOICE_INNER_GAP.dp)
        ) {
            if (paused != null) {
                Box(
                    Modifier
                        .size(ACTION_CIRCLE.dp)
                        .clip(CircleShape)
                        .background(theme.surface)
                        .clickable(
                            role = Role.Button,
                            onClick = {
                                val file = controller.preparePreviewFile() ?: return@clickable
                                previewPlayer.toggle(
                                    key = previewKey,
                                    path = file.absolutePath,
                                    declaredMime = VoiceNoteSpec.RECORDING_MIME,
                                    fallbackDurationMs = elapsedMs
                                )
                            }
                        )
                        .semantics { contentDescription = previewPlayLabel }
                        .testTag("voice-composer-preview-play"),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon(if (previewPlaying) "pause" else "play", ACTION_ICON, theme.text)
                }
                VoiceWaveformScrubber(
                    bars = paused.waveform,
                    progress = previewProgress,
                    playedColor = theme.text,
                    unplayedColor = theme.text.copy(alpha = UNPLAYED_BAR_ALPHA),
                    enabled = true,
                    label = scrubLabel,
                    onScrub = { fraction ->
                        val file = controller.preparePreviewFile()
                        previewPlayer.seekToFraction(
                            key = previewKey,
                            fraction = fraction,
                            path = file?.absolutePath,
                            declaredMime = VoiceNoteSpec.RECORDING_MIME,
                            fallbackDurationMs = elapsedMs
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(PREVIEW_WAVE_HEIGHT.dp)
                )
            } else {
                Box(
                    Modifier
                        .size(REC_DOT_SIZE.dp)
                        .alpha(pulseAlpha)
                        .clip(CircleShape)
                        .background(theme.danger)
                )
                LiveAmplitudeStrip(
                    bars = locked?.liveBars.orEmpty(),
                    color = theme.accent,
                    modifier = Modifier
                        .weight(1f)
                        .height(PREVIEW_WAVE_HEIGHT.dp)
                )
            }
            val shownMs = if (paused != null && previewActive && (previewPlaying || previewPlayer.positionMs > 0L)) {
                previewPlayer.positionMs
            } else {
                elapsedMs
            }
            KitText(
                formatVoiceClock(shownMs, ceilSubSecond = false),
                style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, line = 1.2f)
                    .copy(fontFeatureSettings = TABULAR_FEATURE),
                maxLines = 1
            )
        }

        // Pause / Resume Recording button
        Box(
            Modifier
                .size(ACTION_CIRCLE.dp)
                .clip(CircleShape)
                .background(theme.surface)
                .border(BORDER_STROKE.dp, theme.line_strong, CircleShape)
                .clickable(
                    role = Role.Button,
                    onClick = {
                        if (paused != null) {
                            previewPlayer.stopAndReset()
                            controller.resumeLocked()
                        } else {
                            controller.pauseLocked()
                        }
                    }
                )
                .semantics { contentDescription = pauseResumeLabel }
                .testTag(if (paused != null) "voice-composer-resume" else "voice-composer-pause"),
            contentAlignment = Alignment.Center
        ) {
            KitIcon(if (paused != null) "mic" else "pause", ACTION_ICON, if (paused != null) theme.danger else theme.text)
        }

        // Send (`↑`) button
        Box(
            Modifier
                .size(SEND_CIRCLE.dp)
                .clip(CircleShape)
                .background(theme.accent)
                .clickable(
                    role = Role.Button,
                    onClick = {
                        previewPlayer.stopAndReset()
                        controller.sendLocked()
                    }
                )
                .semantics { contentDescription = sendLabel }
                .testTag("voice-composer-send"),
            contentAlignment = Alignment.Center
        ) {
            KitIcon("arrow-up", ACTION_ICON, theme.on_accent)
        }
    }
}

@Composable
private fun LiveAmplitudeStrip(bars: List<Int>, color: Color, modifier: Modifier = Modifier, slideOffsetPx: Int = 0) {
    Canvas(modifier.fillMaxHeight().clipToBounds()) {
        if (bars.isEmpty() || size.width <= 0f || size.height <= 0f) return@Canvas
        val visibleRight = computeLiveWaveClipRightPx(size.width, slideOffsetPx)
        if (visibleRight <= 0f) return@Canvas
        clipRect(left = 0f, top = 0f, right = visibleRight, bottom = size.height) {
            val count = bars.size
            val step = size.width / count.toFloat()
            val barWidth = (step * 0.58f).coerceAtLeast(1.5f)
            val corner = CornerRadius(WAVE_CORNER_DP.dp.toPx(), WAVE_CORNER_DP.dp.toPx())
            for (i in 0 until count) {
                val x = i * step + (step - barWidth) * HALF
                if (x + barWidth > visibleRight) break
                val normalized = (bars[i].coerceIn(0, 100) / 100f)
                val barH = max(barWidth, size.height * (WAVE_MIN_BAR_FRACTION + normalized * (1f - WAVE_MIN_BAR_FRACTION)))
                val y = (size.height - barH) * HALF
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, barH),
                    cornerRadius = corner
                )
            }
        }
    }
}

private const val MAX_COMPOSER_LINES = 4
