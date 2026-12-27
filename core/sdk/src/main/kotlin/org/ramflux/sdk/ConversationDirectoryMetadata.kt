// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

data class ConversationDirectoryEntry(
    val id: String,
    val title: String?,
    val unread: ULong,
    val archived: Boolean,
    val hidden: Boolean,
    val isUnread: Boolean,
    val lastActivity: Long?,
    val kind: String? = null,
    val participants: List<String> = emptyList(),
    val muted: Boolean = false,
    /** The recipient root commitment of a direct conversation's route (public); null for groups and unknown. */
    val peer: String? = null,
    /** The group of a group conversation (public id, needed to address group sends); null for direct rows. */
    val groupId: String? = null,
    /** The direct peer's display name as the SDK resolves it (`peer_display_name`); null for groups and unknown. */
    val peerName: String? = null,
    /** The row's `preview.kind` (`text`, `attachment`, `voice_note`, `system`, `unsupported`); null when the row has no preview. */
    val previewKind: String? = null,
    /** The row's `preview.text`: plain stored text of the last visible message, bounded by core; null for non-text kinds. */
    val previewText: String? = null,
    /** True when `preview.kind == "voice_note"` or `preview.voice_note == true`. */
    val previewVoiceNote: Boolean = false,
    /** Positive voice-note length in milliseconds from `preview.duration_ms`, when declared. */
    val previewDurationMs: Long? = null,
    /** Pre-formatted duration string (e.g. `"0:12"`) from `preview.duration_text`, when declared. */
    val previewDurationText: String? = null,
    /** Direct peer's `peer_principal_id`, when projected on the conversation row. */
    val peerPrincipalId: String? = null,
    /** True when the conversation row directly advertises `voice_call_capable: true`. */
    val peerVoiceCallCapable: Boolean = false,
    /** Local account's own `self_principal_id` when projected on the conversation row, never treated as a direct peer. */
    val selfPrincipalId: String? = null
)
/** One event of the directory topics; [row] is null when the frame carries no usable row. */
data class ConversationDirectoryEvent(val topic: String?, val row: ConversationDirectoryEntry?)
data class ConversationDirectoryMetadata(val rows: List<ConversationDirectoryEntry>, val nextCursor: String?)
object ConversationDirectoryMetadataReader {
    /** No routing records, keys, peer credentials or message ciphertext are materialized. */
    fun read(reply: SecretReply): CoreResult<ConversationDirectoryMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val rows = fields.rows("conversations").map { row ->
                val participants = participantNames(fields, row)
                val preview = previewOf(fields, row)
                ConversationDirectoryEntry(requireNotNull(fields.text(row, "id", true)), fields.text(row, "title"),
                    fields.unsigned(row, "unread_count"), fields.boolean(row, "archived"), fields.boolean(row, "hidden"),
                    fields.boolean(row, "is_unread"),
                    fields.optionalSigned(row, "last_activity")?.takeIf { it != 0L }?.let(::normalizeEpochSeconds)?.takeIf { it != 0L },
                    fields.text(row, "kind"), participants, fields.optionalBoolean(row, "muted") == true, directPeer(fields, row),
                    groupOf(fields, row), peerName(fields, row), preview.kind, preview.text,
                    previewVoiceNote = preview.voiceNote,
                    previewDurationMs = preview.durationMs,
                    previewDurationText = preview.durationText,
                    peerPrincipalId = peerPrincipal(fields, row),
                    peerVoiceCallCapable = peerVoiceCapable(fields, row),
                    selfPrincipalId = selfPrincipal(fields, row))
            }
            require(rows.map { it.id }.distinct().size == rows.size)
            CoreResult.Success(ConversationDirectoryMetadata(rows, fields.text(fields.root, "next_cursor")))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /**
     * The topic of one directory event and the row it carries: the body of `conversation.changed`, or
     * the `conversation` field of `message.received`. The row is null when the frame has none that is
     * usable (the caller reloads). A `{"id":…,"removed":true}` body becomes a hidden row.
     */
    fun change(reply: SecretReply): ConversationDirectoryEvent = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val topic = fields.text(fields.root, "method")
            ConversationDirectoryEvent(topic, eventRow(fields, topic))
        }
    } catch (_: Exception) { ConversationDirectoryEvent(null, null) }
    finally { reply.close() }
}

/** The recipient commitment of a direct route; a route that does not read is omitted, never a failure. */
private fun directPeer(fields: DisplayFields, row: ByteJson.Node): String? = try {
    fields.field(row, "direct_route")?.takeIf { it.kind == 123 }
        ?.let { fields.text(it, "recipient_principal_commitment") }?.takeIf { it.length in 1..128 }
} catch (_: Exception) {
    null
}

/** The SDK's name of a direct peer (CHAT-ACTIONS-01); a value that does not read is omitted, never a failure. */
private fun peerName(fields: DisplayFields, row: ByteJson.Node): String? = try {
    fields.field(row, "peer_display_name")?.takeIf { it.kind == 34 }?.let { fields.text(row, "peer_display_name") }
        ?.takeIf { it.isNotBlank() && it.length <= 256 }
} catch (_: Exception) {
    null
}

