// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls
sealed interface CallsAction {
    data class Visible(val value: Boolean) : CallsAction
    data object Refresh : CallsAction
    data object Back : CallsAction
    data object SetupAccount : CallsAction
    data class Select(val id: String) : CallsAction
    data class End(val id: String, val sequence: ULong, val decline: Boolean) : CallsAction

    /** Opens the call screen for one listed call (answering an incoming call or returning to a live call happens there). */
    data class Open(val id: String) : CallsAction

    /** Starts a fresh call for an ended call's conversation. */
    data class CallAgain(val conversationId: String) : CallsAction
    data object ToggleFacts : CallsAction
}
