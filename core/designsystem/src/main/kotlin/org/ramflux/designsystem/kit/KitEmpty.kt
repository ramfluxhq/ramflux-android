// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import org.ramflux.designsystem.LocalRFTheme

@Composable
fun KitEmpty(
    icon: String,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    tag: String? = null,
    compactAction: Boolean = false,
    actionTag: String? = tag?.let { "$it-action" }
) {
    val theme = LocalRFTheme.current
    Column(
        modifier.fillMaxWidth().padding(dp(RfMetrics.gutter)).kitTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.headerGap))
    ) {
        KitIconTile(icon)
        // Title and body share the centre axis: a centred title over a start-aligned paragraph reads as misaligned (A12).
        KitText(
            title,
            Modifier.kitTag(tag?.let { "$it-title" }),
            style = kitStyle(theme.size_mobile_body, FontWeight.SemiBold, theme.text, RfMetrics.lineTitle),
            textAlign = TextAlign.Center
        )
        if (body.isNotEmpty()) {
            KitText(
                body,
                Modifier.kitTag(tag?.let { "$it-body" }),
                style = kitStyle(theme.size_body, FontWeight.Normal, theme.secondary, RfMetrics.lineBody),
                textAlign = TextAlign.Center
            )
        }
        if (action != null && onAction != null) {
            // Boards MOB-B01X and MOB-B12 use a compact outlined button sized to its label.
            if (compactAction) {
                KitButton(action, onAction, kind = KitButtonKind.Secondary, size = KitButtonSize.Compact, tag = actionTag)
            } else {
                KitButton(action, onAction, Modifier.fillMaxWidth(), tag = actionTag)
            }
        }
    }
}
