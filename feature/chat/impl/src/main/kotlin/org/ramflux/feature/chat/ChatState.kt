// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.chat
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.*
import org.ramflux.data.cards.CardImageSource
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.UiText
/** Timeline entries carry typed values; the screen formats times and dates for the current locale. */
@Immutable sealed interface TimelineItem {
    val id: String

    /** Creation time in epoch seconds, or null when the read model has none. */
    val sentAt: Long?
}

@Immutable data class CallItem(override val id: String, override val sentAt: Long?) : TimelineItem

/**
 * An agent surface in the timeline (beta flow 13). [state] is the card runtime's view of the card; the renderer draws its
 * tree, lifecycle and host requests. [staleKey] and [staleSeq] report the last control whose event came back stale.
 */
@Immutable data class CardItem(
    override val id: String,
    override val sentAt: Long?,
    val ref: String,
    val state: CardState,
    val staleKey: String? = null,
    val staleSeq: Long = 0,
    /** Where this account's card images are read (the object API); images are unavailable without it. */
    val images: CardImageSource = CardImageSource.None
) : TimelineItem {
    override fun toString() = "CardItem(<redacted>)"
}

/** The strongest delivery state the read model reports for an own message. */
enum class Receipt { SENT, DELIVERED, READ }

enum class ComposerMode { SEND, REPLY, EDIT }

/** A message this device has not yet handed to the SDK, shown at the end of the timeline. */
/** What a local row is, which decides the actions it offers. */
enum class LocalRow {
    /** A send whose request never left this device: it can be sent again or discarded. */
    LOCAL,

    /** Cancelled by the person before its request left: shown neutral, with "Send again" and "Delete". */
    CANCELLED,

    /** A media send whose request may have left: Retry, or delete for everyone; never dropped here alone. */
    SENT_MAYBE,

    /** A delete for everyone in progress: no action. */
    DELETING,

    /** A delete for everyone that did not finish: Retry, or remove from this phone after a confirmation. */
    UNDECIDED,

    /** A send this device stopped without proof that it never left: delete for everyone, or remove from this phone. */
    STOPPED
}

enum class LocalDelivery {
    /** Waiting for a live session; it is sent when the connection returns (board MOB-B08). */
    QUEUED,
    SENDING,

    /** Refused or failed; the person can retry or discard it (board MOB-B05). */
    FAILED
}

/** One reaction token with its count; the token is peer-controlled text. */
@Immutable data class ReactionCount(val token: String, val count: Int)

@Immutable data class MessageItem(
    override val id: String,
    val sender: String,
    val own: Boolean,
    val deleted: Boolean,
    val content: UiText,
    override val sentAt: Long? = null,
    val revision: Long = 0,
    val edited: Boolean = false,
    val replyPreview: UiText? = null,
    val placeholder: Boolean = false,
    val service: Boolean = false,
    val receipt: Receipt? = null,
    val reactions: ImmutableList<ReactionCount> = persistentListOf(),
    val delivery: LocalDelivery? = null,
    val attachments: ImmutableList<AttachmentItem> = persistentListOf(),
    /** The author is an SDK-verified AI agent (shown with the AI marker). */
    val senderAi: Boolean = false,
    /** What failed, when it is not the send itself (a delete for everyone that did not go through); null is "Not sent". */
    val failure: UiText? = null,
    /** A second line under [failure] ("It may have reached the chat."). */
    val failureDetail: UiText? = null,
    /** For a local row: what it is, which decides the actions it offers. */
    val local: LocalRow = LocalRow.LOCAL,
    /** For a local row: whether Retry or "Send again" is offered (not when the files to send are gone). */
    val canRetry: Boolean = true
) : TimelineItem {
    override fun toString() = "MessageItem(<redacted>)"
}

/** The PRX history erase of this conversation as shown under the timeline; [retry] offers erasing again. */
@Immutable data class EraseNotice(val text: UiText, val failed: Boolean = false, val retry: Boolean = false)

