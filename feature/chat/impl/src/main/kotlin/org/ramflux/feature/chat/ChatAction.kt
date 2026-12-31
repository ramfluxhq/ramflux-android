// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlinx.serialization.json.JsonObject
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.CardStamp
sealed interface ChatAction {
    /** A host event for the control at [key] of agent card [ref] (`input`, `activate`, `select_tab`, modal events). */
    data class CardInteract(val ref: String, val key: String, val event: CardEvent, val seen: CardStamp) : ChatAction

    /** The answer to a card's link or approval slot. [url] is the link the sheet showed; null for approvals. */
    data class CardAnswer(
        val ref: String,
        val slotId: String,
        val requestId: String,
        val token: JsonObject,
        val outcome: CardSlotOutcome,
        val url: String?
    ) : ChatAction {
        override fun toString() = "CardAnswer(<redacted>)"
    }

    /** First tap on a suspended card: resume it. */
    data class CardShow(val ref: String) : ChatAction

    /** Out of sync: re-read the card from the latest surface. */
    data class CardResync(val ref: String) : ChatAction

    /** The app locale and theme the cards draw with; changes are sent to the card runtime. */
    data class CardAppearance(val locale: String, val dark: Boolean) : ChatAction

    data class Load(val accountId: String, val conversationId: String, val groupId: String? = null, val title: String? = null) : ChatAction
    data object Refresh : ChatAction

    /** Lifecycle ON_RESUME: refreshes only if not loaded, watcher is inactive, or returning from background suspension. */
    data object Resume : ChatAction

    /** An MLS group window that lost its newest rows loads the newest page again. */
    data object JumpToNewest : ChatAction
    data class Draft(val text: String, val cursor: Int = text.length) : ChatAction
    data object Send : ChatAction

    /** Sends a curated bundled sticker immediately without opening a caption preview sheet. */
    data class SendSticker(val packId: String, val stickerId: String) : ChatAction

    /** Sends a recorded `.m4a` voice note from app-private cache with normalized 64-bar waveform. */
    data class SendVoiceNote(
        val path: String,
        val fileName: String,
        val mime: String,
        val durationMs: Long,
        val waveform: List<Int>
    ) : ChatAction {
        override fun toString() = "SendVoiceNote(<redacted>)"
    }

    /** Downloads/decrypts an uncached voice note into app-private storage without launching an external app chooser. */
    data class FetchVoiceNote(val key: String) : ChatAction

    /** Marks an incoming voice note as played locally and dispatches `message.voice_played` / `group.voice_played`. */
    data class MarkVoicePlayed(val messageId: String) : ChatAction

    /** Runs on-device TinyASR voice-note speech-to-text (`conversation.transcribe_voice`) for [messageId]. */
    data class TranscribeVoiceNote(val messageId: String, val force: Boolean = false) : ChatAction

    /** Toggles per-session local collapse/expand visibility of an already-transcribed voice note with zero extra RPCs. */
    data class ToggleVoiceTranscript(val messageId: String) : ChatAction

    /** Copies the completed transcript text of voice note [messageId] to the system clipboard. */
    data class CopyVoiceTranscript(val messageId: String) : ChatAction
    data object Back : ChatAction
    data class Select(val id: String) : ChatAction
    data object Dismiss : ChatAction
    data object Reply : ChatAction
    data object Edit : ChatAction

    /** Toggles [token], one grapheme the SDK accepts, on [messageId] (or the currently selected message when null). */
    data class React(val token: String, val messageId: String? = null) : ChatAction
    data object Copy : ChatAction

    /** Asks to delete the selected message from this person's own devices; nothing is deleted until [ConfirmDelete]. */
    data object DeleteForMe : ChatAction

    /** Asks to delete the selected message for everyone; nothing is deleted until [ConfirmDelete]. */
    data object DeleteForEveryone : ChatAction

    /** Erases the agent's history again after PRX gave up (re-issues the delete for everyone that started it). */
    data object RetryErase : ChatAction

    /** The person confirmed the delete that was asked. */
    data object ConfirmDelete : ChatAction

    /** The person declined the delete that was asked. */
    data object DismissDelete : ChatAction
    data object CancelComposer : ChatAction

    /** The timeline reached its oldest loaded row. */
    data object LoadOlder : ChatAction

    /** [id] is the newest row currently on screen. */
    data class Shown(val id: String) : ChatAction

    /** Sends a failed or queued local message again. */
    data class Retry(val id: String) : ChatAction

    /** Drops a failed local message whose request never left this device. */
    data class Discard(val id: String) : ChatAction

    /** Hands a ready attachment to another app (after the confirmation), when this device cannot show it. */
    data class OpenElsewhere(val key: String) : ChatAction

    /** Asks to delete for everyone a local media send whose request may have left (it opens the confirmation). */
    data class DeleteSend(val id: String) : ChatAction

    /** Asks to remove an undecided delete for everyone from this phone only (it opens the confirmation). */
    data class RemoveFromPhone(val id: String) : ChatAction
    data object ConfirmRemove : ChatAction
    data object DismissRemove : ChatAction
    data object Details : ChatAction
    data object Call : ChatAction
    data object VideoCall : ChatAction

    /** Downloads, opens or views the attachment with [key] depending on its state. */
    data class OpenAttachment(val key: String) : ChatAction
    data object CloseViewer : ChatAction

    /** Pauses the upload or download of the attachment with [key] (a local send pauses as a whole). */
    data class PauseTransfer(val key: String) : ChatAction

    /** Resumes a paused upload or download from where it stopped. */
    data class ResumeTransfer(val key: String) : ChatAction

    /** Cancels the transfer; a send that already reached the SDK asks to delete it for everyone first. */
    data class CancelTransfer(val key: String) : ChatAction

