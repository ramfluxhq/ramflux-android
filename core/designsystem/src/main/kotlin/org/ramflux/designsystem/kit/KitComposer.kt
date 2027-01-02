// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import kotlin.math.max
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind

@Composable
fun KitComposer(
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    onSend: () -> Unit,
    onAttach: () -> Unit,
    modifier: Modifier = Modifier,
    sendActive: Boolean = false,
    attachEnabled: Boolean = true,
    mode: String? = null,
    option: String? = null,
    optionChecked: Boolean = false,
    onOption: (Boolean) -> Unit = {},
    replyAuthor: String? = null,
    replyExcerpt: String? = null,
    onCloseReply: (() -> Unit)? = null,
    attachmentName: String? = null,
    attachmentState: String? = null,
    onRemoveAttachment: (() -> Unit)? = null,
    maxLines: Int = 1,
    enabled: Boolean = true,
    sendLabel: String = "send",
    attachLabel: String = "plus",
    closeLabel: String = "x",
    tag: String? = null,
    bottomInset: WindowInsets = WindowInsets(0),
    onExpression: (() -> Unit)? = null,
    expressionActive: Boolean = false,
    expressionEnabled: Boolean = attachEnabled,
    expressionLabel: String = "smile-plus",
    onInputFocused: (() -> Unit)? = null,
    cursor: Int? = null,
    onDraftChange: ((String, Int) -> Unit)? = null,
    showMic: Boolean = false,
    micLabel: String = "mic",
    micModifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    val dark = theme.bg.luminance() < COMPOSER_DARK_LUMINANCE
    val glassSurface = if (dark) {
        theme.surface.copy(alpha = RfMetrics.chromeGlassDarkAlpha)
    } else {
        theme.surface_white.copy(alpha = RfMetrics.chromeGlassLightAlpha)
    }
    val sendBg by animateColorAsState(
        targetValue = if (sendActive) theme.accent else Color.Transparent,
        animationSpec = tween(COMPOSER_SEND_MS),
        label = "composer-send-bg"
    )
    val sendTint by animateColorAsState(
        targetValue = if (sendActive) theme.on_accent else theme.control,
        animationSpec = tween(COMPOSER_SEND_MS),
        label = "composer-send-tint"
    )
    // As the tab bar does, the composer band draws over the home-indicator area and keeps its controls above it.
    Column(
        modifier
            .fillMaxWidth()
            .background(glassSurface)
            .kitHairline(theme.line, top = true)
            .kitTag(tag)
            .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom))
            .padding(dp(RfMetrics.composerPad)),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
    ) {
        if (!mode.isNullOrEmpty()) {
            Row(
                Modifier
                    .heightIn(min = dp(RfMetrics.modeChip))
                    .background(theme.surface, shapeOf(theme.radius_chip))
                    .padding(horizontal = dp(RfMetrics.modePad)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
            ) {
                KitText(mode, style = kitStyle(theme.size_secondary, FontWeight.Medium, theme.text, RfMetrics.lineSecondary))
                KitIcon("chevron-down", RfMetrics.chevron, theme.secondary)
            }
        }
        if (!option.isNullOrEmpty()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = dp(RfMetrics.optionRow)).padding(horizontal = dp(RfMetrics.headerGap)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.approvalGap))
            ) {
                KitCheckbox(optionChecked, onOption, size = RfMetrics.optionBox, radius = theme.radius_xs, strokeColor = theme.line_strong)
                KitText(option, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
            }
        }
        if (!replyAuthor.isNullOrEmpty()) {
            Row(
                Modifier.fillMaxWidth().heightIn(
                    min =
                    dp(RfMetrics.replyBar)
                ).padding(start = dp(RfMetrics.gutter), top = dp(RfMetrics.capsulePad), bottom = dp(RfMetrics.capsulePad)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.approvalGap))
            ) {
                Box(
                    Modifier.size(
                        dp(RfMetrics.replyAccentWidth),
                        dp(RfMetrics.replyAccentHeight)
                    ).clip(shapeOf(RfMetrics.replyRadius)).background(theme.accent)
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))) {
                    KitText(
                        untrustedDisplay(replyAuthor, UntrustedKind.Excerpt),
                        style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, RfMetrics.lineSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!replyExcerpt.isNullOrEmpty()) {
                        KitText(
                            untrustedDisplay(replyExcerpt, UntrustedKind.Excerpt),
                            style = kitStyle(theme.size_button, FontWeight.Normal, theme.secondary, RfMetrics.lineTitle),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (onCloseReply != null) IconHit("x", RfMetrics.iconInfo, theme.secondary, onCloseReply, label = closeLabel)
            }
        }
        if (!attachmentName.isNullOrEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = dp(RfMetrics.attachment))
                    .background(theme.surface, shapeOf(theme.radius_md))
                    .padding(start = dp(RfMetrics.headerGap)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
            ) {
                Box(
                    Modifier.size(dp(RfMetrics.fileTile)).background(theme.surface_white, shapeOf(theme.radius_md)),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon("file-text", RfMetrics.fileGlyph, theme.text)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.labelGap))) {
                    KitText(
                        attachmentName,
                        style = kitStyle(theme.size_body, FontWeight.Medium, theme.text, RfMetrics.lineBody),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!attachmentState.isNullOrEmpty()) {
                        KitText(
                            attachmentState,
                            style = kitStyle(theme.size_meta, FontWeight.Normal, theme.secondary, RfMetrics.lineTitle),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (onRemoveAttachment != null) IconHit("x", RfMetrics.fieldIcon, theme.secondary, onRemoveAttachment, label = closeLabel)
            }
        }
        // Keep the local TextFieldValue intact during typing and CJK IME composition; when `value` changes
        // externally (emoji/mention insertion, edit prefill, draft restore, send clear), place cursor at `cursor` or end.
        var textFieldValueState by remember {
            val initialCursor = (cursor ?: value.length).coerceIn(0, value.length)
            mutableStateOf(TextFieldValue(text = value, selection = TextRange(initialCursor)))
        }
        val textFieldValue = if (textFieldValueState.text == value) {
            textFieldValueState
        } else {
            val targetCursor = (cursor ?: value.length).coerceIn(0, value.length)
            TextFieldValue(text = value, selection = TextRange(targetCursor))
        }
        SideEffect {
            if (textFieldValue.selection != textFieldValueState.selection ||
                textFieldValue.composition != textFieldValueState.composition ||
                textFieldValue.text != textFieldValueState.text
            ) {
                textFieldValueState = textFieldValue
            }
        }
        var lastTextValue by remember(value) { mutableStateOf(value) }
        var lastSelection by remember(value) { mutableStateOf(textFieldValue.selection) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = dp(RfMetrics.composerRow)),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
        ) {
            HitOverlap(
                onAttach,
                modifier = Modifier.alpha(if (attachEnabled) 1f else RfMetrics.disabledAlpha),
                slotWidth = RfMetrics.composerAttachDisc,
                slotHeight = RfMetrics.composerRow,
                enabled = attachEnabled,
                label = attachLabel,
                tag = if (tag == null) null else tag + "-attach"
            ) {
                Box(
                    Modifier
                        .size(dp(RfMetrics.composerAttachDisc))
                        .clip(CircleShape)
                        .background(theme.surface, CircleShape)
                        .border(dp(RfMetrics.hairline), theme.line, CircleShape)
                        .kitTag(if (tag == null) null else tag + "-attach-disc"),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon("plus", RfMetrics.composerAttachIcon, theme.text)
                }
            }
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = dp(RfMetrics.composerRow))
                    .clip(shapeOf(RfMetrics.capsuleRadius))
                    .background(theme.input)
                    .border(dp(RfMetrics.composerBorder), theme.line, shapeOf(RfMetrics.capsuleRadius))
                    .padding(
                        start = dp(RfMetrics.capsulePadStart),
                        top = dp(RfMetrics.capsulePad),
                        end = dp(RfMetrics.capsulePad),
                        bottom = dp(RfMetrics.capsulePad)
                    ),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
            ) {
                BasicTextField(
                    value = textFieldValue,
                    onValueChange = { next ->
                        textFieldValueState = next
                        val textChanged = lastTextValue != next.text
                        val selectionChanged = lastSelection != next.selection
                        lastTextValue = next.text
                        lastSelection = next.selection
                        if (onDraftChange != null) {
                            if (textChanged || selectionChanged) {
                                val nextCursor = if (next.selection.collapsed) next.selection.end else -1
                                onDraftChange(next.text, nextCursor)
                            }
                        } else if (textChanged) {
                            onValue(next.text)
                        }
                    },
                    enabled = enabled,
                    singleLine = maxLines == 1,
                    maxLines = maxLines,
                    textStyle = kitStyle(theme.size_mobile_body, FontWeight.Normal, theme.text, RfMetrics.lineTitle).forScript(value),
                    cursorBrush = SolidColor(theme.focus),
                    modifier = Modifier.weight(1f).heightIn(min = dp(RfMetrics.send)).then(
                        if (onInputFocused != null) {
                            Modifier.onFocusChanged { if (it.isFocused) onInputFocused() }
                        } else {
                            Modifier
                        }
                    ),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (value.isEmpty()) {
                                KitText(
                                    placeholder,
                                    style = kitStyle(theme.size_mobile_body, FontWeight.Normal, theme.secondary, RfMetrics.lineTitle),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            inner()
                        }
                    }
                )
                if (onExpression != null) {
                    HitOverlap(
                        onExpression,
                        slotWidth = RfMetrics.send,
                        slotHeight = RfMetrics.send,
                        enabled = expressionEnabled,
                        label = expressionLabel,
                        tag = if (tag == null) null else tag + "-expression"
                    ) {
                        Box(
                            Modifier
                                .size(dp(RfMetrics.send))
                                .alpha(if (expressionEnabled) 1f else RfMetrics.disabledAlpha),
                            contentAlignment = Alignment.Center
                        ) {
                            KitIcon(
                                "smile-plus",
                                RfMetrics.expressionIcon,
                                if (expressionActive) theme.accent else theme.secondary
                            )
                        }
                    }
                }
                if (showMic) {
                    val hit = dp(RfMetrics.hit)
                    val slot = dp(RfMetrics.send)
                    Layout(
                        content = {
                            Box(
                                Modifier
                                    .size(slot)
                                    .clip(shapeOf(theme.radius_xl))
                                    .kitTag(if (tag == null) null else tag + "-send-icon"),
                                contentAlignment = Alignment.Center
                            ) {
                                KitIcon("mic", RfMetrics.sendIcon, theme.secondary)
                            }
                            Box(
                                micModifier
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = micLabel
                                    }
                                    .kitTag(if (tag == null) null else tag + "-mic")
                            )
                        }
                    ) { measurables, constraints ->
                        val hitPx = hit.roundToPx()
                        val slotPx = slot.roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                        val slotHPx = slot.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
                        val drawn = measurables[0].measure(constraints.copy(minWidth = slotPx, minHeight = slotHPx))
                        val hitW = max(drawn.width, hitPx)
                        val hitH = max(drawn.height, hitPx)
                        val target = measurables[1].measure(Constraints.fixed(hitW, hitH))
                        layout(drawn.width, drawn.height) {
                            drawn.placeRelative(0, 0)
                            target.placeRelative((drawn.width - hitW) / 2, (drawn.height - hitH) / 2)
                        }
                    }
                } else {
                    HitOverlap(
                        onSend,
                        slotWidth = RfMetrics.send,
                        slotHeight = RfMetrics.send,
                        enabled = sendActive,
                        label = sendLabel,
                        tag = if (tag == null) null else tag + "-send"
                    ) {
                        Box(
                            Modifier
                                .size(dp(RfMetrics.send))
                                .clip(shapeOf(theme.radius_xl))
                                .background(sendBg)
                                .kitTag(if (tag == null) null else tag + "-send-icon"),
                            contentAlignment = Alignment.Center
                        ) {
                            KitIcon("arrow-up", RfMetrics.sendIcon, sendTint)
                        }
                    }
                }
            }
        }
    }
}

private const val COMPOSER_DARK_LUMINANCE = 0.5f
private const val COMPOSER_SEND_MS = 140
