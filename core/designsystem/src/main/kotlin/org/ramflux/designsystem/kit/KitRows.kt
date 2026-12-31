// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

enum class KitRowTrailing { Chevron, Check, None }

/**
 * The AI marker (AP-10): the only difference between how an agent and a person are shown. Used only for the SDK's
 * verified `ai_agent` class, never for a self-declared one. Announced as "AI agent".
 */
@Composable
fun KitAiMarker(modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    val description = stringResource(R.string.kit_ai_marker_description)
    Box(
        modifier
            .background(theme.surface, shapeOf(theme.radius_chip))
            .padding(horizontal = dp(RfMetrics.tagPadH), vertical = dp(RfMetrics.tagPadV))
            .semantics { contentDescription = description }
            .kitTag("ai-marker")
    ) {
        KitText(
            stringResource(R.string.kit_ai_marker),
            style = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.secondary, RfMetrics.lineMetaRow())
        )
    }
}

@Composable
fun KitIconTile(icon: String, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Box(
        modifier.size(dp(RfMetrics.tile)).background(theme.surface, shapeOf(theme.radius_sm)).kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (icon == "loader-circle") {
            KitLoaderMark(RfMetrics.tileGlyph, theme.primary)
        } else {
            KitIcon(icon, RfMetrics.tileGlyph, theme.text)
        }
    }
}

@Composable
fun KitInfoButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.kit_info_label),
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    Box(
        modifier
            .size(dp(RfMetrics.hit))
            .semantics { contentDescription = label }
            .clickableNoRipple(true, onClick)
            .kitTag(tag?.let { "$it-hit" }),
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(dp(RfMetrics.iconButton)).kitTag(tag), contentAlignment = Alignment.Center) {
            KitIcon("info", RfMetrics.iconInfo, theme.secondary)
        }
    }
}

/** A row's own trailing action (for example "Recover" in an account picker): a compact text button sized to its label. */
data class KitRowAction(val label: String, val onClick: () -> Unit, val enabled: Boolean = true, val tag: String? = null)

/**
 * A settings or action row. Label and value wrap instead of clipping; the row grows from its 58 dp frame.
 * With [peer], the label is peer-supplied (a contact or group name): it is neutralised and laid out in its
 * own content direction, so it cannot reorder the row. The value stays host text.
 *
 * The text column always takes the width left after the leading slot and the end items, and the end items (the tag, the
 * trailing slot or chevron, the [action]) are measured at their own width, capped at half of the row: a full-width child
 * placed in [trailingContent] cannot squeeze the label to a few letters. An [action] is drawn beside the text while the text
 * column keeps at least the action's width and 40 % of the row after the leading slot; otherwise (large text, a narrow
 * window) it drops under the row content, aligned with the text column. With [singleLineLabel] the label keeps one line (two from a 130 % font scale) and ends
 * with an ellipsis. [valueMono] draws the value in the monospaced face (an identifier compared character by character),
 * [detail] adds a secondary line under the value ([detailMono] in the monospaced face), and [chevronWithTrailing] keeps the chevron after [trailingContent] for a
 * row that opens a page and also shows a state.
 */
