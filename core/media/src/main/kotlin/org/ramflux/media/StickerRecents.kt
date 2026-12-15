// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import org.ramflux.data.StickerGuard

/** Stable `(packId, stickerId)` pair for local sticker recents. */
@Immutable
data class StickerRef(val packId: String, val stickerId: String) {
    val key: String get() = "$packId/$stickerId"
}

/**
 * Local device-only store of up to [MAX_RECENTS] recently sent stickers.
 * Persists only non-sensitive curated pack/sticker ids in private SharedPreferences.
 */
object StickerRecents {
    const val MAX_RECENTS = 16
    private const val PREFS_NAME = "ramflux_sticker_recents"
    private const val KEY_ITEMS = "recent_stickers"
    private const val ENTRY_SEP = ","
    private const val PART_SEP = "/"

    fun load(context: Context): List<StickerRef> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "")
            .orEmpty()
        return parse(raw)
    }

    fun record(context: Context, packId: String, stickerId: String): List<StickerRef> {
        val current = load(context)
        val updated = push(current, packId, stickerId)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit {
                putString(KEY_ITEMS, encode(updated))
            }
        return updated
    }

    fun push(current: List<StickerRef>, packId: String, stickerId: String, max: Int = MAX_RECENTS): List<StickerRef> {
        if (!StickerGuard.isValidId(packId) || !StickerGuard.isValidId(stickerId)) return current.take(max)
        val next = StickerRef(packId, stickerId)
        return (listOf(next) + current.filterNot { it == next }).take(max)
    }

    fun parse(raw: String): List<StickerRef> {
        if (raw.isBlank()) return emptyList()
        return raw.split(ENTRY_SEP)
            .mapNotNull { entry ->
                val parts = entry.split(PART_SEP)
                if (parts.size != 2) return@mapNotNull null
                val packId = parts[0].trim()
                val stickerId = parts[1].trim()
                if (StickerGuard.isValidId(packId) && StickerGuard.isValidId(stickerId)) {
                    StickerRef(packId, stickerId)
                } else {
                    null
                }
            }
            .distinct()
            .take(MAX_RECENTS)
    }

    fun encode(items: List<StickerRef>): String = items.take(MAX_RECENTS).joinToString(ENTRY_SEP) { it.key }
}
