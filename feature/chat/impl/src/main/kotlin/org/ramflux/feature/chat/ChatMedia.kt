// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.kit.ALBUM_TILES
import org.ramflux.designsystem.kit.KitAlbumGrid
import org.ramflux.designsystem.kit.KitBubble
import org.ramflux.designsystem.kit.KitBubbleKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitIconButton
import org.ramflux.designsystem.kit.KitMediaBubble
import org.ramflux.designsystem.kit.KitMediaControl
import org.ramflux.designsystem.kit.KitMediaGlyph
import org.ramflux.designsystem.kit.KitMediaScrubber
import org.ramflux.designsystem.kit.KitMeta
import org.ramflux.designsystem.kit.KitPageHeader
import org.ramflux.designsystem.kit.KitRow
import org.ramflux.designsystem.kit.KitRowTrailing
import org.ramflux.designsystem.kit.KitSegmented
import org.ramflux.designsystem.kit.KitStatusGlyph
import org.ramflux.designsystem.kit.KitStickerBubble
import org.ramflux.designsystem.kit.KitTextField
import org.ramflux.designsystem.kit.KitTipBar
import org.ramflux.designsystem.kit.KitTransferRing
import org.ramflux.designsystem.kit.KitZoomableImage
import org.ramflux.designsystem.render
import org.ramflux.feature.chat.impl.R
import org.ramflux.media.MediaAnimatedImage
import org.ramflux.media.MediaMotion
import org.ramflux.media.MediaVideoSurface
import org.ramflux.media.rememberAutoplayAllowed
import org.ramflux.media.rememberLocalVideoPlayer
import org.ramflux.media.rememberMediaImage
import org.ramflux.media.rememberMediaThumbnail
import org.ramflux.media.rememberVideoDuration
import org.ramflux.media.rememberVideoPoster

/**
 * Pictures and videos of one message: one box, or an album grid from two items on; voice notes as dedicated
 * waveform bubbles; files as rows.
 */
@Composable
internal fun Attachments(
    items: List<AttachmentItem>,
    own: Boolean,
    time: String?,
    cap: Dp,
    onAction: (ChatAction) -> Unit,
    row: MessageItem? = null,
    group: Boolean = false,
    showFooterMeta: Boolean = true,
    provenance: String? = null,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val voiceNotes = items.filter { it.voiceNote }
    if (voiceNotes.isNotEmpty() && row != null) {
        voiceNotes.forEachIndexed { idx, item ->
            VoiceNoteBubble(
                row = row,
                item = item,
                own = own,
                group = group,
                time = time,
                cap = cap,
                showFooterMeta = showFooterMeta && idx == voiceNotes.lastIndex && items.size == voiceNotes.size,
                provenance = if (idx == 0) provenance else null,
                longClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onAction = onAction
            )
        }
    }
    val nonVoice = items.filter { !it.voiceNote }
    val visual = nonVoice.filter { it.kind != AttachmentKind.FILE }
    val visualProvenance = if (voiceNotes.isEmpty()) provenance else null
    if (visual.size >= 2) {
        Album(
            items = visual,
            own = own,
            time = time,
            cap = cap,
            onAction = onAction,
            provenance = visualProvenance,
            longClickLabel = longClickLabel,
            onLongClick = onLongClick
        )
    } else {
        visual.firstOrNull()?.let {
            MediaBox(
                item = it,
                own = own,
                time = time,
                cap = cap,
                onAction = onAction,
                provenance = visualProvenance,
                longClickLabel = longClickLabel,
                onLongClick = onLongClick
            )
        }
    }
    val files = nonVoice.filter { it.kind == AttachmentKind.FILE }
    val fileProvenance = if (voiceNotes.isEmpty() && visual.isEmpty()) provenance else null
    files.forEachIndexed { idx, item ->
        FileAttachment(
            item = item,
            time = time,
            cap = cap,
            onAction = onAction,
            provenance = if (idx == 0) fileProvenance else null,
            longClickLabel = longClickLabel,
            onLongClick = onLongClick
        )
    }
}

/**
 * Chromeless transparent 160x160 sticker message (STICKER-MEDIA-SPEC-01 sections 3 and 4).
 * Routes static WebP (`animated != true`) through static [rememberMediaImage] / [rememberMediaThumbnail]
 * with [ContentScale.Fit], enforces [AttachmentStatus.HIDDEN] for untrusted senders, and preserves
 * long-press actions and compact timestamp + receipt ticks underneath.
 */
@Composable
internal fun StickerMessage(
    row: MessageItem,
    own: Boolean,
    group: Boolean,
    time: String?,
    modifier: Modifier = Modifier,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onAction: (ChatAction) -> Unit
) {
    val item = row.attachments.firstOrNull() ?: return
    val target = with(LocalDensity.current) { STICKER_DECODE_EDGE.dp.roundToPx() }
    val hidden = item.status == AttachmentStatus.HIDDEN
    val fullPath = if (hidden) null else item.decodable
    val fullImage = rememberMediaImage(fullPath, target)
    val thumbImage = if (!hidden && fullImage == null && item.thumbnail != null) {
        rememberMediaThumbnail(item.key, item.thumbnail, target)
    } else {
        null
    }
    val image = fullImage ?: thumbImage
    val paused = item.status == AttachmentStatus.PAUSED
    val timeLabel = when {
        paused -> stringResource(R.string.chat_media_paused)
        else -> when (row.delivery) {
            LocalDelivery.QUEUED -> stringResource(R.string.chat_queued)
            LocalDelivery.SENDING -> stringResource(R.string.chat_sending)
            LocalDelivery.FAILED, null -> time
        }
    }
    val pending = row.delivery == LocalDelivery.QUEUED || row.delivery == LocalDelivery.SENDING ||
        (row.groupDelivery != null && row.groupDelivery.kind != GroupDeliveryKind.NOT_SENT)
    val ticks = row.receipt != null && row.delivery == null && !row.deleted
    val receiptText = row.receipt?.let {
        stringResource(
            when (it) {
                Receipt.SENT -> R.string.ui_receipt_sent
                Receipt.DELIVERED -> R.string.ui_receipt_delivered
                Receipt.READ -> R.string.ui_receipt_read
            }
        )
    }
    val transferring = item.status in TRANSFERRING
    val dimmed = item.status in DIMMED
    val canTapFetch = item.status == AttachmentStatus.HIDDEN ||
        item.status == AttachmentStatus.AVAILABLE ||
        item.status == AttachmentStatus.FAILED ||
        item.status == AttachmentStatus.PAUSED
    KitStickerBubble(
        image = image,
        own = own,
        modifier = modifier,
        sender = if (group && !own) row.sender.ifBlank { stringResource(R.string.chat_member_fallback) } else null,
        agentTag = if (group && !own && row.senderAi) stringResource(org.ramflux.core.designsystem.R.string.kit_ai_marker) else null,
        icon = if (transferring) null else statusIcon(item),
        status = if (transferring) null else statusText(item),
        time = timeLabel,
        pending = pending,
        read = row.receipt == Receipt.READ,
        sentOnly = row.receipt == Receipt.SENT,
        ticks = ticks,
        receiptLabel = receiptText,
        description = stringResource(R.string.chat_media_sticker),
        onClick = if (canTapFetch) ({ onAction(ChatAction.OpenAttachment(item.key)) }) else null,
        onLongClick = onLongClick,
        longClickLabel = longClickLabel,
        tag = "sticker-" + row.id,
        overlay = if (transferring && !item.outgoing) {
            {
                BoxWithConstraints(Modifier.matchParentSize()) {
                    TransferOverlay(item, compact = true, onAction = onAction, edge = maxWidth, height = maxHeight)
                }
            }
        } else {
            null
        },
        dimmed = dimmed
    )
}

