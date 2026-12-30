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
    val selfPrincipalId: String? = null,
    /** True when this row is the account's canonical Personal E2EE Notepad (`notepad:<43-char-base64url>`). */
    val isNotepad: Boolean = false,
    /** True when this conversation is pinned to the top of the conversation list (`conversation.pin`). */
    val pinned: Boolean = false,
    /** Optional sort rank among pinned conversations (`pin_order`). */
    val pinOrder: Long? = null,
    /** True when OS/in-app notifications and unread inflation are strictly suppressed for this row/event. */
    val notificationSuppressed: Boolean = false
)
/** Direct lookup payload of `conversation.notepad.get`. */
data class ConversationNotepadMetadata(
    val conversationId: String,
    val isNotepad: Boolean,
    val row: ConversationDirectoryEntry?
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
                decodeDirectoryRow(fields, row, requireId = true)
            }
            require(rows.map { it.id }.distinct().size == rows.size)
            CoreResult.Success(ConversationDirectoryMetadata(rows, fields.text(fields.root, "next_cursor")))
        }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }

    /** Reads `conversation.notepad.get` (`{conversation_id, is_notepad, conversation?}`). */
    fun notepad(reply: SecretReply): CoreResult<ConversationNotepadMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val nested = fields.field(fields.root, "conversation")?.takeIf { it.kind == 123 }
            val conversationId = fields.text(fields.root, "conversation_id")?.takeIf { it.isNotEmpty() && it.length <= 4096 }
                ?: nested?.let { fields.text(it, "id") }?.takeIf { it.isNotEmpty() && it.length <= 4096 }
                ?: throw IllegalArgumentException("missing notepad conversation_id")
            require(conversationId.startsWith(NOTEPAD_ID_PREFIX))
            val parsedRow = nested?.let {
                runCatching {
                    decodeDirectoryRow(fields, it, requireId = false, fallbackId = conversationId, strict = false)
                }.getOrNull()
            }
            CoreResult.Success(
                ConversationNotepadMetadata(
                    conversationId = conversationId,
                    isNotepad = true,
                    row = parsedRow
                )
            )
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

private const val NOTEPAD_ID_PREFIX = "notepad:"

private fun decodeDirectoryRow(
    fields: DisplayFields,
    row: ByteJson.Node,
    requireId: Boolean,
    fallbackId: String? = null,
    bodySuppressed: Boolean = false,
    strict: Boolean = true
): ConversationDirectoryEntry {
    val id = if (requireId) {
        requireNotNull(fields.text(row, "id", true))
    } else {
        fields.text(row, "id")?.takeIf { it.isNotEmpty() && it.length <= 4096 } ?: requireNotNull(fallbackId)
    }
    val kind = fields.text(row, "kind")
    val peerKind = runCatching { fields.text(row, "peer_kind") }.getOrNull()
    val explicitNotepad = runCatching { fields.optionalBoolean(row, "is_notepad") }.getOrNull() == true
    val isNotepad = id.startsWith(NOTEPAD_ID_PREFIX) || kind == "notepad" || peerKind == "notepad" || explicitNotepad
    val rowSuppressed = runCatching { fields.optionalBoolean(row, "notification_suppressed") }.getOrNull() == true
    val suppressed = isNotepad || bodySuppressed || rowSuppressed
    val parsedUnread = if (strict) {
        fields.unsigned(row, "unread_count")
    } else {
        runCatching { fields.unsigned(row, "unread_count") }.getOrDefault(0uL)
    }
    val parsedIsUnread = if (strict) {
        fields.boolean(row, "is_unread")
    } else {
        runCatching { fields.boolean(row, "is_unread") }.getOrDefault(false)
    }
    val archived = if (strict) {
        fields.boolean(row, "archived")
    } else {
        runCatching { fields.boolean(row, "archived") }.getOrDefault(false)
    }
    val hidden = if (strict) {
        fields.boolean(row, "hidden")
    } else {
        runCatching { fields.boolean(row, "hidden") }.getOrDefault(false)
    }
    val rawUnread = if (suppressed) 0uL else parsedUnread
    val rawIsUnread = if (suppressed) false else parsedIsUnread
    val pinned = runCatching { fields.optionalBoolean(row, "pinned") }.getOrNull() == true
    val pinOrder = runCatching { fields.optionalSigned(row, "pin_order") }.getOrNull()
    val participants = participantNames(fields, row)
    val preview = previewOf(fields, row)
    return ConversationDirectoryEntry(
        id = id,
        title = fields.text(row, "title"),
        unread = rawUnread,
        archived = archived,
        hidden = hidden,
        isUnread = rawIsUnread,
        lastActivity = fields.optionalSigned(row, "last_activity")?.takeIf { it != 0L }?.let(::normalizeEpochSeconds)?.takeIf { it != 0L },
        kind = if (isNotepad && kind.isNullOrBlank()) "notepad" else kind,
        participants = participants,
        muted = runCatching { fields.optionalBoolean(row, "muted") }.getOrNull() == true,
        peer = if (isNotepad) null else directPeer(fields, row),
        groupId = if (isNotepad) null else groupOf(fields, row),
        peerName = if (isNotepad) null else peerName(fields, row),
        previewKind = preview.kind,
        previewText = preview.text,
        previewVoiceNote = preview.voiceNote,
        previewDurationMs = preview.durationMs,
        previewDurationText = preview.durationText,
        peerPrincipalId = if (isNotepad) null else peerPrincipal(fields, row),
        peerVoiceCallCapable = if (isNotepad) false else peerVoiceCapable(fields, row),
        selfPrincipalId = selfPrincipal(fields, row),
        isNotepad = isNotepad,
        pinned = pinned,
        pinOrder = pinOrder,
        notificationSuppressed = suppressed
    )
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
    val bodySuppressed = body?.let { runCatching { fields.optionalBoolean(it, "notification_suppressed") }.getOrNull() } == true
    val row = when (topic) {
        "conversation.changed" -> body
        "message.received" -> body?.let { fields.field(it, "conversation") }?.takeIf { it.kind == 123 }
        else -> null
    }
    val id = row?.let { fields.text(it, "id") }?.takeIf { it.isNotEmpty() && it.length <= 4096 }
    when {
        row == null || id == null -> null
        fields.optionalBoolean(row, "removed") == true ->
            ConversationDirectoryEntry(
                id,
                null,
                0uL,
                archived = false,
                hidden = true,
                isUnread = false,
                lastActivity = null,
                isNotepad = id.startsWith(NOTEPAD_ID_PREFIX),
                notificationSuppressed = id.startsWith(NOTEPAD_ID_PREFIX) || bodySuppressed
            )
        else -> decodeDirectoryRow(fields, row, requireId = false, fallbackId = id, bodySuppressed = bodySuppressed)
    }
} catch (_: Exception) { null }

/** Normalizes millisecond epoch timestamps (> 100,000,000,000 in magnitude) to Unix seconds. */
private fun normalizeEpochSeconds(value: Long): Long =
    if (value > EPOCH_MILLIS_THRESHOLD || value < -EPOCH_MILLIS_THRESHOLD) value / MILLIS_PER_SECOND else value

private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L
