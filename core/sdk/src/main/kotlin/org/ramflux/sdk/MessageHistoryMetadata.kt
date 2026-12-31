// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import java.text.BreakIterator

sealed interface TimelineMetadata {
    val id: String
    val conversationId: String
    val createdAt: Long?
    val hlcMs: Long? get() = null
}
data class TimelineReaction(
    val token: String,
    val count: Int,
    val mine: Boolean = false,
    val actors: List<String> = emptyList(),
) {
    override fun toString() = "TimelineReaction(<redacted>)"
}
data class TimelineReceipt(val deviceId: String, val state: String) {
    override fun toString() = "TimelineReceipt(<redacted>)"
}
data class MessageHistoryEntry(
    override val id: String,
    override val conversationId: String,
    val sender: String?,
    val own: Boolean,
    val deleted: Boolean,
    val text: String?,
    override val createdAt: Long? = null,
    val revision: Long = 0,
    val edited: Boolean = false,
    val reactions: List<TimelineReaction> = emptyList(),
    val receipts: List<TimelineReceipt> = emptyList(),
    val replyTo: String? = null,
    val replyPreview: String? = null,
    val placeholder: Boolean = false,
    val service: Boolean = false,
    val attachments: List<TimelineAttachment> = emptyList(),
    /** The author's account anchor (root commitment), for naming the author of a group message. */
    val senderRoot: String? = null,
    /** A service row's action without its `SERVICE_` prefix, lower case (`member_added`, ...); null otherwise. */
    val serviceAction: String? = null,
    /** Millisecond hybrid logical clock timestamp from `hlc_ms`, when present. */
    override val hlcMs: Long? = null,
    /** Top-level or media-derived voice note metadata. */
    val voiceNote: TimelineVoiceNote? = null,
    /** Monotonic played marker from `voice_played` on the read-model row. */
    val voicePlayed: Boolean = false,
    /** Hydrated on-device speech-to-text transcript (`voice_transcript`), when cached in the account vault. */
    val voiceTranscript: VoiceTranscriptMetadata? = null,
    /** Optional raw provenance label projected by Core on saved Notepad notes (`source_label`). */
    val sourceLabel: String? = null,
) : TimelineMetadata {
    override fun toString() = "MessageHistoryEntry(<redacted>)"
}

/** Top-level `voice_note` projection on a `message.read` row. */
data class TimelineVoiceNote(
    val objectId: String? = null,
    val mimeType: String,
    val size: Long,
    val durationMs: Long? = null,
    val durationText: String? = null,
    val waveform: List<Int> = emptyList(),
) {
    override fun toString() = "TimelineVoiceNote(<redacted>)"
}

/** An inline preview carried in the read model; at most 64 KiB, 1..4096 px per side. */
class TimelineThumbnail(val mimeType: String, val width: Int, val height: Int, val bytes: ByteArray) {
    override fun toString() = "TimelineThumbnail(<redacted>)"
}

/** One `content.message.media[]` reference of a message row. Key material never reaches the host. */
data class TimelineAttachment(
    val index: Int,
    val mimeType: String,
    val fileName: String,
    val size: Long,
    val thumbnail: TimelineThumbnail?,
    val expiresAt: Long?,
    /** Pixel size of the sent picture or video, when the sender declared it (both or neither). */
    val width: Int? = null,
    val height: Int? = null,
    /** Video or voice-note length in milliseconds, when the sender declared it. */
    val durationMs: Long? = null,
    /** True for an animated image, false for a still one; absent for video, voice notes, and files. */
    val animated: Boolean? = null,
    /** True when this media entry is a voice message (`voice_note: true`). */
    val voiceNote: Boolean = false,
    /** Normalized `0..=100` waveform bars (`1..=100` samples, canonically 64). */
    val waveform: List<Int>? = null,
    /** Hydrated on-device speech-to-text transcript attached to this voice-note entry, when present. */
    val voiceTranscript: VoiceTranscriptMetadata? = null,
) {
    override fun toString() = "TimelineAttachment(<redacted>)"
}

/**
 * One `message.read` page: visible rows, the backwards cursor passed back unchanged as `before_order_key`,
 * [trailingPeerReadId] when a hidden peer row (`"task"` or `"surface"`) sits newer than every visible incoming row,
 * and [allVisibleIncomingRead] when Core's `read_through_message_id` already covers the newest visible incoming row.
 */
data class MessageHistoryPage(
    val rows: List<TimelineMetadata>,
    val nextBefore: String?,
    val trailingPeerReadId: String? = null,
    val allVisibleIncomingRead: Boolean = false,
    val surfaceReactions: Map<String, List<TimelineReaction>> = emptyMap(),
    val surfaceOwn: Map<String, Boolean> = emptyMap(),
    val tombstonedSurfaceMessageIds: Set<String> = emptySet(),
) {
    override fun toString() = "MessageHistoryPage(<redacted>)"
}
data class CallHistoryEntry(
    override val id: String,
    override val conversationId: String,
    override val createdAt: Long?,
    val own: Boolean = false,
    override val hlcMs: Long? = null,
) : TimelineMetadata {
    override fun toString() = "CallHistoryEntry(<redacted>)"
}
/** One peer typing indicator. `active` is false when the protobuf flag is omitted or the deadline has passed. */
/**
 * One step of the PRX history erase of [conversationId] for one PRX target ([agentId]; null when PRX could not name the
 * targets). [state] is `in_progress`, `completed` or `failed_final`; [attempt] runs from 1 to 8.
 */
data class HistoryErase(val conversationId: String, val agentId: String?, val attempt: Int, val state: String) {
    override fun toString() = "HistoryErase(<redacted>)"

    companion object {
        const val TOPIC = "prx.history.erase.changed"
        const val IN_PROGRESS = "in_progress"
        const val COMPLETED = "completed"
        const val FAILED_FINAL = "failed_final"
        val STATES = setOf(IN_PROGRESS, COMPLETED, FAILED_FINAL)
    }
}

/** One target delivery row inside a `conversation.send.changed` event body. */
data class SendChangedDelivery(
    val target: String?,
    val state: String,
    val messageId: String? = null,
    val errorCode: String? = null,
) {
    override fun toString() = "SendChangedDelivery(<redacted>)"
}

/** One async send lifecycle event (`conversation.send.changed`). */
data class SendChanged(
    val operationId: String,
    val clientMessageId: String?,
    val conversationId: String,
    val deliveryState: String,
    val messageId: String?,
    val reason: String?,
    val errorCode: String?,
    val partial: Boolean = false,
    val deliveries: List<SendChangedDelivery> = emptyList(),
) {
    override fun toString() = "SendChanged(<redacted>)"

    companion object {
        const val TOPIC = "conversation.send.changed"
        const val PENDING = "pending"
        const val SUBMITTED = "submitted"
        const val FAILED = "failed"
        const val LOCAL = "local"
        val STATES = setOf(PENDING, SUBMITTED, FAILED, LOCAL)
    }
}

