// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Counts and visibility come from the SDK's reader-qualified projection. */
data class ConversationSummary(
    val id: String,
    val title: String,
    val unread: ULong,
    val archived: Boolean,
    val isUnread: Boolean,
    val lastActivity: Long? = null,
    val muted: Boolean = false,
    val group: Boolean = false,
    /** The group id of a group conversation, when the directory row carries it. */
    val groupId: String? = null,
    /** True when no name is known and [title] is a short identifier; the screen isolates it left to right. */
    val titleIsIdentifier: Boolean = false,
    /** The direct peer carries the SDK-verified AI marker. */
    val ai: Boolean = false,
    /** True when the direct peer supports 1:1 realtime voice calls (`voice_call_capable`). */
    val voiceCallCapable: Boolean = false,
    /** The direct peer's contact identifier (the route's root commitment), when the directory row names it. */
    val peer: String? = null,
    /** What the row's last message is, from core's `preview`: its text, an attachment, or nothing to say. */
    val preview: ConversationPreview = ConversationPreview.None,
    /** Unread `@`-mentions count for MLS groups (`group.list`). */
    val unreadMentions: Long = 0L,
    /** True when an MLS group has been dissolved (read-only). */
    val dissolved: Boolean = false,
    /** Confirmed `read_log_seq` for MLS group rows when known from `group.list`. */
    val readLogSeq: Long? = null,
    /** Latest `last_log_seq` for MLS group rows when known from `group.list`. */
    val lastLogSeq: Long? = null,
    /** True when the conversation is hidden from both primary and archived conversation lists. */
    val hidden: Boolean = false,
    /** True when this conversation is the account's canonical Personal E2EE Notepad (`notepad:<43-char-base64url>`). */
    val isNotepad: Boolean = false,
    /** True when this conversation is pinned to the top of the conversation list (`conversation.pin` / `group.pin`). */
    val pinned: Boolean = false,
    /** Optional sort rank among pinned conversations (`pin_order`). */
    val pinOrder: Long? = null,
    /** True when OS/in-app notifications and unread inflation are suppressed for this row. */
    val notificationSuppressed: Boolean = false
)

/** The last-message line of a conversation row (`preview` of `conversation.directory`); core gives no sender or attachment type. */
sealed interface ConversationPreview {
    data object None : ConversationPreview
    data class Text(val text: String) : ConversationPreview
    data object Attachment : ConversationPreview
    data class VoiceNote(
        val durationText: String? = null,
        val durationMs: Long? = null,
        val author: String? = null,
    ) : ConversationPreview
}
data class ConversationPage(val rows: List<ConversationSummary>, val nextCursor: String?)

/** One live change of the directory, from the shared event subscription. */
sealed interface ConversationChange {
    /** A changed row. [titled] is false when the event carried no title; keep the one already shown. */
    data class Upsert(val row: ConversationSummary, val titled: Boolean) : ConversationChange
    data class Remove(val id: String) : ConversationChange

    /** Inbound contact requests changed; recount the message-requests row. */
    data object Requests : ConversationChange

    /** The event queue was reset or the event had no usable row: reload the loaded window. */
    data object Reload : ConversationChange
}

interface ConversationDirectoryRepository {
    suspend fun page(account: String, cursor: String? = null): ClientResult<ConversationPage>

    /** Archived conversations (`archived && !hidden`) for [account], merging archived 1:1 DMs and archived MLS groups. */
    suspend fun archivedPage(account: String, cursor: String? = null): ClientResult<ConversationPage> =
        ClientResult.Ready(ConversationPage(emptyList(), null))

    /** Archives or unarchives a 1:1 conversation (`conversation.archive`) or MLS group (`group.archive`). */
    suspend fun setArchived(
        account: String,
        conversation: String,
        archived: Boolean,
        groupId: String? = null,
    ): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Hides or unhides a 1:1 conversation (`conversation.hide`) or MLS group (`group.hide`) while preserving 100% of history. */
    suspend fun setHidden(
        account: String,
        conversation: String,
        hidden: Boolean,
        groupId: String? = null,
    ): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Permanently erases all stored messages, downloaded media, and search index entries (`conversation.purge` / `group.purge`). */
    suspend fun purge(
        account: String,
        conversation: String,
        groupId: String? = null,
    ): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Pins or unpins a 1:1/Notepad conversation (`conversation.pin`) or MLS group (`group.pin`). */
    suspend fun setPinned(
        account: String,
        conversation: String,
        pinned: Boolean,
        groupId: String? = null,
    ): ClientResult<Unit> = ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** O(1) direct lookup of the account's canonical Personal Notepad (`conversation.notepad.get`), even when `hidden == true`. */
    suspend fun getNotepad(account: String): ClientResult<ConversationSummary> =
        ClientResult.Unavailable(ClientFeature.CONVERSATIONS, UnavailableReason.UNSUPPORTED_BY_CORE)

    suspend fun searchAvailability(): ClientResult<Unit>
    suspend fun openAvailability(account: String, conversation: String): ClientResult<Unit>

    /** Pending inbound contact requests: the message-requests row of the list. */
    suspend fun pendingRequests(account: String): ClientResult<Int> =
        ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Live changes for [account]; collect while the list is visible. */
    fun changes(account: String): Flow<ClientResult<ConversationChange>> = emptyFlow()
}
