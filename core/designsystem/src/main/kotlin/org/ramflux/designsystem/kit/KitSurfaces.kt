// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.ramflux.designsystem.CoverAwareModalBottomSheet
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme

enum class KitWarningTone { Warning, Danger }

/**
 * Canonical titled section card surface shared across settings, group info, and sub-pages.
 */
@Composable
fun KitSectionCard(modifier: Modifier = Modifier, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val theme = LocalRFTheme.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))) {
        if (!title.isNullOrEmpty()) {
            KitText(
                title,
                modifier = Modifier.padding(horizontal = dp(RfMetrics.gutter)),
                style = kitStyle(theme.size_button, FontWeight.Medium, theme.secondary, RfMetrics.lineTitle)
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(theme.surface_white),
            content = content
        )
    }
}

/**
 * Standardized app-lock-gated modal bottom sheet with [KitSheetHandle], optional [KitSheetTitle],
 * navigation bar + IME insets, and vertical scrolling so form inputs stay visible above the keyboard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KitModalSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null,
    title: String? = null,
    titleTag: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val theme = LocalRFTheme.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    CoverAwareModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = theme.overlay,
        dragHandle = { KitSheetHandle(Modifier.padding(top = dp(RfMetrics.sheetPadTop))) }
    ) {
        Column(
            modifier
                .fillMaxWidth()
                .kitTag(tag)
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = dp(RfMetrics.sheetPadH), vertical = dp(RfMetrics.sheetGap)),
            verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.sheetGap))
        ) {
            if (!title.isNullOrEmpty()) {
                KitSheetTitle(title, tag = titleTag)
            }
            content()
        }
    }
}

/** The drag handle at the top of a bottom sheet or confirmation panel. */
@Composable
fun KitSheetHandle(modifier: Modifier = Modifier) {
    val theme = LocalRFTheme.current
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(dp(RfMetrics.grabberWidth), dp(RfMetrics.grabberHeight)).clip(shapeOf(RfMetrics.grabberRadius))
                .background(theme.line_strong)
        )
    }
}

/**
 * The title of a sheet, dialog or confirmation: the kit's sheet title token (mobile body size, semibold, main text colour). Every
 * confirmation uses it, so the question it asks is the most prominent text on it.
 */
@Composable
fun KitSheetTitle(text: String, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    KitText(text, modifier.kitTag(tag), style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle))
}

/** The supporting text under [KitSheetTitle]: body size in the secondary colour. */
@Composable
fun KitSheetBody(text: String, modifier: Modifier = Modifier, tag: String? = null, tone: Color? = null) {
    val theme = LocalRFTheme.current
    KitText(text, modifier.kitTag(tag), style = kitStyle(theme.size_body, FontWeight.Normal, tone ?: theme.secondary, RfMetrics.lineBody))
}

@Composable
fun KitSheet(
    title: String,
    body: String,
    closeLabel: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    showClose: Boolean = true,
    tag: String? = null
) {
    // Not shown under the app-lock cover.
    if (LocalAppLockCovered.current) return
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(topStart = dp(theme.radius_sheet), topEnd = dp(theme.radius_sheet))
    Column(
        modifier
            .fillMaxWidth()
            .shadow(dp(RfMetrics.shadowBlur), shape, clip = false, ambientColor = theme.shadow, spotColor = theme.shadow)
            .border(dp(RfMetrics.stroke), theme.overlay_border, shape)
            .background(theme.overlay, shape)
            .kitTag(tag)
            .padding(
                start = dp(RfMetrics.sheetPadH),
                top = dp(RfMetrics.sheetPadTop),
                end = dp(RfMetrics.sheetPadH),
                bottom = dp(RfMetrics.sheetPadBottom)
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.sheetGap))
    ) {
        KitSheetHandle()
        KitSheetTitle(title)
        KitText(body, style = kitStyle(theme.size_body, FontWeight.Normal, theme.text, RfMetrics.lineBody))
        if (showClose) KitButton(closeLabel, onClose, kind = KitButtonKind.Secondary)
    }
}

@Composable
fun KitTipBar(
    text: String,
    icon: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    loading: Boolean = false,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    Row(
        modifier
            .fillMaxWidth()
            .background(theme.surface, shapeOf(theme.radius_card))
            .kitTag(tag)
            .padding(horizontal = dp(RfMetrics.tipPadH), vertical = dp(RfMetrics.tipPadV)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.tipGap))
    ) {
        if (loading) KitSpinner(RfMetrics.tipIcon, theme.secondary) else KitIcon(icon, RfMetrics.tipIcon, theme.secondary)
        KitText(
            text,
            modifier = Modifier.weight(1f),
            style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, RfMetrics.lineSecondary)
        )
        if (!action.isNullOrEmpty() && onAction != null) {
            HitOverlap(onAction, label = action) {
                KitText(
                    action,
                    style = kitStyle(theme.size_secondary, FontWeight.SemiBold, theme.text, RfMetrics.lineSecondary)
                )
            }
        }
    }
}