/** Live owner-visible PRX agent progress step (`agent.progress`). */
data class AgentProgress(
    val conversationId: String,
    val runId: String,
    val kind: String,
    val state: String? = null,
    val tool: String? = null,
    val taskId: String? = null,
    val turnId: String? = null,
    val agent: String? = null
) {
    override fun toString() = "AgentProgress(<redacted>)"

    companion object {
        const val TOPIC = "agent.progress"
        val KINDS = setOf("typing", "delta", "tool", "gap", "final", "attachment")
    }
}

/** Hydrated `voice_transcript` projection or `conversation.transcribe_voice` reply. */
data class VoiceTranscriptMetadata(
    val status: String,
    val text: String = "",
    val language: String? = null,
    val modelPack: String? = null,
    val durationMs: Long? = null,
    val transcribedAtMs: Long? = null,
    val cached: Boolean = false,
    val errorCode: String? = null,
) {
    override fun toString() = "VoiceTranscriptMetadata(<redacted>)"
}

/** Real-time journal/bus notification on topic `voice.transcript.updated`. */
data class VoiceTranscriptUpdated(
    val conversationId: String?,
    val groupId: String?,
    val messageId: String,
    val status: String,
    val phase: String? = null,
    val progressPct: Int? = null,
    val text: String? = null,
    val language: String? = null,
    val modelPack: String? = null,
    val durationMs: Long? = null,
    val transcribedAtMs: Long? = null,
    val errorCode: String? = null,
) {
    override fun toString() = "VoiceTranscriptUpdated(<redacted>)"

    companion object {
        const val TOPIC = "voice.transcript.updated"
        val PHASES = setOf("fetching_audio", "downloading_model", "transcribing")
        val STATUSES = setOf("fetching_audio", "downloading_model", "transcribing", "ready", "no_speech", "failed")
    }
}

/** What one event frame tells the chat; [conversationId] scopes reloads when present and [transient] suppresses history reloads. */
data class EventSignal(
    val typing: PeerTyping? = null,
    val erase: HistoryErase? = null,
    val sendChanged: SendChanged? = null,
    val agentProgress: AgentProgress? = null,
    val voiceTranscript: VoiceTranscriptUpdated? = null,
    val conversationId: String? = null,
    val transient: Boolean = false
)

data class PeerTyping(val conversationId: String, val active: Boolean, val expiresAtMs: Long) {
    override fun toString() = "PeerTyping(<redacted>)"
}

data class MessageDelivery(
    val conversationId: String,
    val messageId: String?,
    val targetMessageId: String?,
    val state: String,
    val partial: Boolean,
    val clientMessageId: String? = null,
    val reason: String? = null,
    val errorCode: String? = null,
) {
    override fun toString() = "MessageDelivery(<redacted>)"
}

/** Result of `conversation.save_to_notepad`. */
data class SavedToNotepadMetadata(
    val conversationId: String,
    val messageId: String,
    val clientMessageId: String? = null,
    val deliveryState: String = "submitted",
    val mediaCount: Int = 0,
) {
    override fun toString() = "SavedToNotepadMetadata(<redacted>)"
}

object MessageHistoryMetadataReader {
    private const val SCHEMA = "ramflux.message.read_model.v1"
    private val HIDDEN = setOf(
        "edit",
        "reaction",
        "receipt",
        "delete",
        "typing",
        "control",
        "surface",
        "task",
        "self_sync",
        "unsupported",
    )
    private val RECEIPT_STATES = setOf("sent", "delivered", "read")
    private val DELIVERY_STATES = setOf("submitted", "failed", "local", "pending")
    private const val MAX_DELIVERIES = 512
    private const val MAX_MS = 253_402_300_799_000L
    private const val MAX_SECONDS = 253_402_300_799L
    private const val MAX_CURSOR = 8192
    const val MAX_ATTACHMENTS = 16
    private const val MAX_DIMENSION = 32_768L
    /** A declared length beyond a day is not a real clip; the chip is hidden instead of drawing a giant clock. */
    private const val MAX_DURATION_MS = 24L * 60 * 60 * 1000

    /** Generation-1 read model only. An unknown kind is a placeholder and never fails the page. */
    fun read(reply: SecretReply): CoreResult<List<TimelineMetadata>> = when (val page = page(reply)) {
        is CoreResult.Success -> CoreResult.Success(page.value.rows)
        is CoreResult.Failure -> page
    }

