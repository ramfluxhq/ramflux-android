// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.ramflux.sdk.HistoryErase

sealed interface TimelineSummary {
    val id: String
    val createdAt: Long?
    val hlcMs: Long? get() = null
}
data class MessageReaction(
    val token: String,
    val count: Int,
    val mine: Boolean = false,
    val actors: List<String> = emptyList(),
) {
    override fun toString() = "MessageReaction(<redacted>)"
}
data class MessageReceipt(val deviceId: String, val state: String) {
    override fun toString() = "MessageReceipt(<redacted>)"
}
data class MessageSummary(
    override val id: String,
    val sender: String?,
    val own: Boolean,
    val deleted: Boolean,
    val text: String?,
    override val createdAt: Long? = null,
    val revision: Long = 0,
    val edited: Boolean = false,
    val reactions: List<MessageReaction> = emptyList(),
    val receipts: List<MessageReceipt> = emptyList(),
    val replyPreview: String? = null,
    val placeholder: Boolean = false,
    val service: Boolean = false,
    /** The `content.message.media[]` references, addressed as (message id, index). */
    val attachments: List<MediaAttachment> = emptyList(),
    /** The author's contact name (group messages from known people); [sender] stays the device. */
    val senderName: String? = null,
    /** The author is an SDK-verified AI agent. */
    val senderAi: Boolean = false,
    /** A service row's action (`member_added`, `member_removed`, `name_changed`, ..., `other`). */
    val serviceAction: String? = null,
    /** Millisecond hybrid logical clock timestamp from Core, when available. */
    override val hlcMs: Long? = null,
    /** Monotonic played flag for an incoming voice note (`voice_played`). */
    val voicePlayed: Boolean = false,
    /** Hydrated on-device speech-to-text transcript (`voice_transcript`), when available in the local vault. */
    val voiceTranscript: VoiceTranscriptRecord? = null,
    /** Optional raw provenance label projected by Core on saved Notepad notes (`source_label`). */
    val sourceLabel: String? = null,
) : TimelineSummary {
    override fun toString() = "MessageSummary(<redacted>)"
}
data class CallSummary(
    override val id: String,
    override val createdAt: Long?,
    val own: Boolean = false,
    override val hlcMs: Long? = null,
) : TimelineSummary {
    override fun toString() = "CallSummary(<redacted>)"
}
/**
 * [unread] is the reader-scoped unread count of `conversation.directory`; the read-model page has no read
 * position, so it is the only unread signal.
 */
/**
 * [peer] is the recipient root commitment of a direct conversation's route (public; null for groups or when the
 * row carries no route); [muted] is the directory row's mute state.
 */
data class ConversationHeader(
    val title: String?,
    val groupId: String? = null,
    val unread: Long = 0,
    val peer: String? = null,
    val muted: Boolean = false,
    /** The direct peer is an SDK-verified AI agent. */
    val ai: Boolean = false,
    /** True when the direct peer supports 1:1 realtime voice calls (`voice_call_capable`). */
    val voiceCallCapable: Boolean = false,
    /** Direct peer's `peer_principal_id` when projected separately from [peer] (`root_commitment`). */
    val peerPrincipalId: String? = null,
    val archived: Boolean = false,
    val hidden: Boolean = false,
    /** True when this conversation is the account's canonical Personal E2EE Notepad (`notepad:<43-char-base64url>`). */
    val isNotepad: Boolean = false,
    val pinned: Boolean = false,
    val pinOrder: Long? = null
) {
    override fun toString() = "ConversationHeader(<redacted>)"
}
data class SendReceipt(
    val messageId: String?,
    val pending: Boolean = false,
    val clientMessageId: String? = null,
    val reason: String? = null,
) {
    override fun toString() = "SendReceipt(<redacted>)"
}
data class PeerTyping(val conversationId: String, val active: Boolean, val expiresAtMs: Long) {
    override fun toString() = "PeerTyping(<redacted>)"
}
/** The state of one PRX history erase step (`prx.history.erase.changed`). */
enum class HistoryEraseState {
    IN_PROGRESS, COMPLETED, FAILED_FINAL;

    companion object {
        fun of(wire: String) = when (wire) {
            HistoryErase.COMPLETED -> COMPLETED
            HistoryErase.FAILED_FINAL -> FAILED_FINAL
            else -> IN_PROGRESS
        }
    }
}

/** One PRX history erase step of [conversationId] for the PRX target [agentId] (null when PRX named none). */
data class HistoryEraseStep(val conversationId: String, val agentId: String?, val attempt: Int, val state: HistoryEraseState) {
    override fun toString() = "HistoryEraseStep(<redacted>)"
}