@Immutable data class ChatState(
    val conversationId: String = "",
    val groupId: String? = null,
    val title: UiText? = null,
    /** The direct peer is an SDK-verified AI agent (the header shows the AI marker). */
    val titleAi: Boolean = false,
    val headerProblem: UiText? = null,
    val rows: ImmutableList<TimelineItem> = persistentListOf(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val sending: Boolean = false,
    val draft: String = "",
    val canSend: Boolean = false,
    val problem: UiText? = null,
    val unavailable: UiText? = null,
    val composer: ComposerMode = ComposerMode.SEND,
    val actionTarget: String? = null,
    val expectedRevision: Long = 0,
    val selectedId: String? = null,
    val peerTyping: Boolean = false,
    val deliveryNotice: UiText? = null,
    val typingProblem: UiText? = null,
    /** The first unread message, when the read model reports one; the timeline draws the unread divider above it. */
    val firstUnreadId: String? = null,
    /** The SDK reported an older page; scrolling to the top loads it. */
    val hasOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    /** At least one send waits for a live session; the timeline shows the offline notice. */
    val queued: Boolean = false,
    /** The image shown full screen, when one is open. */
    val viewer: AttachmentItem? = null,
    /** The forward chooser, while it is open. */
    val forward: ForwardSheet? = null,
    /** The send preview of picked photos and videos, while it is open. */
    val preview: SendPreview? = null,
    /** "2 of 5" in the viewer when the message has more than one picture or video. */
    val viewerPosition: ViewerPosition? = null,
    /** The conversation gallery, while it is open. */
    val gallery: GallerySheet? = null,
    /** The live import the viewer plays from while the video still downloads; null otherwise. */
    val viewerStream: org.ramflux.data.ImportReader? = null,
    /** The local send whose cancel waits for the "delete for everyone" confirmation. */
    val cancelSend: String? = null,
    /** The undecided delete whose "Remove from this phone" waits for confirmation. */
    val removeSend: String? = null,
    /** The message whose delete waits for its confirmation, with the scope asked about; null when none is asked. */
    val confirmDelete: DeleteConfirm? = null,
    /** The agent history erase that a delete for everyone started (`prx.history.erase.changed`); null when none runs. */
    val erase: EraseNotice? = null
) {
    override fun toString() = "ChatState(<redacted>)"
}

/** One conversation the chooser offers; [title] is peer-controlled. */
@Immutable data class ForwardRow(val conversation: String, val title: String, val group: String? = null) {
    override fun toString() = "ForwardRow(<redacted>)"
}

/** The forward chooser: a paged list of conversations, following the directory cursor. */
@Immutable data class ForwardSheet(
    val rows: ImmutableList<ForwardRow> = persistentListOf(),
    val loading: Boolean = true,
    val hasMore: Boolean = false,
    val problem: UiText? = null,
    /** The message is being re-sent; the chooser shows progress without a percentage. */
    val sending: Boolean = false
) {
    override fun toString() = "ForwardSheet(<redacted>)"
}

enum class GalleryTab { MEDIA, FILES }

/** The conversation gallery: one tab of items from a bounded window over the paged history. */
@Immutable data class GallerySheet(
    val tab: GalleryTab = GalleryTab.MEDIA,
    val items: ImmutableList<AttachmentItem> = persistentListOf(),
    val loading: Boolean = true,
    val hasMore: Boolean = false,
    val problem: UiText? = null
) {
    override fun toString() = "GallerySheet(<redacted>)"
}

@Immutable data class ViewerPosition(val index: Int, val count: Int)

/** One staged item of the send preview; [path] is its outbox file. */
@Immutable data class PreviewItem(val index: Int, val kind: AttachmentKind, val path: String, val fileName: String, val size: Long) {
    override fun toString() = "PreviewItem(<redacted>)"
}

/** Picked photos and videos staged for one message; [progress] is local staging and transcoding work. */
@Immutable data class SendPreview(
    val items: ImmutableList<PreviewItem> = persistentListOf(),
    val preparing: Boolean = false,
    val progress: Float? = null,
    val caption: String = "",
    val problem: UiText? = null
) {
    override fun toString() = "SendPreview(<redacted>)"
}

enum class AttachmentKind { IMAGE, ANIMATED, VIDEO, FILE }

/** What the bubble of one attachment shows; mapped from the transfer state of the media repository. */
enum class AttachmentStatus {
    /** An untrusted sender: nothing is decoded or downloaded until the person taps. */
    HIDDEN,

    /** Not on this device yet; tapping downloads it. */
    AVAILABLE,
    LOADING,
    READY,

    /** Failed in a way a retry may fix. */
    FAILED,

    /** The 24-hour access window has passed. */
    EXPIRED,

    /** Removed by the sender. */
    REVOKED,

    /** This device holds no key for it (paired after the message was sent). */
    NOT_ON_DEVICE,

    /** A local send that is staged or uploading. */
    SENDING,

    /** A local send waiting for the connection; it goes out on its own. */
    QUEUED,

    /** A local send the SDK refused; the message offers retry and discard. */
    UNSENT,

    /** A local send being staged and handed to the SDK (prepare chunks); it can be cancelled. */
    PREPARING,

    /** An upload or download the person paused; it keeps its percent and resumes from there. */
    PAUSED,

    /** A local send the person cancelled before it was sent; it offers retry and discard. */
    CANCELLED,

    /** A download waiting for a free slot (at most three run at once). */
    WAITING,

    /** A local send the person deletes for everyone; the delete is running. */
    DELETING,

    /** That delete did not go through; Retry tries it again. */
    DELETE_FAILED,

    /** A send this device stopped without proof that it never left; the line under it says so. */
    STOPPED
}

@Immutable data class AttachmentItem(
    val messageId: String,
    val index: Int,
    val kind: AttachmentKind,
    /** Peer-controlled; always rendered through the untrusted file-name primitive. */
    val fileName: String,
    val size: Long,
    /** Width over height from message data only, so the row never changes height after download. */
    val aspect: Float,
    val status: AttachmentStatus,
    /** The decrypted file in app-private storage once [status] is READY. */
    val localPath: String? = null,
    val mime: String = "",
    /** Determinate transfer progress (0-1) for PREPARING, SENDING, LOADING and PAUSED; null is indeterminate. */
    val progress: Float? = null,
    /** Video length the sender declared, for the duration chip before the file is here. */
    val durationMs: Long? = null,
    /** Why a send or download failed, in the person's words; null uses the state's own text. */
    val note: UiText? = null,
    /** A video that can play while it downloads (the viewer reads the verified part through the SDK). */
    val playable: Boolean = false,
    /** An own send whose request may have left: its cancel control is the delete for everyone. */
    val issued: Boolean = false
) {
    val key: String get() = messageId + "/" + index
    override fun toString() = "AttachmentItem(<redacted>)"
}

/** A delete of [id] that waits for the person to confirm it; [scope] picks the wording and the delete that runs. */
data class DeleteConfirm(val id: String, val scope: org.ramflux.data.MessageDeleteScope) {
    override fun toString() = "DeleteConfirm(<redacted>)"
}
