// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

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

/** The glyph of SAS index [index]; an out-of-range index shows its number instead of a guess. */
fun sasGlyph(index: Int): String {
    val point = SAS_CODE_POINTS.getOrNull(index) ?: return index.toString()
    val glyph = String(Character.toChars(point))
    return if (index in SAS_PRESENTATION) glyph + Char(0xFE0F) else glyph
}
