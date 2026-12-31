// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.*
import org.ramflux.data.IdentityReviewState
import org.ramflux.data.IdentityState
import org.ramflux.data.MlsGroupRejoinReason
import org.ramflux.data.MlsGroupWarning
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskRecord
import org.ramflux.data.VoiceTranscriptUiState
import org.ramflux.data.cards.CardImageSource
import org.ramflux.data.cards.CardState
import org.ramflux.designsystem.UiText
/** Timeline entries carry typed values; the screen formats times and dates for the current locale. */
@Immutable sealed interface TimelineItem {
    val id: String

    /** Creation time in epoch seconds, or null when the read model has none. */
    val sentAt: Long?
}

@Immutable data class CallItem(override val id: String, override val sentAt: Long?, val own: Boolean = false) : TimelineItem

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
    val images: CardImageSource = CardImageSource.None,
    /** Confirmed wire `message_id` backing a direct-chat card surface, or null when unbound. */
    val messageId: String? = null,
    /** True when this account authored the card surface. */
    val own: Boolean = false,
    /** Reactions attached to a direct-chat card surface (`conversation.react`). */
    val reactions: ImmutableList<ReactionCount> = persistentListOf()
) : TimelineItem {
    override fun toString() = "CardItem(<redacted>)"
}

/**
 * A task (or standalone conversation-level approval) rendered inside a direct-message timeline.
 * All peer/agent-controlled strings inside [task] and [approvals] are rendered through `UntrustedText`.
 */
@Immutable data class TaskItem(
    override val id: String,
    override val sentAt: Long?,
    val task: TaskRecord,
    val approvals: ImmutableList<TaskPermission> = persistentListOf(),
    val expanded: Boolean = false,
    val busy: Boolean = false,
    val declining: Boolean = false,
    val notice: UiText? = null,
    val standaloneApproval: Boolean = false
) : TimelineItem {
    override fun toString() = "TaskItem(<redacted>)"
}

/** Pending host confirmation for cancelling a task or answering a linked approval in a direct chat. */
@Immutable sealed interface TaskConfirm {
    val taskId: String

    data class CancelTask(override val taskId: String, val title: String) : TaskConfirm {
        override fun toString() = "TaskConfirm.CancelTask(<redacted>)"
    }

    data class DecideApproval(
        override val taskId: String,
        val permission: TaskPermission,
        val approve: Boolean
    ) : TaskConfirm {
        override fun toString() = "TaskConfirm.DecideApproval(<redacted>)"
    }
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

/** One reaction token with its count, own-reaction marker, and reactor identifiers when supplied by Core. */
@Immutable data class ReactionCount(
    val token: String,
    val count: Int,
    val mine: Boolean = false,
    val actors: ImmutableList<String> = persistentListOf()
)

/** What an MLS group row shows besides its text: a send state (the SDK owns queued and delayed posts) or "Deleting…". */
enum class GroupDeliveryKind { QUEUED, DELAYED, NOT_SENT, DELETING }

/** The typed reason a group state line shows; the screen turns it into its text. */
enum class GroupReason {
    CATCHING_UP,
    HOST_UNREACHABLE,
    FETCHING_TOKENS,
    WAITING,
    DELAYED,
    RATE_LIMITED,
    RATE_LIMITED_NO_RESET,
    TOO_LARGE,
    NOT_MEMBER,
    REJOIN_NEEDED,
    PACED,
    DELETING,
    UNAVAILABLE,
    MESSAGE_NOT_FOUND,
    NOT_AUTHOR,
    NOT_ADMIN,
    VOID_NOT_HEAD,
    SYNCING,
    SYNC_BUSY,
    MUTATION_REFUSED,
    GENERIC
}

/** [number] is the time (unix ms), the byte limit or the count the reason's text names. */
@Immutable data class GroupDelivery(val kind: GroupDeliveryKind, val reason: GroupReason, val number: Long? = null)

/** A group service row (member change, settings, a row the client cannot draw). Names are peer data. */
@Immutable data class GroupName(val display: String?, val me: Boolean) {
    override fun toString() = "GroupName(<redacted>)"
}

@Immutable sealed interface GroupLine {
    data class Joined(val first: GroupName, val others: Int) : GroupLine
    data class Left(val first: GroupName, val others: Int) : GroupLine
    data class Removed(val actor: GroupName?, val target: GroupName) : GroupLine
    data class Banned(val actor: GroupName?, val target: GroupName) : GroupLine
    data class Role(val actor: GroupName?, val target: GroupName, val admin: Boolean) : GroupLine
    data class Renamed(val actor: GroupName?, val name: String) : GroupLine
    data class Approval(val actor: GroupName?, val on: Boolean) : GroupLine
    data object Void : GroupLine