private fun peerPrincipal(fields: DisplayFields, row: ByteJson.Node): String? = try {
    fields.field(row, "peer_principal_id")?.takeIf { it.kind == 34 }?.let { fields.text(row, "peer_principal_id") }
        ?.takeIf { it.isNotBlank() && it.length <= 256 }
} catch (_: Exception) {
    null
}

private fun selfPrincipal(fields: DisplayFields, row: ByteJson.Node): String? = try {
    fields.field(row, "self_principal_id")?.takeIf { it.kind == 34 }?.let { fields.text(row, "self_principal_id") }
        ?.takeIf { it.isNotBlank() && it.length <= 256 }
} catch (_: Exception) {
    null
}

private fun peerVoiceCapable(fields: DisplayFields, row: ByteJson.Node): Boolean {
    if (runCatching { fields.optionalBoolean(row, "voice_call_capable") }.getOrNull() == true) return true
    if (runCatching { fields.optionalBoolean(row, "peer_voice_call_capable") }.getOrNull() == true) return true
    val route = runCatching { fields.field(row, "direct_route")?.takeIf { it.kind == 123 } }.getOrNull() ?: return false
    return runCatching { fields.optionalBoolean(route, "voice_call_capable") }.getOrNull() == true
}

private data class PreviewFields(
    val kind: String? = null,
    val text: String? = null,
    val voiceNote: Boolean = false,
    val durationMs: Long? = null,
    val durationText: String? = null,
)

/**
 * The row's `preview` object (`{kind, text?, voice_note?, duration_ms?, duration_text?, at}`, core `list_facts.rs`).
 * A preview that does not read is omitted, never a failure: the row then lists without a preview line.
 */
private fun previewOf(fields: DisplayFields, row: ByteJson.Node): PreviewFields = try {
    val node = fields.field(row, "preview")?.takeIf { it.kind == 123 }
    if (node == null) {
        PreviewFields()
    } else {
        val kind = fields.text(node, "kind")?.takeIf { it.length <= 32 }
        val text = fields.text(node, "text")?.takeIf { it.length <= 1024 }
        val voiceFlag = runCatching { fields.optionalBoolean(node, "voice_note") }.getOrNull() == true
        val durationMs = runCatching { fields.optionalUnsigned(node, "duration_ms") }.getOrNull()
            ?.takeIf { it in 1L..86_400_000L }
        val durationText = fields.text(node, "duration_text")?.takeIf { it.isNotBlank() && it.length <= 32 }
        PreviewFields(
            kind = kind,
            text = text,
            voiceNote = kind == "voice_note" || voiceFlag,
            durationMs = durationMs,
            durationText = durationText,
        )
    }
} catch (_: Exception) {
    PreviewFields()
}

/** The `group_id` of a row; a value that does not read is omitted, never a failure. */
private fun groupOf(fields: DisplayFields, row: ByteJson.Node): String? = try {
    fields.field(row, "group_id")?.takeIf { it.kind == 34 }?.let { fields.text(row, "group_id") }?.takeIf { it.length in 1..256 }
} catch (_: Exception) {
    null
}

/** A participants array that does not fit is omitted. The row and the rest of the page still list. */
private fun participantNames(fields: DisplayFields, row: ByteJson.Node): List<String> {
    val field = fields.field(row, "participants") ?: return emptyList()
    if (field.kind != 91) return emptyList()
    return try {
        fields.texts(row, "participants", bound = 1024, minimum = 0, maximum = 256)
    } catch (_: Exception) {
        emptyList()
    }
}

private fun eventRow(fields: DisplayFields, topic: String?): ConversationDirectoryEntry? = try {
    val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 }
    val row = when (topic) {
        "conversation.changed" -> body
        "message.received" -> body?.let { fields.field(it, "conversation") }?.takeIf { it.kind == 123 }
        else -> null
    }
    val id = row?.let { fields.text(it, "id") }?.takeIf { it.isNotEmpty() && it.length <= 4096 }
    when {
        row == null || id == null -> null
        fields.optionalBoolean(row, "removed") == true ->
            ConversationDirectoryEntry(id, null, 0uL, archived = false, hidden = true, isUnread = false, lastActivity = null)
        else -> {
            val preview = previewOf(fields, row)
            ConversationDirectoryEntry(id, fields.text(row, "title"), fields.unsigned(row, "unread_count"), fields.boolean(row, "archived"),
                fields.boolean(row, "hidden"), fields.boolean(row, "is_unread"),
                fields.optionalSigned(row, "last_activity")?.takeIf { it != 0L }?.let(::normalizeEpochSeconds)?.takeIf { it != 0L },
                fields.text(row, "kind"), participantNames(fields, row), fields.optionalBoolean(row, "muted") == true,
                peer = directPeer(fields, row), groupId = groupOf(fields, row), peerName = peerName(fields, row),
                previewKind = preview.kind, previewText = preview.text,
                previewVoiceNote = preview.voiceNote, previewDurationMs = preview.durationMs,
                previewDurationText = preview.durationText,
                peerPrincipalId = peerPrincipal(fields, row),
                peerVoiceCallCapable = peerVoiceCapable(fields, row),
                selfPrincipalId = selfPrincipal(fields, row))
        }
    }
} catch (_: Exception) { null }

/** Normalizes millisecond epoch timestamps (> 100,000,000,000 in magnitude) to Unix seconds. */
private fun normalizeEpochSeconds(value: Long): Long =
    if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L