/** Delivery state carried by `conversation.send.changed`. */
enum class SendDeliveryState {
    PENDING, SUBMITTED, FAILED, LOCAL;

    companion object {
        fun of(wire: String): SendDeliveryState = when (wire) {
            org.ramflux.sdk.SendChanged.SUBMITTED -> SUBMITTED
            org.ramflux.sdk.SendChanged.FAILED -> FAILED
            org.ramflux.sdk.SendChanged.LOCAL -> LOCAL
            else -> PENDING
        }
    }
}

/** One async send lifecycle update (`conversation.send.changed`). */
data class SendChangedSignal(
    val operationId: String,
    val clientMessageId: String? = null,
    val conversationId: String,
    val deliveryState: SendDeliveryState,
    val messageId: String? = null,
    val reason: String? = null,
    val errorCode: String? = null,
    val partial: Boolean = false,
) {
    /** True when the async failure is explicitly retryable under the same `operation_id`. */
    val retryableSameKey: Boolean get() = errorCode == SendRefusals.NETWORKING_PENDING

    /** Converts an async failure code into a typed [ClientProblem] for UI and block handling. */
    fun failureProblem(): ClientProblem = when (errorCode) {
        SendBlock.IDENTITY_CHANGE_PENDING ->
            ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = errorCode, check = errorCode)
        else ->
            ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE, statusName = errorCode, check = errorCode)
    }

    override fun toString() = "SendChangedSignal(<redacted>)"
}

/** Live owner-visible PRX agent progress signal (`agent.progress`). [taskId] is an opaque string. */
data class AgentProgressSignal(
    val conversationId: String,
    val runId: String,
    val kind: String,
    val state: String? = null,
    val tool: String? = null,
    val taskId: String? = null,
    val turnId: String? = null,
    val agent: String? = null
) {
    val isTerminal: Boolean
        get() = kind == "final" || state == "cancelled" || state == "interrupted"

    val isActive: Boolean
        get() = !isTerminal && (kind == "typing" || kind == "delta" || kind == "tool")

    override fun toString() = "AgentProgressSignal(<redacted>)"
}

data class ChatSignal(
    val refresh: Boolean,
    val peerTyping: PeerTyping? = null,
    val resubscribe: Boolean = false,
    val erase: HistoryEraseStep? = null,
    val sendChanged: SendChangedSignal? = null,
    val agentProgress: AgentProgressSignal? = null,
    val voiceTranscript: VoiceTranscriptSignal? = null,
    val conversationId: String? = null
)
enum class MessageDeleteScope { LOCAL, EVERYONE }

/** Reaction tokens: the SDK accepts exactly one grapheme, at most 64 bytes, no controls or blanks. */
object ChatReaction {
    /** The acknowledgement token other clients send; its UI label stays in resources. */
    const val ACK: String = "+"

    fun accepts(token: String): Boolean {
        if (token.isEmpty() || token.toByteArray(Charsets.UTF_8).size > 64) return false
        if (token.any { it.isISOControl() || it.isWhitespace() } || token.isBlank()) return false
        val iterator = java.text.BreakIterator.getCharacterInstance()
        iterator.setText(token)
        iterator.first()
        if (iterator.next() == token.length && iterator.next() == java.text.BreakIterator.DONE) {
            return true
        }
        return isSingleEmojiGraphemeSequence(token)
    }

    private fun isSingleEmojiGraphemeSequence(token: String): Boolean {
        val cps = token.codePoints().toArray()
        if (cps.isEmpty()) return false
        if (cps.size == 2 && cps.all { it in 0x1F1E6..0x1F1FF }) return true
        if ((cps[0] == 0x23 || cps[0] == 0x2A || cps[0] in 0x30..0x39) && cps.last() == 0x20E3) {
            return cps.size == 2 || (cps.size == 3 && cps[1] == 0xFE0F)
        }
        if (!isEmojiBaseCodePoint(cps[0])) return false
        var expectJoinedEmoji = false
        for (i in 1 until cps.size) {
            val cp = cps[i]
            if (expectJoinedEmoji) {
                if (!isEmojiBaseCodePoint(cp)) return false
                expectJoinedEmoji = false
            } else if (cp == 0x200D) {
                if (i == cps.lastIndex) return false
                expectJoinedEmoji = true
            } else if (!isEmojiClusterExtender(cp)) {
                return false
            }
        }
        return !expectJoinedEmoji
    }

