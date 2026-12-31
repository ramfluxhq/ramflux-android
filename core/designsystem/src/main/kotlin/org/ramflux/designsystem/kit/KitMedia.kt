// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.initialFocus
import org.ramflux.designsystem.requestInitialFocus

/**
 * An image, animated image or video bubble. The box size comes only from [aspect] (message data, clamped
 * to 0.5-2.0) and the width cap, so the row never changes height when the download completes. Without
 * [image] the box shows [icon] and [status] (download, progress, expired, removed, hidden).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KitMediaBubble(
    image: ImageBitmap?,
    aspect: Float,
    own: Boolean,
    modifier: Modifier = Modifier,
    icon: String? = null,
    status: String? = null,
    time: String? = null,
    badge: String? = null,
    description: String? = null,
    maxWidth: Dp? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    tag: String? = null,
    glyph: String? = null,
    content: (@Composable () -> Unit)? = null,
    /** Transfer controls drawn over the picture (progress ring, pause, cancel); they never change the box size. */
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    /**
     * The picture is the person's own copy of a send that is being deleted, or did not go: drawn under the media scrim,
     * with [icon] and [status] (when given) over it in the scrim's tone.
     */
    dimmed: Boolean = false
) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_bubble)
    val ratio = aspect.coerceIn(MIN_RATIO, MAX_RATIO)
    BoxWithConstraints(modifier) {
        val cap = maxWidth ?: kitBubbleCap(this.maxWidth)
        val clickMod = when {
            onLongClick != null -> Modifier.combinedClickable(
                role = Role.Button,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = { onClick?.invoke() }
            )
            onClick != null -> Modifier.clickable(role = Role.Button, onClick = onClick)
            else -> Modifier
        }
        Box(
            Modifier
                .width(cap)
                .aspectRatio(ratio)
                .clip(shape)
                .background(if (own) theme.outgoing else theme.incoming)
                .then(clickMod)
                .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
                .kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            if (content != null) {
                content()
            } else if (image != null) {
                Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                val tone = if (own) theme.outgoing_meta else theme.secondary
                Column(
                    // The status keeps the bubble's side inset, and its wrapped lines stay centred.
                    Modifier.padding(horizontal = dp(RfMetrics.bubblePadH)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))
                ) {
                    if (icon != null) KitIcon(icon, RfMetrics.fileGlyph, tone)
                    if (!status.isNullOrEmpty()) {
                        KitText(
                            status,
                            style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, tone, RfMetrics.lineTitle)
                                .copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        )
                    }
                }
            }
            val drawn = image != null || content != null
            if (dimmed && drawn) {
                Box(Modifier.matchParentSize().background(MediaScrim))
                if (icon != null || !status.isNullOrEmpty()) {
                    Column(
                        Modifier.padding(horizontal = dp(RfMetrics.bubblePadH)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))
                    ) {
                        if (icon != null) KitIcon(icon, RfMetrics.fileGlyph, theme.onScrim)
                        if (!status.isNullOrEmpty()) {
                            KitText(
                                status,
                                style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.onScrim, RfMetrics.lineTitle)
                                    .copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            )
                        }
                    }
                }
            }
            if (glyph != null && drawn && overlay == null && !dimmed) KitMediaGlyph(glyph)
            overlay?.invoke(this)
            if (!badge.isNullOrEmpty() || !time.isNullOrEmpty()) {
                Row(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(dp(RfMetrics.bubblePadV))
                        .background(MediaScrim, shapeOf(theme.radius_chip))
                        .padding(horizontal = dp(RfMetrics.chipPadH)),
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOfNotNull(badge, time).forEach {
                        KitText(
                            it,
                            style = kitStyle(
                                theme.size_mobile_caption,
                                FontWeight.Normal,
                                theme.onScrim,
                                RfMetrics.lineTitle,
                                RfFonts.latin
                            )
                        )
                    }
                }
            }
        }
    }
}

