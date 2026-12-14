// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
sealed interface ContactsEvent {
    data object Back : ContactsEvent
    data object SetupAccount : ContactsEvent
    data class OpenChat(val account: String, val conversation: String) : ContactsEvent
    data class OpenCall(val account: String, val conversation: String) : ContactsEvent
}