    /** The person confirmed deleting the cancelled send for everyone. */
    data object ConfirmCancelSend : ChatAction

    /** The person kept the send after all. */
    data object DismissCancelSend : ChatAction
    data class SaveAttachment(val key: String) : ChatAction
    data class ShareAttachment(val key: String) : ChatAction

    /** Opens the system photo picker, the document picker or the system camera. */
    data class Pick(val source: PickSource) : ChatAction

    /** Picker results; [uris] are the opaque content URIs the picker or the camera returned. */
    data class Picked(val uris: List<String>, val source: PickSource) : ChatAction

    /** Opens the forward chooser for message [messageId] (the selected one when null), or one item of it. */
    data class Forward(val messageId: String? = null, val index: Int? = null) : ChatAction

    /** The forward chooser reached its last loaded conversation. */
    data object ForwardMore : ChatAction

    /** Sends the message being forwarded to [conversation] again, with new keys. */
    data class ForwardTo(val conversation: String) : ChatAction
    data object CloseForward : ChatAction

    /** Removes item [index] from the send preview. */
    data class PreviewRemove(val index: Int) : ChatAction

    /** Moves item [index] of the send preview one place towards the start. */
    data class PreviewMove(val index: Int) : ChatAction
    data class PreviewCaption(val text: String) : ChatAction
    data object PreviewSend : ChatAction
    data object PreviewCancel : ChatAction

    data object OpenGallery : ChatAction

    /** The gallery reached its last loaded item. */
    data object GalleryMore : ChatAction
    data class GalleryTab(val tab: org.ramflux.feature.chat.GalleryTab) : ChatAction
    data object CloseGallery : ChatAction

    /** Opens the media storage screen of this account. */
    data object Storage : ChatAction

    /** Shows the next ([delta] 1) or previous (-1) picture or video of the message in the viewer. */
    data class ViewerStep(val delta: Int) : ChatAction

    /** "Review" on the identity banner or the composer prompt: opens the identity change sheet. */
    data object ReviewIdentity : ChatAction

    /** The explicit "Accept new identity" tap of the sheet; the only way a changed identity is accepted. */
    data object AcceptIdentity : ChatAction

    /** "Not now" in the sheet. */
    data object LaterIdentity : ChatAction

    /** The screen left the foreground; the draft is sealed to storage now. */
    data object Pause : ChatAction

    /** MLS group chat: dismissal of the "Delete for everyone" confirmation (confirmation shares [ConfirmDelete]). */
    data object CancelDelete : ChatAction

    /**
     * MLS group chat (M3). Skip opens the dialog; only [MlsConfirmSkip] calls `group.catch_up{skip: true}`. [MlsHideBanner] hides
     * a hideable banner for the session. [MlsShowUndecryptable] scrolls to the placeholder row (older pages load by the M2
     * paging path). [MlsUndo] opens the void confirmation for the row (or the log position `head_commit_rejected` names).
     */
    data object MlsSkip : ChatAction
    data object MlsConfirmSkip : ChatAction
    data object MlsCancelSkip : ChatAction
    data class MlsHideBanner(val code: String) : ChatAction
    data object MlsShowUndecryptable : ChatAction
    data class MlsUndo(val rowId: String) : ChatAction
    data object MlsConfirmUndo : ChatAction
    data object MlsCancelUndo : ChatAction
    data object MlsOpenInvite : ChatAction
    data object MlsOpenAlerts : ChatAction

    /** Reset a hosted agent's shared group history (`/new`) — owner/admin/agent-owner only, confirmed first. */
    data class MlsResetAgent(val anchor: String, val name: String) : ChatAction
    data object MlsConfirmResetAgent : ChatAction
    data object MlsCancelResetAgent : ChatAction

    /** DM Join card: taps "Join group" on a `ramflux://group/join?l=...` message (verbatim link, never logged). */
    data class JoinGroupFromLink(val link: String) : ChatAction

    /** Asks the agent host to stop a running reply turn (`agent.turn.stop`) in this DM or group. */
    data class StopAgentTurn(val agentAnchor: String? = null, val turnId: String? = null) : ChatAction

    /** MLS group chat: inline `@` mention autocomplete over loaded members. */
    data object MentionMore : ChatAction
    data object MentionClose : ChatAction
    data class MentionPick(val anchor: String, val fallbackDisplay: String? = null) : ChatAction {
        override fun toString() = "MentionPick(<redacted>)"
    }

    /** Direct chat tasks and linked approvals (`task.*`, `grant.approve`, `grant.deny`). */
    data class TaskAccept(val taskId: String) : ChatAction
    data class TaskDecline(val taskId: String) : ChatAction
    data class TaskRequestCancel(val taskId: String) : ChatAction
    data class TaskToggleSteps(val taskId: String) : ChatAction
    data class TaskRequestApprovalDecision(val taskId: String, val reference: String, val approve: Boolean) : ChatAction
    data object TaskConfirmAction : ChatAction
    data object TaskDismissConfirm : ChatAction

    /** Saves [messageId] (or the selected message/card when null) to the personal Notepad (`conversation.save_to_notepad`). */
    data class SaveToNotepad(val messageId: String? = null) : ChatAction

    /** Destructive Clear Notepad (`conversation.purge` on `notepad:...`) confirmation actions. */
    data object AskClearNotepad : ChatAction
    data object ConfirmClearNotepad : ChatAction
    data object DismissClearNotepad : ChatAction

    /** Single-tap direct decision on a pending PRX `agent.approval.list` item (`agent.approval.decide`). */
    data class AgentApprovalDecide(val approvalId: String, val approve: Boolean) : ChatAction
}
