// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

enum class KitBubbleKind { Own, Incoming, File }

/** The widest a bubble may be in a container of [container] width: min(design maximum, 78% of the container). */
@Composable
fun kitBubbleCap(container: Dp): Dp = minOf(dp(LocalRFTheme.current.mobile_bubble_max), container * RfMetrics.bubbleWidthFraction)

@Composable
fun KitBubble(
    body: String,
    modifier: Modifier = Modifier,
    kind: KitBubbleKind = KitBubbleKind.Own,
    time: String? = null,
    edited: String? = null,
    sender: String? = null,
    agentTag: String? = null,
    pending: Boolean = false,
    read: Boolean = false,
    sentOnly: Boolean = false,
    failed: Boolean = false,
    transient: Boolean = false,
    fileName: String? = null,
    fileMeta: String? = null,
    fileIcon: String = "file-text",
    /** A file transfer with a known fraction: the icon box shows a determinate ring instead of the icon. */
    fileProgress: Float? = null,
    maxWidth: Dp? = null,
    quote: String? = null,
    ticks: Boolean = true,
    /** A deleted message: no fill, an outline in the quiet line colour, italic secondary text (D-9). */
    tombstone: Boolean = false,
    receiptLabel: String? = null,
    provenance: String? = null,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val own = kind == KitBubbleKind.Own
    val fill = if (tombstone) Color.Transparent else if (own) theme.outgoing else theme.incoming
    val text = if (tombstone) theme.secondary else if (own) theme.outgoing_text else theme.text
    val meta = if (tombstone) theme.secondary else if (own) theme.outgoing_meta else theme.incoming_meta
    val shape = if (kind == KitBubbleKind.File) {
        RoundedCornerShape(
            topStart = dp(theme.radius_bubble_joined),
            topEnd = dp(theme.radius_bubble),
            bottomEnd = dp(theme.radius_bubble),
            bottomStart = dp(theme.radius_bubble)
        )
    } else {
        shapeOf(theme.radius_bubble)
    }
    BoxWithConstraints(modifier.alpha(if (transient) 0f else 1f)) {
        val cap = maxWidth ?: kitBubbleCap(this.maxWidth)
        Column(
            Modifier
                .widthIn(max = cap)
                .clip(shape)
                .background(fill)
                .then(if (failed) Modifier.border(dp(RfMetrics.controlStroke), theme.danger, shape) else Modifier)
                .then(if (tombstone) Modifier.border(dp(RfMetrics.stroke), theme.line, shape) else Modifier)
                .kitTag(tag)
                .padding(
                    horizontal = dp(if (kind == KitBubbleKind.File) RfMetrics.bubblePadV else RfMetrics.bubblePadH),
                    vertical = dp(RfMetrics.bubblePadV)
                ),
            verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
        ) {
            if (!tombstone && !provenance.isNullOrEmpty()) {
                Row(
                    Modifier.kitTag(tag?.let { "$it-provenance" }),
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KitIcon("bookmark", RfMetrics.metaIcon, meta)
                    KitText(
                        untrustedDisplay(provenance, UntrustedKind.Excerpt),
                        style = kitStyle(theme.size_mobile_caption, FontWeight.Medium, meta, RfMetrics.lineSecondary)
                            .copy(textDirection = TextDirection.Content),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (kind == KitBubbleKind.Incoming && (!sender.isNullOrEmpty() || !agentTag.isNullOrEmpty())) {
                Row(horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)), verticalAlignment = Alignment.CenterVertically) {
                    if (!sender.isNullOrEmpty()) {
                        KitText(
                            untrustedDisplay(sender, UntrustedKind.Name),
                            Modifier.weight(1f, fill = false),
                            style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, RfMetrics.lineSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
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
            if (!quote.isNullOrEmpty()) {
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))) {
                    Box(
                        Modifier
                            .width(dp(RfMetrics.replyAccentWidth))
                            .fillMaxHeight()
                            .clip(shapeOf(RfMetrics.replyRadius))
                            .background(meta)
                    )
                    KitText(
                        untrustedDisplay(quote, UntrustedKind.Excerpt),
                        style = kitStyle(
                            theme.size_secondary,
                            FontWeight.Normal,
                            meta,
                            RfMetrics.lineSecondary
                        ).copy(textAlign = TextAlign.Start),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (kind == KitBubbleKind.File) {
                Row(horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(dp(RfMetrics.fileTile)).background(theme.surface_white, shapeOf(theme.radius_md)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (fileProgress != null) {
                            KitProgressArc(
                                fileProgress,
                                RfMetrics.fileTile - FILE_RING_INSET,
                                theme.text
                            )
                        } else {
                            KitIcon(fileIcon, RfMetrics.fileGlyph, theme.text)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))) {
                        KitText(
                            untrustedDisplay(fileName.orEmpty(), UntrustedKind.FileName),
                            style = kitStyle(theme.size_body, FontWeight.Medium, theme.text, RfMetrics.lineBody)
                        )
                        if (!fileMeta.isNullOrEmpty() || !time.isNullOrEmpty()) {
                            FileMetaLine(
                                fileMeta?.takeIf { it.isNotEmpty() },
                                time?.takeIf { it.isNotEmpty() },
                                kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin, 1f),
                                kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin)
                            )
                        }
                    }
                }
            } else if (!tombstone && hasMarkdownSyntax(body)) {
                KitMarkdown(
                    text = body,
                    textColor = text,
                    metaColor = meta,
                    bodySize = theme.size_mobile_body,
                    lineHeight = RfMetrics.lineBubble
                )
                Row(
                    Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.replyRadius)),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!edited.isNullOrEmpty()) {
                        KitText(
                            edited,
                            style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin)
                        )
                    }
                    if (!time.isNullOrEmpty()) {
                        KitText(
                            time,
                            style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin)
                        )
                    }
                    if (pending) KitIcon("clock-3", RfMetrics.metaIcon, meta)
                    if (own && !pending && ticks && (read || !time.isNullOrEmpty())) {
                        KitIcon(
                            if (sentOnly && !read) "check" else "check-check",
                            RfMetrics.metaIcon,
                            if (read) text else meta,
                            description = receiptLabel
                        )
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)), verticalAlignment = Alignment.Bottom) {
                    // The paragraph direction follows the message content, not the UI locale.
                    KitText(
                        untrustedDisplay(body, UntrustedKind.Excerpt),
                        modifier = Modifier.weight(1f, fill = false),
                        style = kitStyle(theme.size_mobile_body, FontWeight.Normal, text, RfMetrics.lineBubble)
                            .copy(
                                textDirection = TextDirection.Content,
                                textAlign = TextAlign.Start,
                                fontStyle = if (tombstone) FontStyle.Italic else null
                            ),
                        designLine = true
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.replyRadius)),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!edited.isNullOrEmpty()) {
                            KitText(
                                edited,
                                style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin)
                            )
                        }
                        if (!time.isNullOrEmpty()) {
                            KitText(
                                time,
                                style = kitStyle(theme.size_mobile_caption, FontWeight.Normal, meta, RfMetrics.lineTitle, RfFonts.latin)
                            )
                        }
                        if (pending) KitIcon("clock-3", RfMetrics.metaIcon, meta)
                        if (own && !pending && ticks && (read || !time.isNullOrEmpty())) {
                            KitIcon(
                                if (sentOnly && !read) "check" else "check-check",
                                RfMetrics.metaIcon,
                                if (read) text else meta,
                                description = receiptLabel
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The danger mark beside an own bubble the SDK did not accept (board MOB-B05). */
@Composable
fun KitFailedMark(description: String?, modifier: Modifier = Modifier, tag: String? = null, onClick: (() -> Unit)? = null) {
    val interaction = if (onClick != null) {
        Modifier
            .sizeIn(minWidth = dp(RfMetrics.hit), minHeight = dp(RfMetrics.hit))
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { if (description != null) contentDescription = description }
    } else {
        Modifier
    }
    Box(modifier.then(interaction).kitTag(tag), contentAlignment = Alignment.Center) {
        KitIcon("circle-alert", RfMetrics.failedMark, LocalRFTheme.current.danger, description = if (onClick == null) description else null)
    }
}

/**
 * The meta line of a file row and its time. The time never wraps: both share one line when they fit, otherwise the meta
 * takes the whole width (and may wrap) and the time moves under it at the end.
 */
@Composable
private fun FileMetaLine(
    meta: String?,
    time: String?,
    metaStyle: androidx.compose.ui.text.TextStyle,
    timeStyle: androidx.compose.ui.text.TextStyle
) {
    val gap = dp(RfMetrics.headerGap)
    androidx.compose.ui.layout.Layout(
        content = {
            if (meta != null) KitText(meta, style = metaStyle)
            if (time != null) KitText(time, style = timeStyle, maxLines = 1)
        }
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val space = gap.roundToPx()
        val metaPart = if (meta != null) measurables.first() else null
        val timePart = if (time != null) measurables.last() else null
        val timeWidth = timePart?.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity)?.coerceAtMost(width) ?: 0
        val timePlaced = timePart?.measure(androidx.compose.ui.unit.Constraints(timeWidth, timeWidth, 0, constraints.maxHeight))
        val metaNatural = metaPart?.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity) ?: 0
        val together = metaPart == null || timePart == null || metaNatural + space + timeWidth <= width
        if (together || metaPart == null) {
            val metaPlaced = metaPart?.measure(
                androidx.compose.ui.unit.Constraints(0, (width - if (timePart != null) timeWidth + space else 0).coerceAtLeast(0))
            )
            val used = (metaPlaced?.width ?: 0) + (if (metaPlaced != null && timePlaced != null) space else 0) + (timePlaced?.width ?: 0)
            val height = maxOf(metaPlaced?.height ?: 0, timePlaced?.height ?: 0)
            layout(used.coerceAtMost(width), height) {
                metaPlaced?.placeRelative(0, (height - metaPlaced.height) / 2)
                timePlaced?.placeRelative(used - timePlaced.width, (height - timePlaced.height) / 2)
            }
        } else {
            val metaPlaced = metaPart.measure(androidx.compose.ui.unit.Constraints(0, width))
            val used = maxOf(metaPlaced.width, timePlaced?.width ?: 0)
            layout(used, metaPlaced.height + (timePlaced?.height ?: 0)) {
                metaPlaced.placeRelative(0, 0)
                timePlaced?.placeRelative(used - timePlaced.width, metaPlaced.height)
            }
        }
    }
}

private const val FILE_RING_INSET = 10f