private const val STICKER_DECODE_EDGE = 256f

/** A whole percent, floor; null while the transfer has no byte count yet. */
/** The whole percent of [progress], formatted for the locale ("45%", "٤٥٪"); null while unknown. */
@Composable
private fun percent(progress: Float?): String? {
    val whole = progress?.let { (it.coerceIn(0f, 1f) * 100).toInt() } ?: return null
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    return java.text.NumberFormat.getPercentInstance(locale).format(whole / 100.0)
}

/** A file size whose number and unit never break apart ("300\u00A0MB"). */
internal fun sizeText(context: android.content.Context, bytes: Long): String =
    android.text.format.Formatter.formatShortFileSize(context, bytes).replace(' ', '\u00A0')

@Composable
private fun statusText(item: AttachmentItem): String? {
    val percent = percent(item.progress)
    return when (item.status) {
        AttachmentStatus.HIDDEN -> stringResource(R.string.chat_media_hidden)
        // The size goes with the offer, so the person decides before a large download on mobile data.
        AttachmentStatus.AVAILABLE -> if (item.size > 0) {
            stringResource(R.string.chat_media_download_size, sizeText(LocalContext.current, item.size))
        } else {
            stringResource(R.string.chat_media_download)
        }
        AttachmentStatus.LOADING -> percent?.let { stringResource(R.string.chat_media_downloading_percent, it) }
            ?: stringResource(R.string.chat_media_loading)
        AttachmentStatus.READY -> null
        AttachmentStatus.FAILED -> item.note?.render() ?: stringResource(R.string.chat_media_failed)
        AttachmentStatus.EXPIRED -> stringResource(R.string.chat_media_expired)
        AttachmentStatus.REVOKED -> stringResource(R.string.chat_media_revoked)
        AttachmentStatus.NOT_ON_DEVICE -> stringResource(R.string.chat_media_not_on_device)
        AttachmentStatus.SENDING -> percent?.let { stringResource(R.string.chat_media_sending_percent, it) }
            ?: stringResource(R.string.chat_media_sending)
        AttachmentStatus.QUEUED -> stringResource(R.string.chat_media_queued)
        AttachmentStatus.UNSENT -> item.note?.render() ?: stringResource(R.string.chat_media_unsent)
        AttachmentStatus.PREPARING -> percent?.let { stringResource(R.string.chat_media_preparing_percent, it) }
            ?: stringResource(R.string.chat_media_preparing)
        AttachmentStatus.PAUSED -> percent?.let { stringResource(R.string.chat_media_paused_percent, it) }
            ?: stringResource(R.string.chat_media_paused)
        AttachmentStatus.CANCELLED -> stringResource(R.string.chat_media_cancelled)
        AttachmentStatus.WAITING -> stringResource(R.string.chat_media_waiting)
        AttachmentStatus.DELETING -> stringResource(R.string.chat_media_deleting)
        // The line under the bubble says it, with its actions; the bubble does not repeat it.
        AttachmentStatus.DELETE_FAILED, AttachmentStatus.STOPPED -> null
    }
}

private fun statusIcon(item: AttachmentItem): String? = when (item.status) {
    AttachmentStatus.HIDDEN -> "eye"
    AttachmentStatus.AVAILABLE, AttachmentStatus.FAILED -> if (item.kind == AttachmentKind.FILE) "download" else "image-down"
    AttachmentStatus.LOADING, AttachmentStatus.SENDING, AttachmentStatus.PREPARING, AttachmentStatus.DELETING -> "loader-circle"
    AttachmentStatus.PAUSED -> "pause"
    AttachmentStatus.QUEUED, AttachmentStatus.WAITING -> "clock-3"
    AttachmentStatus.UNSENT -> "circle-alert"
    // The failed mark beside the bubble already says it; the row keeps its own icon.
    AttachmentStatus.DELETE_FAILED, AttachmentStatus.STOPPED -> null
    AttachmentStatus.CANCELLED -> "circle-x"
    AttachmentStatus.EXPIRED -> "timer-off"
    AttachmentStatus.REVOKED -> "trash-2"
    AttachmentStatus.NOT_ON_DEVICE -> "ban"
    AttachmentStatus.READY -> null
}

/** A local send: its key names the local message, not an SDK message. */
private val AttachmentItem.outgoing: Boolean get() = messageId.startsWith("local:")

/** The decrypted or staged file may be decoded only when it is this device's own copy. */
private val AttachmentItem.decodable: String?
    get() = localPath?.takeIf { status == AttachmentStatus.READY || outgoing }

/** File-row states whose own text already says how far they are ("Sending 12%", "Paused · 45%"). */
private val SELF_DESCRIBED = setOf(AttachmentStatus.PAUSED, AttachmentStatus.SENDING, AttachmentStatus.PREPARING)

/** States that show the transfer ring over the media: preparing, sending, paused, downloading and waiting. */
private val TRANSFERRING = setOf(
    AttachmentStatus.PREPARING,
    AttachmentStatus.SENDING,
    AttachmentStatus.PAUSED,
    AttachmentStatus.LOADING,
    AttachmentStatus.WAITING
)

