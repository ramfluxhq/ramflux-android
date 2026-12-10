// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/**
 * Recognizes the MLS group invite deep link (`ramflux://group/join?l=...`).
 * The payload `l` is opaque to the client: it is NEVER parsed, NEVER logged, and NEVER shown in notifications.
 * The verbatim string is handed directly to `group.join`.
 */
object MlsGroupDeepLink {
    const val SCHEME = "ramflux"
    const val HOST = "group"
    const val PATH = "/join"
    const val PREFIX = "ramflux://group/join?l="
    private const val JOIN_PREFIX = "ramflux://group/join?"
    private const val MAX_LINK_LENGTH = 4096

    /** True when [text] is a trimmed MLS group invite deep link (without parsing the opaque payload). */
    fun isGroupJoinLink(text: String?): Boolean = extract(text) != null

    /** True when [text] starts with the MLS group join link prefix (case-insensitive) or is a valid join deep link. */
    fun startsWithJoinLink(text: String?): Boolean {
        val trimmed = text?.trim() ?: return false
        return trimmed.startsWith(JOIN_PREFIX, ignoreCase = true) || isGroupJoinLink(trimmed)
    }

    /** Returns the trimmed verbatim deep link if [text] starts with [PREFIX] and has a non-empty opaque payload; else null. */
    fun extract(text: String?): String? {
        val trimmed = text?.trim() ?: return null
        if (!trimmed.startsWith(PREFIX)) return null
        if (trimmed.length <= PREFIX.length || trimmed.length > MAX_LINK_LENGTH) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
        return trimmed
    }

    /** Wraps a raw invite link in the deep-link prefix if it does not already start with [PREFIX]. */
    fun asDeepLink(link: String): String {
        val trimmed = link.trim()
        return if (trimmed.startsWith(PREFIX)) trimmed else PREFIX + java.net.URLEncoder.encode(trimmed, "UTF-8")
    }
}
