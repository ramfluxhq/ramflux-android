// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

/** Active `@query` mention token anchored at [atIndex] through the cursor at [endIndex]. */
internal data class ActiveMentionQuery(
    val atIndex: Int,
    val endIndex: Int,
    val query: String
) {
    override fun toString() = "ActiveMentionQuery(<redacted>)"
}

/**
 * Telegram-style inline `@` mention token detection, candidate filtering, inline replacement, and
 * structured anchor extraction for MLS group chats.
 */
internal object MlsMentionAutocomplete {
    const val AT = '@'
    const val SPACE = ' '

    /**
     * Returns the active `@query` token ending at [cursor], or null when no valid trigger is active.
     *
     * Rules:
     * - `@` triggers ONLY at index 0 or immediately after whitespace (including newline).
     * - Negative control: `user@example.com` returns null because `@` is preceded by a non-whitespace char.
     * - There must be zero whitespace/newline characters between `@` and [cursor].
     */
    fun activeQuery(text: String, cursor: Int = text.length): ActiveMentionQuery? {
        if (text.isEmpty() || cursor <= 0 || cursor > text.length) return null
        var i = cursor - 1
        while (i >= 0) {
            val ch = text[i]
            if (ch == AT) {
                val boundaryOk = i == 0 || text[i - 1].isWhitespace()
                return if (boundaryOk) {
                    ActiveMentionQuery(atIndex = i, endIndex = cursor, query = text.substring(i + 1, cursor))
                } else {
                    null
                }
            }
            if (ch.isWhitespace()) return null
            i--
        }
        return null
    }

    /**
     * Filters non-self mention candidates case-insensitively by display name, optional handle, or anchor
     * prefix fallback when [query] is non-empty. Empty [query] returns all candidates.
     */
    fun filterCandidates(candidates: List<MentionRow>, query: String): List<MentionRow> {
        val needle = query.trim()
        if (needle.isEmpty()) return candidates
        return candidates.filter { row ->
            val displayMatch = row.display?.contains(needle, ignoreCase = true) == true
            val handleMatch = row.handle?.contains(needle, ignoreCase = true) == true
            val anchorMatch = row.anchor.startsWith(needle, ignoreCase = true)
            displayMatch || handleMatch || anchorMatch
        }
    }

    /**
     * Replaces ONLY the active `@query` span (`active.atIndex..active.endIndex`) with `@<display> `
     * (with trailing ASCII space) and returns the updated draft paired with the new cursor offset.
     */
    fun replace(text: String, active: ActiveMentionQuery, display: String): Pair<String, Int> {
        val safeStart = active.atIndex.coerceIn(0, text.length)
        val safeEnd = active.endIndex.coerceIn(safeStart, text.length)
        val insertedLength = 1 + display.length + 1
        val updated = buildString(text.length - (safeEnd - safeStart) + insertedLength) {
            append(text, 0, safeStart)
            append(AT)
            append(display)
            append(SPACE)
            append(text, safeEnd, text.length)
        }
        return updated to (safeStart + insertedLength)
    }

    /** Extracts every unique anchor whose `@<display>` token still appears in [text]. */
    fun extractMentionedAnchors(text: String, picked: Map<String, String>): List<String> {
        if (text.isEmpty() || picked.isEmpty()) return emptyList()
        return picked.entries
            .asSequence()
            .filter { (_, display) ->
                if (display.isEmpty()) {
                    false
                } else {
                    val token = buildString(display.length + 1) {
                        append(AT)
                        append(display)
                    }
                    text.contains(token)
                }
            }
            .map { it.key }
            .distinct()
            .toList()
    }
}
