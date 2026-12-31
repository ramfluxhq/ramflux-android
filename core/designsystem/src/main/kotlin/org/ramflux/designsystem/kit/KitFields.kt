// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme

@Composable
fun KitTextField(
    value: String,
    onValue: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    error: String? = null,
    helper: String? = null,
    enabled: Boolean = true,
    focused: Boolean = false,
    tag: String? = null,
    /**
     * A secret entry (a recovery phrase): masked, multi-line, with the password keyboard so the IME keeps no suggestions
     * and no autocorrect history. Off for every other field.
     */
    secure: Boolean = false,
    /** An opaque code entry (an invite link): no autocorrect, no capitalisation, and the password keyboard variant so the IME makes no suggestions and learns nothing. Off for every other field. */
    code: Boolean = false,
    singleLine: Boolean = !secure,
    minLines: Int = 1,
    keyboardType: KeyboardType? = null,
    imeAction: ImeAction = ImeAction.Default,
    onImeAction: (() -> Unit)? = null
) {
    val theme = LocalRFTheme.current
    val interaction = remember { MutableInteractionSource() }
    val editing by interaction.collectIsFocusedAsState()
    val activeFocus = focused || editing
    // Rule 2.4-9: a focused field is a 1.5 dp control-tone ring, never a 2 dp ink rectangle.
    val border = when {
        error != null -> theme.danger
        activeFocus -> theme.control
        else -> theme.input_border
    }
    val borderWidth = if (activeFocus) RfMetrics.controlStroke else RfMetrics.stroke
    val multiLine = !singleLine && !secure
    Column(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else RfMetrics.disabledContent).kitBackdrop().kitTag(tag),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.fieldGap))
    ) {
        KitText(label, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        BasicTextField(
            value = value,
            onValueChange = onValue,
            enabled = enabled,
            singleLine = singleLine,
            minLines = if (singleLine) 1 else minLines,
            keyboardOptions = if (secure) {
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = imeAction
                )
            } else if (code) {
                KeyboardOptions(
                    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    // The password variant is the one the IME treats as no suggestions and no learning; the text itself stays visible.
                    keyboardType = KeyboardType.Password,
                    imeAction = imeAction
                )
            } else if (keyboardType != null) {
                KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction)
            } else {
                KeyboardOptions(imeAction = imeAction)
            },
            keyboardActions = if (onImeAction != null) {
                KeyboardActions(
                    onDone = { onImeAction() },
                    onGo = { onImeAction() },
                    onNext = { onImeAction() },
                    onSearch = { onImeAction() },
                    onSend = { onImeAction() }
                )
            } else {
                KeyboardActions.Default
            },
            visualTransformation = if (secure) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = kitStyle(
                theme.size_mobile_body,
                FontWeight.Normal,
                theme.text,
                if (multiLine) RfMetrics.lineBody else RfMetrics.lineTitle
            ),
            cursorBrush = SolidColor(theme.focus),
            interactionSource = interaction,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = dp(RfMetrics.fieldBox))
                .background(fieldFill(enabled), shapeOf(theme.radius_input))
                .border(dp(borderWidth), border, shapeOf(theme.radius_input))
                .then(
                    if (multiLine) {
                        Modifier.padding(horizontal = dp(RfMetrics.fieldPad), vertical = dp(RfMetrics.fieldPadV))
                    } else {
                        Modifier.padding(horizontal = dp(RfMetrics.fieldPad))
                    }
                ),
            decorationBox = { inner ->
                Row(
                    verticalAlignment = if (multiLine) Alignment.Top else Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
                ) {
                    Box(
                        Modifier.weight(1f),
                        contentAlignment = if (multiLine) Alignment.TopStart else Alignment.CenterStart
                    ) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            KitText(
                                placeholder,
                                style = kitStyle(
                                    theme.size_mobile_body,
                                    FontWeight.Normal,
                                    theme.secondary,
                                    if (multiLine) RfMetrics.lineBody else RfMetrics.lineTitle
                                )
                            )
                        }
                        inner()
                    }
                    if (error != null) KitIcon("circle-alert", RfMetrics.fieldIcon, theme.danger)
                }
            }
        )
        if (error != null) {
            KitText(error, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.danger, RfMetrics.lineSecondary))
        } else if (helper != null) {
            KitText(helper, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        }
    }
}

@Composable
fun KitSearchField(
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    focused: Boolean = false,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val shape = shapeOf(theme.radius_input)
    val interaction = remember { MutableInteractionSource() }
    val editing by interaction.collectIsFocusedAsState()
    val activeFocus = focused || editing
    val keyboardController = LocalSoftwareKeyboardController.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(RfMetrics.search))
            .alpha(if (enabled) 1f else RfMetrics.disabledAlpha)
            .background(if (activeFocus) theme.input else theme.surface, shape)
            .then(if (activeFocus) Modifier.border(dp(RfMetrics.controlStroke), theme.control, shape) else Modifier)
            .kitTag(tag)
            .padding(horizontal = dp(RfMetrics.searchPad)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
    ) {
        KitIcon("search", RfMetrics.searchIcon, theme.secondary)
        BasicTextField(
            value = value,
            onValueChange = onValue,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
            textStyle = kitStyle(theme.size_mobile_body, FontWeight.Normal, theme.text, RfMetrics.lineTitle),
            cursorBrush = SolidColor(theme.focus),
            interactionSource = interaction,
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        KitText(
                            placeholder,
                            style = kitStyle(theme.size_mobile_body, FontWeight.Normal, theme.secondary, RfMetrics.lineTitle)
                        )
                    }
                    inner()
                }
            }
        )
        if (value.isNotEmpty()) {
            HitOverlap(
                { onValue("") },
                slotWidth = RfMetrics.searchIcon,
                slotHeight = RfMetrics.searchIcon,
                enabled = enabled,
                label = stringResource(R.string.kit_clear),
                tag = if (tag == null) null else tag + "-clear"
            ) {
                Box(
                    Modifier.size(dp(RfMetrics.searchIcon)).kitTag(if (tag == null) null else tag + "-clear-icon"),
                    contentAlignment = Alignment.Center
                ) {
                    KitIcon("circle-x", RfMetrics.searchIcon, theme.secondary)
                }
            }
        }
    }
}