/**
 * Chromeless transparent 160x160 sticker visual (STICKER-MEDIA-SPEC-01 section 4): no bubble box and no
 * rounded clipping card around ready stickers, [ContentScale.Fit] preserving full alpha transparency, with a
 * compact subtle timestamp and receipt ticks pill aligned cleanly underneath.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KitStickerBubble(
    image: ImageBitmap?,
    own: Boolean,
    modifier: Modifier = Modifier,
    sender: String? = null,
    agentTag: String? = null,
    icon: String? = null,
    status: String? = null,
    time: String? = null,
    pending: Boolean = false,
    read: Boolean = false,
    sentOnly: Boolean = false,
    ticks: Boolean = false,
    receiptLabel: String? = null,
    description: String? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    tag: String? = null,
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    dimmed: Boolean = false
) {
    val theme = LocalRFTheme.current
    val align = if (own) Alignment.End else Alignment.Start
    Column(
        modifier,
        horizontalAlignment = align,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
    ) {
        if (!own && (!sender.isNullOrEmpty() || !agentTag.isNullOrEmpty())) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!sender.isNullOrEmpty()) {
                    KitText(
                        untrustedDisplay(sender, org.ramflux.designsystem.UntrustedKind.Name),
                        Modifier.weight(1f, fill = false),
                        style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, RfMetrics.lineSecondary),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                if (!agentTag.isNullOrEmpty()) {
                    Box(
                        Modifier
                            .heightIn(min = dp(RfMetrics.agentTag))
                            .background(theme.surface_white, shapeOf(theme.radius_chip))
                            .padding(horizontal = dp(RfMetrics.chipPadH)),
                        contentAlignment = Alignment.Center
                    ) {
                        KitText(
                            agentTag,
                            style = kitStyle(
                                theme.size_mobile_caption,
                                FontWeight.SemiBold,
                                theme.secondary,
                                RfMetrics.lineTitle,
                                RfFonts.latin
                            )
                        )
                    }
                }
            }
        }
        val interaction = if (onClick != null || onLongClick != null) {
            Modifier.combinedClickable(
                role = Role.Button,
                onClickLabel = description,
                onLongClickLabel = longClickLabel,
                onLongClick = onLongClick,
                onClick = { onClick?.invoke() }
            )
        } else {
            Modifier
        }
        Box(
            Modifier
                .size(dp(RfMetrics.stickerSize))
                .background(Color.Transparent)
                .then(interaction)
                .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
                .kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            if (image != null) {
                Image(
                    image,
                    null,
                    Modifier.fillMaxSize().alpha(if (dimmed) RfMetrics.disabledAlpha else 1f),
                    contentScale = ContentScale.Fit
                )
            } else {
                val shape = shapeOf(theme.radius_bubble)
                Column(
                    Modifier
                        .fillMaxSize()
                        .clip(shape)
                        .background(theme.surface.copy(alpha = RfMetrics.stickerPlaceholderAlpha))
                        .border(dp(RfMetrics.stroke), theme.line, shape)
                        .padding(horizontal = dp(RfMetrics.bubblePadH)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap), Alignment.CenterVertically)
                ) {
                    if (icon != null) KitIcon(icon, RfMetrics.fileGlyph, theme.secondary)
                    if (!status.isNullOrEmpty()) {
                        KitText(
                            status,
                            style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.secondary, RfMetrics.lineTitle)
                                .copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        )
                    }
                }
            }
            overlay?.invoke(this)
        }
        val showTicks = own && !pending && ticks && (read || !time.isNullOrEmpty())
        if (!time.isNullOrEmpty() || pending || showTicks) {
            Row(
                Modifier
                    .background(theme.surface.copy(alpha = RfMetrics.stickerMetaAlpha), shapeOf(theme.radius_chip))
                    .padding(horizontal = dp(RfMetrics.chipPadH), vertical = dp(RfMetrics.tagPadV)),
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.replyRadius)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!time.isNullOrEmpty()) {
                    KitText(
                        time,
                        style = kitStyle(
                            theme.size_mobile_caption,
                            FontWeight.Normal,
                            theme.secondary,
                            RfMetrics.lineTitle,
                            RfFonts.latin
                        )
                    )
                }
                if (pending) KitIcon("clock-3", RfMetrics.metaIcon, theme.secondary)
                if (showTicks) {
                    KitIcon(
                        if (sentOnly && !read) "check" else "check-check",
                        RfMetrics.metaIcon,
                        if (read) theme.accent else theme.secondary,
                        description = receiptLabel
                    )
                }
            }
        }
    }
}

/**
 * A state mark on an empty tile (expired, removed, unavailable): the glyph alone in the secondary tone, never on the
 * dark disc that actions use, so it never reads as a button.
 */