/** The ring's action: cancel while preparing or waiting, pause while moving, resume when paused; [label] names it. */
private data class RingAction(val glyph: String, val label: String, val action: (String) -> ChatAction)

@Composable
private fun ringAction(item: AttachmentItem, name: String): RingAction = when (item.status) {
    AttachmentStatus.PREPARING, AttachmentStatus.WAITING -> RingAction("x", cancelLabel(item, name)) { ChatAction.CancelTransfer(it) }
    AttachmentStatus.PAUSED -> RingAction(
        if (item.outgoing) "arrow-up" else "download",
        stringResource(R.string.chat_media_resume_of, name)
    ) {
        ChatAction.ResumeTransfer(it)
    }
    else -> RingAction("pause", stringResource(R.string.chat_media_pause_of, name)) { ChatAction.PauseTransfer(it) }
}

/**
 * "Cancel sending image" for an own send not issued yet, "Delete for everyone: image" for one whose request may have
 * left (the control opens that confirmation), "Cancel download of image" for a received item.
 */
@Composable
private fun cancelLabel(item: AttachmentItem, name: String) = stringResource(
    when {
        item.outgoing && item.issued -> R.string.chat_media_delete_sending_of
        item.outgoing -> R.string.chat_media_cancel_sending_of
        else -> R.string.chat_media_cancel_download_of
    },
    name
)

/** What a control names: the file name of a file, else the kind, in lower case mid-sentence in English ("image"). */
@Composable
private fun nameOf(item: AttachmentItem): String {
    if (item.kind == AttachmentKind.FILE && item.fileName.isNotEmpty()) return item.fileName
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val kind = description(item)
    return if (locale.language == "en") kind.lowercase(locale) else kind
}

/** The person's own copy of a send being deleted for everyone, or that did not go: drawn dimmed, never blank. */
private val DIMMED = setOf(AttachmentStatus.DELETING, AttachmentStatus.DELETE_FAILED, AttachmentStatus.STOPPED, AttachmentStatus.CANCELLED)

/** The glyph of a kind, for an own item whose file is gone. */
private fun kindGlyph(item: AttachmentItem) = when (item.kind) {
    AttachmentKind.VIDEO -> "video"
    AttachmentKind.FILE -> "file-text"
    else -> "images"
}

/** The size line of a download: "{done} of {total}" in plaintext bytes. */
@Composable
private fun sizeLine(item: AttachmentItem): String? {
    if (item.outgoing || item.status !in setOf(AttachmentStatus.LOADING, AttachmentStatus.PAUSED)) return null
    val fraction = item.progress ?: return null
    val context = LocalContext.current
    val done = sizeText(context, (item.size * fraction).toLong())
    val total = sizeText(context, item.size)
    return stringResource(R.string.chat_media_size_of, done, total)
}

/**
 * The ring, plus a cancel control at the top end and, for a video that can stream, a play control at the bottom start.
 * An album tile ([compact]) shows the percent only, and the corner controls only when the tile has room for them.
 */
@Composable
private fun BoxScope.TransferOverlay(
    item: AttachmentItem,
    compact: Boolean,
    onAction: (ChatAction) -> Unit,
    edge: Dp = Dp.Infinity,
    height: Dp = Dp.Infinity,
    controls: Boolean = true,
    /** A tile of an own album: the album's row pauses and cancels the send as one, so the tile only shows progress. */
    progressOnly: Boolean = false
) {
    val name = nameOf(item)
    val ring = ringAction(item, name)
    val gap = LocalRFTheme.current.gap
    val roomy = controls && (!compact || edge >= (gap * COMPACT_CONTROLS_GAPS).dp)
    // The text lines under the ring must stay clear of the time chip at the bottom, also at large text sizes.
    val scale = LocalDensity.current.fontScale
    val lines = (2 downTo 1).firstOrNull { count ->
        height == Dp.Infinity || ringHeight(count, scale, gap) / 2 <= height / 2 - chipClearance(scale, gap)
    } ?: 0
    KitTransferRing(
        item.progress,
        ring.glyph,
        ring.label,
        if (progressOnly) null else ({ onAction(ring.action(item.key)) }),
        // A small album tile keeps its ring at the top, clear of the album's time chip in the bottom corner.
        Modifier.align(if (compact && edge < (gap * COMPACT_LABEL_GAPS).dp) Alignment.TopCenter else Alignment.Center),
        label = when {
            lines < 1 -> null
            !compact -> statusText(item)
            edge >= (gap * COMPACT_LABEL_GAPS).dp -> percent(item.progress)?.let { stringResource(R.string.chat_media_percent, it) }
            else -> null
        },
        detail = if (compact || lines < 2) null else sizeLine(item),
        tag = "transfer-" + item.key,
        state = statusText(item)
    )
    if (!roomy || progressOnly) return
    if (item.status != AttachmentStatus.PREPARING && item.status != AttachmentStatus.WAITING) {
        KitMediaControl(
            "x",
            cancelLabel(item, name),
            { onAction(ChatAction.CancelTransfer(item.key)) },
            Modifier.align(Alignment.TopEnd),
            tag = "transfer-cancel-" + item.key
        )
    }
    if (item.playable && item.kind == AttachmentKind.VIDEO) {
        KitMediaControl(
            "play",
            stringResource(R.string.chat_viewer_play),
            { onAction(ChatAction.OpenAttachment(item.key)) },
            Modifier.align(Alignment.BottomStart),
            tag = "transfer-play-" + item.key
        )
    }
}

private val AttachmentItem.animated: Boolean
    get() = when {
        kind == AttachmentKind.ANIMATED -> true
        mime == "image/webp" -> if (isStickerAttachment(this)) animatedFlag == true else animatedFlag != false
        else -> false
    }

