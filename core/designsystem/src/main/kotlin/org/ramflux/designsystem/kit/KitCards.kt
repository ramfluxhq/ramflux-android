// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import org.ramflux.designsystem.LocalRFTheme

/** The tone of a status pill on a card: done is success, waiting on the person is warning, failed is danger. */
enum class KitStatusTone { Neutral, Success, Warning, Danger }

/** A compact capsule that names a card's state in its tone (rule 2.4-6). */
@Composable
fun KitStatusPill(label: String, tone: KitStatusTone, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    val (fill, ink) = when (tone) {
        KitStatusTone.Success -> theme.success_bg to theme.success
        KitStatusTone.Warning -> theme.warning_bg to theme.warning
        KitStatusTone.Danger -> theme.danger_bg to theme.danger
        KitStatusTone.Neutral -> theme.surface to theme.secondary
    }
    Box(
        modifier
            .background(fill, shapeOf(theme.radius_chip))
            .kitTag(tag)
            .padding(horizontal = dp(RfMetrics.tagPadH), vertical = dp(RfMetrics.tagPadV)),
        contentAlignment = Alignment.Center
    ) {
        KitText(label, style = kitStyle(theme.size_meta, FontWeight.Medium, ink, RfMetrics.lineTitle), maxLines = 1)
    }
}

/**
 * A left-aligned disclosure row in a card ("View all steps (3)"): secondary meta-size text with a chevron, 32 dp tall and as
 * wide as the card, so it never reads as a button competing with the card's title. [tag] names the touch target and
 * `"$tag-frame"` the drawn row.
 */
@Composable
fun KitDisclosureRow(label: String, expanded: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, tag: String? = null) {
    val theme = LocalRFTheme.current
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = dp(DISCLOSURE_HEIGHT))
            .clip(shapeOf(theme.radius_sm))
            .clickable(role = Role.Button, onClick = onClick)
            .kitTag(tag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.fillMaxWidth().kitTag(tag?.let { "$it-frame" }),
            horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.bubbleGap)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KitText(
                label,
                Modifier.weight(1f, fill = false),
                style = kitStyle(theme.size_secondary, FontWeight.Normal, theme.secondary, RfMetrics.lineTitle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            KitIcon(if (expanded) "chevron-down" else "chevron-right", DISCLOSURE_ICON, theme.secondary)
        }
    }
}

/** The monospace style of tool names, commands and results on cards. */
fun kitMonoStyle(size: Float, color: Color, weight: FontWeight = FontWeight.Normal, line: Float = RfMetrics.lineSecondary): TextStyle =
    kitStyle(size, weight, color, line, RfFonts.mono)

private const val DISCLOSURE_HEIGHT = 32f
private const val DISCLOSURE_ICON = 14f