/** A form column: at most the kit's form width (480), filling a narrower parent, so slots and fields stop stretching. */
fun Modifier.kitFormColumn(): Modifier = widthIn(max = dp(RfMetrics.formMaxWidth)).fillMaxWidth()

/**
 * The outlined field frame of [KitTextField] for an input the host draws itself (a secret entry that must not become a
 * String): the label above, the outlined box with the input in [content], and an optional trailing text action inside the
 * box ([trailingLabel], for example Show / Hide). The box grows with its content and the font scale; it has no fixed height.
 * The content supplies its own start inset (the kit field's is 12 dp).
 */
@Composable
fun KitOutlinedField(
    label: String,
    modifier: Modifier = Modifier,
    focused: Boolean = false,
    enabled: Boolean = true,
    trailingLabel: String? = null,
    onTrailing: () -> Unit = {},
    trailingTag: String? = null,
    tag: String? = null,
    content: @Composable RowScope.() -> Unit
) {
    val theme = LocalRFTheme.current
    val border = if (focused) theme.control else theme.input_border
    val borderWidth = if (focused) RfMetrics.controlStroke else RfMetrics.stroke
    Column(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else RfMetrics.disabledContent).kitBackdrop().kitTag(tag),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.fieldGap))
    ) {
        KitText(label, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = dp(RfMetrics.fieldBox))
                .background(fieldFill(enabled), shapeOf(theme.radius_input))
                .border(dp(borderWidth), border, shapeOf(theme.radius_input)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            content()
            if (trailingLabel != null) {
                // The trailing action keeps a 48 dp touch target inside the box and never takes the field's width. It is one
                // button node whose label is its drawn text, so a screen reader announces it once.
                Box(
                    Modifier
                        .widthIn(min = dp(RfMetrics.hit))
                        .heightIn(min = dp(RfMetrics.hit))
                        .kitTag(trailingTag)
                        .clearAndSetSemantics {
                            contentDescription = trailingLabel
                            role = Role.Button
                            if (enabled) {
                                onClick {
                                    onTrailing()
                                    true
                                }
                            } else {
                                disabled()
                            }
                        }
                        .clickableNoRipple(enabled, onTrailing)
                        .padding(horizontal = dp(RfMetrics.fieldPad)),
                    contentAlignment = Alignment.Center
                ) {
                    KitText(trailingLabel, style = kitStyle(theme.size_mobile_body, FontWeight.Medium, theme.text, RfMetrics.lineTitle))
                }
            }
        }
    }
}

/**
 * Six-slot code entry (the account code). The slots show how many digits are entered, never the
 * digits, and stay left to right in every locale. The secure input itself is supplied by the host
 * through [input], laid over the slots, so the digits never become Compose state or a String.
 */
@Composable
fun KitCodeField(
    label: String,
    filled: Int,
    modifier: Modifier = Modifier,
    length: Int = 6,
    error: String? = null,
    helper: String? = null,
    enabled: Boolean = true,
    focused: Boolean = false,
    tag: String? = null,
    input: @Composable BoxScope.() -> Unit = {}
) {
    val theme = LocalRFTheme.current
    val border = when {
        error != null -> theme.danger
        focused -> theme.control
        else -> theme.input_border
    }
    val borderWidth = if (focused) RfMetrics.controlStroke else RfMetrics.stroke
    Column(
        modifier.kitFormColumn()
            .alpha(if (enabled) 1f else RfMetrics.disabledContent).kitBackdrop().kitTag(tag),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.fieldGap))
    ) {
        KitText(label, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))) {
                    repeat(length) { index ->
                        val current = index == filled
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = dp(RfMetrics.fieldBox))
                                .background(fieldFill(enabled), shapeOf(theme.radius_input))
                                .border(
                                    dp(if (current) borderWidth else RfMetrics.stroke),
                                    if (current) border else theme.input_border,
                                    shapeOf(theme.radius_input)
                                )
                                .kitTag(tag?.let { it + "-slot-" + index }),
                            contentAlignment = Alignment.Center
                        ) {
                            if (index < filled) {
                                Box(Modifier.size(dp(RfMetrics.codeDot)).background(theme.text, CircleShape))
                            }
                        }
                    }
                }
                input()
            }
        }
        if (error != null) {
            KitText(error, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.danger, RfMetrics.lineSecondary))
        } else if (helper != null) {
            KitText(helper, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        }
    }
}

/**
 * A field's container: the input tone, or when disabled the Material disabled container (the text tone at 12 %). The field
 * itself is drawn at the disabled content alpha (38 %), so the fill is raised by that factor to land at 12 % on the page.
 */
@Composable
private fun fieldFill(enabled: Boolean): Color {
    val theme = LocalRFTheme.current
    return if (enabled) theme.input else theme.text.copy(alpha = RfMetrics.disabledContainer / RfMetrics.disabledContent)
}