@Composable
fun KitStatusGlyph(glyph: String, modifier: Modifier = Modifier) {
    KitIcon(glyph, RfMetrics.fileGlyph, LocalRFTheme.current.secondary, modifier)
}

/** A play or pause mark over a picture, on a scrim disc so it reads on any frame; it never mirrors. */
@Composable
fun KitMediaGlyph(glyph: String, modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    Box(
        modifier.size(dp(RfMetrics.hit)).background(MediaScrim, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        KitIcon(glyph, RfMetrics.fileGlyph, theme.onScrim)
    }
}

/**
 * Transfer progress over media: a disc with a ring that fills with [fraction] (a spinning mark while
 * it is null), the action [glyph] in the middle, and [label] (and [detail], the size line) under it. Tapping the disc
 * runs [onClick]; without [onClick] the disc only shows progress (no glyph, no tap). Screen readers hear the progress
 * and [state] ("Downloading 40%") also when the label does not fit, and the named [actionLabel] of the tap.
 */
@Composable
fun KitTransferRing(
    fraction: Float?,
    glyph: String,
    actionLabel: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    label: String? = null,
    detail: String? = null,
    tag: String? = null,
    state: String? = null
) {
    val theme = LocalRFTheme.current
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap * 4))
    ) {
        Box(
            Modifier
                .size(dp(RfMetrics.hit))
                .clip(CircleShape)
                .background(MediaScrim)
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .semantics {
                    if (onClick != null) contentDescription = actionLabel
                    progressBarRangeInfo = if (fraction == null) {
                        androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate
                    } else {
                        androidx.compose.ui.semantics.ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
                    }
                    state?.let { stateDescription = it }
                }
                .kitTag(tag),
            contentAlignment = Alignment.Center
        ) {
            if (fraction == null) {
                KitSpinner(RfMetrics.hit - RING_INSET, theme.onScrim.copy(alpha = RING_TRACK_ALPHA * 2))
            } else {
                val track = theme.onScrim.copy(alpha = RING_TRACK_ALPHA)
                val fill = theme.onScrim
                Box(
                    Modifier.size(dp(RfMetrics.hit - RING_INSET)).drawBehind {
                        val stroke = RING_STROKE.dp.toPx()
                        val inset = stroke / 2
                        val arc = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke)
                        val origin = Offset(inset, inset)
                        val style = androidx.compose.ui.graphics.drawscope.Stroke(
                            stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        drawArc(track, 0f, 360f, false, origin, arc, style = style)
                        drawArc(fill, -90f, 360f * fraction.coerceIn(0f, 1f), false, origin, arc, style = style)
                    }
                )
            }
            if (onClick != null) KitIcon(glyph, RfMetrics.fileGlyph * GLYPH_SCALE, theme.onScrim)
        }
        val lines = listOfNotNull(label, detail).filter { it.isNotEmpty() }
        if (lines.isNotEmpty()) {
            Column(
                Modifier.background(MediaScrim, shapeOf(theme.radius_chip)).padding(horizontal = dp(RfMetrics.chipPadH)),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                lines.forEach {
                    KitText(
                        it,
                        style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, theme.onScrim, RfMetrics.lineTitle),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** A determinate ring of [size] that fills with [fraction], on a faint track; no glyph and no tap of its own. */
@Composable
fun KitProgressArc(fraction: Float, size: Float, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Box(
        modifier.size(dp(size)).drawBehind {
            val stroke = RING_STROKE.dp.toPx()
            val inset = stroke / 2
            val arc = androidx.compose.ui.geometry.Size(this.size.width - stroke, this.size.height - stroke)
            val origin = Offset(inset, inset)
            val style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            drawArc(color.copy(alpha = RING_TRACK_ALPHA), 0f, 360f, false, origin, arc, style = style)
            drawArc(color, -90f, 360f * fraction.coerceIn(0f, 1f), false, origin, arc, style = style)
        }
    )
}

/** A small control over media (cancel, play while downloading): a scrim disc with a white mark, a full touch target. */
@Composable
fun KitMediaControl(icon: String, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Box(
        modifier
            .size(dp(RfMetrics.hit))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(dp(RfMetrics.hit - RING_INSET * 2)).background(MediaScrim, CircleShape), contentAlignment = Alignment.Center) {
            KitIcon(icon, RfMetrics.fileGlyph * GLYPH_SCALE, theme.onScrim)
        }
    }
}

/**
 * The video scrubber: the played part, the verified (buffered) part of a download behind it, and a thumb. A tap or a
 * drag seeks to that point, anywhere on the track; it always runs left to right, also in right-to-left layouts.
 */
@Composable
fun KitMediaScrubber(
    position: Float,
    buffered: Float,
    onSeek: (Float) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = (dragging ?: position).coerceIn(0f, 1f)
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr
    ) {
        Box(
            modifier
                .height(dp(RfMetrics.hit))
                .semantics {
                    contentDescription = description
                    progressBarRangeInfo = androidx.compose.ui.semantics.ProgressBarRangeInfo(shown, 0f..1f)
                    setProgress { target ->
                        onSeek(target.coerceIn(0f, 1f))
                        true
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset -> if (size.width > 0) onSeek((offset.x / size.width).coerceIn(0f, 1f)) }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset -> dragging = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        onDragEnd = {
                            dragging?.let(onSeek)
                            dragging = null
                        },
                        onDragCancel = { dragging = null },
                        onHorizontalDrag = { change, _ -> dragging = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) }
                    )
                }
                .drawBehind {
                    val stroke = SCRUB_TRACK.dp.toPx()
                    val y = size.height / 2
                    val cap = androidx.compose.ui.graphics.StrokeCap.Round
                    drawLine(theme.onScrim.copy(alpha = RING_TRACK_ALPHA), Offset(0f, y), Offset(size.width, y), stroke, cap)
                    drawLine(
                        theme.onScrim.copy(alpha = RING_TRACK_ALPHA * 2),
                        Offset(0f, y),
                        Offset(size.width * buffered.coerceIn(0f, 1f), y),
                        stroke,
                        cap
                    )
                    drawLine(theme.onScrim, Offset(0f, y), Offset(size.width * shown, y), stroke, cap)
                    drawCircle(theme.onScrim, SCRUB_THUMB.dp.toPx(), Offset(size.width * shown, y))
                }
                .kitTag(tag)
        )
    }
}