    private fun isEmojiBaseCodePoint(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2300..0x23FF ||
            cp in 0x2B00..0x2BFF ||
            cp == 0x00A9 ||
            cp == 0x00AE ||
            cp == 0x203C ||
            cp == 0x2049 ||
            cp == 0x2122 ||
            cp == 0x2139 ||
            cp in 0x2194..0x21AA ||
            cp in 0x25AA..0x25FE ||
            cp == 0x3030 ||
            cp == 0x303D ||
            cp == 0x3297 ||
            cp == 0x3299

    private fun isEmojiClusterExtender(cp: Int): Boolean {
        val charType = Character.getType(cp)
        return cp == 0xFE0E ||
            cp == 0xFE0F ||
            cp in 0x1F3FB..0x1F3FF ||
            cp in 0xE0020..0xE007F ||
            charType == Character.NON_SPACING_MARK.toInt() ||
            charType == Character.COMBINING_SPACING_MARK.toInt() ||
            charType == Character.ENCLOSING_MARK.toInt()
    }
}

/**
 * One read-model page in reading order (oldest first). [older] is the opaque cursor of the previous page, and
 * [trailingPeerReadId] carries the newest hidden peer row (`"task"` or `"surface"`) when it sits newer than all
 * visible incoming rows.
 */
data class TimelinePage(
    val rows: List<TimelineSummary>,
    val older: String?,
    val trailingPeerReadId: String? = null,
    val allVisibleIncomingRead: Boolean = false,
    val surfaceReactions: Map<String, List<MessageReaction>> = emptyMap(),
    val surfaceOwn: Map<String, Boolean> = emptyMap(),
    val tombstonedSurfaceMessageIds: Set<String> = emptySet(),
) {
    override fun toString() = "TimelinePage(<redacted>)"
}

/** A conversation a message can be forwarded to; [title] is peer-controlled. [group] is set for group conversations. */
data class ForwardTarget(val conversation: String, val title: String, val group: String? = null) {
    override fun toString() = "ForwardTarget(<redacted>)"
}

data class ForwardTargetPage(val rows: List<ForwardTarget>, val next: String?) {
    override fun toString() = "ForwardTargetPage(<redacted>)"
}

interface MessageHistoryRepository {
    suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>>

    /** The newest page when [before] is null, otherwise the page older than the [TimelinePage.older] cursor. */
    suspend fun page(account: String, conversation: String, before: String? = null): ClientResult<TimelinePage> =
        if (before != null) {
            ClientResult.Ready(TimelinePage(emptyList(), null))
        } else {
            when (val rows = read(account, conversation)) {
                is ClientResult.Ready -> ClientResult.Ready(TimelinePage(rows.value, null))
                is ClientResult.Failed -> rows
                is ClientResult.Unavailable -> rows
            }
        }

    /** Moves this device's read position to [message] (local projection; see the implementation). */
    suspend fun markRead(account: String, conversation: String, message: String): ClientResult<Unit> = unavailable()

    /** Marks an incoming voice note played monotonically (`message.voice_played`). */
    suspend fun markVoicePlayed(account: String, conversation: String, message: String): ClientResult<Unit> = ClientResult.Ready(Unit)

