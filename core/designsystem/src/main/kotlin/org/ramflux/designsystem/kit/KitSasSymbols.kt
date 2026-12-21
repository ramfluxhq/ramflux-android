// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import org.ramflux.core.designsystem.R
import org.ramflux.designsystem.LocalRFTheme

/** The SDK's short-authentication-string table (`ramflux-crypto` `custody/pairing/sas.rs`), by index, as code points. */
private val SAS_CODE_POINTS = intArrayOf(
    0x1F436, 0x1F431, 0x1F981, 0x1F434, 0x1F984, 0x1F437, 0x1F418, 0x1F430,
    0x1F43C, 0x1F413, 0x1F427, 0x1F422, 0x1F41F, 0x1F419, 0x1F98B, 0x1F337,
    0x1F333, 0x1F335, 0x1F344, 0x1F30F, 0x1F319, 0x2601, 0x1F525, 0x1F34C,
    0x1F34E, 0x1F353, 0x1F33D, 0x1F355, 0x1F382, 0x2764, 0x1F600, 0x1F916,
    0x1F3A9, 0x1F453, 0x1F527, 0x1F385, 0x1F44D, 0x2602, 0x231B, 0x23F0,
    0x1F381, 0x1F4A1, 0x1F4D5, 0x270F, 0x1F4CE, 0x2702, 0x1F512, 0x1F511,
    0x1F528, 0x260E, 0x1F3C1, 0x1F682, 0x1F6B2, 0x2708, 0x1F680, 0x1F3C6,
    0x26BD, 0x1F3B8, 0x1F3BA, 0x1F514, 0x2693, 0x1F3A7, 0x1F4C1, 0x1F4CC
)

/** Entries the SDK table writes with the emoji presentation selector (U+FE0F). */
private val SAS_PRESENTATION = setOf(21, 29, 37, 43, 45, 49, 53)

private const val SAS_MAX_ITEMS_PER_ROW = 4
private const val TAG_DASH = "-"

/** The glyph of SAS index [index]; an out-of-range index shows its number instead of a guess. */
fun sasGlyph(index: Int): String {
    val point = SAS_CODE_POINTS.getOrNull(index) ?: return index.toString()
    val glyph = String(Character.toChars(point))
    return if (index in SAS_PRESENTATION) glyph + Char(0xFE0F) else glyph
}

/**
 * Formats the accessible TalkBack description for one SAS symbol combining its localized name
 * and 1-based number (for example `"Pencil, 44"` for index 43).
 */
fun sasSymbolDescription(index: Int, names: Array<String>, formatPair: (String, Int) -> String, formatFallback: (Int) -> String): String {
    val number = index + 1
    val label = names.getOrNull(index)?.takeIf { it.isNotBlank() }
    return if (label != null) formatPair(label, number) else formatFallback(number)
}

/**
 * Renders the 7 pairing SAS symbols as unified emoji + 1-based number cards in a centered responsive grid.
 * Each card merges semantics into a single localized description (`"<name>, <number>"`) so TalkBack announces
 * each symbol once without splitting digits or repeating the glyph.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KitSasSymbols(indices: List<Int>, modifier: Modifier = Modifier, tag: String = "sas-symbols", prefix: String = "sas-symbol") {
    val theme = LocalRFTheme.current
    val names = stringArrayResource(R.array.kit_sas_emoji_names)
    val tileShape = shapeOf(theme.radius_card)
    FlowRow(
        modifier = modifier.kitTag(tag),
        horizontalArrangement = Arrangement.spacedBy(dp(RfMetrics.sasGap), Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.sasGap)),
        maxItemsInEachRow = SAS_MAX_ITEMS_PER_ROW
    ) {
        indices.forEachIndexed { position, index ->
            val number = index + 1
            val label = names.getOrNull(index)?.takeIf { it.isNotBlank() }
            val description = if (label != null) {
                stringResource(R.string.kit_sas_symbol_description, label, number)
            } else {
                stringResource(R.string.kit_sas_symbol_fallback, number)
            }
            Column(
                modifier = Modifier
                    .widthIn(min = dp(RfMetrics.sasTileMin))
                    .clip(tileShape)
                    .background(theme.surface)
                    .border(dp(RfMetrics.stroke), theme.line, tileShape)
                    .kitTag(prefix + TAG_DASH + position)
                    .semantics(mergeDescendants = true) { contentDescription = description }
                    .padding(horizontal = dp(RfMetrics.sasTilePadH), vertical = dp(RfMetrics.sasTilePadV)),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(dp(RfMetrics.sasTileGap))
            ) {
                KitText(
                    sasGlyph(index),
                    modifier = Modifier.clearAndSetSemantics {},
                    style = kitStyle(RfMetrics.sasEmojiSize, FontWeight.Normal, theme.text, RfMetrics.lineTight)
                )
                KitText(
                    number.toString(),
                    modifier = Modifier.clearAndSetSemantics {},
                    style = kitStyle(theme.size_meta, FontWeight.SemiBold, theme.secondary, RfMetrics.lineTight, family = RfFonts.mono)
                )
            }
        }
    }
}