@Composable
fun KitRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    value: String? = null,
    tagLabel: String? = null,
    trailing: KitRowTrailing = KitRowTrailing.Chevron,
    enabled: Boolean = true,
    locked: Boolean = false,
    divider: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    peer: Boolean = false,
    testTag: String? = null,
    ai: Boolean = false,
    action: KitRowAction? = null,
    singleLineLabel: Boolean = false,
    /** The label colour of a destructive entry (remove, ban); null for the main text colour. */
    labelTone: androidx.compose.ui.graphics.Color? = null,
    valueMono: Boolean = false,
    detail: String? = null,
    detailMono: Boolean = false,
    chevronWithTrailing: Boolean = false
) {
    val theme = LocalRFTheme.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val tappable = enabled && !locked
    val shownLabel = if (peer) untrustedDisplay(label, UntrustedKind.Name) else label
    val direction = if (peer) TextDirection.Content else TextDirection.Unspecified
    val labelLines = if (!singleLineLabel) Int.MAX_VALUE else if (LocalDensity.current.fontScale >= LABEL_TWO_LINE_SCALE) 2 else 1
    // A monospaced value is an identifier compared character by character: beside an action it keeps one line, and the
    // action drops under the text when the value would not fit beside it.
    val measurer = rememberTextMeasurer()
    val keepValue = if (action != null && valueMono && !value.isNullOrEmpty()) {
        val style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary, family = RfFonts.mono)
        measurer.measure(value, style, softWrap = false).size.width
    } else {
        0
    }
    KitRowLayout(
        keepValue,
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(RfMetrics.row))
            .alpha(if (enabled) 1f else RfMetrics.disabledAlpha)
            .kitBackdrop()
            .background(
                if (pressed && tappable) {
                    theme.primary.copy(
                        alpha = RfMetrics.rowPressAlpha
                    )
                } else {
                    androidx.compose.ui.graphics.Color.Transparent
                }
            )
            .then(if (divider) Modifier.kitHairline(theme.line) else Modifier)
            .kitTag(testTag)
            // The checked row is the selected one, so a test or an accessibility service can read the choice.
            .then(if (trailing == KitRowTrailing.Check) Modifier.semantics { selected = true } else Modifier)
            .clickable(
                interactionSource = interaction,
                indication = ripple(bounded = true, color = theme.primary),
                enabled = tappable,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = dp(RfMetrics.gutter), vertical = dp(RfMetrics.rowPadV)),
        leading = {
            if (leading != null) {
                leading()
            } else if (icon != null) {
                KitIconTile(icon)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))) {
                    KitText(
                        shownLabel,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = labelLines,
                        overflow = if (singleLineLabel) TextOverflow.Ellipsis else TextOverflow.Clip,
                        designLine = true,
                        style = kitStyle(
                            theme.size_mobile_body,
                            FontWeight.Normal,
                            labelTone ?: theme.text,
                            RfMetrics.lineTitle
                        ).copy(textDirection = direction)
                    )
                    if (ai) KitAiMarker()
                }
                if (!value.isNullOrEmpty()) {
                    KitText(
                        value,
                        designLine = true,
                        style = kitStyle(
                            theme.size_secondary,
                            FontWeight.Normal,
                            theme.secondary,
                            RfMetrics.lineSecondary,
                            family = if (valueMono) RfFonts.mono else RfFonts.ui
                        )
                    )
                }
                if (!detail.isNullOrEmpty()) {
                    KitText(
                        detail,
                        designLine = true,
                        style = kitStyle(
                            theme.size_secondary,
                            FontWeight.Normal,
                            theme.secondary,
                            RfMetrics.lineSecondary,
                            family = if (detailMono) RfFonts.mono else RfFonts.ui
                        )
                    )
                }
            }
        },
        end = {
            if (!tagLabel.isNullOrEmpty()) {
                Box(
                    Modifier.background(
                        theme.warning_bg,
                        shapeOf(theme.radius_chip)
                    ).padding(horizontal = dp(RfMetrics.tagPadH), vertical = dp(RfMetrics.tagPadV))
                ) {
                    KitText(tagLabel, style = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.warning, RfMetrics.lineMetaRow()))
                }
            }
            if (trailingContent != null) {
                // One slot for whatever the caller emits, so its children stay in a row and share the capped width.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
                ) {
                    trailingContent()
                    if (chevronWithTrailing && action == null) KitIcon("chevron-right", RfMetrics.chevron, theme.control)
                }
            } else if (action == null) {
                when (trailing) {
                    KitRowTrailing.Chevron -> if (locked) {
                        Box(Modifier.alpha(RfMetrics.disabledAlpha)) {
                            KitIcon("chevron-right", RfMetrics.chevron, theme.control)
                        }
                    } else {
                        KitIcon("chevron-right", RfMetrics.chevron, theme.control)
                    }
                    KitRowTrailing.Check -> KitIcon("circle-check", RfMetrics.chevron, theme.text)
                    KitRowTrailing.None -> Unit
                }
            }
        },
        action = { if (action != null) KitRowActionButton(action) }
    )
}

