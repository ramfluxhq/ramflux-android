// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import org.ramflux.designsystem.LocalRFTheme

/**
 * [QuietDestructive] is a destructive action that is not the page's main action: error-coloured text with no fill, drawn like
 * [Text] (a compact frame in a full-width 48 dp touch target). [Secondary] is a white surface with a hairline in the line
 * colour (never the text colour). [Tonal] is a quiet filled action on the surface tone with no border: the dismiss control
 * of a sheet. [DestructiveTonal] is an inline destructive action (cancel a task): the danger tint with a danger label; the
 * solid [Destructive] fill stays for confirmations.
 */
enum class KitButtonKind { Primary, Secondary, Destructive, Disabled, Text, QuietDestructive, Tonal, DestructiveTonal }

/** [Card] is the 36 dp frame of a button inside a card (task, approval), still with a 48 dp touch target. */
enum class KitButtonSize { Regular, Compact, Card }

@Composable
fun KitButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: KitButtonKind = KitButtonKind.Primary,
    size: KitButtonSize = KitButtonSize.Regular,
    enabled: Boolean = true,
    loading: Boolean = false,
    focused: Boolean = false,
    tag: String? = null,
    /** A label that may wrap (a dialog button at large text): centred lines, vertical padding, at least the hit height. */
    wrapping: Boolean = false,
    /**
     * A compact button's [tag] names its touch target (the node that is clicked, focused and announced) instead of its drawn
     * frame, whose tag then ends in "-frame". Regular buttons always tag their touch target.
     */
    tagTarget: Boolean = false,
    singleLine: Boolean = false
) {
    val theme = LocalRFTheme.current
    // A filled action that cannot be used takes the Material disabled look (the text tone at 12 % for the container and at
    // 38 % for the label), never its own colour at a lower alpha: a disabled Remove does not read as a pale active red.
    val designedDisabled = kind == KitButtonKind.Disabled ||
        (!enabled && (kind == KitButtonKind.Primary || kind == KitButtonKind.Destructive))
    val active = enabled && kind != KitButtonKind.Disabled && !loading
    val quiet = kind == KitButtonKind.Text || kind == KitButtonKind.QuietDestructive
    val height = when {
        wrapping -> RfMetrics.hit
        size == KitButtonSize.Card -> RfMetrics.buttonCard
        quiet || size == KitButtonSize.Compact -> RfMetrics.buttonCompact
        else -> RfMetrics.buttonHeight
    }
    val weight = if (quiet || kind == KitButtonKind.Secondary || kind == KitButtonKind.Tonal) FontWeight.Medium else FontWeight.SemiBold
    val labelSize = if (size == KitButtonSize.Card) theme.size_button else theme.size_mobile_body
    val fill = when {
        designedDisabled -> theme.text.copy(alpha = RfMetrics.disabledContainer)
        kind == KitButtonKind.Primary -> theme.primary
        kind == KitButtonKind.Destructive -> theme.danger
        kind == KitButtonKind.Secondary -> theme.surface_white
        kind == KitButtonKind.Tonal -> theme.surface
        kind == KitButtonKind.DestructiveTonal -> theme.danger_bg
        else -> Color.Transparent
    }
    val labelColor = when {
        designedDisabled -> theme.text.copy(alpha = RfMetrics.disabledContent)
        kind == KitButtonKind.Primary -> theme.on_primary
        kind == KitButtonKind.Destructive -> theme.on_danger
        kind == KitButtonKind.QuietDestructive || kind == KitButtonKind.DestructiveTonal -> theme.danger
        else -> theme.text
    }
    val stroke = if (kind == KitButtonKind.Secondary && !designedDisabled) theme.line else null
    val shape = shapeOf(theme.radius_button)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val filled = kind == KitButtonKind.Primary || kind == KitButtonKind.Destructive
    val pressedAlpha = if (pressed && filled && active) RfMetrics.pressedAlpha else 1f
    val disabledAlpha = if (!enabled && !designedDisabled) RfMetrics.disabledAlpha else 1f
    val effectiveFill = if (pressed && !filled && active) {
        theme.primary.copy(alpha = RfMetrics.buttonPressFillAlpha)
    } else {
        fill
    }
    val rippleColor = if (filled) labelColor else theme.primary
    val focusColor = if (fill == theme.focus) theme.on_primary else theme.focus
    val visual: @Composable () -> Unit = {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = dp(height))
                .alpha(pressedAlpha * disabledAlpha)
                .kitBackdrop()
                .background(effectiveFill, shape)
                .then(if (stroke == null) Modifier else Modifier.border(dp(RfMetrics.stroke), stroke, shape))
                .then(if (focused) Modifier.border(dp(RfMetrics.focusRing), focusColor, shape) else Modifier)
                .kitTag(if (height >= RfMetrics.hit) null else if (tagTarget) tag?.let { "$it-frame" } else tag),
            contentAlignment = Alignment.Center
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)),
                verticalAlignment = Alignment.CenterVertically,
                // The vertical inset only shows once a wrapped label outgrows the button's frame: it keeps air above and below.
                modifier = Modifier.padding(
                    horizontal = dp(RfMetrics.buttonPadH),
                    vertical = dp(if (wrapping) WRAP_PAD_V else RfMetrics.headerGap)
                )
            ) {
                if (loading) KitSpinner(RfMetrics.tileGlyph, labelColor, Modifier.kitTag(tag?.let { "$it-spinner" }))
                // A label that wraps (large text, a narrow window) stays centred in the button.
                KitText(
                    label,
                    style = kitStyle(labelSize, weight, labelColor, RfMetrics.lineTitle),
                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    softWrap = !singleLine,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
    if (height >= RfMetrics.hit) {
        Box(
            modifier
                .fillMaxWidth()
                .heightIn(min = dp(height))
                .clip(shape)
                .semantics { contentDescription = label }
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(bounded = true, color = rippleColor),
                    enabled = active,
                    role = Role.Button,
                    onClick = onClick
                )
                .kitTag(tag)
        ) { visual() }
    } else {
        val hit = dp(RfMetrics.hit)
        val drawn = dp(height)
        Layout(
            modifier = modifier.fillMaxWidth(),
            content = {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = hit)
                        .clip(shape)
                        .semantics { contentDescription = label }
                        .clickable(
                            interactionSource = interaction,
                            indication = ripple(bounded = true, color = rippleColor),
                            enabled = active,
                            role = Role.Button,
                            onClick = onClick
                        )
                        .kitTag(if (tagTarget) tag else tag?.let { "$it-hit" }),
                    contentAlignment = Alignment.Center
                ) { visual() }
            }
        ) { measurables, constraints ->
            val hitPx = hit.roundToPx()
            val drawnPx = drawn.roundToPx()
            // Unbounded (an intrinsic width query, a row of actions sized to their labels): the label's own width.
            val minWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
            val placeable = measurables[0].measure(
                constraints.copy(minWidth = minWidth, minHeight = hitPx, maxHeight = Constraints.Infinity)
            )
            // The drawn frame keeps the compact height; a label taller than the hit frame grows the button.
            val height = if (placeable.height > hitPx) placeable.height else drawnPx
            layout(placeable.width, height) { placeable.placeRelative(0, (height - placeable.height) / 2) }
        }
    }
}