@Composable
fun KitSecurityWarning(
    title: String,
    body: String,
    tone: KitWarningTone,
    modifier: Modifier = Modifier,
    icon: String? = null,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    val danger = tone == KitWarningTone.Danger
    Row(
        modifier
            .fillMaxWidth()
            .background(if (danger) theme.danger_bg else theme.warning_bg, shapeOf(theme.radius_card))
            .kitTag(tag)
            .padding(dp(RfMetrics.securityPad)),
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.securityGap))
    ) {
        KitIcon(
            icon ?: if (danger) "shield-alert" else "triangle-alert",
            RfMetrics.securityIcon,
            if (danger) theme.danger else theme.warning
        )
        Column(verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))) {
            KitText(title, style = kitStyle(theme.size_body, FontWeight.SemiBold, theme.text, RfMetrics.lineBubble))
            KitText(body, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.text, 1.5f))
        }
    }
}

@Composable
fun KitStatusHero(icon: String, modifier: Modifier = Modifier, tint: Color? = null, tag: String? = null) {
    val theme = LocalRFTheme.current
    Box(
        modifier.size(dp(RfMetrics.hero)).kitBackdrop().clip(shapeOf(RfMetrics.heroRadius)).background(theme.surface).kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        KitIcon(icon, RfMetrics.heroGlyph, tint ?: theme.secondary)
    }
}

@Composable
fun KitApprovalCard(
    requester: String,
    status: String,
    title: String,
    scopeLabel: String,
    scopeDetail: String,
    decline: String,
    approve: String,
    onDecline: () -> Unit,
    onApprove: () -> Unit,
    modifier: Modifier = Modifier,
    result: String? = null,
    actions: Boolean = true,
    tag: String? = null
) {
    val theme = LocalRFTheme.current
    Column(
        modifier
            .widthIn(max = dp(RfMetrics.approval))
            .fillMaxWidth()
            .border(dp(RfMetrics.stroke), theme.line, shapeOf(theme.radius_card))
            .background(theme.surface_white, shapeOf(theme.radius_card))
            .kitTag(tag)
            .padding(dp(RfMetrics.approvalPad)),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.approvalGap))
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))) {
            KitAvatar("", RfMetrics.approvalAvatar, KitAvatarKind.Agent)
            KitText(
                requester,
                modifier = Modifier.weight(1f),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary)
            )
            Box(
                Modifier.background(
                    theme.surface,
                    shapeOf(theme.radius_chip)
                ).padding(horizontal = dp(RfMetrics.tagPadH), vertical = dp(RfMetrics.tagPadV))
            ) {
                KitText(status, style = kitStyle(theme.size_meta, FontWeight.Normal, theme.text, RfMetrics.lineTitle))
            }
        }
        KitText(title, style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle))
        Column(
            Modifier.fillMaxWidth().background(theme.surface, shapeOf(theme.radius_md)).padding(dp(RfMetrics.scopePad)),
            verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.summaryGap))
        ) {
            KitText(scopeLabel, style = kitStyle(theme.size_secondary, FontWeight.Medium, theme.text, RfMetrics.lineSecondary))
            KitText(scopeDetail, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        }
        if (!result.isNullOrEmpty()) {
            KitText(result, style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineSecondary))
        }
        if (actions) {
            Row(horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))) {
                Box(Modifier.weight(1f)) {
                    KitButton(
                        decline,
                        onDecline,
                        kind = KitButtonKind.Secondary,
                        size = KitButtonSize.Compact,
                        tag = tag?.let { "$it-decline" }
                    )
                }
                Box(Modifier.weight(1f)) {
                    KitButton(
                        approve,
                        onApprove,
                        size = KitButtonSize.Compact,
                        tag = tag?.let { "$it-approve" }
                    )
                }
            }
        }
    }
}

@Composable
fun KitMonoBlock(value: String, onCopy: () -> Unit, modifier: Modifier = Modifier, groupSize: Int = 0, tag: String? = null) {
    val theme = LocalRFTheme.current
    Row(
        modifier
            .fillMaxWidth()
            .background(theme.surface, shapeOf(theme.radius_md))
            .kitTag(tag)
            .padding(
                start = dp(RfMetrics.monoPadStart),
                top = dp(RfMetrics.monoPadTop),
                end = dp(RfMetrics.monoPadEnd),
                bottom = dp(RfMetrics.monoPadBottom)
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap))
    ) {
        LtrCode(value, Modifier.weight(1f), groupSize = groupSize)
        IconHit("copy", RfMetrics.iconInfo, theme.secondary, onCopy)
    }
}

@Composable
fun KitPairingCode(code: String, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Box(
        modifier.fillMaxWidth().heightIn(min = dp(RfMetrics.pairing)).background(theme.surface, shapeOf(theme.radius_md)).kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        LtrCode(
            code,
            size = RfMetrics.pairingSize,
            weight = FontWeight.SemiBold,
            tracking = RfMetrics.pairingTrack,
            line = RfMetrics.lineTitle,
            centered = true
        )
    }
}

@Composable
fun KitQrPlaceholder(modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    val ink = theme.text
    val tile = theme.surface_white
    val stroke = theme.line_strong
    Box(
        modifier
            .size(dp(RfMetrics.qr))
            .kitBackdrop()
            .border(dp(RfMetrics.stroke), stroke, shapeOf(theme.radius_md))
            .background(tile, shapeOf(theme.radius_md))
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        KitIcon("qr-code", RfMetrics.qrGlyph, ink)
    }
}