/**
 * Marks drawn over pictures sit on the black scrim in both themes, so they take the light token of the theme: the
 * card white in the light theme, the text colour in the dark one (where the card token is dark).
 */
private val org.ramflux.generated.RFTheme.onScrim: androidx.compose.ui.graphics.Color
    get() = if (text.luminance() > surface_white.luminance()) text else surface_white

/**
 * The backing of marks drawn over pictures (rings, chips, controls, the time chip): black at 60 % in both themes, so
 * white labels keep their contrast over light pictures and the light placeholder. The theme's general scrim stays lighter.
 */
private val MediaScrim = androidx.compose.ui.graphics.Color.Black.copy(alpha = .6f)

private const val RING_INSET = 8f
private const val RING_STROKE = 3f
private const val RING_TRACK_ALPHA = .3f
private const val GLYPH_SCALE = .8f
private const val SCRUB_TRACK = 4f
private const val SCRUB_THUMB = 7f

/**
 * An album of 2 to 16 items in one bubble (media design 4.6, board B23 to be drawn). Heights depend
 * only on [count] and the width cap: two squares side by side, one tall item beside two stacked, or a
 * two-by-two grid whose last tile shows how many more there are ([more]). The first item sits at the
 * leading edge. [tile] draws item `index` filling the modifier it is given.
 */