@Composable
private fun description(item: AttachmentItem) = stringResource(
    when {
        item.kind == AttachmentKind.VIDEO -> R.string.chat_media_video
        item.kind == AttachmentKind.ANIMATED -> R.string.chat_media_animated
        else -> R.string.chat_media_image
    }
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileAttachment(
    item: AttachmentItem,
    time: String?,
    cap: Dp,
    onAction: (ChatAction) -> Unit,
    provenance: String? = null,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val status = statusText(item)
    val size = sizeText(LocalContext.current, item.size)
    val transferring = item.status in TRANSFERRING
    // A refusal reason goes on its own line under the row, where it may wrap; the row keeps the size only.
    val meta = when {
        item.status == AttachmentStatus.UNSENT || item.status == AttachmentStatus.DELETE_FAILED ||
            item.status == AttachmentStatus.STOPPED -> size
        item.status == AttachmentStatus.AVAILABLE -> if (item.size > 0) {
            stringResource(R.string.chat_file_meta, size, stringResource(R.string.chat_media_download))
        } else {
            stringResource(R.string.chat_media_download)
        }
        item.status == AttachmentStatus.FAILED && item.note != null -> stringResource(
            R.string.chat_file_meta,
            size,
            stringResource(R.string.chat_media_failed)
        )
        item.status == AttachmentStatus.LOADING -> {
            // A running download says how far it is: "12% · 36 MB of 300 MB".
            val percent = percent(item.progress)
            val line = sizeLine(item)
            if (percent != null && line != null) stringResource(R.string.chat_media_percent_size, percent, line) else status
        }
        item.status in SELF_DESCRIBED -> status
        status == null -> size
        else -> stringResource(R.string.chat_file_meta, size, status)
    }
    val tapMod = if (onLongClick != null) {
        Modifier.combinedClickable(
            onClick = { onAction(ChatAction.OpenAttachment(item.key)) },
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel
        )
    } else {
        Modifier.clickable { onAction(ChatAction.OpenAttachment(item.key)) }
    }
    Column(horizontalAlignment = Alignment.End) {
        KitBubble(
            "",
            tapMod.testTag("attachment-" + item.key),
            kind = KitBubbleKind.File,
            time = time,
            provenance = provenance,
            fileName = item.fileName.ifEmpty { stringResource(R.string.chat_attach_file) },
            fileMeta = meta,
            fileIcon = statusIcon(item) ?: "file-text",
            // A known fraction is drawn as a determinate ring in the icon box, frozen while paused.
            fileProgress = item.progress?.takeIf { transferring },
            maxWidth = cap
        )
        item.note?.let { note ->
            val gap = LocalRFTheme.current.gap
            KitMeta(note.render(), Modifier.widthIn(max = cap).padding(top = (gap * .125f).dp).testTag("attachment-note-" + item.key))
        }
        if (transferring) {
            // A file row has no picture to draw over: the transfer controls sit under it.
            val name = nameOf(item)
            val ring = ringAction(item, name)
            Row {
                KitIconButton(ring.glyph, ring.label, { onAction(ring.action(item.key)) }, tag = "transfer-" + item.key)
                if (item.status != AttachmentStatus.PREPARING && item.status != AttachmentStatus.WAITING) {
                    KitIconButton(
                        "x",
                        cancelLabel(item, name),
                        { onAction(ChatAction.CancelTransfer(item.key)) },
                        tag = "transfer-cancel-" + item.key
                    )
                }
            }
        }
    }
}

/** One picture, animation or video sized from message data; videos never play in the timeline. */
@Composable
private fun MediaBox(
    item: AttachmentItem,
    own: Boolean,
    time: String?,
    cap: Dp,
    onAction: (ChatAction) -> Unit,
    provenance: String? = null,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val target = with(LocalDensity.current) { cap.roundToPx() }
    val path = item.decodable
    val video = item.kind == AttachmentKind.VIDEO
    // The declared length shows before the file is here; the file's own length afterwards when none was declared.
    val probed = if (video && item.durationMs == null) rememberVideoDuration(path) else null
    val duration = item.durationMs ?: probed
    var share by remember { mutableFloatStateOf(0f) }
    val autoplay = rememberAutoplayAllowed()
    val transferring = item.status in TRANSFERRING
    val image = when {
        path == null -> null
        video -> rememberVideoPoster(path, target)
        item.animated -> null
        else -> rememberMediaImage(path, target)
    }
    val dimmed = item.status in DIMMED
    // An own item whose staged copy is gone shows its kind and name, never a blank box.
    val lost = dimmed && path == null && item.outgoing && statusIcon(item) == null
    Column(horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
        if (!provenance.isNullOrBlank()) {
            KitMeta(
                provenance,
                Modifier.widthIn(max = cap).padding(bottom = (LocalRFTheme.current.gap * MEDIA_PROVENANCE_GAP).dp),
                tag = "bubble-provenance"
            )
        }
        KitMediaBubble(
            image,
            item.aspect,
            own,
            Modifier.onGloballyPositioned { share = visibleShare(it) },
            icon = when {
                transferring -> null
                lost -> kindGlyph(item)
                else -> statusIcon(item)
            },
            status = when {
                transferring -> null
                lost -> org.ramflux.designsystem.Bidi.sanitize(
                    item.fileName,
                    org.ramflux.designsystem.UntrustedKind.FileName
                ).ifEmpty { description(item) }
                else -> statusText(item)
            },
            time = time,
            badge = duration?.let(::mediaClock),
            description = description(item),
            maxWidth = cap,
            onClick = { onAction(ChatAction.OpenAttachment(item.key)) },
            onLongClick = onLongClick,
            longClickLabel = longClickLabel,
            tag = "attachment-" + item.key,
            glyph = if (video) "play" else null,
            content = if (path != null && item.animated && !video) {
                // A dimmed own animation holds its first frame.
                {
                    MediaAnimatedImage(
                        path,
                        item.key,
                        target,
                        !dimmed && autoplay && share >= MediaMotion.VISIBLE_SHARE,
                        Modifier.fillMaxSize()
                    )
                }
            } else {
                null
            },
            overlay = if (transferring) {
                {
                    BoxWithConstraints(Modifier.matchParentSize()) {
                        TransferOverlay(item, compact = false, onAction = onAction, height = maxHeight)
                    }
                }
            } else {
                null
            },
            dimmed = dimmed
        )
    }
}

private const val MEDIA_PROVENANCE_GAP = 0.125f

@Composable
private fun Album(
    items: List<AttachmentItem>,
    own: Boolean,
    time: String?,
    cap: Dp,
    onAction: (ChatAction) -> Unit,
    provenance: String? = null,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val label = pluralStringResource(R.plurals.chat_media_album, items.size, items.size)
    val extra = items.size - ALBUM_TILES
    var share by remember { mutableFloatStateOf(0f) }
    val autoplay = rememberAutoplayAllowed()
    val edge = cap / 2
    // Every album in transfer has one status row under the grid, sent or received, at every width. A send moves as a
    // whole, so its tiles only show progress; a received tile keeps its own controls where its real size has room.
    val outgoing = items.first().outgoing
    val moving = items.filter { it.status in TRANSFERRING }
    val deleting = items.any { it.status == AttachmentStatus.DELETING }
    Column(horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
        if (!provenance.isNullOrBlank()) {
            KitMeta(
                provenance,
                Modifier.widthIn(max = cap).padding(bottom = (LocalRFTheme.current.gap * MEDIA_PROVENANCE_GAP).dp),
                tag = "bubble-provenance"
            )
        }
        KitAlbumGrid(
            items.size,
            own,
            Modifier.semantics { contentDescription = label }.onGloballyPositioned { share = visibleShare(it) },
            maxWidth = cap,
            more = if (extra > 0) stringResource(R.string.chat_media_more, extra) else null,
            time = time,
            tag = "album-" + items.first().messageId
        ) { index, modifier ->
            val item = items[index]
            AlbumTile(
                item,
                modifier,
                edge,
                autoplay && share >= MediaMotion.VISIBLE_SHARE,
                onAction,
                progressOnly = outgoing,
                longClickLabel = longClickLabel,
                onLongClick = onLongClick
            )
        }
        if (moving.isNotEmpty()) AlbumStatus(moving, outgoing, cap, onAction)
        // A delete for everyone of an album says so once, in the album's row, with no controls.
        if (deleting && moving.isEmpty()) {
            KitMeta(
                stringResource(R.string.chat_media_deleting),
                Modifier.widthIn(
                    max = cap
                ).padding(vertical = (LocalRFTheme.current.gap * .25f).dp).testTag("album-status-" + items.first().messageId)
            )
        }
    }
}

/**
 * The status row of an album in transfer: "Sending 60%", "Paused · 45%" or "Downloading 40%" for the album as a whole,
 * with Pause or Resume and Cancel. A send pauses and cancels as one; downloads act on every moving tile.
 */
@Composable
private fun AlbumStatus(moving: List<AttachmentItem>, outgoing: Boolean, cap: Dp, onAction: (ChatAction) -> Unit) {
    val paused = moving.all { it.status == AttachmentStatus.PAUSED }
    val fractions = moving.map { it.progress }
    val fraction = if (fractions.any { it == null }) null else fractions.filterNotNull().average().toFloat()
    // The album's own state: paused only when every moving tile is; otherwise the furthest-back running state.
    val status = when {
        paused -> AttachmentStatus.PAUSED
        else -> listOf(AttachmentStatus.PREPARING, AttachmentStatus.SENDING, AttachmentStatus.LOADING, AttachmentStatus.WAITING)
            .firstOrNull { wanted -> moving.any { it.status == wanted } } ?: moving.first().status
    }
    val lead = moving.first().copy(status = status, progress = fraction)
    val targets = if (outgoing) listOf(moving.first()) else moving
    val name = stringResource(R.string.chat_media_the_album)
    val ring = ringAction(lead, name)
    Row(
        Modifier.widthIn(max = cap).testTag("album-status-" + lead.messageId),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KitMeta(statusText(lead).orEmpty(), Modifier.weight(1f, fill = false))
        KitIconButton(ring.glyph, ring.label, {
            targets.forEach { onAction(ring.action(it.key)) }
        }, tag = "album-transfer-" + lead.messageId)
        if (lead.status != AttachmentStatus.PREPARING && lead.status != AttachmentStatus.WAITING) {
            KitIconButton(
                "x",
                cancelLabel(lead, name),
                { targets.forEach { onAction(ChatAction.CancelTransfer(it.key)) } },
                tag = "album-cancel-" + lead.messageId
            )
        }
    }
}

/** States of an album tile that can no longer be opened; the tile names them in words where it has room. */
private val TERMINAL = setOf(AttachmentStatus.EXPIRED, AttachmentStatus.REVOKED, AttachmentStatus.NOT_ON_DEVICE, AttachmentStatus.FAILED)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumTile(
    item: AttachmentItem,
    modifier: Modifier,
    edge: Dp,
    play: Boolean,
    onAction: (ChatAction) -> Unit,
    progressOnly: Boolean = false,
    longClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val theme = LocalRFTheme.current
    val target = with(LocalDensity.current) { edge.roundToPx() }
    val path = item.decodable
    val video = item.kind == AttachmentKind.VIDEO
    val kind = description(item)
    val state = if (item.status in TERMINAL) statusText(item) else null
    val label = state?.let { stringResource(R.string.chat_media_tile_state, kind, it) } ?: kind
    val cancelLabel = cancelLabel(item, kind)
    val transferring = item.status in TRANSFERRING
    val tapMod = if (onLongClick != null) {
        Modifier.combinedClickable(
            onClick = { onAction(ChatAction.OpenAttachment(item.key)) },
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel
        )
    } else {
        Modifier.clickable { onAction(ChatAction.OpenAttachment(item.key)) }
    }
    Box(
        modifier
            .then(tapMod)
            .semantics {
                contentDescription = label
                // Cancel of one tile stays reachable with TalkBack when the tile has no room for its own control.
                if (transferring && item.status != AttachmentStatus.PREPARING && item.status != AttachmentStatus.WAITING) {
                    customActions = listOf(
                        androidx.compose.ui.semantics.CustomAccessibilityAction(cancelLabel) {
                            onAction(ChatAction.CancelTransfer(item.key))
                            true
                        }
                    )
                }
            }
            .testTag("attachment-" + item.key),
        contentAlignment = Alignment.Center
    ) {
        when {
            path == null -> if (!transferring) {
                // An own tile whose staged copy is gone shows its kind, never a blank square.
                (statusIcon(item) ?: kindGlyph(item).takeIf { item.outgoing && item.status in DIMMED })?.let { glyph ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy((theme.gap * .25f).dp)
                    ) {
                        KitStatusGlyph(glyph)
                        // Words under the glyph when the tile is large enough for them at the current text size, so they
                        // never run into the album's time chip; TalkBack always hears them.
                        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                        if (state != null && edge >= (theme.gap * COMPACT_LABEL_GAPS * scale).dp) {
                            KitMeta(state, Modifier.padding(horizontal = (theme.gap * .5f).dp), centered = true)
                        }
                    }
                }
            }
            item.animated && !video -> MediaAnimatedImage(path, item.key, target, play && item.status !in DIMMED, Modifier.fillMaxSize())
            else -> {
                val image = if (video) rememberVideoPoster(path, target) else rememberMediaImage(path, target)
                image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (video && !transferring && item.status !in DIMMED) KitMediaGlyph("play")
            }
        }
        // The person's own copy of an album being deleted, or that did not go: dimmed; the album's row says what happens.
        if (path != null && item.status in DIMMED) Box(Modifier.matchParentSize().background(MEDIA_DIM))
        if (path == null && item.status == AttachmentStatus.LOADING) {
            Box(Modifier.matchParentSize().background(theme.scrim))
        }
        if (transferring) {
            BoxWithConstraints(Modifier.matchParentSize()) {
                TransferOverlay(
                    item,
                    compact = true,
                    onAction = onAction,
                    edge = minOf(maxWidth, maxHeight),
                    height = maxHeight,
                    progressOnly = progressOnly
                )
            }
        }
    }
}

