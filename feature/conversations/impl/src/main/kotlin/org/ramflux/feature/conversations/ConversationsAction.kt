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
    data object OpenContacts : ConversationsAction
    data object OpenStrangers : ConversationsAction

    /** The list is on screen (subscribe to changes) or not (cancel the subscription). */
    data class Visible(val visible: Boolean) : ConversationsAction
    data class Open(val id: String) : ConversationsAction
}