    /** A void row: [actor] undid a change. */
    data class VoidBy(val actor: GroupName) : GroupLine

    /** The placeholder row at `from_log_seq` of an `undecryptable` warning: [count] messages cannot be read on this device. */
    data class Undecryptable(val count: Int) : GroupLine
    data object Updated : GroupLine
    data object Unsupported : GroupLine
    data object Floor : GroupLine
}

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
    /** The MLS group send or delete state of this row; null for every direct-chat row. */
    val groupDelivery: GroupDelivery? = null,
    /** The MLS group service row to draw instead of [content]; null for every direct-chat row. */
    val line: GroupLine? = null,
    /** An MLS group row whose change a later `void` row undid: it shows the "Undone" mark. */
    val undone: Boolean = false,
    /** An own, posted MLS group row: "Delete for everyone" is offered. */
    val deletable: Boolean = false,
    /** What failed, when it is not the send itself (a delete for everyone that did not go through); null is "Not sent". */
    val failure: UiText? = null,
    /** A second line under [failure] ("It may have reached the chat."). */
    val failureDetail: UiText? = null,
    /** For a local row: what it is, which decides the actions it offers. */
    val local: LocalRow = LocalRow.LOCAL,
    /** For a local row: whether Retry or "Send again" is offered (not when the files to send are gone). */
    val canRetry: Boolean = true,
    /** An MLS group card surface bound to this post via the SDK `card.session.*` pipeline; null for non-card rows. */
    val card: CardItem? = null,
    /** Non-blank raw source display name projected on notes saved via `conversation.save_to_notepad`. */
    val sourceLabel: String? = null,
    /** On-device TinyASR voice transcription UI state for a voice-note message (`Idle` for non-voice rows). */
    val voiceTranscript: VoiceTranscriptUiState = VoiceTranscriptUiState.Idle,
    /** True when the person collapsed an available `Ready` voice transcript during this session. */
    val voiceTranscriptCollapsed: Boolean = false
) : TimelineItem {
    override fun toString() = "MessageItem(<redacted>)"
}

/** Resolved display identity for reactor attribution in the Reaction Details bottom sheet. */
@Immutable data class ReactorProfile(val name: String, val ai: Boolean = false) {
    override fun toString() = "ReactorProfile(<redacted>)"
}

/** Pending PRX agent run approval (`agent.approval.list`) rendered inline inside [ChatScreen] for single-tap decision. */
@Immutable data class InlineAgentApprovalUi(
    val approvalId: String,
    val agentLabel: String,
    val tool: String,
    val preview: String,
    val expiresAt: String
) {
    override fun toString() = "InlineAgentApprovalUi(<redacted>)"
}

/** The PRX history erase of this conversation as shown under the timeline; [retry] offers erasing again. */
@Immutable data class EraseNotice(val text: UiText, val failed: Boolean = false, val retry: Boolean = false)