    /** Runs or reads local on-device TinyASR voice-note speech-to-text (`conversation.transcribe_voice`). */
    suspend fun transcribeVoiceNote(
        account: String,
        conversation: String,
        message: String,
        uiLocale: String = java.util.Locale.getDefault().toLanguageTag(),
        languageHint: String = "auto",
        force: Boolean = false,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<VoiceTranscriptRecord> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Runs or reads local on-device TinyASR voice-note speech-to-text, passing an optional verified local audio path. */
    suspend fun transcribeVoiceNote(
        account: String,
        conversation: String,
        message: String,
        uiLocale: String = java.util.Locale.getDefault().toLanguageTag(),
        languageHint: String = "auto",
        force: Boolean = false,
        operationId: String = java.util.UUID.randomUUID().toString(),
        localAudioPath: String? = null,
    ): ClientResult<VoiceTranscriptRecord> =
        transcribeVoiceNote(account, conversation, message, uiLocale, languageHint, force, operationId)
    suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader>

    /** Cached [ConversationHeader] in memory for instant first-frame display, if still fresh. */
    fun cachedHeader(account: String, conversation: String): ConversationHeader? = null

    /** Cached newest [TimelinePage] in memory for instant first-frame display, if available. */
    fun cachedPage(account: String, conversation: String): TimelinePage? = null

    /** Enriches an already-cached [ConversationHeader] in memory with resolved peer display name or AI flag. */
    fun cacheHeaderHint(account: String, conversation: String, title: String? = null, ai: Boolean? = null) = Unit

    /** Reads [header] bypassing any in-memory directory/header cache (used on explicit user refresh). */
    suspend fun refreshHeader(account: String, conversation: String): ClientResult<ConversationHeader> = header(account, conversation)

    /** Unhides [conversation] when hidden (`conversation.hide` `{hidden: false}`), preserving 100% of message history. */
    suspend fun ensureUnhidden(account: String, conversation: String): ClientResult<Unit> = ClientResult.Ready(Unit)

    /**
     * Mutes or unmutes the conversation on this account (`conversation.mute`, indefinitely). Returns the muted
     * state the SDK accepted.
     */
    suspend fun setMuted(account: String, conversation: String, muted: Boolean): ClientResult<Boolean> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    /** Group presentation is enabled only after canonical group/conversation readback. */
    suspend fun groupHeader(account: String, group: String, conversation: String): ClientResult<ConversationHeader> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
    suspend fun sendAvailability(): ClientResult<Unit>
    suspend fun send(
        account: String,
        conversation: String,
        text: String,
        operationId: String,
    ): ClientResult<SendReceipt>
    suspend fun edit(
        account: String,
        conversation: String,
        message: String,
        text: String,
        expectedRevision: Long,
        operationId: String,
    ): ClientResult<Unit> = unavailable()
    suspend fun reply(
        account: String,
        conversation: String,
        message: String,
        text: String,
        operationId: String,
    ): ClientResult<Unit> = unavailable()
    suspend fun react(
        account: String,
        conversation: String,
        message: String,
        token: String,
        remove: Boolean,
        operationId: String,
    ): ClientResult<Unit> = unavailable()
    suspend fun delete(
        account: String,
        conversation: String,
        message: String,
        scope: MessageDeleteScope,
        operationId: String,
    ): ClientResult<Unit> = unavailable()
    suspend fun setTyping(account: String, conversation: String, active: Boolean): ClientResult<Unit> = unavailable()
    fun updates(account: String): Flow<ClientResult<ChatSignal>> = emptyFlow()

    /** One page of conversations a message can be forwarded to, following the directory cursor. */
    suspend fun forwardTargets(account: String, cursor: String? = null): ClientResult<ForwardTargetPage> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Titles of [conversations] from the directory, in one pass over its pages; unknown ids are absent. */
    suspend fun conversationTitles(account: String, conversations: Set<String>): ClientResult<Map<String, String>> =
        ClientResult.Ready(emptyMap())

    /** Lists unfinished prepare-backed sends (`conversation.send.pending`). */
    suspend fun pendingSends(account: String, cursor: String? = null, limit: Int = 64): ClientResult<PendingSendPage> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Reads the status of one send operation without replaying it (`conversation.send.status`). */
    suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * Saves a 1:1 DM, Agent DM, or MLS group message to the account's Personal E2EE Notepad
     * (`conversation.save_to_notepad`). [sourceLabel] is the raw peer/agent/group display name (`<= 256` UTF-8 bytes).
     */
    suspend fun saveToNotepad(
        account: String,
        sourceConversationId: String?,
        sourceMessageId: String? = null,
        groupId: String? = null,
        postId: String? = null,
        sourceLabel: String? = null,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<SavedNoteReceipt> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)

    /**
     * Permanently erases all notes, attachments, and search tokens in the account's Personal Notepad
     * across own devices (`conversation.purge` on `"notepad:..."`), keeping Notepad usable for new notes.
     */
    suspend fun clearNotepad(
        account: String,
        conversation: String,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
}

/** Confirmation receipt returned by `conversation.save_to_notepad`. */
data class SavedNoteReceipt(
    val conversationId: String,
    val messageId: String,
    val mediaCount: Int = 0,
) {
    override fun toString() = "SavedNoteReceipt(<redacted>)"
}

/** One unfinished send from `conversation.send.pending` (without plaintext body). */
data class PendingSendSummary(
    val operationId: String,
    val clientMessageId: String,
    val phase: String,
    val drainPaused: Boolean,
    val live: Boolean,
    val expiresAt: Long,
    val conversationId: String,
    val prepareIds: List<String>,
) {
    override fun toString() = "PendingSendSummary(<redacted>)"
}

/** One page of unfinished sends from `conversation.send.pending`. */
data class PendingSendPage(val sends: List<PendingSendSummary>, val nextCursor: String?)

/** Outcome of one send operation from `conversation.send.status`. */
data class SendStatusSummary(
    val phase: String,
    val delivered: Boolean?,
    val effects: String?,
    val cancelled: Boolean,
    val messageId: String?,
    val errorCode: String? = null,
)

private fun unavailable(): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