/** The share of a laid-out bubble that is inside the window, after every clipping parent. */
private fun visibleShare(coordinates: androidx.compose.ui.layout.LayoutCoordinates): Float {
    val height = coordinates.size.height
    return if (height <= 0) 0f else coordinates.boundsInWindow().height / height
}

/** The ring disc plus [lines] caption lines at text [scale], in units of the theme [gap]. */
private fun ringHeight(lines: Int, scale: Float, gap: Float): Dp = (gap * (RING_GAPS + lines * scale)).dp

/** Room kept below the centre for the time chip in the bottom corner. */
private fun chipClearance(scale: Float, gap: Float): Dp = (gap * (scale + 1)).dp

/** Album tiles from this many gaps on show the percent under the ring, and the corner controls from the larger size. */
private const val COMPACT_LABEL_GAPS = 7f
private const val COMPACT_CONTROLS_GAPS = 9.25f
private const val RING_GAPS = 3.25f

/** Media time is not text: Western digits, left to right, minutes and seconds (design 8). */
fun mediaClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return buildString {
        if (hours > 0) {
            append(hours)
            append(':')
            append(minutes.toString().padStart(2, '0'))
        } else {
            append(minutes)
        }
        append(':')
        append(seconds.toString().padStart(2, '0'))
    }
}