@Immutable data class ChatState(
    val conversationId: String = "",
    val groupId: String? = null,
    val title: UiText? = null,
    /** The direct peer is an SDK-verified AI agent (the header shows the AI marker). */
    val titleAi: Boolean = false,
    /** True when an AI agent direct peer supports 1:1 realtime voice calls (`voice_call_capable`). */
    val agentVoiceCallCapable: Boolean = false,
    val peerAvatarPath: String? = null,
    val peerAvatarCacheKey: String? = null,
    val headerProblem: UiText? = null,
    val rows: ImmutableList<TimelineItem> = persistentListOf(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val sending: Boolean = false,
    val draft: String = "",
    /** Cursor offset applied on programmatic draft updates (e.g. inline mention replacement); null defaults to end. */
    val draftCursor: Int? = null,
    val canSend: Boolean = false,
    val problem: UiText? = null,
    val unavailable: UiText? = null,
    val composer: ComposerMode = ComposerMode.SEND,
    val actionTarget: String? = null,
    val expectedRevision: Long = 0,
    val selectedId: String? = null,
    val peerTyping: Boolean = false,
    val deliveryNotice: UiText? = null,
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
    /** The direct peer's name for the identity banner and sheet (peer-controlled); null until the header names it. */
    val peerName: String? = null,
    /** The direct peer's `identity_state`; [IdentityState.CHANGED] shows the banner, which has no dismiss. */
    val identityState: IdentityState = IdentityState.UNKNOWN,
    /** A send was refused with `identity_change_pending`: the composer shows the prompt while the identity stays changed. */
    val sendBlocked: Boolean = false,
    /** The identity change sheet, while it is open. */
    val review: IdentityReviewState? = null,
    /** The MLS group chat extras; null for every other chat. */
    val mls: MlsChatUi? = null,
    /** The live import the viewer plays from while the video still downloads; null otherwise. */
    val viewerStream: org.ramflux.data.ImportReader? = null,
    /** The local send whose cancel waits for the "delete for everyone" confirmation. */
    val cancelSend: String? = null,
    /** The undecided delete whose "Remove from this phone" waits for confirmation. */
    val removeSend: String? = null,
    /** The message whose delete waits for its confirmation, with the scope asked about; null when none is asked. */
    val confirmDelete: DeleteConfirm? = null,
    /** The agent history erase that a delete for everyone started (`prx.history.erase.changed`); null when none runs. */
    val erase: EraseNotice? = null,
    /** True while a stop request (`agent.turn.stop`) is in flight for an active agent reply. */
    val stoppingAgentTurn: Boolean = false,
    /** Pending host confirmation for a DM task cancellation or approval decision; null when none is open. */
    val pendingTaskConfirm: TaskConfirm? = null,
    /** True when this conversation is the account's built-in personal E2EE Notepad (`notepad:...`). */
    val isNotepad: Boolean = false,
    /** True when the Clear Notepad destructive confirmation dialog is open inside Notepad. */
    val confirmClearNotepad: Boolean = false,
    /** True while `conversation.purge` on Notepad is in flight. */
    val clearingNotepad: Boolean = false,
    /** Pending `agent.approval.list` requests targeting this conversation (`status == "pending" && decision == null`). */
    val agentApprovals: ImmutableList<InlineAgentApprovalUi> = persistentListOf(),
    /** Resolved reactor profiles (human contacts, group members, AI agents) keyed by principal/anchor. */
    val reactorDirectory: ImmutableMap<String, ReactorProfile> = persistentMapOf(),
    /** Identifiers belonging to the signed-in account so own actor entries are deduplicated against `mine`. */
    val selfPrincipals: ImmutableSet<String> = persistentSetOf()
) {
    override fun toString() = "ChatState(<redacted>)"
}

/** One member the inline mention overlay offers. [display] is null for a non-contact (the screen shows "Member"). */
@Immutable data class MentionRow(val anchor: String, val display: String?, val ai: Boolean, val handle: String? = null) {
    override fun toString() = "MentionRow(<redacted>)"
}

@Immutable data class MentionSheet(
    val rows: ImmutableList<MentionRow> = persistentListOf(),
    val loading: Boolean = false,
    val hasMore: Boolean = false
) {
    override fun toString() = "MentionSheet(<redacted>)"
}

/** Why an MLS group is read-only: no composer is shown and nothing is sent. [NOT_MEMBER]: a call was refused as a non-member. */
enum class GroupReadOnly { LEFT, REMOVED, BANNED, NOT_MEMBER, DISSOLVED }

/** The catch-up banner of an MLS group (D-M3-2). */
@Immutable sealed interface MlsCatchUpUi {
    /** [total] is 0 when unknown: the text has no numbers. Skip is offered. */
    data class Running(val done: Long, val total: Long) : MlsCatchUpUi

    /** The skip call is out. */
    data object Skipping : MlsCatchUpUi

    /** The SDK rejoins by itself; [reason] picks the text, null is the plain rejoining text. No Skip. */
    data class Rejoining(val reason: MlsGroupRejoinReason?) : MlsCatchUpUi
}

/** One warning banner (D-M3-3). [hideable] banners show "Hide"; the critical ones cannot be dismissed. */
@Immutable data class MlsBannerUi(val warning: MlsGroupWarning, val hideable: Boolean) {
    override fun toString() = "MlsBannerUi(<redacted>)"
}

/** Where "Show" scrolls the timeline to; the nonce makes a second tap on the same row scroll again. */
@Immutable data class MlsScrollTarget(val rowId: String, val nonce: Int)

/** The extras of an MLS group chat; null for a direct chat and for the old group chat. */
@Immutable data class MlsChatUi(
    val readOnly: GroupReadOnly? = null,
    /** Verified owner display name when dissolved; null when `closer_unverified` or `owner == null` (never guess). */
    val dissolvedBy: String? = null,
    /**
     * This account is out of the group and no row is in memory: the body shows this one centred line instead of a blank area
     * (rows that are in memory stay visible with the footer notice).
     */
    val historyUnavailable: UiText? = null,
    /** The composer is off until this unix-ms time (a temporary rate limit). */
    val limitedUntil: Long? = null,
    val refreshing: Boolean = false,
    /** The window lost its newest rows: posts of others are held out until it reloads, so the chat offers a jump to the newest. */
    val trimmed: Boolean = false,
    val confirmDelete: Boolean = false,
    val mention: MentionSheet? = null,
    val notice: GroupDelivery? = null,
    val catchUp: MlsCatchUpUi? = null,
    /** At most two, most severe first; [bannersMore] counts the rest, which group info lists. */
    val banners: ImmutableList<MlsBannerUi> = persistentListOf(),
    val bannersMore: Int = 0,
    /** The agent hint and "Get invite link" show with the admission banner (members of a group that is not read-only). */
    val admissionActions: Boolean = false,
    /** Messages sent now go out around this time (a privacy delay in the future). */
    val privacyEta: Long? = null,
    /** The head commit's service row: the only row that can be selected, with the one action "Undo this change". */
    val voidableRowId: String? = null,
    val voiding: Boolean = false,
    val confirmSkip: Boolean = false,
    val confirmVoid: Boolean = false,
    /** When non-null, names the hosted agent whose shared group history reset (`/new`) is awaiting confirmation. */
    val confirmResetAgent: String? = null,
    val scrollTo: MlsScrollTarget? = null,
    val syncing: Boolean = false
) {
    override fun toString() = "MlsChatUi(<redacted>)"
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
    val issued: Boolean = false,
    /** Pixel dimensions declared in message metadata, required by the strict sticker presentation guard. */
    val width: Int? = null,
    val height: Int? = null,
    /** Explicit animation flag from message metadata (`false` for static WebP stickers). */
    val animatedFlag: Boolean? = null,
    /** Optional inline thumbnail bytes carried by the message (e.g. 192x192 transparent WebP). */
    val thumbnail: org.ramflux.data.MediaThumbnail? = null,
    /** True when this attachment is a dedicated voice note. */
    val voiceNote: Boolean = false,
    /** Monotonic local/device-synced played flag for incoming voice notes. */
    val voicePlayed: Boolean = false,
    /** Normalized `0..=100` waveform bars (up to 64 bars when rendered). */
    val waveform: ImmutableList<Int> = persistentListOf()
) {
    val key: String get() = messageId + "/" + index
    override fun toString() = "AttachmentItem(<redacted>)"
}

/** True when [item] renders through the dedicated voice-note bubble instead of generic file rows. */
fun isVoiceNoteAttachment(item: AttachmentItem): Boolean = item.voiceNote

/** Strict attachment check for chromeless sticker rendering (STICKER-MEDIA-SPEC-01 section 3). */
fun isStickerAttachment(item: AttachmentItem): Boolean = org.ramflux.data.StickerGuard.isStickerAttachment(
    fileName = item.fileName,
    mimeType = item.mime,
    width = item.width,
    height = item.height,
    sizeBytes = item.size
)

/**
 * Strict message check for chromeless sticker rendering (STICKER-MEDIA-SPEC-01 section 3):
 * non-deleted, non-service message with empty/blank text and exactly 1 attachment passing [isStickerAttachment].
 */
fun isStickerMessage(row: MessageItem): Boolean {
    if (row.deleted || row.placeholder || row.service || row.line != null) return false
    val text = (row.content as? UiText.Data)?.value
    val first = row.attachments.singleOrNull() ?: return false
    return org.ramflux.data.StickerGuard.isStickerMessage(
        text = text,
        attachmentCount = row.attachments.size,
        fileName = first.fileName,
        mimeType = first.mime,
        width = first.width,
        height = first.height,
        sizeBytes = first.size
    )
}

/** A delete of [id] that waits for the person to confirm it; [scope] picks the wording and the delete that runs. */
data class DeleteConfirm(val id: String, val scope: org.ramflux.data.MessageDeleteScope) {
    override fun toString() = "DeleteConfirm(<redacted>)"
}