    /** As [read], plus the paging cursor `next_before` and each row's attachment references. */
    fun page(reply: SecretReply): CoreResult<MessageHistoryPage> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            require(fields.text(fields.root, "schema") == SCHEMA)
            val pageConversation = requireNotNull(fields.text(fields.root, "conversation_id", true))
            val rows = fields.rows("messages", 100)
            val normalized = rows.map { normalize(requireNotNull(fields.text(it, "id", true))) }
            require(normalized.all { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 256 })
            require(normalized.distinct().size == normalized.size)
            val overlays = overlays(fields, rows)
            val visible = ArrayList<TimelineMetadata>(rows.size)
            val surfaceReactions = LinkedHashMap<String, List<TimelineReaction>>()
            val surfaceOwn = LinkedHashMap<String, Boolean>()
            val tombstonedSurfaces = LinkedHashSet<String>()
            val readThroughId = fields.text(fields.root, "read_through_message_id")?.takeIf { it.isNotEmpty() }
            var seenReadThrough = false
            var hasVisibleIncoming = false
            var readThroughCoversVisibleIncoming = false
            var newestCountedPeerId: String? = null
            var newestCountedPeerHidden = false
            for (row in rows) {
                require(fields.text(row, "conversation_id", true) == pageConversation)
                val rowId = requireNotNull(fields.text(row, "id", true))
                if (readThroughId != null && rowId == readThroughId) {
                    seenReadThrough = true
                }
                val kind = fields.text(row, "kind").orEmpty()
                val state = fields.text(row, "state")
                val own = fields.optionalBoolean(row, "is_own") == true
                val tombstone = state == "tombstone" ||
                    fields.field(row, "erasure")?.kind == 123
                if (kind == "surface") {
                    if (tombstone) {
                        tombstonedSurfaces += rowId
                    } else {
                        surfaceOwn[rowId] = own
                        val rx = reactions(fields, row)
                        if (rx.isNotEmpty()) surfaceReactions[rowId] = rx
                    }
                }
                val hidden = kind in HIDDEN || state == "unsupported"
                if (newestCountedPeerId == null && !own && !tombstone) {
                    newestCountedPeerId = rowId
                    newestCountedPeerHidden = hidden
                }
                if (hidden) continue
                if (!own && !tombstone && !hasVisibleIncoming) {
                    hasVisibleIncoming = true
                    readThroughCoversVisibleIncoming = seenReadThrough
                }
                visible += rowOf(fields, row, pageConversation, kind, overlays)
            }
            val trailingPeerReadId = newestCountedPeerId.takeIf { newestCountedPeerHidden }
            val allVisibleIncomingRead = !hasVisibleIncoming || readThroughCoversVisibleIncoming
            CoreResult.Success(
                MessageHistoryPage(
                    withPreviews(visible),
                    nextBefore(fields),
                    trailingPeerReadId,
                    allVisibleIncomingRead,
                    surfaceReactions = surfaceReactions,
                    surfaceOwn = surfaceOwn,
                    tombstonedSurfaceMessageIds = tombstonedSurfaces,
                ),
            )
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    fun delivery(reply: SecretReply, conversation: String, target: String?): CoreResult<MessageDelivery> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val conversationId = requireNotNull(fields.text(fields.root, "conversation_id", true))
            require(conversationId == conversation)
            val state = requireNotNull(fields.text(fields.root, "delivery_state", true))
            require(state in DELIVERY_STATES)
            val messageId = fields.text(fields.root, "message_id")?.takeIf { it.isNotEmpty() }
            if (state == "submitted" || state == "local") requireNotNull(messageId)
            val targetId = fields.text(fields.root, "target_message_id")?.takeIf { it.isNotEmpty() }
            val targeted = targetId ?: messageId
            if (target != null) require(targeted == target)
            val clientMessageId = boundedText(fields, fields.root, "client_message_id")
            val reason = boundedText(fields, fields.root, "reason")
            val errorCode = extractErrorCode(fields, fields.root)
            CoreResult.Success(
                MessageDelivery(
                    conversationId = conversationId,
                    messageId = messageId,
                    targetMessageId = targetId,
                    state = state,
                    partial = partial(fields, fields.root),
                    clientMessageId = clientMessageId,
                    reason = reason,
                    errorCode = errorCode,
                ),
            )
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    /** Reads `conversation.save_to_notepad` reply (`{conversation_id, message_id, client_message_id?, delivery_state?, media_count?}`). */
    fun savedToNotepad(reply: SecretReply): CoreResult<SavedToNotepadMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val conversationId = requireNotNull(fields.text(fields.root, "conversation_id", true))
            require(conversationId.startsWith("notepad:"))
            val messageId = requireNotNull(fields.text(fields.root, "message_id", true))
            require(messageId.isNotEmpty() && messageId.toByteArray(Charsets.UTF_8).size <= 256)
            val clientMessageId = boundedText(fields, fields.root, "client_message_id")
            val state = fields.text(fields.root, "delivery_state")?.takeIf { it in DELIVERY_STATES } ?: "submitted"
            val mediaCount = runCatching { fields.optionalUnsigned(fields.root, "media_count") }.getOrNull()
                ?.coerceIn(0L, MAX_ATTACHMENTS.toLong())?.toInt() ?: 0
            CoreResult.Success(
                SavedToNotepadMetadata(
                    conversationId = conversationId,
                    messageId = messageId,
                    clientMessageId = clientMessageId,
                    deliveryState = state,
                    mediaCount = mediaCount,
                ),
            )
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    /** Reads `conversation.transcribe_voice` reply fail-closed (`status: ready | no_speech | failed`). */
    fun voiceTranscript(reply: SecretReply): CoreResult<VoiceTranscriptMetadata> = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val parsed = requireNotNull(voiceTranscriptNode(fields, fields.root, strictReadyText = true))
            CoreResult.Success(parsed)
        }
    } catch (_: Exception) {
        CoreResult.Failure(CoreError.InvalidResponse())
    } finally {
        reply.close()
    }

    /** Null when the frame is not a typing indicator for one conversation. Never fails the subscription. */
    fun peerTyping(reply: SecretReply, nowMs: Long): PeerTyping? = signal(reply, nowMs).typing

    /** Null when the frame is not a `conversation.send.changed` event. Never fails the subscription. */
    fun sendChanged(reply: SecretReply): SendChanged? = signal(reply, 0L).sendChanged

    /** Reads one event frame once: typing, PRX history erase (`prx.history.erase.changed`), send change (`conversation.send.changed`), or conversation scope. */
    fun signal(reply: SecretReply, nowMs: Long): EventSignal = try {
        reply.useOnce { raw ->
            val fields = DisplayFields(raw)
            val method = fields.text(fields.root, "method")
            when (method) {
                HistoryErase.TOPIC -> {
                    val erase = historyErase(fields)
                    return@useOnce EventSignal(erase = erase, conversationId = erase?.conversationId)
                }
                SendChanged.TOPIC -> {
                    val changed = sendChanged(fields)
                    return@useOnce EventSignal(sendChanged = changed, conversationId = changed?.conversationId)
                }
                AgentProgress.TOPIC -> {
                    val progress = agentProgress(fields)
                    return@useOnce EventSignal(
                        agentProgress = progress,
                        conversationId = progress?.conversationId,
                        transient = true
                    )
                }
                VoiceTranscriptUpdated.TOPIC -> {
                    val transcript = voiceTranscriptUpdated(fields)
                    return@useOnce EventSignal(
                        voiceTranscript = transcript,
                        conversationId = transcript?.conversationId,
                        transient = true,
                    )
                }
            }
            val isTransient = method == "message.transient"
            val typing = findTyping(fields, fields.root, 0)
            if (typing != null) {
                val conversation = conversationOf(fields)
                if (conversation != null) {
                    val expiresAtMs = expiresMillis(fields, typing)
                    val active = fields.optionalBoolean(typing, "active") == true && expiresAtMs > nowMs
                    return@useOnce EventSignal(
                        typing = PeerTyping(conversation, active, expiresAtMs),
                        conversationId = conversation,
                        transient = true,
                    )
                }
            }
            EventSignal(
                conversationId = eventConversationId(fields, method),
                transient = isTransient,
            )
        }
    } catch (_: Exception) {
        EventSignal()
    } finally {
        reply.close()
    }

    /** Extracts the affected conversation id from standard journal event frames (`message.received`, `message.updated`, `conversation.changed`, etc.). */
    private fun eventConversationId(fields: DisplayFields, method: String?): String? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: return null
        boundedText(fields, body, "conversation_id")?.let { return it }
        boundedText(fields, body, "conversationId")?.let { return it }
        val message = fields.field(body, "message")?.takeIf { it.kind == 123 }
        if (message != null) {
            boundedText(fields, message, "conversation_id")?.let { return it }
            boundedText(fields, message, "conversationId")?.let { return it }
        }
        val conversation = fields.field(body, "conversation")?.takeIf { it.kind == 123 }
        if (conversation != null) {
            boundedText(fields, conversation, "id")?.let { return it }
            boundedText(fields, conversation, "conversation_id")?.let { return it }
        }
        val identity = fields.field(body, "identity")?.takeIf { it.kind == 123 }
        if (identity != null) {
            boundedText(fields, identity, "conversationId")?.let { return it }
            boundedText(fields, identity, "conversation_id")?.let { return it }
        }
        if (method == "conversation.changed") {
            boundedText(fields, body, "id")?.let { return it }
        }
        return null
    }

    /** Reads a `conversation.send.changed` event body; malformed frames return null without failing the subscription. */
    private fun sendChanged(fields: DisplayFields): SendChanged? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: return null
        val operationId = boundedText(fields, body, "operation_id") ?: return null
        val conversationId = boundedText(fields, body, "conversation_id") ?: return null
        val deliveryState = fields.text(body, "delivery_state")?.takeIf { it in SendChanged.STATES } ?: return null
        val clientMessageId = boundedText(fields, body, "client_message_id")
        val messageId = boundedText(fields, body, "message_id")
        val reason = boundedText(fields, body, "reason")
        val deliveriesNode = fields.field(body, "deliveries")?.takeIf { it.kind == 91 }
        val deliveries = deliveriesNode?.children?.take(MAX_DELIVERIES)?.mapNotNull { entry ->
            if (entry.kind != 123) return@mapNotNull null
            val state = fields.text(entry, "state")?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return@mapNotNull null
            SendChangedDelivery(
                target = boundedText(fields, entry, "target"),
                state = state,
                messageId = boundedText(fields, entry, "message_id"),
                errorCode = nodeErrorCode(fields, entry),
            )
        }.orEmpty()
        val errorCode = nodeErrorCode(fields, body) ?: deliveries.firstNotNullOfOrNull { it.errorCode }
        return SendChanged(
            operationId = operationId,
            clientMessageId = clientMessageId,
            conversationId = conversationId,
            deliveryState = deliveryState,
            messageId = messageId,
            reason = reason,
            errorCode = errorCode,
            partial = partial(fields, body),
            deliveries = deliveries,
        )
    }

    private fun boundedText(fields: DisplayFields, node: ByteJson.Node, key: String): String? =
        fields.text(node, key)?.takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 256 }

    private fun nodeErrorCode(fields: DisplayFields, node: ByteJson.Node): String? {
        boundedText(fields, node, "error_code")?.let { return it }
        boundedText(fields, node, "reason_code")?.let { return it }
        val errorField = fields.field(node, "error")
        if (errorField?.kind == 34) {
            boundedText(fields, node, "error")?.let { return it }
        } else if (errorField?.kind == 123) {
            boundedText(fields, errorField, "reason_code")?.let { return it }
            boundedText(fields, errorField, "error_code")?.let { return it }
            boundedText(fields, errorField, "code")?.let { return it }
            boundedText(fields, errorField, "name")?.let { return it }
        }
        return null
    }

    private fun extractErrorCode(fields: DisplayFields, root: ByteJson.Node): String? {
        nodeErrorCode(fields, root)?.let { return it }
        val deliveries = fields.field(root, "deliveries")?.takeIf { it.kind == 91 } ?: return null
        for (entry in deliveries.children.take(MAX_DELIVERIES)) {
            if (entry.kind != 123) continue
            nodeErrorCode(fields, entry)?.let { return it }
        }
        return null
    }

    private fun boundedCleanText(fields: DisplayFields, node: ByteJson.Node, key: String, maxBytes: Int): String? =
        fields.text(node, key)?.takeIf {
            it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= maxBytes && it.none(Char::isISOControl)
        }

    /** Reads an `agent.progress` journal event body (`agent_activity.rs`). */
    private fun agentProgress(fields: DisplayFields): AgentProgress? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: return null
        val conversationId = boundedCleanText(fields, body, "conversation_id", 512) ?: return null
        val runId = boundedCleanText(fields, body, "run_id", 1024) ?: return null
        val kind = fields.text(body, "kind")?.takeIf { it in AgentProgress.KINDS } ?: return null
        return AgentProgress(
            conversationId = conversationId,
            runId = runId,
            kind = kind,
            state = boundedCleanText(fields, body, "state", 64),
            tool = boundedCleanText(fields, body, "tool", 512),
            taskId = boundedCleanText(fields, body, "task_id", 1024),
            turnId = boundedCleanText(fields, body, "turn_id", 1024),
            agent = boundedCleanText(fields, body, "agent", 256)
        )
    }

    /** Reads a `voice.transcript.updated` journal/bus event body. */
    internal fun voiceTranscriptUpdated(fields: DisplayFields): VoiceTranscriptUpdated? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: fields.root
        val messageId = boundedCleanText(fields, body, "message_id", 256)
            ?: boundedCleanText(fields, body, "post_id", 256)
            ?: return null
        val rawStatus = boundedCleanText(fields, body, "status", 64)?.lowercase(java.util.Locale.ROOT)
        val rawPhase = boundedCleanText(fields, body, "phase", 64)?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it in VoiceTranscriptUpdated.PHASES }
        val status = when {
            rawStatus == "error" -> "failed"
            rawStatus != null && rawStatus in VoiceTranscriptUpdated.STATUSES -> rawStatus
            rawPhase != null -> rawPhase
            else -> return null
        }
        val conversationId = boundedCleanText(fields, body, "conversation_id", 512)
        val groupId = boundedCleanText(fields, body, "group_id", 256)
            ?: conversationId?.takeIf { it.startsWith("mls:") || it.startsWith("group:") }
                ?.substringAfter(':')
                ?.takeIf { it.isNotEmpty() }
        val progressPct = numberOf(fields, body, "progress_pct")?.coerceIn(0L, 100L)?.toInt()
        val text = fields.text(body, "text")?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 65536 }
        val language = boundedCleanText(fields, body, "language", 64)
        val modelPack = boundedCleanText(fields, body, "model_pack", 64)
        val durationMs = numberOf(fields, body, "duration_ms")?.takeIf { it in 0L..MAX_DURATION_MS }
        val transcribedAtMs = numberOf(fields, body, "transcribed_at_ms", "updated_at_ms")?.takeIf { it in 0L..MAX_MS }
        val errorCode = nodeErrorCode(fields, body)
        return VoiceTranscriptUpdated(
            conversationId = conversationId,
            groupId = groupId,
            messageId = messageId,
            status = status,
            phase = rawPhase ?: status.takeIf { it in VoiceTranscriptUpdated.PHASES },
            progressPct = progressPct,
            text = text,
            language = language,
            modelPack = modelPack,
            durationMs = durationMs,
            transcribedAtMs = transcribedAtMs,
            errorCode = errorCode,
        )
    }

    internal fun voiceTranscriptNode(
        fields: DisplayFields,
        node: ByteJson.Node,
        strictReadyText: Boolean = false,
    ): VoiceTranscriptMetadata? {
        val rawStatus = textOf(fields, node, "status")?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
        val normalizedStatus = if (rawStatus == "error") "failed" else rawStatus
        if (normalizedStatus !in VoiceTranscriptUpdated.STATUSES) return null
        val rawText = textOf(fields, node, "text").orEmpty()
        if (rawText.toByteArray(Charsets.UTF_8).size > 65536) return null
        if (normalizedStatus == "ready" && rawText.trim().isEmpty()) {
            return if (strictReadyText) null else VoiceTranscriptMetadata(status = "no_speech", text = "")
        }
        val language = textOf(fields, node, "language")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 && it.none(Char::isISOControl) }
        val modelPack = textOf(fields, node, "model_pack", "modelPack")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 64 && it.none(Char::isISOControl) }
        val durationMs = numberOf(fields, node, "duration_ms", "durationMs")?.takeIf { it in 0L..MAX_DURATION_MS }
        val transcribedAtMs = numberOf(fields, node, "transcribed_at_ms", "updated_at_ms", "transcribedAtMs")
            ?.takeIf { it in 0L..MAX_MS }
        val cached = runCatching { fields.optionalBoolean(node, "cached") }.getOrNull() == true
        val errorCode = nodeErrorCode(fields, node)
        return VoiceTranscriptMetadata(
            status = normalizedStatus,
            text = if (normalizedStatus == "ready") rawText.trim() else "",
            language = language,
            modelPack = modelPack,
            durationMs = durationMs,
            transcribedAtMs = transcribedAtMs,
            cached = cached,
            errorCode = errorCode,
        )
    }

    /** `{conversation_id, agent_id|null, attempt 1..8, state}`; anything else is not an erase step. */
    private fun historyErase(fields: DisplayFields): HistoryErase? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: return null
        val conversation = fields.text(body, "conversation_id")?.takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 256 } ?: return null
        val agent = fields.text(body, "agent_id")?.takeIf { it.isNotEmpty() && it.length <= 256 }
        val attempt = fields.optionalUnsigned(body, "attempt")?.takeIf { it in 1..8 } ?: return null
        val state = fields.text(body, "state")?.takeIf { it in HistoryErase.STATES } ?: return null
        return HistoryErase(conversation, agent, attempt.toInt(), state)
    }

    private fun rowOf(
        fields: DisplayFields,
        row: ByteJson.Node,
        conversation: String,
        kind: String,
        overlays: Map<String, Pair<Long, String>>,
    ): TimelineMetadata {
        val id = requireNotNull(fields.text(row, "id", true))
        val own = fields.optionalBoolean(row, "is_own") == true
        val hlcMs = displayMillis(fields, row)
        val createdAt = hlcMs?.div(1000L)
        val erasure = fields.field(row, "erasure")?.takeIf { it.kind == 123 }
        val state = fields.text(row, "state")
        if (state == "tombstone" || erasure != null) return deleted(id, conversation, own, createdAt, hlcMs)
        if (kind == "call") return CallHistoryEntry(id, conversation, createdAt, own, hlcMs)
        val sequence = fields.field(row, "device_sequence")
        val sequenceOk = sequence == null || sequence.kind == 110 ||
            (sequence.kind == 34 && fields.text(row, "device_sequence")?.matches(Regex("\\d{20}")) == true)
        if (!sequenceOk || state == "unsupported" || kind == "unsupported" || kind !in setOf("message", "service")) {
            return placeholder(id, conversation, own, createdAt, kind == "service", hlcMs)
        }
        val revision = fields.optionalUnsigned(row, "revision") ?: 0L
        var resolved = messageText(fields, row, kind)
        var edited = fields.optionalBoolean(row, "edited") == true || revision > 0L
        overlays[normalize(id)]?.let { overlay ->
            if (overlay.first > revision || resolved == null) {
                resolved = overlay.second
                edited = true
            }
        }
        val shown = resolved?.takeUnless { it.toByteArray(Charsets.UTF_8).size > 65536 }
        val action = if (kind == "service") serviceAction(fields, row) else null
        val topVoiceNote = voiceNoteOf(fields, row)
        val rawAttachments = attachments(fields, row)
        val mergedAttachments = mergeVoiceNoteAttachments(rawAttachments, topVoiceNote)
        val resolvedVoiceNote = topVoiceNote ?: mergedAttachments.firstOrNull { it.voiceNote }?.let { att ->
            TimelineVoiceNote(
                objectId = null,
                mimeType = att.mimeType,
                size = att.size,
                durationMs = att.durationMs,
                durationText = null,
                waveform = att.waveform.orEmpty(),
            )
        }
        val voicePlayed = try {
            fields.optionalBoolean(row, "voice_played") == true
        } catch (_: IllegalArgumentException) {
            false
        } || fields.field(row, "voice_note")?.takeIf { it.kind == 123 }?.let { vn ->
            try {
                fields.optionalBoolean(vn, "voice_played") == true
            } catch (_: IllegalArgumentException) {
                false
            }
        } == true
        val rowVoiceTranscript = fields.field(row, "voice_transcript")?.takeIf { it.kind == 123 }
            ?.let { voiceTranscriptNode(fields, it) }
            ?: fields.field(row, "voice_note")?.takeIf { it.kind == 123 }
                ?.let { fields.field(it, "voice_transcript") }?.takeIf { it.kind == 123 }
                ?.let { voiceTranscriptNode(fields, it) }
        val hydratedAttachments = if (rowVoiceTranscript != null) {
            mergedAttachments.map { att ->
                if (att.voiceNote && att.voiceTranscript == null) att.copy(voiceTranscript = rowVoiceTranscript) else att
            }
        } else {
            mergedAttachments
        }
        val resolvedVoiceTranscript = if (resolvedVoiceNote != null) {
            rowVoiceTranscript ?: hydratedAttachments.firstOrNull { it.voiceNote }?.voiceTranscript
        } else {
            null
        }
        // A service row or media/voice-note row needs no text caption to be a valid non-placeholder row.
        val usable = shown != null || action != null || hydratedAttachments.isNotEmpty() || resolvedVoiceNote != null
        return MessageHistoryEntry(
            id, conversation, if (usable) sender(fields, row) else null, own, deleted = false,
            shown, createdAt, revision, edited,
            reactions(fields, row), if (own) receipts(fields, row) else emptyList(),
            replyTo = replyTo(fields, row), placeholder = !usable, service = kind == "service",
            attachments = hydratedAttachments, senderRoot = if (usable) senderRoot(fields, row) else null,
            serviceAction = action,
            hlcMs = hlcMs,
            voiceNote = resolvedVoiceNote,
            voicePlayed = voicePlayed,
            voiceTranscript = resolvedVoiceTranscript,
            sourceLabel = if (usable) sourceLabelOf(fields, row) else null,
        )
    }

    private fun sourceLabelOf(fields: DisplayFields, row: ByteJson.Node): String? {
        boundedCleanText(fields, row, "source_label", 256)?.let { return it }
        val savedFrom = fields.field(row, "saved_from")?.takeIf { it.kind == 123 }
        if (savedFrom != null) {
            boundedCleanText(fields, savedFrom, "label", 256)?.let { return it }
            boundedCleanText(fields, savedFrom, "source_label", 256)?.let { return it }
        }
        val source = fields.field(row, "source")?.takeIf { it.kind == 123 }
        if (source != null) {
            boundedCleanText(fields, source, "label", 256)?.let { return it }
            boundedCleanText(fields, source, "source_label", 256)?.let { return it }
        }
        val nestedMsg = fields.field(row, "content")?.takeIf { it.kind == 123 }
            ?.let { fields.field(it, "message") }?.takeIf { it.kind == 123 }
        if (nestedMsg != null) {
            boundedCleanText(fields, nestedMsg, "source_label", 256)?.let { return it }
        }
        return null
    }

    private fun nextBefore(fields: DisplayFields): String? {
        val node = fields.field(fields.root, "next_before") ?: return null
        if (node.kind == 110) return null
        require(node.kind == 123)
        val cursor = fields.raw(node)
        require(cursor.length <= MAX_CURSOR)
        return cursor
    }

    private fun attachments(fields: DisplayFields, row: ByteJson.Node): List<TimelineAttachment> {
        val nestedMedia = fields.field(row, "content")?.takeIf { it.kind == 123 }
            ?.let { fields.field(it, "message") }?.takeIf { it.kind == 123 }
            ?.let { fields.field(it, "media") }?.takeIf { it.kind == 91 }
        val list = nestedMedia ?: fields.field(row, "media")?.takeIf { it.kind == 91 } ?: return emptyList()
        return list.children.take(MAX_ATTACHMENTS).mapIndexedNotNull { index, item ->
            if (item.kind != 123) return@mapIndexedNotNull null
            val mime = textOf(fields, item, "mimeType", "mime_type")?.takeIf { it.length in 1..256 } ?: "application/octet-stream"
            val size = numberOf(fields, item, "size")?.takeIf { it >= 0 } ?: 0L
            val name = textOf(fields, item, "fileName", "file_name")?.takeIf { it.length <= 256 }.orEmpty()
            val manifest = (fields.field(item, "largeManifest") ?: fields.field(item, "large_manifest"))?.takeIf { it.kind == 123 }
            val expires = manifest?.let { numberOf(fields, it, "expiresAt", "expires_at") }?.takeIf { it > 0 }
            val thumbnail = (fields.field(item, "inlineThumbnail") ?: fields.field(item, "inline_thumbnail"))
                ?.takeIf { it.kind == 123 }?.let { thumbnail(fields, it) }
            // Declared metadata is untrusted layout input: out-of-range values drop the field, never the item.
            val width = numberOf(fields, item, "width")?.takeIf { it in 1..MAX_DIMENSION }?.toInt()
            val height = numberOf(fields, item, "height")?.takeIf { it in 1..MAX_DIMENSION }?.toInt()
            val sized = width != null && height != null
            val duration = numberOf(fields, item, "durationMs", "duration_ms")?.takeIf { it in 1..MAX_DURATION_MS }
            val animated = try {
                fields.optionalBoolean(item, "animated")
            } catch (_: IllegalArgumentException) {
                null
            }
            val voiceNote = try {
                fields.optionalBoolean(item, "voice_note") ?: fields.optionalBoolean(item, "voiceNote")
            } catch (_: IllegalArgumentException) {
                null
            } == true
            val waveform = waveformOf(fields, item)
            val itemTranscript = if (voiceNote) {
                fields.field(item, "voice_transcript")?.takeIf { it.kind == 123 }?.let { voiceTranscriptNode(fields, it) }
            } else {
                null
            }
            TimelineAttachment(
                index, mime, name, size, thumbnail.takeUnless { voiceNote }, expires,
                width.takeIf { sized && !voiceNote }, height.takeIf { sized && !voiceNote }, duration,
                animated.takeUnless { voiceNote },
                voiceNote = voiceNote,
                waveform = waveform,
                voiceTranscript = itemTranscript,
            )
        }
    }

    private fun voiceNoteOf(fields: DisplayFields, row: ByteJson.Node): TimelineVoiceNote? {
        val node = fields.field(row, "voice_note")?.takeIf { it.kind == 123 } ?: return null
        val mime = textOf(fields, node, "mime_type", "mimeType")?.takeIf { it.length in 1..256 } ?: "audio/mp4"
        val size = numberOf(fields, node, "size")?.takeIf { it >= 0L } ?: 0L
        val objectId = textOf(fields, node, "object_id", "objectId")?.takeIf { it.length in 1..256 }
        val durationMs = numberOf(fields, node, "duration_ms", "durationMs")?.takeIf { it in 1..MAX_DURATION_MS }
        val durationText = textOf(fields, node, "duration_text", "durationText")?.takeIf { it.length in 1..32 }
        val waveform = waveformOf(fields, node).orEmpty()
        return TimelineVoiceNote(
            objectId = objectId,
            mimeType = mime,
            size = size,
            durationMs = durationMs,
            durationText = durationText,
            waveform = waveform,
        )
    }

    private fun waveformOf(fields: DisplayFields, node: ByteJson.Node): List<Int>? {
        val array = fields.field(node, "waveform")?.takeIf { it.kind == 91 } ?: return null
        if (array.children.isEmpty() || array.children.size > MAX_WAVEFORM_SAMPLES) return null
        val out = ArrayList<Int>(array.children.size)
        for (child in array.children) {
            if (child.kind !in 48..57) return null
            val parsed = fields.raw(child).toLongOrNull() ?: return null
            out += parsed.coerceIn(0L, 100L).toInt()
        }
        return out
    }

    private fun mergeVoiceNoteAttachments(
        items: List<TimelineAttachment>,
        topVoiceNote: TimelineVoiceNote?,
    ): List<TimelineAttachment> {
        if (topVoiceNote == null) return items
        if (items.isEmpty()) {
            val ext = when (topVoiceNote.mimeType.substringBefore(';').trim().lowercase(java.util.Locale.ROOT)) {
                "audio/ogg", "audio/opus" -> ".ogg"
                "audio/aac" -> ".aac"
                else -> ".m4a"
            }
            return listOf(
                TimelineAttachment(
                    index = 0,
                    mimeType = topVoiceNote.mimeType,
                    fileName = "voice$ext",
                    size = topVoiceNote.size,
                    thumbnail = null,
                    expiresAt = null,
                    durationMs = topVoiceNote.durationMs,
                    voiceNote = true,
                    waveform = topVoiceNote.waveform.takeIf { it.isNotEmpty() },
                ),
            )
        }
        val targetIndex = items.indexOfFirst { it.voiceNote }.takeIf { it >= 0 } ?: 0
        return items.mapIndexed { idx, att ->
            if (idx != targetIndex) {
                att
            } else {
                att.copy(
                    mimeType = att.mimeType.takeUnless { it == "application/octet-stream" } ?: topVoiceNote.mimeType,
                    size = if (att.size > 0L) att.size else topVoiceNote.size,
                    thumbnail = null,
                    width = null,
                    height = null,
                    durationMs = att.durationMs ?: topVoiceNote.durationMs,
                    animated = null,
                    voiceNote = true,
                    waveform = att.waveform?.takeIf { it.isNotEmpty() } ?: topVoiceNote.waveform.takeIf { it.isNotEmpty() },
                )
            }
        }
    }

    private const val MAX_WAVEFORM_SAMPLES = 100

    private fun thumbnail(fields: DisplayFields, node: ByteJson.Node): TimelineThumbnail? {
        val mime = textOf(fields, node, "mimeType", "mime_type")?.takeIf { it.length in 1..256 } ?: return null
        val width = numberOf(fields, node, "width")?.takeIf { it in 1..4096 }?.toInt() ?: return null
        val height = numberOf(fields, node, "height")?.takeIf { it in 1..4096 }?.toInt() ?: return null
        val encoded = textOf(fields, node, "encodedImage", "encoded_image") ?: return null
        if (encoded.length > 90_000) return null
        val bytes = try {
            java.util.Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > 64 * 1024) return null
        return TimelineThumbnail(mime, width, height, bytes)
    }

    /** A malformed optional field drops that field, never the page. */
    private fun textOf(fields: DisplayFields, node: ByteJson.Node, vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        val value = fields.field(node, name) ?: return@firstNotNullOfOrNull null
        if (value.kind == 34) fields.text(node, name) else null
    }

    /** pbjson writes 64-bit integers as strings; both forms are read. */
    private fun numberOf(fields: DisplayFields, node: ByteJson.Node, vararg names: String): Long? = names.firstNotNullOfOrNull { name ->
        val value = fields.field(node, name) ?: return@firstNotNullOfOrNull null
        if (value.kind != 34 && value.kind !in 48..57) return@firstNotNullOfOrNull null
        try {
            fields.optionalUnsigned(node, name)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun replyTo(fields: DisplayFields, row: ByteJson.Node): String? {
        val content = fields.field(row, "content")?.takeIf { it.kind == 123 } ?: return null
        val message = fields.field(content, "message")?.takeIf { it.kind == 123 } ?: return null
        val reply = fields.field(message, "replyTo")?.takeIf { it.kind == 123 } ?: return null
        val id = fields.text(reply, "id") ?: return null
        val normalized = normalize(id)
        return normalized.takeIf { it.isNotEmpty() }
    }

    private fun messageText(fields: DisplayFields, row: ByteJson.Node, kind: String): String? {
        fields.text(row, "text")?.let { return it }
        val content = fields.field(row, "content")?.takeIf { it.kind == 123 } ?: return null
        val message = fields.field(content, "message")?.takeIf { it.kind == 123 }
        message?.let { fields.text(it, "text") }?.let { return it }
        if (kind != "service") return null
        val service = fields.field(content, "service")?.takeIf { it.kind == 123 } ?: return null
        return fields.text(service, "text")
    }

    private fun overlays(fields: DisplayFields, rows: List<ByteJson.Node>): Map<String, Pair<Long, String>> {
        val overlays = LinkedHashMap<String, Pair<Long, String>>()
        for (row in rows) {
            if (fields.text(row, "kind") != "edit") continue
            val content = fields.field(row, "content")?.takeIf { it.kind == 123 } ?: continue
            val edit = fields.field(content, "edit")?.takeIf { it.kind == 123 } ?: continue
            val targetNode = fields.field(edit, "target")?.takeIf { it.kind == 123 } ?: continue
            val target = fields.text(targetNode, "id") ?: continue
            val replacementNode = fields.field(edit, "replacement")?.takeIf { it.kind == 123 } ?: continue
            val replacement = fields.text(replacementNode, "text") ?: continue
            if (replacement.toByteArray(Charsets.UTF_8).size > 65536) continue
            val key = normalize(target)
            if (key.isEmpty()) continue
            val revision = fields.optionalUnsigned(edit, "revision") ?: fields.optionalUnsigned(row, "revision") ?: 0L
            val current = overlays[key]
            if (current == null || revision >= current.first) overlays[key] = revision to replacement
        }
        return overlays
    }

    private fun withPreviews(rows: List<TimelineMetadata>): List<TimelineMetadata> {
        val texts = rows.mapNotNull { row ->
            val message = row as? MessageHistoryEntry ?: return@mapNotNull null
            if (message.deleted || message.placeholder || message.text == null) null else normalize(message.id) to message.text
        }.toMap()
        return rows.map { row ->
            val message = row as? MessageHistoryEntry ?: return@map row
            val reply = message.replyTo ?: return@map row
            val preview = texts[reply] ?: return@map row
            message.copy(replyPreview = preview)
        }
    }

    private fun deleted(id: String, conversation: String, own: Boolean, createdAt: Long?, hlcMs: Long?) =
        MessageHistoryEntry(id, conversation, null, own, true, null, createdAt, hlcMs = hlcMs)

    private fun placeholder(id: String, conversation: String, own: Boolean, createdAt: Long?, service: Boolean, hlcMs: Long?) =
        MessageHistoryEntry(id, conversation, null, own, false, null, createdAt, placeholder = true, service = service, hlcMs = hlcMs)

    private fun senderRoot(fields: DisplayFields, row: ByteJson.Node): String? {
        val author = fields.field(row, "author")?.takeIf { it.kind == 123 } ?: return null
        return fields.text(author, "account_anchor")?.takeIf { it.length in 1..128 }
    }

    /** `content.service.action` as the SDK serializes the enum: its name, or its number. Unknown actions read `other`. */
    private fun serviceAction(fields: DisplayFields, row: ByteJson.Node): String? = try {
        val service = fields.field(row, "content")?.takeIf { it.kind == 123 }?.let { fields.field(it, "service") }?.takeIf { it.kind == 123 }
        val node = service?.let { fields.field(it, "action") }
        val name = when (node?.kind) {
            34 -> fields.text(service, "action")?.removePrefix("SERVICE_")?.lowercase()
            110, null -> null
            else -> SERVICE_ACTIONS[fields.optionalUnsigned(service, "action")?.toInt()]
        }
        name?.takeIf { it in SERVICE_ACTIONS.values } ?: if (service != null) "other" else null
    } catch (_: Exception) {
        "other"
    }

    private val SERVICE_ACTIONS = mapOf(
        1 to "member_added", 2 to "member_removed", 3 to "name_changed", 5 to "key_changed", 6 to "pin_added", 7 to "pin_removed"
    )

    private fun sender(fields: DisplayFields, row: ByteJson.Node): String? {
        val author = fields.field(row, "author")?.takeIf { it.kind == 123 } ?: return null
        val device = fields.text(author, "device_id")?.takeIf { it.isNotEmpty() }
        return device ?: fields.text(author, "account_anchor")?.takeIf { it.isNotEmpty() }
    }

    private fun reactions(fields: DisplayFields, row: ByteJson.Node): List<TimelineReaction> {
        val node = fields.field(row, "reactions") ?: return emptyList()
        if (node.kind == 110 || node.kind != 91 || node.children.size > 64) return emptyList()
        val seen = HashSet<String>()
        return node.children.mapNotNull { entry ->
            if (entry.kind != 123) return@mapNotNull null
            val token = fields.text(entry, "token") ?: return@mapNotNull null
            val count = fields.optionalUnsigned(entry, "count") ?: return@mapNotNull null
            if (!reactionToken(token) || count !in 1..10_000 || !seen.add(token)) null
            else {
                val mine = fields.optionalBoolean(entry, "mine") == true ||
                    fields.optionalBoolean(entry, "is_me") == true ||
                    fields.optionalBoolean(entry, "me") == true ||
                    fields.optionalBoolean(entry, "reacted_by_me") == true
                TimelineReaction(token, count.toInt(), mine, reactionActors(fields, entry))
            }
        }
    }

    private fun reactionActors(fields: DisplayFields, entry: ByteJson.Node): List<String> {
        val listNode = (fields.field(entry, "actors") ?: fields.field(entry, "by"))
            ?.takeIf { it.kind == 91 } ?: return emptyList()
        return listNode.children.take(64).mapNotNull { item ->
            when (item.kind) {
                34 -> runCatching { fields.raw(item).removeSurrounding("\"") }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it.length <= 256 }
                123 -> (
                    fields.text(item, "display")
                        ?: fields.text(item, "anchor")
                        ?: fields.text(item, "principal_id")
                    )?.takeIf { it.isNotBlank() && it.length <= 256 }
                else -> null
            }
        }
    }

    private fun receipts(fields: DisplayFields, row: ByteJson.Node): List<TimelineReceipt> {
        val node = fields.field(row, "receipts") ?: return emptyList()
        if (node.kind == 110 || node.kind != 91) return emptyList()
        return node.children.mapNotNull { entry ->
            if (entry.kind != 123) return@mapNotNull null
            val device = fields.text(entry, "device_id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val state = fields.text(entry, "state") ?: return@mapNotNull null
            if (state !in RECEIPT_STATES || device.toByteArray(Charsets.UTF_8).size > 256) null
            else TimelineReceipt(device, state)
        }
    }

    private fun partial(fields: DisplayFields, parent: ByteJson.Node): Boolean {
        val node = fields.field(parent, "deliveries") ?: return false
        if (node.kind != 91) return false
        var submitted = false
        var failed = false
        for (entry in node.children) {
            if (entry.kind != 123) continue
            when (fields.text(entry, "state")) {
                "submitted" -> submitted = true
                "failed" -> failed = true
            }
        }
        return submitted && failed
    }

    private fun findTyping(fields: DisplayFields, node: ByteJson.Node, depth: Int): ByteJson.Node? {
        if (depth > 8 || node.kind != 123) return null
        fields.field(node, "typing")?.takeIf { it.kind == 123 }?.let { return it }
        var index = 1
        while (index < node.children.size) {
            findTyping(fields, node.children[index], depth + 1)?.let { return it }
            index += 2
        }
        return null
    }

    /** `hlc_ms` is milliseconds. A present value that is not a millisecond integer fails the page. */
    private fun displayMillis(fields: DisplayFields, row: ByteJson.Node): Long? {
        val value = fields.field(row, "hlc_ms") ?: return null
        if (value.kind == 110) return null
        if (value.kind !in 48..57) throw IllegalArgumentException("hlc_ms")
        val raw = fields.optionalUnsigned(row, "hlc_ms") ?: throw IllegalArgumentException("hlc_ms")
        if (raw < 0 || raw > MAX_MS) throw IllegalArgumentException("hlc_ms")
        val seconds = raw / 1000
        if (seconds !in 0..MAX_SECONDS) throw IllegalArgumentException("hlc_ms")
        return raw
    }

    /** The bus event carries the update in `body`. Identity is not a root field of that frame. */
    private fun conversationOf(fields: DisplayFields): String? {
        val body = fields.field(fields.root, "body")?.takeIf { it.kind == 123 } ?: return null
        val identity = fields.field(body, "identity")?.takeIf { it.kind == 123 } ?: return null
        val raw = fields.text(identity, "conversationId") ?: return null
        return raw.takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 256 }
    }

    private fun expiresMillis(fields: DisplayFields, typing: ByteJson.Node): Long {
        val seconds = fields.optionalUnsigned(typing, "expiresAt")
            ?: fields.optionalUnsigned(typing, "expires_at")
            ?: return 0L
        if (seconds <= 0 || seconds > MAX_SECONDS) return 0L
        return seconds * 1000
    }

    internal fun normalize(value: String) = value.replace('+', '-').replace('/', '_').replace("=", "")

    private fun reactionToken(token: String): Boolean {
        if (token.isEmpty() || token.toByteArray(Charsets.UTF_8).size > 64) return false
        if (token.any { it.isWhitespace() || it.isISOControl() }) return false
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(token)
        var count = 0
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            count += 1
            if (count > 1) return false
            end = iterator.next()
        }
        return count == 1
    }
}