/**
 * Full-screen picture, animation or video. Pictures zoom; animations loop with a pause control; videos
 * wait for play, with sound on and a mute control. Save, forward and share go through the system; the
 * window keeps its secure flag.
 */
@Composable
internal fun BoxScope.Viewer(
    item: AttachmentItem,
    position: ViewerPosition?,
    bottomInset: WindowInsets,
    onAction: (ChatAction) -> Unit,
    stream: org.ramflux.data.ImportReader? = null
) {
    // The viewer is dark in both themes, as media viewers are on Android, so a picture never sits on white.
    androidx.compose.runtime.CompositionLocalProvider(LocalRFTheme provides org.ramflux.generated.RFDesign.dark) {
        ViewerContent(item, position, bottomInset, onAction, stream)
    }
}

@Composable
private fun BoxScope.ViewerContent(
    item: AttachmentItem,
    position: ViewerPosition?,
    bottomInset: WindowInsets,
    onAction: (ChatAction) -> Unit,
    stream: org.ramflux.data.ImportReader?
) {
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.CloseViewer) }
    var dragOffsetY by remember(item.key) { mutableFloatStateOf(0f) }
    var dragging by remember(item.key) { mutableStateOf(false) }
    var imageZoomed by remember(item.key) { mutableStateOf(false) }
    val dismissThresholdPx = with(LocalDensity.current) { VIEWER_DISMISS_DRAG.dp.toPx() }
    val dismissFadeRangePx = with(LocalDensity.current) { VIEWER_DISMISS_FADE_RANGE.dp.toPx() }
    val animatedOffsetY by animateFloatAsState(
        targetValue = if (dragging) dragOffsetY else 0f,
        label = "viewer-dismiss-offset"
    )
    val effectiveOffsetY = if (dragging) dragOffsetY else animatedOffsetY
    val bgAlpha = (1f - (effectiveOffsetY / dismissFadeRangePx).coerceIn(0f, VIEWER_DISMISS_MAX_FADE))
    val swipeDismissModifier = Modifier.pointerInput(item.key, imageZoomed) {
        if (imageZoomed) return@pointerInput
        detectVerticalDragGestures(
            onDragStart = { dragging = true },
            onDragCancel = {
                dragging = false
                dragOffsetY = 0f
            },
            onDragEnd = {
                val shouldClose = dragOffsetY >= dismissThresholdPx
                dragging = false
                dragOffsetY = 0f
                if (shouldClose) onAction(ChatAction.CloseViewer)
            },
            onVerticalDrag = { _, dragAmount ->
                dragOffsetY = (dragOffsetY + dragAmount).coerceAtLeast(0f)
            }
        )
    }
    BoxWithConstraints(Modifier.matchParentSize().background(theme.bg.copy(alpha = bgAlpha)).testTag("media-viewer")) {
        val target = with(LocalDensity.current) { (maxOf(maxWidth, maxHeight) * 2).roundToPx() }
        val path = item.localPath
        // Where a stream stopped, so the finished file continues from there when the download completes.
        val resumeAt = remember(item.key) { longArrayOf(0L) }
        val mediaModifier = Modifier
            .fillMaxSize()
            .then(swipeDismissModifier)
            .graphicsLayer { translationY = effectiveOffsetY }
        when {
            stream != null && item.kind == AttachmentKind.VIDEO -> StreamPane(
                item.key,
                stream,
                resumeAt,
                bottomInset,
                mediaModifier
            )
            path == null -> Unit
            item.kind == AttachmentKind.VIDEO -> VideoPane(path, item.mime, resumeAt, bottomInset, mediaModifier) {
                onAction(ChatAction.OpenElsewhere(item.key))
            }
            item.animated -> {
                var paused by remember(item.key) { mutableStateOf(false) }
                MediaAnimatedImage(path, "viewer:" + item.key, target, !paused, mediaModifier)
                KitIconButton(
                    if (paused) "play" else "pause",
                    stringResource(if (paused) R.string.chat_viewer_play else R.string.chat_viewer_pause),
                    { paused = !paused },
                    Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
                        .padding(theme.gap.dp),
                    tag = "viewer-pause"
                )
            }
            else -> rememberMediaImage(path, target)?.let {
                KitZoomableImage(it, description(item), mediaModifier, onZoomChanged = { zoomed -> imageZoomed = zoomed })
            }
        }
        Row(
            Modifier.align(Alignment.TopEnd).padding(theme.gap.dp),
            horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)
        ) {
            // Save, forward and share need the finished file; a stream offers only close.
            if (item.status == AttachmentStatus.READY) MediaActions(item, onAction)
            KitIconButton("x", stringResource(R.string.chat_media_close), { onAction(ChatAction.CloseViewer) }, tag = "viewer-close")
        }
        position?.let {
            Row(
                Modifier.align(Alignment.TopStart).padding(theme.gap.dp),
                horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KitIconButton("chevron-left", stringResource(R.string.chat_viewer_previous), { onAction(ChatAction.ViewerStep(-1)) })
                KitMeta(stringResource(R.string.chat_viewer_position, it.index, it.count))
                KitIconButton("chevron-right", stringResource(R.string.chat_viewer_next), { onAction(ChatAction.ViewerStep(1)) })
            }
        }
    }
}