/**
 * The row's compact action: sized to its label, at least 48 dp each way, announced once as a button. It draws the outlined
 * compact container (the secondary button's outline), so it reads as a button beside the text and when it drops under it.
 */
@Composable
private fun KitRowActionButton(action: KitRowAction) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_button)
    Box(
        Modifier
            .widthIn(min = dp(RfMetrics.hit))
            .heightIn(min = dp(RfMetrics.hit))
            .alpha(if (action.enabled) 1f else RfMetrics.disabledAlpha)
            .clickableNoRipple(action.enabled, action.onClick)
            .kitTag(action.tag),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .heightIn(min = dp(RfMetrics.buttonCompact))
                .border(dp(RfMetrics.stroke), theme.text, shape)
                .padding(horizontal = dp(RfMetrics.fieldPad)),
            contentAlignment = Alignment.Center
        ) {
            KitText(
                action.label,
                style = kitStyle(theme.size_mobile_body, FontWeight.Medium, theme.text, RfMetrics.lineTitle),
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Places the row's slots: the leading slot at its own width, the end items and the action at their own width (each capped
 * at half of the width after the leading slot), and the text column in all the width left. Gaps sit only between slots that
 * draw something. When the text column would end up narrower than the action, than 40 % of that width or than
 * [keepTextWidth] (a value that keeps one line), the action goes under the content, at its own width and aligned with the
 * start of the text column.
 */
@Composable
private fun KitRowLayout(
    keepTextWidth: Int,
    modifier: Modifier,
    leading: @Composable () -> Unit,
    text: @Composable () -> Unit,
    end: @Composable () -> Unit,
    action: @Composable () -> Unit
) {
    Layout(contents = listOf(leading, text, end, action), modifier = modifier) { slots, constraints ->
        val (leadSlot, textSlot, endSlot, actionSlot) = slots
        val gap = dp(RfMetrics.rowGap).roundToPx()
        // In an unbounded parent (a horizontal scroll) the row is as wide as its slots side by side.
        val width = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            slots.sumOf { slot -> slot.sumOf { it.maxIntrinsicWidth(constraints.maxHeight) } } + gap * (slots.size - 1)
        }
        val stackGap = dp(RfMetrics.rowPadV).roundToPx()

        /** The width of items laid side by side, with a gap between the ones that draw something. */
        fun span(items: List<Placeable>): Int {
            val drawn = items.filter { it.width > 0 }
            return drawn.sumOf { it.width } + gap * (drawn.size - 1).coerceAtLeast(0)
        }
        val leads = leadSlot.map { it.measure(Constraints(maxWidth = width, maxHeight = constraints.maxHeight)) }
        val leadWidth = span(leads)
        val free = (width - leadWidth - if (leadWidth > 0) gap else 0).coerceAtLeast(0)
        val capped = Constraints(maxWidth = free / 2, maxHeight = constraints.maxHeight)
        val ends = endSlot.map { it.measure(capped) }
        val endWidth = span(ends)
        val endSpace = if (endWidth > 0) endWidth + gap else 0
        // The action is measured once, so its place is decided from its natural width first.
        val actionWidth = actionSlot.sumOf { it.maxIntrinsicWidth(constraints.maxHeight) }.coerceAtMost(free / 2)
        val besideWidth = free - endSpace - if (actionWidth > 0) actionWidth + gap else 0
        val stacked = actionWidth > 0 && besideWidth < maxOf(actionWidth, (free * TEXT_SHARE_BESIDE_ACTION).toInt(), keepTextWidth)
        val textWidth = (if (stacked) free - endSpace else besideWidth).coerceAtLeast(0)
        val texts = textSlot.map {
            it.measure(Constraints(minWidth = textWidth, maxWidth = textWidth, maxHeight = constraints.maxHeight))
        }
        val dropped = Constraints(maxWidth = free, maxHeight = constraints.maxHeight)
        val actions = actionSlot.map { it.measure(if (stacked) dropped else capped) }
        val textStart = if (leadWidth > 0) leadWidth + gap else 0
        val beside = if (stacked) emptyList() else actions
        val under = if (stacked) actions else emptyList()
        val top = (leads + texts + ends + beside).maxOfOrNull { it.height } ?: 0
        val underHeight = under.sumOf { it.height }
        val content = top + if (underHeight > 0) stackGap + underHeight else 0
        val height = content.coerceIn(constraints.minHeight, constraints.maxHeight)
        val topY = ((height - content) / 2f).roundToInt()

        // Centred like a Row's CenterVertically (rounded the same way), within the top line when the action is under it.
        fun y(item: Placeable): Int = if (under.isEmpty()) {
            ((height - item.height) / 2f).roundToInt()
        } else {
            topY + ((top - item.height) / 2f).roundToInt()
        }
        layout(width, height) {
            var x = 0
            fun place(items: List<Placeable>) {
                items.forEach { item ->
                    item.placeRelative(x, y(item))
                    if (item.width > 0) x += item.width + gap
                }
            }
            place(leads)
            place(texts)
            place(ends)
            place(beside)
            under.forEach { it.placeRelative(textStart, topY + top + stackGap) }
        }
    }
}

