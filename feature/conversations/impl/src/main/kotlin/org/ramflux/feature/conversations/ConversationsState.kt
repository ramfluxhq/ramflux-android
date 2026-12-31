// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.*
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.UnavailableReason
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.UiText

@Immutable data class ConversationItem(
    val id: String,
    val title: String,
    val summary: UiText,
    val unread: String,
    val hasUnread: Boolean,
    val timestamp: UiText = UiText.Empty,
    val muted: Boolean = false,
    val pinned: Boolean = false,
    val pinOrder: Long? = null,
    val isNotepad: Boolean = false,
    val read: Boolean = false,
    val sender: String? = null,
    val group: Boolean = false,
    val groupId: String? = null,
    /** [title] is a short identifier (no contact name is known); shown left-to-right isolated. */
    val identifier: Boolean = false,
    /** The direct peer is an SDK-verified AI agent: shown with the AI marker, otherwise like a person. */
    val ai: Boolean = false,
    /** The direct peer's contact identifier, to match identity changes against; null for a group. */
    val peer: String? = null,
    /** Unread `@`-mentions count for MLS group rows (`0` for direct chats). */
    val unreadMentions: Long = 0L,
    /** Confirmed read position for MLS group rows when known from live session state. */
    val readLogSeq: Long? = null,
    /** Latest log sequence for MLS group rows when known from `group.list` or live session state. */
    val lastLogSeq: Long? = null,
    /** True when the conversation is archived (lives under the Archived folder rather than the primary list). */
    val archived: Boolean = false
) {
    /** The title as drawn: identifiers through the left-to-right identifier primitive. */
    val shownTitle: String get() = if (identifier) Bidi.ltr(title) else title
}

@Immutable data class ConversationsState(
    val accountId: String? = null,
    val accountLabel: String? = null,
    val rows: ImmutableList<ConversationItem> = persistentListOf(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val opening: Boolean = false,
    val loaded: Boolean = false,
    val hasMore: Boolean = false,
    /** False after a page that added no row to the bounded window: further pages load on request only. */
    val autoLoad: Boolean = true,
    /** Pending inbound contact requests (the message-requests row); null when they could not be read. */
    val requests: Int? = null,
    val accountRequired: Boolean = false,
    val problem: UiText? = null,
    val problemKind: ClientFailureKind? = null,
    val unavailable: UiText? = null,
    val unavailableReason: UnavailableReason? = null,
    /** Contacts whose identity is changed and not accepted (the list shows a warning glyph on their direct rows). */
    val changedPeers: ImmutableSet<String> = persistentSetOf(),
    /** Cached local PNG paths for direct contact avatars, keyed by peer principal. */
    val avatarPaths: ImmutableMap<String, String> = persistentMapOf(),
    /** Cached local PNG paths for MLS group avatars, keyed by group id. */
    val groupAvatarPaths: ImmutableMap<String, String> = persistentMapOf(),
    /** Confirmed `avatar_id` revision tokens for MLS group avatars, keyed by group id for cache-busting. */
    val groupAvatarIds: ImmutableMap<String, String> = persistentMapOf(),
    /** Archived conversations (`archived && !hidden`), merging archived 1:1 DMs and archived MLS groups. */
    val archivedRows: ImmutableList<ConversationItem> = persistentListOf(),
    /** Total visible archived conversations (`archivedRows.size`); `0` hides the Archived entry row on the main list. */
    val archivedCount: Int = 0,
    /** True while the user is viewing the Archived conversations folder screen. */
    val viewingArchived: Boolean = false,
    /** Row whose long-press action sheet is open; null when closed. */
    val menuTarget: ConversationItem? = null,
    /** Row awaiting destructive Delete Conversation confirmation; null when closed. */
    val confirmDeleteTarget: ConversationItem? = null,
    /** True while a conversation delete/purge request is in flight. */
    val mutatingConversation: Boolean = false,
    /** Active search query typed in the conversations search field. */
    val searchQuery: String = "",
    /** Supplemental search hits from `search.query` and hidden Notepad discovery. */
    val searchResults: ImmutableList<ConversationItem> = persistentListOf()
)