@Composable
fun KitAlbumGrid(
    count: Int,
    own: Boolean,
    modifier: Modifier = Modifier,
    maxWidth: Dp? = null,
    more: String? = null,
    time: String? = null,
    tag: String? = null,
    tile: @Composable (index: Int, modifier: Modifier) -> Unit
) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_bubble)
    val gap = dp(RfMetrics.albumGap)
    BoxWithConstraints(modifier) {
        val cap = maxWidth ?: kitBubbleCap(this.maxWidth)
        val half = (cap - gap) / 2
        Box(Modifier.width(cap).clip(shape).background(if (own) theme.outgoing else theme.incoming).kitTag(tag)) {
            when {
                count <= 2 -> Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    repeat(count.coerceAtLeast(1)) { tile(it, Modifier.size(half)) }
                }
                count == 3 -> {
                    val height = cap * 2 / 3
                    val side = (cap - gap) / 3
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        tile(0, Modifier.width(cap - gap - side).height(height))
                        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                            tile(1, Modifier.width(side).height((height - gap) / 2))
                            tile(2, Modifier.width(side).height((height - gap) / 2))
                        }
                    }
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                    for (row in 0 until 2) {
                        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                            for (column in 0 until 2) {
                                val index = row * 2 + column
                                Box(Modifier.size(half), contentAlignment = Alignment.Center) {
                                    tile(index, Modifier.size(half))
                                    if (index == ALBUM_TILES - 1 && !more.isNullOrEmpty()) AlbumMore(more)
                                }
                            }
                        }
                    }
                }
            }
            if (!time.isNullOrEmpty()) {
                KitText(
                    time,
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(dp(RfMetrics.bubblePadV))
                        .background(MediaScrim, shapeOf(theme.radius_chip))
                        .padding(horizontal = dp(RfMetrics.chipPadH)),
                    style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, theme.onScrim, RfMetrics.lineTitle, RfFonts.latin)
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.AlbumMore(more: String) {
    val theme = LocalRFTheme.current
    Box(Modifier.matchParentSize().background(MediaScrim), contentAlignment = Alignment.Center) {
        KitText(more, style = kitStyle(theme.size_title, FontWeight.SemiBold, theme.onScrim, RfMetrics.lineTitle))
    }
}

/** Tiles an album shows before the last one counts the rest. */
const val ALBUM_TILES = 4

/**
 * Full-screen image with pinch zoom (up to five times) and panning while zoomed. The window keeps its
 * secure flag; this composable opens no separate window.
 */
@Composable
fun KitZoomableImage(
    image: ImageBitmap,
    description: String?,
    modifier: Modifier = Modifier,
    tag: String? = null,
    onZoomChanged: ((Boolean) -> Unit)? = null
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val state = rememberTransformableState { zoom, pan, _ ->
        val nextScale = (scale * zoom).coerceIn(1f, MAX_ZOOM)
        val wasZoomed = scale > ZOOM_EPSILON
        scale = nextScale
        offset = if (scale == 1f) Offset.Zero else offset + pan
        val isZoomed = scale > ZOOM_EPSILON
        if (wasZoomed != isZoomed) onZoomChanged?.invoke(isZoomed)
    }
    Box(modifier.fillMaxSize().transformable(state).kitTag(tag), contentAlignment = Alignment.Center) {
        Image(
            image,
            description,
            Modifier.fillMaxWidth().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
            contentScale = ContentScale.Fit
        )
    }
}

private const val MIN_RATIO = .5f
private const val MAX_RATIO = 2f
private const val MAX_ZOOM = 5f
private const val ZOOM_EPSILON = 1.01f

/**
 * A two-button confirmation in a host dialog window. The dialog inherits the activity's secure flag
 * (the default secure policy), so screen capture rules hold inside it.
 */
@Composable
fun KitConfirmDialog(
    title: String,
    body: String,
    confirm: String,
    dismiss: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    tag: String? = null,
    /** The confirm action cannot be undone (delete, erase): it takes the destructive style. */
    destructive: Boolean = false,
    /** Disables buttons and shows a spinner on the confirm CTA while the confirmed action is running. */
    busy: Boolean = false
) {
    org.ramflux.designsystem.HostConfirmationDialog(onDismissRequest = { if (!busy) onDismiss() }) {
        KitConfirmPanel(title, body, confirm, dismiss, onConfirm, onDismiss, tag, destructive, busy)
    }
}

/** The panel of [KitConfirmDialog], drawn inside the dialog window (and on its own in layout tests). */
@Composable
internal fun KitConfirmPanel(
    title: String,
    body: String,
    confirm: String,
    dismiss: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    tag: String? = null,
    destructive: Boolean = false,
    busy: Boolean = false
) {
    val theme = LocalRFTheme.current
    Column(
        Modifier
            .fillMaxWidth()
            .background(theme.overlay, shapeOf(theme.radius_menu))
            .padding(dp(theme.gap))
            .kitTag(tag),
        verticalArrangement = Arrangement.spacedBy(dp(theme.gap))
    ) {
        KitSheetTitle(title)
        KitSheetBody(body)
        // A destructive confirmation starts on its dismiss button, so a keyboard or switch user never lands on the
        // irreversible action first.
        val start = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
        ConfirmButtons(dp(theme.gap), listOf(dismiss, confirm), busy = busy) {
            KitButton(
                dismiss,
                onDismiss,
                modifier = if (destructive) Modifier.initialFocus(start) else Modifier,
                kind = KitButtonKind.Text,
                size = KitButtonSize.Compact,
                enabled = !busy,
                tag = tag?.let { "$it-dismiss" },
                wrapping = true
            )
            KitButton(
                confirm,
                onConfirm,
                kind = if (destructive) KitButtonKind.Destructive else KitButtonKind.Primary,
                size = KitButtonSize.Compact,
                enabled = !busy,
                loading = busy,
                tag = tag?.let { "$it-confirm" },
                wrapping = true,
                singleLine = busy
            )
        }
        if (destructive) androidx.compose.runtime.LaunchedEffect(Unit) { start.requestInitialFocus() }
    }
}

/**
 * The two dialog buttons (dismiss, then confirm): side by side at the end when both labels fit on one line at the
 * current width and font scale, else stacked full width with the confirm button on top (Material dialog guidance).
 * Kit buttons fill the width they are given, so each one gets its own measured width: a long label never squeezes the
 * other button to nothing.
 */
@Composable
private fun ConfirmButtons(gap: Dp, labels: List<String>, busy: Boolean = false, content: @Composable () -> Unit) {
    val theme = LocalRFTheme.current
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle)
    androidx.compose.ui.layout.Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val space = gap.roundToPx()
        val padding = (dp(RfMetrics.buttonPadH) * 2).roundToPx()
        val spinnerExtra = (dp(RfMetrics.tileGlyph) + dp(RfMetrics.headerGap)).roundToPx()
        val width = constraints.maxWidth
        // A margin covers the script fonts the label may be drawn with.
        val naturals = labels.mapIndexed { index, label ->
            val base = (measurer.measure(label, style.forScript(label), maxLines = 1, density = this).size.width * LABEL_MARGIN)
                .toInt() + padding
            if (busy && index == labels.lastIndex) base + spinnerExtra else base
        }
        val fits = naturals.sum() + space * (naturals.size - 1).coerceAtLeast(0) <= width
        if (fits) {
            val placeables = measurables.mapIndexed { index, measurable ->
                measurable.measure(androidx.compose.ui.unit.Constraints(naturals[index], naturals[index], 0, constraints.maxHeight))
            }
            val height = placeables.maxOfOrNull { it.height } ?: 0
            layout(width, height) {
                var x = width
                placeables.asReversed().forEach { placeable ->
                    x -= placeable.width
                    placeable.placeRelative(x, (height - placeable.height) / 2)
                    x -= space
                }
            }
        } else {
            val stacked = measurables.map { it.measure(constraints.copy(minWidth = width, minHeight = 0)) }.asReversed()
            val height = stacked.sumOf { it.height } + space * (stacked.size - 1).coerceAtLeast(0)
            layout(width, height) {
                var y = 0
                stacked.forEach { placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height + space
                }
            }
        }
    }
}

private const val LABEL_MARGIN = 1.08f