/** Vertical padding of a wrapping button label (dp). */
private const val WRAP_PAD_V = 8f

/** The tone of a text action: the person's next step, a destructive step, or a quiet one. */
enum class KitActionTone { Accent, Danger, Quiet }

/**
 * A text action under a message ("Retry", "Remove from this phone", "Delete for everyone"): a real button with a 48 dp
 * target and the button role, its label at medium weight in its tone, so it never reads as more status text. The label
 * may wrap; the target grows with it.
 */
@Composable
fun KitTextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: KitActionTone = KitActionTone.Accent,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val color = when (tone) {
        KitActionTone.Accent -> theme.primary
        KitActionTone.Danger -> theme.danger
        KitActionTone.Quiet -> theme.secondary
    }
    Box(
        modifier
            .sizeIn(minWidth = dp(RfMetrics.hit), minHeight = dp(RfMetrics.hit))
            .clip(shapeOf(theme.radius_button))
            .clickable(role = Role.Button, onClick = onClick)
            .kitTag(tag)
            .padding(horizontal = dp(TEXT_ACTION_PAD_H), vertical = dp(TEXT_ACTION_PAD_V)),
        contentAlignment = Alignment.Center
    ) {
        KitText(
            label,
            style = kitStyle(theme.size_secondary, FontWeight.Medium, color, RfMetrics.lineTitle)
                .copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        )
    }
}

/** Padding of a text action's label inside its target (dp). */
private const val TEXT_ACTION_PAD_H = 8f
private const val TEXT_ACTION_PAD_V = 4f