/** The least share of the width after the leading slot that the text column keeps beside an action. */
private const val TEXT_SHARE_BESIDE_ACTION = 0.4f

/** From this font scale a single-line row label may take a second line. */
private const val LABEL_TWO_LINE_SCALE = 1.3f

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KitConversationRow(
    title: String,
    preview: String,
    time: String,
    avatar: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sender: String? = null,
    muted: Boolean = false,
    pinned: Boolean = false,
    read: Boolean = false,
    badge: String? = null,
    unreadDot: Boolean = false,
    unreadDotLabel: String? = null,
    enabled: Boolean = true,
    tag: String? = null,
    ai: Boolean = false,
    /** The accessibility text of a warning glyph beside the title (a contact whose identity changed); null shows none. */
    warning: String? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    /** A neutral count in the badge slot (how many chats a folder holds): a quiet capsule that is not an unread badge. */
    count: String? = null
) {
    val theme = LocalRFTheme.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hasUnread = !badge.isNullOrEmpty() || unreadDot
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = ripple(bounded = true, color = theme.primary),
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = ripple(bounded = true, color = theme.primary),
            enabled = enabled,
            role = Role.Button,
            onClick = onClick
        )
    }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(RfMetrics.conversation))
            .height(IntrinsicSize.Min)
            .alpha(if (enabled) 1f else RfMetrics.disabledAlpha)
            .kitBackdrop()
            .background(
                if (pressed && enabled) {
                    theme.primary.copy(
                        alpha = RfMetrics.rowPressAlpha
                    )
                } else {
                    androidx.compose.ui.graphics.Color.Transparent
                }
            )
            .kitTag(tag)
            .then(clickModifier)
            .padding(start = dp(RfMetrics.gutter)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.avatarGap))
    ) {
        avatar()
        Column(
            Modifier.weight(1f).fillMaxHeight().kitHairline(theme.line).padding(end = dp(RfMetrics.gutter)),
            verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.summaryGap), Alignment.CenterVertically)
        ) {
            val hasInlineMeta = ai || warning != null || muted
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
                ) {
                    KitText(
                        untrustedDisplay(title, UntrustedKind.Excerpt),
                        modifier = Modifier.weight(1f, fill = !hasInlineMeta).kitTag(tag?.let { "$it-title" }),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            theme.size_mobile_body,
                            if (hasUnread) FontWeight.Bold else FontWeight.SemiBold,
                            theme.text,
                            RfMetrics.lineTitle
                        ).copy(textDirection = TextDirection.Content)
                    )
                    if (ai) KitAiMarker()
                    if (warning != null) {
                        KitIcon(
                            "triangle-alert",
                            RfMetrics.metaIcon,
                            theme.warning,
                            Modifier.kitTag("identity-badge"),
                            description = warning
                        )
                    }
                    if (muted) KitIcon("bell-off", RfMetrics.metaIcon, theme.secondary)
                }
                if (time.isNotEmpty()) {
                    KitText(
                        time,
                        modifier = Modifier.kitTag(tag?.let { "$it-time" }),
                        maxLines = 1,
                        style = kitStyle(
                            theme.size_mobile_caption,
                            if (hasUnread) FontWeight.SemiBold else FontWeight.Normal,
                            if (hasUnread) theme.primary else theme.secondary,
                            RfMetrics.lineTitle,
                            RfFonts.latin
                        )
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
            ) {
                if (read) KitIcon("check-check", RfMetrics.metaIcon, theme.secondary)
                if (!sender.isNullOrEmpty()) {
                    KitText(
                        untrustedDisplay(sender, UntrustedKind.Excerpt),
                        style = kitStyle(
                            theme.size_body,
                            if (hasUnread) FontWeight.Medium else FontWeight.Normal,
                            theme.text,
                            RfMetrics.lineBody
                        ).copy(textDirection = TextDirection.Content)
                    )
                }
                if (preview.isNotEmpty()) {
                    KitText(
                        untrustedDisplay(preview, UntrustedKind.Excerpt),
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = kitStyle(
                            theme.size_body,
                            if (hasUnread) FontWeight.Medium else FontWeight.Normal,
                            if (hasUnread) theme.text else theme.secondary,
                            RfMetrics.lineBody
                        ).copy(textDirection = TextDirection.Content)
                    )
                } else {
                    // An empty conversation has no preview line (no placeholder word); the badge keeps its end slot.
                    Spacer(Modifier.weight(1f))
                }
                if (!badge.isNullOrEmpty()) {
                    Box(
                        Modifier
                            .kitTag(tag?.let { "$it-badge" })
                            .heightIn(min = dp(RfMetrics.listBadge))
                            .background(theme.badge, shapeOf(RfMetrics.listBadgeRadius))
                            .padding(horizontal = dp(RfMetrics.listBadgePad)),
                        contentAlignment = Alignment.Center
                    ) {
                        KitText(badge, style = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.on_badge, RfMetrics.lineTitle))
                    }
                } else if (!count.isNullOrEmpty()) {
                    Box(
                        Modifier
                            .kitTag(tag?.let { "$it-count" })
                            .heightIn(min = dp(RfMetrics.listBadge))
                            .background(theme.surface, shapeOf(RfMetrics.listBadgeRadius))
                            .padding(horizontal = dp(RfMetrics.listBadgePad)),
                        contentAlignment = Alignment.Center
                    ) {
                        KitText(count, style = kitStyle(theme.size_meta, FontWeight.Medium, theme.secondary, RfMetrics.lineTitle))
                    }
                } else if (unreadDot) {
                    Box(
                        Modifier
                            .size(dp(RfMetrics.unreadDot))
                            .clip(CircleShape)
                            .background(theme.badge)
                            .semantics { unreadDotLabel?.let { contentDescription = it } }
                            .kitTag(tag?.let { "$it-unread-dot" })
                    )
                }
                if (pinned) KitIcon("pin", RfMetrics.metaIcon, theme.secondary, Modifier.kitTag(tag?.let { "$it-pinned" }))
            }
        }
    }
}

private fun RfMetrics.lineMetaRow(): Float = lineTitle