@Composable
private fun MediaActions(item: AttachmentItem, onAction: (ChatAction) -> Unit) {
    KitIconButton("download", stringResource(R.string.chat_media_save), { onAction(ChatAction.SaveAttachment(item.key)) })
    KitIconButton(
        "forward",
        stringResource(R.string.chat_action_forward),
        { onAction(ChatAction.Forward(item.messageId, item.index)) }
    )
    KitIconButton("share-2", stringResource(R.string.chat_media_share), { onAction(ChatAction.ShareAttachment(item.key)) })
}

@Composable
private fun VideoPane(
    path: String,
    mime: String,
    resumeAt: LongArray,
    bottomInset: WindowInsets,
    modifier: Modifier,
    openElsewhere: () -> Unit
) {
    val player = rememberLocalVideoPlayer(path, autoPlay = true, declaredMime = mime)
    LaunchedEffect(player, player.durationMs) {
        if (resumeAt[0] > 0 && player.durationMs > 0) {
            player.seekTo(resumeAt[0])
            resumeAt[0] = 0
            player.play()
        }
    }
    PlayerPane(player, bottomInset, modifier, openElsewhere)
}

/** Plays a video while it downloads; seeking past the verified part buffers until it arrives. */
@Composable
private fun StreamPane(
    key: String,
    stream: org.ramflux.data.ImportReader,
    resumeAt: LongArray,
    bottomInset: WindowInsets,
    modifier: Modifier
) {
    val player = org.ramflux.media.rememberRangeVideoPlayer(key, stream)
    LaunchedEffect(player, player.positionMs) { resumeAt[0] = player.positionMs }
    PlayerPane(player, bottomInset, modifier)
}

@Composable
private fun PlayerPane(
    player: org.ramflux.media.LocalVideoPlayer,
    bottomInset: WindowInsets,
    modifier: Modifier,
    openElsewhere: (() -> Unit)? = null
) {
    val theme = LocalRFTheme.current
    // Nothing plays behind the lock cover: leaving the foreground stops the player; the person starts it again.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { player.pause() }
    Box(modifier) {
        if (player.failed) {
            // The way on when this device cannot play it: another app may.
            Column(
                Modifier.align(Alignment.Center).padding(theme.gap.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp)
            ) {
                KitTipBar(stringResource(R.string.chat_viewer_video_failed), "circle-alert", Modifier.testTag("viewer-error"))
                openElsewhere?.let {
                    org.ramflux.designsystem.kit.KitButton(
                        stringResource(R.string.chat_media_open_elsewhere),
                        it,
                        kind = org.ramflux.designsystem.kit.KitButtonKind.Secondary,
                        tag = "viewer-open-elsewhere"
                    )
                }
            }
            return@Box
        }
        MediaVideoSurface(player, Modifier.fillMaxSize().testTag("viewer-video"))
        // Before the first ready frame the length is unknown: the viewer says it is loading and the scrubber waits.
        val loading = !player.ready && player.durationMs <= 0
        if (player.buffering || loading) {
            KitTipBar(
                stringResource(R.string.chat_viewer_buffering),
                "loader-circle",
                Modifier.align(Alignment.Center).testTag("viewer-buffering")
            )
        }
        // Media time and the scrubber run left to right with Western digits, also in right-to-left layouts (design 8).
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
                    .padding(theme.gap.dp)
            ) {
                val duration = player.durationMs
                KitMediaScrubber(
                    if (duration > 0) player.positionMs.toFloat() / duration else 0f,
                    player.buffered,
                    { fraction -> if (!loading) player.seekTo((fraction * duration).toLong()) },
                    stringResource(R.string.chat_viewer_scrubber),
                    Modifier.fillMaxWidth(),
                    tag = "viewer-scrubber"
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * .5f).dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KitIconButton(
                        if (player.playing) "pause" else "play",
                        stringResource(if (player.playing) R.string.chat_viewer_pause else R.string.chat_viewer_play),
                        player::toggle,
                        tag = "viewer-play"
                    )
                    val elapsed = mediaClock(player.positionMs)
                    KitMeta(stringResource(R.string.chat_viewer_time, elapsed, mediaClock(duration)), Modifier.weight(1f))
                    KitIconButton(
                        if (player.muted) "volume-x" else "volume-2",
                        stringResource(if (player.muted) R.string.chat_viewer_unmute else R.string.chat_viewer_mute),
                        player::toggleMute,
                        tag = "viewer-mute"
                    )
                }
            }
        }
    }
}

/**
 * The conversation gallery (board B29 to be drawn): pictures and videos in a lazy grid, files in a lazy
 * list, both keyed by attachment; the next history pages load near the end of the window.
 */
