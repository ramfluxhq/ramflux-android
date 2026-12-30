// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** One item returned by `search.query` (`SearchPage.items[]`). */
data class SearchHitMetadata(
    val id: String,
    val kind: String,
    val conversationId: String,
    val messageId: String? = null,
    val groupId: String? = null,
    val timestamp: Long? = null,
    val title: String? = null,
    val snippet: String? = null,
    val isNotepad: Boolean = false
) {
    override fun toString() = "SearchHitMetadata(<redacted>)"
}

/** Decoded `search.query` page (`{items, next_cursor?, incomplete?}`). */
data class SearchPageMetadata(
    val items: List<SearchHitMetadata>,
    val nextCursor: String? = null,
    val incomplete: Boolean = false,
) {
    override fun toString() = "SearchPageMetadata(count=${items.size})"
}

object SearchMetadataReader {
    private const val MAX_ITEMS = 100
    private const val MAX_ID_BYTES = 256
    private const val MAX_SNIPPET_BYTES = 2048

    fun read(reply: SecretReply): CoreResult<SearchPageMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val arrayField = when {
                fields.field(fields.root, "items")?.kind == 91 -> "items"
                fields.field(fields.root, "hits")?.kind == 91 -> "hits"
                fields.field(fields.root, "results")?.kind == 91 -> "results"
                else -> null
            }
            val rows = if (arrayField != null) fields.rows(arrayField, MAX_ITEMS) else emptyList()
            val items = rows.mapNotNull { row ->
                val conversationId = cleanText(fields, row, "conversation_id", MAX_ID_BYTES)
                    ?: cleanText(fields, row, "id", MAX_ID_BYTES)?.takeIf { it.startsWith("notepad:") || it.startsWith("dm:") || it.startsWith("mls:") }
                    ?: return@mapNotNull null
                val id = cleanText(fields, row, "id", MAX_ID_BYTES) ?: conversationId
                val kind = cleanText(fields, row, "kind", 32) ?: "message"
                val messageId = cleanText(fields, row, "message_id", MAX_ID_BYTES)
                val groupId = cleanText(fields, row, "group_id", MAX_ID_BYTES)
                val timestamp = runCatching { fields.optionalSigned(row, "timestamp") }.getOrNull()
                val title = cleanText(fields, row, "title", MAX_ID_BYTES)
                val snippet = cleanText(fields, row, "snippet", MAX_SNIPPET_BYTES)
                    ?: cleanText(fields, row, "excerpt", MAX_SNIPPET_BYTES)
                    ?: cleanText(fields, row, "text", MAX_SNIPPET_BYTES)
                val isNotepad = runCatching { fields.optionalBoolean(row, "is_notepad") }.getOrNull() == true ||
                    conversationId.startsWith("notepad:")
                SearchHitMetadata(
                    id = id,
                    kind = kind,
                    conversationId = conversationId,
                    messageId = messageId,
                    groupId = groupId,
                    timestamp = timestamp,
                    title = title,
                    snippet = snippet,
                    isNotepad = isNotepad
                )
            }
            val nextCursor = cleanText(fields, fields.root, "next_cursor", MAX_ID_BYTES)
            val incomplete = runCatching { fields.optionalBoolean(fields.root, "incomplete") }.getOrNull() == true
            CoreResult.Success(SearchPageMetadata(items = items, nextCursor = nextCursor, incomplete = incomplete))
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    private fun cleanText(fields: DisplayFields, node: ByteJson.Node, key: String, maxBytes: Int): String? =
        runCatching { fields.text(node, key) }.getOrNull()?.takeIf {
            it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= maxBytes
        }
}
