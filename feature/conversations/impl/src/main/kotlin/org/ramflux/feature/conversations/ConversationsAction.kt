// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
sealed interface ConversationsAction {
    data object Refresh : ConversationsAction
    data object Resume : ConversationsAction
    data object LoadMore : ConversationsAction
    data object Back : ConversationsAction
    data object SetupAccount : ConversationsAction
    data object Compose : ConversationsAction
    data object OpenRequests : ConversationsAction

    /** The list is on screen (subscribe to changes) or not (cancel the subscription). */
    data class Visible(val visible: Boolean) : ConversationsAction
    data class Open(val id: String) : ConversationsAction
    data object OpenNotepad : ConversationsAction
    data object OpenArchived : ConversationsAction
    data object CloseArchived : ConversationsAction
    data class OpenRowMenu(val id: String) : ConversationsAction
    data object DismissRowMenu : ConversationsAction
    data class TogglePin(val id: String) : ConversationsAction
    data class ToggleArchive(val id: String) : ConversationsAction
    data class HideConversation(val id: String) : ConversationsAction
    data class AskDeleteConversation(val id: String) : ConversationsAction
    data object ConfirmDeleteConversation : ConversationsAction
    data object DismissDeleteConversation : ConversationsAction
    data class SearchQueryChanged(val query: String) : ConversationsAction
}
