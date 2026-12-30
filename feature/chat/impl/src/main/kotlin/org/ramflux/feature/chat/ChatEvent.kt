// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
sealed interface ChatEvent {
    data object Back : ChatEvent
    data object Sent : ChatEvent
    data object Details : ChatEvent
    data object Call : ChatEvent
    data object VideoCall : ChatEvent
    data object Storage : ChatEvent

    /** Every PRX target erased the agent's history of this conversation: post the local notification. */
    data object HistoryErased : ChatEvent

    data class Pick(val source: PickSource) : ChatEvent

    /** A decrypted app-private file to hand to the system (view after confirmation, share or save). */
    data class File(val path: String, val mime: String, val name: String, val use: FileUse) : ChatEvent {
        override fun toString() = "File(<redacted>)"
    }

    /** A card link the person confirmed and the runtime answered as opened; hand it to the system browser. */
    data class OpenUrl(val url: String) : ChatEvent {
        override fun toString() = "OpenUrl(<redacted>)"
    }

    /** MLS group chat: open the invite panel of the group ("Get invite link"). Nothing is created or copied by this. */
    data object MlsInvite : ChatEvent

    /** MLS group chat: open group info, where every warning row is listed. */
    data object MlsAlerts : ChatEvent

    /** Copy [text] to the clipboard; it is message plaintext and is never logged. */
    data class Copy(val text: String) : ChatEvent {
        override fun toString() = "Copy(<redacted>)"
    }

    /** The person tapped "Join group" on a DM Join card (`ramflux://group/join?l=...`); link is never logged. */
    data class JoinGroupLink(val link: String) : ChatEvent {
        override fun toString() = "JoinGroupLink(<redacted>)"
    }

    /** A message or attachment was saved to the personal E2EE Notepad (`conversation.save_to_notepad`). */
    data object SavedToNotepad : ChatEvent
}

enum class FileUse { OPEN, SHARE, SAVE }

/** Where new media comes from: the system photo picker, the document picker or the system camera. */
enum class PickSource { PHOTO, FILE, CAMERA }
