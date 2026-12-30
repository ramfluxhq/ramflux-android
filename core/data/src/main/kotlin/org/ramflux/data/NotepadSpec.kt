// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.text.Normalizer
import java.util.Locale

/**
 * Canonical constants and UTF-8 / locale helpers for the Built-in Personal E2EE Notepad
 * (`PERSONAL-NOTEPAD-SPEC-01` & `PERSONAL-NOTEPAD-CONTRACT-01`).
 */
object NotepadSpec {
    const val PREFIX = "notepad:"
    const val DEFAULT_TITLE = "Notepad"
    const val MAX_SOURCE_LABEL_BYTES = 256
    const val MAX_SOURCE_LABEL_UTF8_BYTES = MAX_SOURCE_LABEL_BYTES

    /** Canonical 6-locale Notepad titles matched by local and global search regardless of active UI locale. */
    val CANONICAL_TITLES: Set<String> = setOf(
        "Notepad",
        "记事本",
        "記事本",
        "メモ帳",
        "메모장",
        "Bloc de notas"
    )

    private val FOLDED_TITLES: List<String> = CANONICAL_TITLES.map(::fold)

    fun isNotepadId(id: String?): Boolean = id?.startsWith(PREFIX) == true

    /**
     * True when a non-blank search [query] matches any of the 6 canonical locale Notepad titles
     * (case- and width-insensitive NFKC substring match).
     */
    fun matchesTitleQuery(query: String): Boolean {
        val needle = fold(query.trim())
        if (needle.isEmpty()) return false
        return FOLDED_TITLES.any { title -> title.contains(needle) || needle.contains(title) }
    }

    /**
     * Cleans and truncates a raw source display name (e.g. `"QA-Bot-R4"` or `"QA-Group-R4"`) to at most
     * [MAX_SOURCE_LABEL_BYTES] UTF-8 bytes on a code-point boundary, stripping control characters.
     * Never adds `"Saved from "` prefix (Core stores the raw display name and UI formats `"Saved from %1$s"`).
     */
    fun sanitizeSourceLabel(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                i += Character.charCount(cp)
                if (!Character.isISOControl(cp)) appendCodePoint(cp)
            }
        }.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.toByteArray(Charsets.UTF_8).size <= MAX_SOURCE_LABEL_BYTES) return cleaned
        val out = StringBuilder()
        var usedBytes = 0
        var idx = 0
        while (idx < cleaned.length) {
            val cp = cleaned.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val chunk = cleaned.substring(idx, idx + charCount)
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (usedBytes + chunkBytes > MAX_SOURCE_LABEL_BYTES) break
            out.append(chunk)
            usedBytes += chunkBytes
            idx += charCount
        }
        return out.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
}
