// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** [ai] is the SDK-verified AI marker (`verified_classification` = `ai_agent`); a person and an unknown class read false. */
data class ContactDisplayEntry(
    val id: String,
    val principal: String,
    val name: String?,
    val relation: String,
    val blocked: Boolean,
    val verified: Boolean,
    val root: String? = null,
    val ai: Boolean = false,
    val requestState: String? = null,
    val requestId: String? = null,
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "ContactDisplayEntry(<redacted>)"
}
data class ContactRequestDisplayEntry(
    val id: String,
    val principal: String,
    val name: String?,
    val direction: String,
    val state: String,
    val note: String?,
    val count: ULong,
    val expiresAt: Long,
    val root: String? = null,
    val ai: Boolean = false,
    val voiceCallCapable: Boolean = false
) {
    override fun toString() = "ContactRequestDisplayEntry(<redacted>)"
}
object ContactDirectoryMetadataReader {
    /**
     * `contact.list` and `contact.requests.list` are unpaged. A row is far above 100 bytes, so one 1 MiB
     * frame (the [ByteJson] ceiling) runs out before this bound; it only guards the id uniqueness check.
     */
    const val MAX_ROWS = 10_000

    suspend fun contacts(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default): CoreResult<List<ContactDisplayEntry>> = ListReplyDecoder.decode(reply, dispatcher) { fields, chunks ->
        chunks.map(fields.rows("contacts", MAX_ROWS)) { row ->
            ContactDisplayEntry(
                id = requireNotNull(fields.text(row, "link_id", true)),
                principal = requireNotNull(fields.text(row, "principal_id", true)),
                name = fields.text(row, "display_name"),
                relation = requireNotNull(fields.text(row, "state", true)),
                blocked = fields.boolean(row, "blocked"),
                verified = fields.boolean(row, "verified"),
                root = fields.text(row, "root_commitment"),
                ai = aiMarker(fields, row),
                requestState = fields.text(row, "request_state"),
                requestId = fields.text(row, "request_id"),
                voiceCallCapable = runCatching { fields.optionalBoolean(row, "voice_call_capable") }.getOrNull() == true
            )
        }.also { rows -> require(rows.map { it.id }.distinct().size == rows.size) }
    }
    suspend fun requests(reply: SecretReply, dispatcher: CoroutineDispatcher = Dispatchers.Default): CoreResult<List<ContactRequestDisplayEntry>> = ListReplyDecoder.decode(reply, dispatcher) { fields, chunks ->
        chunks.map(fields.rows("requests", MAX_ROWS)) { row ->
            val direction = requireNotNull(fields.text(row, "direction", true))
            require(direction in setOf("inbound", "outbound"))
            ContactRequestDisplayEntry(
                requireNotNull(fields.text(row, "request_id", true)),
                requireNotNull(fields.text(row, "principal_id", true)),
                fields.text(row, "display_name"),
                direction,
                requireNotNull(fields.text(row, "state", true)),
                fields.text(row, "note"),
                fields.unsigned(row, "message_count"),
                requireNotNull(fields.optionalSigned(row, "expires_at")),
                fields.text(row, "root_commitment"),
                aiMarker(fields, row),
                runCatching { fields.optionalBoolean(row, "voice_call_capable") }.getOrNull() == true
            )
        }.also { rows -> require(rows.map { it.id to it.direction }.distinct().size == rows.size) }
    }
}

/** The SDK-verified class of a person row (AP-10): only verified AI markers set [ai]; `person` and unverified rows do not. */
internal fun aiMarker(fields: DisplayFields, row: ByteJson.Node): Boolean = try {
    fields.optionalBoolean(row, "ai_flag") == true ||
        fields.text(row, "verified_classification") == "ai_agent" ||
        (
            fields.optionalBoolean(row, "kind_verified") == true &&
                fields.text(row, "kind_asserted") in setOf("headless_ai", "ai_agent", "agent")
            )
} catch (_: Exception) {
    false
}