@Composable
internal fun BoxScope.Gallery(sheet: GallerySheet, bottomInset: WindowInsets, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.CloseGallery) }
    val more = { if (sheet.hasMore && !sheet.loading) onAction(ChatAction.GalleryMore) }
    Column(
        Modifier
            .matchParentSize()
            .background(theme.bg)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .testTag("gallery")
    ) {
        KitPageHeader(stringResource(R.string.gallery_title), onBack = { onAction(ChatAction.CloseGallery) }, tag = "gallery-header")
        KitSegmented(
            listOf(stringResource(R.string.gallery_media), stringResource(R.string.gallery_files)),
            sheet.tab.ordinal,
            { onAction(ChatAction.GalleryTab(GalleryTab.entries[it])) },
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            tag = "gallery-tabs"
        )
        sheet.problem?.let { KitTipBar(it.render(), "circle-alert", Modifier.padding(theme.gap.dp)) }
        when {
            sheet.items.isEmpty() && sheet.loading ->
                KitMeta(stringResource(R.string.gallery_loading), Modifier.fillMaxWidth().padding(theme.gap.dp), centered = true)
            sheet.items.isEmpty() -> KitEmpty("images", stringResource(R.string.gallery_empty), "")
            sheet.tab == GalleryTab.MEDIA -> {
                val grid = rememberLazyGridState()
                val nearEnd by remember {
                    derivedStateOf { nearEnd(grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index, grid.layoutInfo.totalItemsCount) }
                }
                LaunchedEffect(nearEnd, sheet.items.size) { if (nearEnd) more() }
                LazyVerticalGrid(
                    GridCells.Adaptive((theme.gap * 6).dp),
                    Modifier.weight(1f).fillMaxWidth().testTag("gallery-grid"),
                    state = grid
                ) {
                    items(sheet.items, key = { it.key }, contentType = { it.kind }) { item ->
                        GalleryTile(item, onAction)
                    }
                }
            }
            else -> {
                val list = rememberLazyListState()
                val nearEnd by remember {
                    derivedStateOf { nearEnd(list.layoutInfo.visibleItemsInfo.lastOrNull()?.index, list.layoutInfo.totalItemsCount) }
                }
                LaunchedEffect(nearEnd, sheet.items.size) { if (nearEnd) more() }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("gallery-files"), state = list) {
                    items(sheet.items, key = { it.key }, contentType = { it.kind }) { item ->
                        val status = statusText(item)
                        val size = sizeText(LocalContext.current, item.size)
                        val value = when {
                            item.status == AttachmentStatus.AVAILABLE -> if (item.size > 0) {
                                stringResource(R.string.chat_file_meta, size, stringResource(R.string.chat_media_download))
                            } else {
                                stringResource(R.string.chat_media_download)
                            }
                            status == null -> size
                            else -> stringResource(R.string.chat_file_meta, size, status)
                        }
                        KitRow(
                            item.fileName.ifEmpty { stringResource(R.string.chat_attach_file) },
                            { onAction(ChatAction.OpenAttachment(item.key)) },
                            value = value,
                            trailing = KitRowTrailing.None,
                            peer = true,
                            testTag = "gallery-" + item.key
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryTile(item: AttachmentItem, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    BoxWithConstraints(Modifier.aspectRatio(1f).padding((theme.gap * .125f).dp).background(theme.surface)) {
        AlbumTile(item, Modifier.fillMaxSize(), maxWidth, play = false, onAction = onAction)
    }
}

private const val GALLERY_PREFETCH = 12

private fun nearEnd(last: Int?, total: Int) = (last ?: 0) >= total - GALLERY_PREFETCH

/**
 * The send preview of picked photos and videos (board B28 to be drawn): staging progress from this
 * device's own work, then the items in album order with move-earlier and remove, a caption and send.
 */
@Composable
internal fun BoxScope.SendPreviewSheet(preview: SendPreview, bottomInset: WindowInsets, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    BackHandler { onAction(ChatAction.PreviewCancel) }
    Column(
        Modifier
            .matchParentSize()
            .background(theme.bg)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .testTag("send-preview")
    ) {
        KitPageHeader(
            stringResource(R.string.chat_preview_title),
            actionLabel = stringResource(R.string.chat_preview_cancel),
            onAction = { onAction(ChatAction.PreviewCancel) },
            tag = "preview-header"
        )
        preview.problem?.let { KitTipBar(it.render(), "circle-alert", Modifier.padding(theme.gap.dp)) }
        if (preview.preparing) {
            val percent = ((preview.progress ?: 0f) * 100).toInt().coerceIn(0, 100)
            KitMeta(
                stringResource(R.string.chat_preview_preparing, percent),
                Modifier.fillMaxWidth().padding(theme.gap.dp),
                centered = true
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            itemsIndexed(preview.items, key = { _, item -> item.path }, contentType = { _, item -> item.kind }) { index, item ->
                PreviewRow(item, index, !preview.preparing, onAction)
            }
        }
        KitTextField(
            preview.caption,
            { onAction(ChatAction.PreviewCaption(it)) },
            "",
            Modifier.padding(horizontal = theme.gap.dp),
            placeholder = stringResource(R.string.chat_preview_caption),
            enabled = !preview.preparing,
            tag = "preview-caption"
        )
        KitButton(
            stringResource(R.string.chat_preview_send),
            { onAction(ChatAction.PreviewSend) },
            Modifier.fillMaxWidth().padding(theme.gap.dp),
            enabled = !preview.preparing && preview.items.isNotEmpty(),
            tag = "preview-send"
        )
    }
}

@Composable
private fun PreviewRow(item: PreviewItem, index: Int, editable: Boolean, onAction: (ChatAction) -> Unit) {
    val theme = LocalRFTheme.current
    val thumb = (theme.gap * 4).dp
    val target = with(LocalDensity.current) { thumb.roundToPx() }
    val image = if (item.kind == AttachmentKind.VIDEO) rememberVideoPoster(item.path, target) else rememberMediaImage(item.path, target)
    val size = sizeText(LocalContext.current, item.size)
    KitRow(
        size,
        {},
        Modifier.testTag("preview-item-$index"),
        trailing = KitRowTrailing.None,
        enabled = editable,
        leading = {
            Box(Modifier.size(thumb).background(theme.surface), contentAlignment = Alignment.Center) {
                image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (item.kind == AttachmentKind.VIDEO) KitMediaGlyph("play")
            }
        },
        trailingContent = {
            Row {
                if (index > 0) {
                    KitIconButton("arrow-up", stringResource(R.string.chat_preview_move), { onAction(ChatAction.PreviewMove(index)) })
                }
                KitIconButton("x", stringResource(R.string.chat_preview_remove), { onAction(ChatAction.PreviewRemove(index)) })
            }
        }
    )
}

/** The media scrim over an own picture that is being deleted or did not go (60 % black, as the kit's media scrim). */
private val MEDIA_DIM = androidx.compose.ui.graphics.Color.Black.copy(alpha = .6f)
private const val VIEWER_DISMISS_DRAG = 120f
private const val VIEWER_DISMISS_FADE_RANGE = 320f
private const val VIEWER_DISMISS_MAX_FADE = 0.7f
