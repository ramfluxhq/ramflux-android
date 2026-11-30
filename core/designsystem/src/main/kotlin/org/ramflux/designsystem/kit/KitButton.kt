// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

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
import androidx.compose.ui.unit.Constraints
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.generated.RFDesign

enum class KitButtonKind { Primary, Secondary, Destructive, Disabled, Text }

enum class KitButtonSize { Regular, Compact }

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
    wrapping: Boolean = false
) {
    val theme = LocalRFTheme.current
    val designedDisabled = kind == KitButtonKind.Disabled || (kind == KitButtonKind.Primary && !enabled)
    val active = enabled && kind != KitButtonKind.Disabled && !loading
    val height = when {
        wrapping -> RfMetrics.hit
        kind == KitButtonKind.Text || size == KitButtonSize.Compact -> RfMetrics.buttonCompact
        else -> RfMetrics.buttonHeight
    }
    val weight = if (kind == KitButtonKind.Text) FontWeight.Medium else FontWeight.SemiBold
    val fill = when {
        designedDisabled -> theme.surface
        kind == KitButtonKind.Primary -> theme.primary
        kind == KitButtonKind.Destructive -> theme.danger
        else -> Color.Transparent
    }
    val labelColor = when {
        designedDisabled -> theme.control
        kind == KitButtonKind.Primary -> theme.on_primary
        kind == KitButtonKind.Destructive -> theme.on_danger
        else -> theme.text
    }
    val stroke = if (kind == KitButtonKind.Secondary && !designedDisabled) theme.text else null
    val shape = shapeOf(theme.radius_button)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val filled = kind == KitButtonKind.Primary || kind == KitButtonKind.Destructive
    val pressedAlpha = if (pressed && filled && active) RfMetrics.pressedAlpha else 1f
    val disabledAlpha = if (!enabled && !designedDisabled) RfMetrics.disabledAlpha else 1f
    val focusColor = if (fill == theme.focus) RFDesign.dark.focus else theme.focus
    val visual: @Composable () -> Unit = {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = dp(height))
                .alpha(pressedAlpha * disabledAlpha)
                .kitBackdrop()
                .background(fill, shape)
                .then(if (stroke == null) Modifier else Modifier.border(dp(RfMetrics.stroke), stroke, shape))
                .then(if (focused) Modifier.border(dp(RfMetrics.focusRing), focusColor, shape) else Modifier)
                .kitTag(if (height >= RfMetrics.hit) null else tag),
            contentAlignment = Alignment.Center
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap)),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = dp(RfMetrics.buttonPadH), vertical = if (wrapping) dp(WRAP_PAD_V) else dp(0f))
            ) {
                if (loading) KitSpinner(RfMetrics.tileGlyph, labelColor, Modifier.kitTag(tag?.let { "$it-spinner" }))
                KitText(
                    label,
                    style = kitStyle(theme.size_mobile_body, weight, labelColor, RfMetrics.lineTitle)
                        .copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                )
            }
        }
    }
    if (height >= RfMetrics.hit) {
        Box(
            modifier
                .fillMaxWidth()
                .heightIn(min = dp(height))
                .semantics { contentDescription = label }
                .clickable(interaction, null, enabled = active, role = Role.Button, onClick = onClick)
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
                        .semantics { contentDescription = label }
                        .clickable(interaction, null, enabled = active, role = Role.Button, onClick = onClick)
                        .kitTag(tag?.let { "$it-hit" }),
                    contentAlignment = Alignment.Center
                ) { visual() }
            }
        ) { measurables, constraints ->
            val hitPx = hit.roundToPx()
            val drawnPx = drawn.roundToPx()
            val placeable = measurables[0].measure(
                constraints.copy(minWidth = constraints.maxWidth, minHeight = hitPx, maxHeight = Constraints.Infinity)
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
