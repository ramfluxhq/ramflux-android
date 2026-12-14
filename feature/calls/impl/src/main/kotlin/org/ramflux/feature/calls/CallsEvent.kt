// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls
sealed interface CallsEvent {
    data object Back : CallsEvent
    data object SetupAccount : CallsEvent
    data class OpenCall(val accountId: String, val callId: String) : CallsEvent
    data class CallAgain(val accountId: String, val conversationId: String) : CallsEvent
}
