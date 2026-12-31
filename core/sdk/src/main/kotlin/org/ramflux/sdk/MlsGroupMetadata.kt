// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/*
 * Readers of the MLS group methods (core's method table) and of the `group.event` topic. They are pure functions over
 * one SDK reply: the reply is read once and wiped. Unknown enum values are kept as UNKNOWN with the raw code; a payload is
 * never logged and every type that holds a link, name, anchor or text prints `<redacted>`.
 *
 * Shapes follow method table r3 as changed by r4 (MLS-GUI-M2-r4-deltas): service rows have no `author` and only `by` names the
 * actor; `settings` has no `push`; refresh uses `group.refresh`; unread state and `last_post` ride on the group rows; own
 * unsent rows are `state: pending` with a `send{state, params}`. The event frame carries the payload in `body` (the frame
 * root is the fallback), a `post` event carries the history row under `post`, and `membership` and `settings` events carry
 * their body under `body`. Where r4 does not give a wire position (the `post` event nesting, the `body` nesting) the reader
 * assumes the nesting above.
 */

enum class MlsRole { OWNER, ADMIN, MEMBER, UNKNOWN }

enum class MlsPush { MENTIONS_REPLIES, ALL, NONE, UNKNOWN }

enum class MlsCatchUpState { IDLE, RUNNING, REJOINING }

/** The SDK-verified author of a post or a roster row. [display] is null for a non-contact (the screen shows "Member"). */
data class MlsAuthor(val anchor: String, val display: String?, val aiFlag: Boolean, val isMe: Boolean) {
    override fun toString() = "MlsAuthor(<redacted>)"
}

/** One invite. [usesLeft] is set only by `group.create` and `group.invite.create`; [revoked] only by `group.invite.list`. */
data class MlsInviteMetadata(
    val inviteId: String,
    val link: String,
    val maxUses: Long?,
    val usesLeft: Long?,
    val expiresAt: Long?,
    val revoked: Boolean,
) {
    override fun toString() = "MlsInviteMetadata(link=<redacted>)"
}

data class MlsQuota(val limit: Long, val remaining: Long, val firstDay: Boolean, val resetsAt: Long?)

/** `privacy_delay`: null (never delays), armed (`send_after` null) or waiting until [sendAfter]. */
sealed interface MlsPrivacyDelay {
    data object Armed : MlsPrivacyDelay
    data class Waiting(val sendAfter: Long) : MlsPrivacyDelay
}

enum class MlsRejoinReason { PRUNED, GATE_REJECTED, APPLY_FAILED, WELCOME_EXPIRED, STATE_LOST, UNKNOWN }

enum class MlsHostUnusualKind { LATE_ROLL, LATE_REPLY, UNKNOWN }

/**
 * One warning code with its typed params (M3 contract 2.7). [key] is the wire code; warnings of a group are a set keyed by it.
 * Params never carry a name or an id except the host node of `host_ip_visible`, which the info row shows.
 */
sealed interface MlsWarningCode {
    val key: String

    data class ForkAlarm(val headN: Long?) : MlsWarningCode {
        override val key get() = "fork_alarm"
    }

    /** [raw] is set only for [MlsRejoinReason.UNKNOWN]. */
    data class RejoinNeeded(val reason: MlsRejoinReason, val raw: String?) : MlsWarningCode {
        override val key get() = "rejoin_needed"
    }

    data class Undecryptable(val count: Long, val fromLogSeq: Long?) : MlsWarningCode {
        override val key get() = "undecryptable"
    }

    data object AdmissionNeedsOnline : MlsWarningCode {
        override val key get() = "admission_needs_online"
    }

    data class HostUnusual(val kind: MlsHostUnusualKind) : MlsWarningCode {
        override val key get() = "host_unusual"
    }

    data object MembershipUnconfirmed : MlsWarningCode {
        override val key get() = "membership_unconfirmed"
    }

    data class HeadCommitRejected(val logSeq: Long?) : MlsWarningCode {
        override val key get() = "head_commit_rejected"
    }

    data class HostIpVisible(val hostNode: String?) : MlsWarningCode {
        override val key get() = "host_ip_visible"
        override fun toString() = "HostIpVisible(<redacted>)"
    }

    data class Unknown(val code: String) : MlsWarningCode {
        override val key get() = code
    }
}

data class MlsWarning(val code: MlsWarningCode, val cleared: Boolean) {
    override fun toString() = "MlsWarning(code=${code.key})"
}

/** One pending join request of an approval group (`group.requests.list` row, `pending_join` event body). */
data class MlsJoinRequestMetadata(
    val requestId: String,
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val requestedAt: Long?,
    val expiresAt: Long?,
) {
    override fun toString() = "MlsJoinRequestMetadata(<redacted>)"
}

data class MlsRequestPageMetadata(val rows: List<MlsJoinRequestMetadata>, val cursor: String?) {
    override fun toString() = "MlsRequestPageMetadata(<redacted>)"
}

/** `group.catch_up{skip: true}` result and the `catch_up` event body. An unknown state reads as idle (r3 item 3). */
data class MlsCatchUpMetadata(val state: MlsCatchUpState, val done: Long, val total: Long)

/** `group.push.set` result: this device's mode. */
data class MlsPushResultMetadata(val push: MlsPush)

/** Readiness of a group row (`readiness: {ready, reasons[]}`). */
data class MlsReadinessMetadata(val ready: Boolean, val reasons: List<String>)

/** A typed refusal of an M3 call: the lower-case [code], optional detail number, [retryable], and [retryAfterSecs]. */
data class MlsRefusalMetadata(
    val code: String,
    val detail: Long?,
    val retryable: Boolean = false,
    val retryAfterSecs: Long? = null,
)

/** Group avatar metadata (`avatar: {avatar_id, updated_at}`). */
data class MlsGroupAvatarMetadata(val avatarId: String, val updatedAt: Long?) {
    override fun toString() = "MlsGroupAvatarMetadata(<redacted>)"
}

/** `group.avatar.get` result: metadata and account-local sanitized PNG path. */
data class MlsGroupAvatarFileMetadata(val avatar: MlsGroupAvatarMetadata?, val path: String?) {
    override fun toString() = "MlsGroupAvatarFileMetadata(<redacted>)"
}

/** `group.avatar.set` / `group.avatar.clear` result. */
data class MlsGroupAvatarSetMetadata(val applied: Boolean, val logSeq: Long?, val avatar: MlsGroupAvatarMetadata?) {
    override fun toString() = "MlsGroupAvatarSetMetadata(<redacted>)"
}

/** One row of `group.bans.list`. */
data class MlsBanEntryMetadata(
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val bannedAt: Long?,
    val by: MlsAuthor?,
) {
    override fun toString() = "MlsBanEntryMetadata(<redacted>)"
}

data class MlsBanPageMetadata(val rows: List<MlsBanEntryMetadata>, val cursor: String?) {
    override fun toString() = "MlsBanPageMetadata(<redacted>)"
}

/** One attachment descriptor on a group history row (`attachments[]`). */
data class MlsAttachmentMetadata(
    val attachmentId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val expired: Boolean,
    val width: Int? = null,
    val height: Int? = null,
    val animated: Boolean? = null,
    val durationMs: Long? = null,
    val durationText: String? = null,
    val voiceNote: Boolean = false,
    val voicePlayed: Boolean = false,
    val waveform: List<Int>? = null,
    val voiceTranscript: VoiceTranscriptMetadata? = null,
) {
    override fun toString() = "MlsAttachmentMetadata(size=$size, expired=$expired)"
}

/** One reaction summary on a group post (`reactions[]`). */
data class MlsReactionMetadata(val token: String, val count: Long, val mine: Boolean, val by: List<String>) {
    override fun toString() = "MlsReactionMetadata(count=$count, mine=$mine)"
}

/** `group.message.edit` result. */
data class MlsEditResultMetadata(
    val postId: String,
    val state: String,
    val revision: Long?,
    val editedAt: Long?,
    val logSeq: Long?,
) {
    override fun toString() = "MlsEditResultMetadata(<redacted>)"
}

/** `group.message.react` result. */
data class MlsReactResultMetadata(
    val postId: String,
    val state: String,
    val token: String?,
    val remove: Boolean,
    val changed: Boolean,
    val reactions: List<MlsReactionMetadata>,
    val logSeq: Long?,
) {
    override fun toString() = "MlsReactResultMetadata(<redacted>)"
}

/** `group.join.cancel` result. */
sealed interface MlsJoinCancelMetadata {
    data class Pending(val requestId: String) : MlsJoinCancelMetadata {
        override fun toString() = "Pending(<redacted>)"
    }
    data class Cancelled(val requestId: String) : MlsJoinCancelMetadata {
        override fun toString() = "Cancelled(<redacted>)"
    }
    data class Joined(val groupId: String) : MlsJoinCancelMetadata {
        override fun toString() = "Joined(<redacted>)"
    }
    data class Refused(val groupId: String?, val refusal: MlsJoinMetadata.Refused) : MlsJoinCancelMetadata {
        override fun toString() = "Refused(reason=${refusal.reason})"
    }
}

/** `group.requests.approve` result: committed or queued (`pending`, `log_seq: 0`). */
data class MlsApproveMetadata(val pending: Boolean, val committed: Boolean, val logSeq: Long?)

/** `group.member.unban` result: applied or unchanged. */
data class MlsUnbanMetadata(val applied: Boolean, val logSeq: Long?)

/** `group.owner.transfer` result. */
data class MlsOwnerTransferMetadata(
    val committed: Boolean,
    val unchanged: Boolean,
    val logSeq: Long?,
    val epoch: Long?,
    val ownerAnchor: String?,
    val previousOwnerAnchor: String?,
) {
    override fun toString() = "MlsOwnerTransferMetadata(<redacted>)"
}

/** `group.dissolve` result. */
data class MlsDissolveMetadata(val dissolved: Boolean, val logSeq: Long?)

/** `group.void` result: `{state: "voided", epoch}`. */
data class MlsVoidMetadata(val voided: Boolean, val epoch: Long?)

/** `agent.group.join` / `agent.group.leave` result. */
data class MlsAgentGroupMetadata(val state: String, val groupId: String?) {
    override fun toString() = "MlsAgentGroupMetadata(state=$state)"
}

/** `attachment.prepare.begin` result (`prepare_id`, `generation`, `state`, optional `max_chunk`). */
data class MlsPrepareBeginMetadata(
    val prepareId: String,
    val generation: Long,
    val state: String,
    val maxChunk: Long? = null,
) {
    override fun toString() = "MlsPrepareBeginMetadata(generation=$generation, state=$state)"
}

/** `attachment.import.begin` result (`import_id`, `generation`, `state`, optional length and file metadata). */
data class MlsImportBeginMetadata(
    val importId: String,
    val generation: Long,
    val state: String,
    val plaintextLength: Long? = null,
    val fileName: String? = null,
    val mime: String? = null,
) {
    override fun toString() = "MlsImportBeginMetadata(generation=$generation, state=$state)"
}

/** `attachment.import.status` result (`state`, optional `generation`, `plaintext_length`, `accepted_through`). */
data class MlsImportStatusMetadata(
    val state: String,
    val generation: Long? = null,
    val plaintextLength: Long? = null,
    val acceptedThrough: Long? = null,
) {
    override fun toString() = "MlsImportStatusMetadata(state=$state, generation=$generation)"
}

/** `attachment.import.read` result (`bytes` decoded from unpadded Base64URL, `eof`, optional `offset`). */
data class MlsImportReadMetadata(
    val bytes: ByteArray,
    val eof: Boolean,
    val offset: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is MlsImportReadMetadata &&
        eof == other.eof &&
        offset == other.offset &&
        bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * (31 * bytes.contentHashCode() + eof.hashCode()) + (offset?.hashCode() ?: 0)

    override fun toString() = "MlsImportReadMetadata(size=${bytes.size}, eof=$eof)"
}

/** A `group.list` row or the `group.info` result. */
data class MlsGroupInfoMetadata(
    val groupId: String,
    val name: String,
    val tier: Long,
    val members: Long,
    val leaves: Long,
    val agents: Long,
    val approval: Boolean,
    val myRole: MlsRole,
    val hostNode: String?,
    val push: MlsPush,
    val catchUp: MlsCatchUpState,
    val catchUpDone: Long,
    val catchUpTotal: Long,
    val privacyDelay: MlsPrivacyDelay?,
    val quotaPost: MlsQuota?,
    val quotaCommit: MlsQuota?,
    val lastLogSeq: Long,
    val lastActivityAt: Long?,
    val warnings: List<MlsWarning>,
    val unread: Long = 0,
    val unreadMentions: Long = 0,
    val readLogSeq: Long = 0,
    val lastPost: MlsLastPost? = null,
    val state: String = "active",
    val dissolvedAtLogSeq: Long? = null,
    val owner: MlsAuthor? = null,
    val closerReason: String? = null,
    val pendingRequests: Long? = null,
    val headCommitLogSeq: Long? = null,
    val avatar: MlsGroupAvatarMetadata? = null,
    val rosterReady: Boolean = true,
    val readiness: MlsReadinessMetadata? = null,
    val archived: Boolean = false,
    val hidden: Boolean = false,
    val pinned: Boolean = false,
    val pinOrder: Long? = null,
    val description: String = "",
) {
    override fun toString() = "MlsGroupInfoMetadata(<redacted>)"
}

/** The preview of a group's newest post (text only, at most 100 characters, or voice-note summary). */
data class MlsLastPost(
    val logSeq: Long?,
    val kind: MlsPostKind,
    val author: MlsAuthor?,
    val snippet: String?,
    val appendedAt: Long?,
    val voiceNote: Boolean = false,
    val durationMs: Long? = null,
    val durationText: String? = null,
) {
    override fun toString() = "MlsLastPost(<redacted>)"
}

/** One pending join request (`group.join.pending`). It is rebuilt after a relaunch; the link is not part of it. */
data class MlsPendingJoinMetadata(
    val requestId: String,
    val groupId: String,
    val hostNode: String?,
    val reason: MlsPendingReason,
    val requestedAt: Long?,
    val expiresAt: Long?,
) {
    override fun toString() = "MlsPendingJoinMetadata(<redacted>)"
}

/** `group.refresh`: one row per group the host answered for. */
data class MlsRefreshedMetadata(
    val groupId: String,
    val lastLogSeq: Long,
    val newPosts: Long,
    val description: String? = null,
) {
    override fun toString() = "MlsRefreshedMetadata(<redacted>)"
}

/** `group.mark_read` and the `read` event. */
data class MlsReadMetadata(val readLogSeq: Long, val unread: Long, val unreadMentions: Long)

data class MlsGroupPageMetadata(val groups: List<MlsGroupInfoMetadata>, val cursor: String?) {
    override fun toString() = "MlsGroupPageMetadata(<redacted>)"
}

data class MlsCreateMetadata(val groupId: String, val invite: MlsInviteMetadata) {
    override fun toString() = "MlsCreateMetadata(<redacted>)"
}

data class MlsMemberMetadata(
    val anchor: String,
    val display: String?,
    val role: MlsRole,
    val aiFlag: Boolean,
    val devices: Long,
    val isMe: Boolean,
) {
    override fun toString() = "MlsMemberMetadata(<redacted>)"
}

data class MlsMemberPageMetadata(val rows: List<MlsMemberMetadata>, val cursor: String?) {
    override fun toString() = "MlsMemberPageMetadata(<redacted>)"
}

enum class MlsJoinRefusal {
    LINK_INVALID, INVITE_EXPIRED, INVITE_INVALID, GROUP_FULL, QUEUE_FULL, REQUEST_EXPIRED, ALREADY_MEMBER, RATE_LIMITED, UNKNOWN
}

enum class MlsPendingReason { AWAITING_ADMIN, AWAITING_MEMBER_ONLINE, UNKNOWN }

/** The result of `group.join`. */
sealed interface MlsJoinMetadata {
    data class Joined(val groupId: String) : MlsJoinMetadata {
        override fun toString() = "Joined(<redacted>)"
    }

    data class Pending(val requestId: String, val reason: MlsPendingReason, val expiresAt: Long?) : MlsJoinMetadata {
        override fun toString() = "Pending(<redacted>)"
    }

    /** [expiredAt], [leafCap] and [retryAfterSecs] are the typed `params`; [groupId] is always present on `already_member` (r4 item 6). */
    data class Refused(
        val reason: MlsJoinRefusal,
        val rawReason: String?,
        val expiredAt: Long? = null,
        val leafCap: Long? = null,
        val retryAfterSecs: Long? = null,
        val groupId: String? = null,
    ) : MlsJoinMetadata {
        override fun toString() = "Refused(reason=$reason)"
    }
}

enum class MlsPostKind { TEXT, ATTACHMENT, CARD, MEMBERSHIP, SETTINGS, VOID, DISSOLVED, UNKNOWN }

enum class MlsChangeKind { JOINED, LEFT, REMOVED, BANNED, UNBANNED, ROLE_CHANGED, DEVICE_ADDED, DEVICE_REMOVED, UNKNOWN }

enum class MlsQueuedReason { CATCHING_UP, HOST_UNREACHABLE, FETCHING_TOKENS, UNKNOWN }

/** The state of a post: the history `state` with its `params`, a `group.send` result or a `post_state` event. */
sealed interface MlsPostState {
    data class Sent(val logSeq: Long?) : MlsPostState
    data class Queued(val reason: MlsQueuedReason) : MlsPostState
    data class Delayed(val sendAfter: Long?, val delaySecs: Long?) : MlsPostState
    data class RateLimited(val quota: MlsQuota?, val bucket: String?) : MlsPostState
    data class Failed(val reason: String?) : MlsPostState
    data object Deleted : MlsPostState
    data class Unknown(val raw: String) : MlsPostState
}

data class MlsMembershipChange(
    val change: MlsChangeKind,
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val role: MlsRole?,
    val isMe: Boolean = false,
) {
    override fun toString() = "MlsMembershipChange(change=$change)"
}

/** The settings a `settings` row changed; absent fields are null. Push mode is a per-device setting and not part of a row. */
data class MlsSettingsChange(
    val name: String?,
    val approval: Boolean?,
    val avatar: MlsGroupAvatarMetadata? = null,
    val avatarCleared: Boolean = false,
    val description: String? = null,
) {
    override fun toString() = "MlsSettingsChange(<redacted>)"
}

/** One history row, or the row a `post`, `membership`, `settings`, `void` or `dissolved` event carries. */
data class MlsPostMetadata(
    val logSeq: Long?,
    val postId: String,
    val author: MlsAuthor?,
    val appendedAt: Long?,
    val kind: MlsPostKind,
    val rawKind: String?,
    val text: String?,
    val replyTo: String?,
    val mentions: List<String>,
    val state: MlsPostState,
    val changes: List<MlsMembershipChange>,
    val settings: MlsSettingsChange?,
    val by: MlsAuthor?,
    /** `void` rows only: the commit the row undoes and the epoch the group returns to. */
    val voidedLogSeq: Long? = null,
    val epoch: Long? = null,
    val revision: Long = 1L,
    val editedAt: Long? = null,
    val reactions: List<MlsReactionMetadata> = emptyList(),
    val attachments: List<MlsAttachmentMetadata> = emptyList(),
    val closerReason: String? = null,
    val surfaceRef: String? = null,
    val surfaceId: String? = null,
    val voiceTranscript: VoiceTranscriptMetadata? = null,
) {
    override fun toString() = "MlsPostMetadata(<redacted>)"
}

data class MlsHistoryMetadata(val posts: List<MlsPostMetadata>, val floorLogSeq: Long, val lastLogSeq: Long, val more: Boolean) {
    override fun toString() = "MlsHistoryMetadata(<redacted>)"
}

data class MlsSendMetadata(val postId: String, val state: MlsPostState) {
    override fun toString() = "MlsSendMetadata(<redacted>)"
}

/** `group.message.delete` and `group.leave`: `state: committed` with the group log position. */
data class MlsCommitMetadata(val committed: Boolean, val logSeq: Long?)

/** The envelope fields of one `group.event`. [seq] is the account log position; [logSeq] the group log position. */
sealed interface MlsEventMetadata {
    val groupId: String?
    val seq: Long?

    data class Post(override val groupId: String?, override val seq: Long?, val post: MlsPostMetadata) : MlsEventMetadata {
        override fun toString() = "Post(<redacted>)"
    }

    data class PostState(
        override val groupId: String?,
        override val seq: Long?,
        val postId: String,
        val state: MlsPostState,
        val logSeq: Long?,
    ) : MlsEventMetadata {
        override fun toString() = "PostState(<redacted>)"
    }

    /** [postLogSeq] is the deleted post's position; the envelope `log_seq` ([logSeq]) is the delete record's own. */
    data class PostDeleted(
        override val groupId: String?,
        override val seq: Long?,
        val postId: String,
        val postLogSeq: Long?,
        val logSeq: Long?,
    ) : MlsEventMetadata {
        override fun toString() = "PostDeleted(<redacted>)"
    }

    /** `read`: the local read position moved (also from another surface of this device). */
    data class Read(override val groupId: String?, override val seq: Long?, val read: MlsReadMetadata) : MlsEventMetadata {
        override fun toString() = "Read(<redacted>)"
    }

    /** A `membership` or `settings` event; the row carries the changes or the settings and the `log_seq`. */
    data class Service(override val groupId: String?, override val seq: Long?, val post: MlsPostMetadata) : MlsEventMetadata {
        override fun toString() = "Service(<redacted>)"
    }

    data class JoinResult(
        override val groupId: String?,
        override val seq: Long?,
        val requestId: String,
        val joined: Boolean,
        val refusal: MlsJoinMetadata.Refused?,
    ) : MlsEventMetadata {
        override fun toString() = "JoinResult(<redacted>)"
    }

    /** `pending_join`: a new request for an admin. */
    data class PendingJoin(override val groupId: String?, override val seq: Long?, val request: MlsJoinRequestMetadata) : MlsEventMetadata {
        override fun toString() = "PendingJoin(<redacted>)"
    }

    data class CatchUp(override val groupId: String?, override val seq: Long?, val catchUp: MlsCatchUpMetadata) : MlsEventMetadata {
        override fun toString() = "CatchUp(state=${catchUp.state})"
    }

    data class Warning(override val groupId: String?, override val seq: Long?, val warning: MlsWarning) : MlsEventMetadata {
        override fun toString() = "Warning(code=${warning.code.key}, cleared=${warning.cleared})"
    }

    data class PostEdited(
        override val groupId: String?,
        override val seq: Long?,
        val postId: String,
        val text: String?,
        val revision: Long?,
        val editedAt: Long?,
        val logSeq: Long?,
    ) : MlsEventMetadata {
        override fun toString() = "PostEdited(<redacted>)"
    }

    data class Reaction(
        override val groupId: String?,
        override val seq: Long?,
        val postId: String,
        val token: String?,
        val remove: Boolean,
        val reactions: List<MlsReactionMetadata>,
        val logSeq: Long?,
        val actor: String? = null,
    ) : MlsEventMetadata {
        override fun toString() = "Reaction(<redacted>)"
    }

    data class MutationRefused(
        override val groupId: String?,
        override val seq: Long?,
        val postId: String,
        val operationId: String?,
        val reason: String?,
    ) : MlsEventMetadata {
        override fun toString() = "MutationRefused(reason=$reason)"
    }

    /** Real-time `voice.transcript.updated` bus event scoped to an MLS group post; [seq] is null so group event sequence stays unperturbed. */
    data class VoiceTranscript(
        override val groupId: String?,
        val postId: String,
        val update: VoiceTranscriptUpdated,
    ) : MlsEventMetadata {
        override val seq: Long? get() = null
        override fun toString() = "VoiceTranscript(<redacted>)"
    }

    /** Any unknown kind: skipped without reading the payload. */
    data class Skipped(override val groupId: String?, override val seq: Long?, val kind: String?) : MlsEventMetadata {
        override fun toString() = "Skipped(kind=$kind)"
    }
}

object MlsGroupMetadataReader {
    private const val BOUND = 4096
    private const val NAME = 4096
    private const val DESCRIPTION = 4096
    private const val BODY = 65536
    private const val MAX_IMPORT_READ_ENCODED = 700_000
    private const val PAGE = 200
    private const val CHANGES = 100
    private const val MENTIONS = 50
    private const val WARNINGS = 32

    /** `group.list`: `{groups[], cursor?}`. */
    fun list(reply: SecretReply): CoreResult<MlsGroupPageMetadata> = decode(reply) { f ->
        MlsGroupPageMetadata(f.rows("groups", PAGE).map { info(f, it) }, cursor(f, f.root))
    }

    /** `group.info`. */
    fun info(reply: SecretReply): CoreResult<MlsGroupInfoMetadata> = decode(reply) { f -> info(f, f.root) }

    /** `group.create`: `{group_id, invite{...}}`. */
    fun created(reply: SecretReply): CoreResult<MlsCreateMetadata> = decode(reply) { f ->
        val invite = requireNotNull(obj(f, f.root, "invite"))
        MlsCreateMetadata(requireNotNull(text(f, f.root, "group_id", BOUND)), invite(f, invite))
    }

    /** `group.invite.create`: the invite is the result itself. */
    fun invite(reply: SecretReply): CoreResult<MlsInviteMetadata> = decode(reply) { f -> invite(f, f.root) }

    /** `group.invite.list`: `invites[]`. */
    fun invites(reply: SecretReply): CoreResult<List<MlsInviteMetadata>> = decode(reply) { f ->
        f.rows("invites", PAGE).map { invite(f, it) }
    }

    /** `group.invite.revoke`: any well-formed reply with a `state` confirms; the state token is returned. */
    fun state(reply: SecretReply): CoreResult<String> = decode(reply) { f -> requireNotNull(token(text(f, f.root, "state", 64))) }

    /** `group.join`: `joined`, `pending` or `refused`. An unknown top-level state is a failure of the read, not a refusal. */
    fun join(reply: SecretReply): CoreResult<MlsJoinMetadata> = decode(reply) { f -> join(f, f.root) }

    /** `group.members`: `{rows[], cursor?}`. Core `bd16a383d` sends `devices: string[]`; unsigned count is also accepted. */
    fun members(reply: SecretReply): CoreResult<MlsMemberPageMetadata> = decode(reply) { f ->
        MlsMemberPageMetadata(
            f.rows("rows", PAGE).map { row ->
                val author = author(f, row, "anchor")
                val devNode = f.field(row, "devices")
                val devices = when {
                    devNode != null && devNode.kind == 91 -> devNode.children.size.toLong()
                    else -> f.optionalUnsigned(row, "devices") ?: 0L
                }
                MlsMemberMetadata(
                    author.anchor, author.display, role(f, row, "role"), author.aiFlag,
                    devices, author.isMe,
                )
            },
            cursor(f, f.root),
        )
    }

    /** `group.history`. */
    fun history(reply: SecretReply): CoreResult<MlsHistoryMetadata> = decode(reply) { f ->
        MlsHistoryMetadata(
            f.rows("posts", PAGE).map { post(f, it) },
            f.optionalUnsigned(f.root, "floor_log_seq") ?: 0L,
            f.optionalUnsigned(f.root, "last_log_seq") ?: 0L,
            f.optionalBoolean(f.root, "more") ?: false,
        )
    }

    /** `group.send`: `{post_id, state, params}`. */
    fun sent(reply: SecretReply): CoreResult<MlsSendMetadata> = decode(reply) { f ->
        MlsSendMetadata(requireNotNull(text(f, f.root, "post_id", BOUND)), postState(f, f.root, obj(f, f.root, "params") ?: f.root))
    }

    /** `group.leave`: `{state: "left"}` (or legacy `committed`). */
    fun left(reply: SecretReply): CoreResult<Boolean> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        s == "left" || s == "committed"
    }

    /** `group.settings.set`: `{state: "applied", log_seq?}` (or `committed`). */
    fun applied(reply: SecretReply): CoreResult<MlsCommitMetadata> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        MlsCommitMetadata(s == "applied" || s == "committed", f.optionalUnsigned(f.root, "log_seq"))
    }

    /** `group.requests.approve`: `{state: "pending", log_seq: 0}` (queued) or `{state: "committed", log_seq}`. */
    fun approved(reply: SecretReply): CoreResult<MlsApproveMetadata> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        MlsApproveMetadata(s == "pending", s == "committed", f.optionalUnsigned(f.root, "log_seq"))
    }

    /** `group.void`: `{state: "voided", epoch}`. */
    fun voided(reply: SecretReply): CoreResult<MlsVoidMetadata> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        MlsVoidMetadata(s == "voided" || s == "committed", f.optionalUnsigned(f.root, "epoch"))
    }

    /** `group.join.cancel`: `pending`, `cancelled`, `joined`, or `refused`. */
    fun joinCancelled(reply: SecretReply): CoreResult<MlsJoinCancelMetadata> = decode(reply) { f ->
        val params = obj(f, f.root, "params") ?: f.root
        when (token(text(f, f.root, "state", 64))) {
            "pending" -> MlsJoinCancelMetadata.Pending(requireNotNull(text(f, f.root, "request_id", BOUND)))
            "cancelled" -> MlsJoinCancelMetadata.Cancelled(requireNotNull(text(f, f.root, "request_id", BOUND)))
            "joined" -> MlsJoinCancelMetadata.Joined(requireNotNull(text(f, f.root, "group_id", BOUND) ?: text(f, params, "group_id", BOUND)))
            "refused" -> MlsJoinCancelMetadata.Refused(
                text(f, f.root, "group_id", BOUND) ?: text(f, params, "group_id", BOUND),
                refusal(f, f.root, text(f, f.root, "reason", 64)),
            )
            else -> throw IllegalArgumentException("join cancel state")
        }
    }

    /** `group.member.unban`: `{state: "applied", log_seq}` or `{state: "unchanged"}`. */
    fun unbanned(reply: SecretReply): CoreResult<MlsUnbanMetadata> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        MlsUnbanMetadata(s == "applied" || s == "committed", f.optionalUnsigned(f.root, "log_seq"))
    }

    /** `group.owner.transfer`: `{state: "committed", log_seq, epoch, owner, previous_owner}` or `{state: "unchanged", owner}`. */
    fun ownerTransferred(reply: SecretReply): CoreResult<MlsOwnerTransferMetadata> = decode(reply) { f ->
        val s = text(f, f.root, "state", 64)
        val ownerAnchor = obj(f, f.root, "owner")?.let { text(f, it, "anchor", BOUND) }
        val prevAnchor = obj(f, f.root, "previous_owner")?.let { text(f, it, "anchor", BOUND) }
        MlsOwnerTransferMetadata(
            committed = s == "committed",
            unchanged = s == "unchanged",
            logSeq = f.optionalUnsigned(f.root, "log_seq"),
            epoch = f.optionalUnsigned(f.root, "epoch"),
            ownerAnchor = ownerAnchor,
            previousOwnerAnchor = prevAnchor,
        )
    }

    /** `group.dissolve`: `{state: "dissolved", log_seq}`. */
    fun dissolved(reply: SecretReply): CoreResult<MlsDissolveMetadata> = decode(reply) { f ->
        MlsDissolveMetadata(text(f, f.root, "state", 64) == "dissolved", f.optionalUnsigned(f.root, "log_seq"))
    }

    /** `group.avatar.get`: `{avatar: {avatar_id, updated_at} | null, path: string | null}`. */
    fun avatarGet(reply: SecretReply): CoreResult<MlsGroupAvatarFileMetadata> = decode(reply) { f ->
        MlsGroupAvatarFileMetadata(avatar(f, f.root), text(f, f.root, "path", BOUND)?.takeIf { it.isNotEmpty() })
    }

    /** `group.avatar.set` / `group.avatar.clear`: `{state: "applied", log_seq, avatar}`. */
    fun avatarSet(reply: SecretReply): CoreResult<MlsGroupAvatarSetMetadata> = decode(reply) { f ->
        MlsGroupAvatarSetMetadata(
            text(f, f.root, "state", 64) == "applied",
            f.optionalUnsigned(f.root, "log_seq"),
            avatar(f, f.root),
        )
    }

    /** `group.bans.list`: `{rows: [{anchor, display, display_source, ai_flag, banned_at, by}], cursor?}`. */
    fun bans(reply: SecretReply): CoreResult<MlsBanPageMetadata> = decode(reply) { f ->
        MlsBanPageMetadata(
            f.rows("rows", PAGE).map { row ->
                val who = author(f, row, "anchor")
                MlsBanEntryMetadata(
                    who.anchor, who.display, who.aiFlag,
                    f.optionalUnsigned(row, "banned_at"),
                    by(f, row),
                )
            },
            cursor(f, f.root),
        )
    }

    /** `group.message.edit`: `{post_id, state: "edited", revision, edited_at, log_seq}`. */
    fun edited(reply: SecretReply): CoreResult<MlsEditResultMetadata> = decode(reply) { f ->
        MlsEditResultMetadata(
            requireNotNull(text(f, f.root, "post_id", BOUND)),
            requireNotNull(token(text(f, f.root, "state", 64))),
            f.optionalUnsigned(f.root, "revision"),
            f.optionalUnsigned(f.root, "edited_at"),
            f.optionalUnsigned(f.root, "log_seq"),
        )
    }

    /** `group.message.react`: `{post_id, state: "reacted", token, remove, reactions, log_seq}` or `{changed: false}`. */
    fun reacted(reply: SecretReply): CoreResult<MlsReactResultMetadata> = decode(reply) { f ->
        MlsReactResultMetadata(
            text(f, f.root, "post_id", BOUND).orEmpty(),
            token(text(f, f.root, "state", 64)) ?: "reacted",
            text(f, f.root, "token", 64),
            f.optionalBoolean(f.root, "remove") ?: false,
            f.optionalBoolean(f.root, "changed") ?: true,
            reactions(f, f.root),
            f.optionalUnsigned(f.root, "log_seq"),
        )
    }

    /** `agent.group.join` / `agent.group.leave`. */
    fun agentGroup(reply: SecretReply): CoreResult<MlsAgentGroupMetadata> = decode(reply) { f ->
        MlsAgentGroupMetadata(
            token(text(f, f.root, "state", 64)) ?: "ok",
            text(f, f.root, "group_id", BOUND),
        )
    }

    /** `group.role.set`, `group.member.remove`, `group.member.ban`: committed only when `state` is `committed`. */
    fun committed(reply: SecretReply): CoreResult<MlsCommitMetadata> = decode(reply) { f ->
        MlsCommitMetadata(text(f, f.root, "state", 64) == "committed", f.optionalUnsigned(f.root, "log_seq"))
    }

    /** `group.message.delete`: `deleted{log_seq}` when the record is written, else `queued` or `delayed_privacy` (r4 item 10). */
    fun deleted(reply: SecretReply): CoreResult<MlsSendMetadata> = decode(reply) { f ->
        MlsSendMetadata(requireNotNull(text(f, f.root, "post_id", BOUND)), postState(f, f.root, obj(f, f.root, "params") ?: f.root))
    }

    /** `group.refresh`: `groups[{group_id, last_log_seq, new_posts, description?}]`. */
    fun refreshed(reply: SecretReply): CoreResult<List<MlsRefreshedMetadata>> = decode(reply) { f ->
        f.rows("groups", PAGE).map {
            MlsRefreshedMetadata(
                requireNotNull(text(f, it, "group_id", BOUND)),
                f.optionalUnsigned(it, "last_log_seq") ?: 0L,
                f.optionalUnsigned(it, "new_posts") ?: 0L,
                text(f, it, "description", DESCRIPTION),
            )
        }
    }

    /** `group.mark_read`: `{read_log_seq, unread, unread_mentions}`. */
    fun marked(reply: SecretReply): CoreResult<MlsReadMetadata> = decode(reply) { f -> read(f, f.root) }

    /** `group.join.pending`: `requests[]`, at most 100 rows, read from the local account database. */
    fun pending(reply: SecretReply): CoreResult<List<MlsPendingJoinMetadata>> = decode(reply) { f ->
        f.rows("requests", 100).map { row ->
            MlsPendingJoinMetadata(
                requireNotNull(text(f, row, "request_id", BOUND)),
                requireNotNull(text(f, row, "group_id", BOUND)),
                text(f, row, "host_node", BOUND)?.takeIf { it.isNotEmpty() },
                pendingReason(token(text(f, row, "reason", 64))),
                f.optionalUnsigned(row, "requested_at"),
                f.optionalUnsigned(row, "expires_at"),
            )
        }
    }

    /** `group.requests.list`: `{requests[], cursor?}`, at most 200 rows. */
    fun requests(reply: SecretReply): CoreResult<MlsRequestPageMetadata> = decode(reply) { f ->
        MlsRequestPageMetadata(f.rows("requests", PAGE).map { request(f, it) }, cursor(f, f.root))
    }

    /** `group.requests.decline`: true when `state` is `declined`. */
    fun declined(reply: SecretReply): CoreResult<Boolean> = decode(reply) { f -> text(f, f.root, "state", 64) == "declined" }

    /** `group.push.set`: `{push}`; an unknown value reads as unknown, never as a mode. */
    fun push(reply: SecretReply): CoreResult<MlsPushResultMetadata> = decode(reply) { f ->
        MlsPushResultMetadata(push(text(f, f.root, "push", 64)))
    }

    /** `group.catch_up{skip: true}`: `{state: rejoining}` or `{state: running, done, total}`. */
    fun catchUp(reply: SecretReply): CoreResult<MlsCatchUpMetadata> = decode(reply) { f -> catchUp(f, f.root) }

    /**
     * The typed refusal of an M3 call, from the error frame's status name and details (pure; the repository at W calls it).
     * `not_admin{required: owner}` is `not_owner`; any other `not_admin` stays `not_admin`; `paced` carries `retry_at` and
     * `void_not_head` carries `head_log_seq`. A code that is not a lower-case token is `unknown`; a token is kept raw.
     */
    fun refusal(statusName: String?, details: JsonObject?): MlsRefusalMetadata {
        val inner = (details?.get("details") as? JsonObject) ?: details
        val rawCode = (details?.get("reason_code") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: statusName
        val name = token(rawCode) ?: return MlsRefusalMetadata("unknown", null)
        fun number(key: String) = (inner?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }
        val retryable = (inner?.get("retryable") as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull() ?: false
        val retryAfterSecs = number("retry_after_s")
        return when (name) {
            "not_admin" ->
                if ((inner?.get("required") as? JsonPrimitive)?.takeIf { it.isString }?.content == "owner") {
                    MlsRefusalMetadata("not_owner", null, retryable, retryAfterSecs)
                } else {
                    MlsRefusalMetadata("not_admin", null, retryable, retryAfterSecs)
                }
            "paced" -> MlsRefusalMetadata(name, number("retry_at"), retryable, retryAfterSecs)
            "void_not_head" -> MlsRefusalMetadata(name, number("head_log_seq"), retryable, retryAfterSecs)
            "edit_conflict" -> {
                val currentRev = number("current_revision") ?: number("expected")?.let { (it - 1L).coerceAtLeast(1L) }
                MlsRefusalMetadata(name, currentRev, retryable, retryAfterSecs)
            }
            "not_ready", "policy_not_ready", "catch_up_running" ->
                MlsRefusalMetadata(name, retryAfterSecs, retryable, retryAfterSecs)
            "host_unreachable", "rate_limited" ->
                MlsRefusalMetadata(name, retryAfterSecs ?: number("resets_at"), retryable, retryAfterSecs)
            "delayed_privacy" -> MlsRefusalMetadata(name, number("send_after"), retryable, retryAfterSecs)
            "group_dissolved" -> MlsRefusalMetadata(name, number("log_seq"), retryable, retryAfterSecs)
            else -> MlsRefusalMetadata(name, null, retryable, retryAfterSecs)
        }
    }

    private fun request(f: DisplayFields, row: ByteJson.Node): MlsJoinRequestMetadata {
        val who = author(f, row, "anchor")
        return MlsJoinRequestMetadata(
            requireNotNull(text(f, row, "request_id", BOUND)?.takeIf { it.isNotEmpty() }),
            who.anchor, who.display, who.aiFlag,
            f.optionalUnsigned(row, "requested_at"), f.optionalUnsigned(row, "expires_at"),
        )
    }

    private fun catchUp(f: DisplayFields, row: ByteJson.Node) = MlsCatchUpMetadata(
        catchUpState(text(f, row, "state", 64)),
        f.optionalUnsigned(row, "done") ?: 0L,
        f.optionalUnsigned(row, "total") ?: 0L,
    )

    private fun catchUpState(raw: String?) = when (raw) {
        "running" -> MlsCatchUpState.RUNNING
        "rejoining" -> MlsCatchUpState.REJOINING
        else -> MlsCatchUpState.IDLE
    }

    /** One warning of the info list or of a `warning` event body; null when the code is not a token. */
    private fun warning(f: DisplayFields, row: ByteJson.Node): MlsWarning? {
        val code = token(text(f, row, "code", 64)) ?: return null
        val params = obj(f, row, "params")
        val parsed = when (code) {
            "fork_alarm" -> MlsWarningCode.ForkAlarm(params?.let { f.optionalUnsigned(it, "head_n") })
            "rejoin_needed" -> {
                val raw = params?.let { token(text(f, it, "reason", 64)) }
                val reason = when (raw) {
                    "pruned" -> MlsRejoinReason.PRUNED
                    "gate_rejected" -> MlsRejoinReason.GATE_REJECTED
                    "apply_failed" -> MlsRejoinReason.APPLY_FAILED
                    "welcome_expired" -> MlsRejoinReason.WELCOME_EXPIRED
                    "state_lost" -> MlsRejoinReason.STATE_LOST
                    else -> MlsRejoinReason.UNKNOWN
                }
                MlsWarningCode.RejoinNeeded(reason, raw.takeIf { reason == MlsRejoinReason.UNKNOWN })
            }
            "undecryptable" -> MlsWarningCode.Undecryptable(
                params?.let { f.optionalUnsigned(it, "count") } ?: 0L, params?.let { f.optionalUnsigned(it, "from_log_seq") },
            )
            "admission_needs_online" -> MlsWarningCode.AdmissionNeedsOnline
            "membership_unconfirmed" -> MlsWarningCode.MembershipUnconfirmed
            "host_unusual" -> MlsWarningCode.HostUnusual(
                when (params?.let { token(text(f, it, "kind", 64)) }) {
                    "late_roll" -> MlsHostUnusualKind.LATE_ROLL
                    "late_reply" -> MlsHostUnusualKind.LATE_REPLY
                    else -> MlsHostUnusualKind.UNKNOWN
                },
            )
            "head_commit_rejected" -> MlsWarningCode.HeadCommitRejected(params?.let { f.optionalUnsigned(it, "log_seq") })
            "host_ip_visible" -> MlsWarningCode.HostIpVisible(params?.let { text(f, it, "host_node", BOUND) })
            else -> MlsWarningCode.Unknown(code)
        }
        return MlsWarning(parsed, f.optionalBoolean(row, "cleared") ?: false)
    }

    private fun read(f: DisplayFields, row: ByteJson.Node) = MlsReadMetadata(
        f.optionalUnsigned(row, "read_log_seq") ?: 0L,
        f.optionalUnsigned(row, "unread") ?: 0L,
        f.optionalUnsigned(row, "unread_mentions") ?: 0L,
    )

    private fun pendingReason(raw: String?) = when (raw) {
        "awaiting_admin" -> MlsPendingReason.AWAITING_ADMIN
        "awaiting_member_online" -> MlsPendingReason.AWAITING_MEMBER_ONLINE
        else -> MlsPendingReason.UNKNOWN
    }

    /**
     * One frame of the `group.event` topic, read once (the frame is wiped). Another topic, a frame that does not parse and a
     * kind with a missing required field give null.
     */
    fun event(reply: SecretReply): MlsEventMetadata? = try {
        reply.useOnce { raw -> event(DisplayFields(raw)) }
    } catch (_: Exception) { null }
    finally { reply.close() }

    internal fun event(f: DisplayFields): MlsEventMetadata? {
        val method = f.field(f.root, "method")?.takeIf { it.kind == 34 }?.let { f.text(f.root, "method") }
        if (method == VoiceTranscriptUpdated.TOPIC) {
            val parsed = MessageHistoryMetadataReader.voiceTranscriptUpdated(f) ?: return null
            val groupId = parsed.groupId ?: return null
            return MlsEventMetadata.VoiceTranscript(groupId, parsed.messageId, parsed)
        }
        if (method != null && method != "group.event" && method != "group.post.appended") return null
        val rootKind = f.field(f.root, "kind")?.takeIf { it.kind == 34 }?.let { f.text(f.root, "kind") }
        val isBusEnvelope = method != null ||
            rootKind == "event" ||
            (f.field(f.root, "group_id") == null && rootKind == null)
        val body = if (isBusEnvelope) f.field(f.root, "body")?.takeIf { it.kind == 123 } ?: f.root else f.root
        val group = text(f, body, "group_id", BOUND)
        val seq = f.optionalUnsigned(body, "seq") ?: f.optionalUnsigned(f.root, "seq")
        val rawKind = token(text(f, body, "kind", 64))
        if (method == "group.post.appended") {
            val postNode = obj(f, body, "post") ?: body
            return MlsEventMetadata.Post(group, seq, post(f, postNode, f.optionalUnsigned(body, "log_seq")))
        }
        val kind = rawKind
        return when (kind) {
            "post" -> MlsEventMetadata.Post(group, seq, post(f, obj(f, body, "post") ?: return null, f.optionalUnsigned(body, "log_seq")))
            "post_state" -> MlsEventMetadata.PostState(
                group, seq, requireNotNull(text(f, body, "post_id", BOUND)), postState(f, body, body), f.optionalUnsigned(body, "log_seq"),
            )
            "post_deleted" -> MlsEventMetadata.PostDeleted(
                group, seq, requireNotNull(text(f, body, "post_id", BOUND)), f.optionalUnsigned(body, "post_log_seq"),
                f.optionalUnsigned(body, "log_seq"),
            )
            "read" -> MlsEventMetadata.Read(group, seq, read(f, body))
            "membership", "settings" -> {
                val row = obj(f, body, "body") ?: body
                val rowSeq = f.optionalUnsigned(row, "log_seq") ?: f.optionalUnsigned(body, "log_seq")
                val rowKind = if (kind == "membership") MlsPostKind.MEMBERSHIP else MlsPostKind.SETTINGS
                MlsEventMetadata.Service(group, seq, serviceRow(f, row, rowKind, rowSeq))
            }
            "join_result" -> {
                val joined = text(f, body, "state", 64) == "joined"
                MlsEventMetadata.JoinResult(
                    group, seq, requireNotNull(text(f, body, "request_id", BOUND)), joined,
                    if (joined) null else refusal(f, body, text(f, body, "reason", 64)),
                )
            }
            "void" -> {
                val row = obj(f, body, "body") ?: body
                val rowSeq = f.optionalUnsigned(row, "log_seq") ?: f.optionalUnsigned(body, "log_seq")
                MlsEventMetadata.Service(group, seq, voidRow(f, row, rowSeq))
            }
            "dissolved" -> {
                val row = obj(f, body, "body") ?: body
                val rowSeq = f.optionalUnsigned(row, "log_seq") ?: f.optionalUnsigned(body, "log_seq")
                MlsEventMetadata.Service(group, seq, dissolvedRow(f, row, rowSeq))
            }
            "post_edited" -> {
                val row = obj(f, body, "body") ?: body
                MlsEventMetadata.PostEdited(
                    group, seq,
                    requireNotNull(text(f, row, "post_id", BOUND)),
                    text(f, row, "text", BODY),
                    f.optionalUnsigned(row, "revision"),
                    f.optionalUnsigned(row, "edited_at"),
                    f.optionalUnsigned(row, "log_seq") ?: f.optionalUnsigned(body, "log_seq"),
                )
            }
            "reaction" -> {
                val row = obj(f, body, "body") ?: body
                MlsEventMetadata.Reaction(
                    group, seq,
                    requireNotNull(text(f, row, "post_id", BOUND)),
                    text(f, row, "token", 64),
                    f.optionalBoolean(row, "remove") ?: false,
                    reactions(f, row),
                    f.optionalUnsigned(row, "log_seq") ?: f.optionalUnsigned(body, "log_seq"),
                    text(f, row, "actor", BOUND)?.takeIf { it.isNotEmpty() },
                )
            }
            "mutation_refused" -> {
                val row = obj(f, body, "body") ?: body
                MlsEventMetadata.MutationRefused(
                    group, seq,
                    requireNotNull(text(f, row, "post_id", BOUND)),
                    text(f, row, "operation_id", BOUND),
                    token(text(f, row, "reason", 64)),
                )
            }
            "pending_join" -> MlsEventMetadata.PendingJoin(group, seq, request(f, obj(f, body, "body") ?: body))
            "catch_up" -> MlsEventMetadata.CatchUp(group, seq, catchUp(f, obj(f, body, "body") ?: body))
            "warning" -> MlsEventMetadata.Warning(group, seq, requireNotNull(warning(f, obj(f, body, "body") ?: body)))
            else -> MlsEventMetadata.Skipped(group, seq, kind)
        }
    }

    private fun info(f: DisplayFields, row: ByteJson.Node): MlsGroupInfoMetadata {
        val catchUp = obj(f, row, "catch_up")
        val warnings = f.field(row, "warnings")?.takeIf { it.kind == 91 }?.children.orEmpty()
        require(warnings.size <= WARNINGS)
        return MlsGroupInfoMetadata(
            groupId = requireNotNull(text(f, row, "group_id", BOUND)),
            name = text(f, row, "name", NAME).orEmpty(),
            tier = f.optionalUnsigned(row, "tier") ?: 0L,
            members = f.optionalUnsigned(row, "members") ?: 0L,
            leaves = f.optionalUnsigned(row, "leaves") ?: 0L,
            agents = f.optionalUnsigned(row, "agents") ?: 0L,
            approval = f.optionalBoolean(row, "approval") ?: false,
            myRole = role(f, row, "my_role"),
            hostNode = text(f, row, "host_node", BOUND)?.takeIf { it.isNotEmpty() },
            push = push(text(f, row, "push", 64)),
            catchUp = catchUpState(catchUp?.let { text(f, it, "state", 64) }),
            catchUpDone = catchUp?.let { f.optionalUnsigned(it, "done") } ?: 0L,
            catchUpTotal = catchUp?.let { f.optionalUnsigned(it, "total") } ?: 0L,
            privacyDelay = obj(f, row, "privacy_delay")?.let { delay ->
                f.optionalUnsigned(delay, "send_after")?.let { MlsPrivacyDelay.Waiting(it) } ?: MlsPrivacyDelay.Armed
            },
            quotaPost = obj(f, row, "quota")?.let { q -> obj(f, q, "post")?.let { quota(f, it) } },
            quotaCommit = obj(f, row, "quota")?.let { q -> obj(f, q, "commit")?.let { quota(f, it) } },
            lastLogSeq = f.optionalUnsigned(row, "last_log_seq") ?: 0L,
            lastActivityAt = f.optionalUnsigned(row, "last_activity_at"),
            unread = f.optionalUnsigned(row, "unread") ?: 0L,
            unreadMentions = f.optionalUnsigned(row, "unread_mentions") ?: 0L,
            readLogSeq = f.optionalUnsigned(row, "read_log_seq") ?: 0L,
            lastPost = obj(f, row, "last_post")?.let { last ->
                val rawLastKind = token(text(f, last, "kind", 64))
                val isVoice = rawLastKind == "voice_note" || (runCatching { f.optionalBoolean(last, "voice_note") }.getOrNull() == true)
                MlsLastPost(
                    logSeq = f.optionalUnsigned(last, "log_seq"),
                    kind = postKind(rawLastKind),
                    author = obj(f, last, "author")?.let { authorOptionalAnchor(f, it, "anchor") },
                    snippet = text(f, last, "snippet", 400)?.take(100),
                    appendedAt = f.optionalUnsigned(last, "appended_at"),
                    voiceNote = isVoice,
                    durationMs = f.optionalUnsigned(last, "duration_ms")?.takeIf { it in 1L..MAX_DURATION_MS },
                    durationText = text(f, last, "duration_text", 32)?.takeIf { it.isNotEmpty() },
                )
            },
            warnings = warnings.mapNotNull { warning(f, it) },
            state = token(text(f, row, "state", 64)) ?: "active",
            dissolvedAtLogSeq = f.optionalUnsigned(row, "dissolved_at_log_seq"),
            owner = obj(f, row, "owner")?.let { authorOrPseudonym(f, it) },
            closerReason = token(text(f, row, "closer_reason", 64)),
            pendingRequests = f.optionalUnsigned(row, "pending_requests"),
            headCommitLogSeq = f.optionalUnsigned(row, "head_commit_log_seq"),
            avatar = avatar(f, row),
            rosterReady = f.optionalBoolean(row, "roster_ready") ?: true,
            readiness = readiness(f, row),
            archived = f.optionalBoolean(row, "archived") ?: false,
            hidden = f.optionalBoolean(row, "hidden") ?: false,
            pinned = f.optionalBoolean(row, "pinned") ?: false,
            pinOrder = runCatching { f.optionalSigned(row, "pin_order") }.getOrNull(),
            description = text(f, row, "description", DESCRIPTION).orEmpty(),
        )
    }

    private fun readiness(f: DisplayFields, row: ByteJson.Node): MlsReadinessMetadata? {
        val node = obj(f, row, "readiness") ?: return null
        val ready = f.optionalBoolean(node, "ready") ?: return null
        val reasons = strings(f, node, "reasons", WARNINGS).mapNotNull(::token)
        return MlsReadinessMetadata(ready, reasons)
    }

    private fun avatar(f: DisplayFields, row: ByteJson.Node): MlsGroupAvatarMetadata? {
        val node = obj(f, row, "avatar") ?: return null
        val id = text(f, node, "avatar_id", BOUND)?.takeIf { it.isNotEmpty() } ?: return null
        return MlsGroupAvatarMetadata(id, f.optionalUnsigned(node, "updated_at"))
    }

    private fun invite(f: DisplayFields, row: ByteJson.Node) = MlsInviteMetadata(
        inviteId = requireNotNull(text(f, row, "invite_id", BOUND)),
        link = requireNotNull(text(f, row, "link", BOUND)),
        maxUses = f.optionalUnsigned(row, "max_uses"),
        usesLeft = f.optionalUnsigned(row, "uses_left"),
        expiresAt = f.optionalUnsigned(row, "expires_at"),
        revoked = f.optionalBoolean(row, "revoked") ?: false,
    )

    private fun quota(f: DisplayFields, row: ByteJson.Node): MlsQuota {
        val limit = f.optionalUnsigned(row, "limit") ?: 0L
        val remaining = f.optionalUnsigned(row, "remaining") ?: 0L
        val firstDayNode = f.field(row, "first_day")
        val firstDay = when {
            firstDayNode == null || firstDayNode.kind == 110 -> false
            firstDayNode.kind == 116 || firstDayNode.kind == 102 -> firstDayNode.kind == 116
            else -> {
                // Core emits `first_day` as the u32 first-day cap (e.g. 20/16); day 1 has limit <= first_day.
                val cap = f.optionalUnsigned(row, "first_day") ?: 0L
                cap > 0L && limit > 0L && limit <= cap
            }
        }
        return MlsQuota(limit, remaining, firstDay, f.optionalUnsigned(row, "resets_at"))
    }

    private fun join(f: DisplayFields, row: ByteJson.Node): MlsJoinMetadata {
        val params = obj(f, row, "params") ?: row
        return when (token(text(f, row, "state", 64))) {
            "joined" -> MlsJoinMetadata.Joined(requireNotNull(text(f, params, "group_id", BOUND) ?: text(f, row, "group_id", BOUND)))
            "pending" -> MlsJoinMetadata.Pending(
                requireNotNull(text(f, row, "request_id", BOUND) ?: text(f, params, "request_id", BOUND)),
                pendingReason(token(text(f, row, "reason", 64) ?: text(f, params, "reason", 64))),
                f.optionalUnsigned(row, "expires_at") ?: f.optionalUnsigned(params, "expires_at"),
            )
            "refused" -> refusal(f, row, text(f, row, "reason", 64))
            else -> throw IllegalArgumentException("join state")
        }
    }

    private fun refusal(f: DisplayFields, row: ByteJson.Node, rawReason: String?): MlsJoinMetadata.Refused {
        val params = obj(f, row, "params") ?: row
        val raw = token(rawReason)
        val reason = when (raw) {
            "link_invalid" -> MlsJoinRefusal.LINK_INVALID
            "invite_expired" -> MlsJoinRefusal.INVITE_EXPIRED
            "invite_invalid" -> MlsJoinRefusal.INVITE_INVALID
            "group_full" -> MlsJoinRefusal.GROUP_FULL
            "queue_full" -> MlsJoinRefusal.QUEUE_FULL
            "request_expired" -> MlsJoinRefusal.REQUEST_EXPIRED
            "already_member" -> MlsJoinRefusal.ALREADY_MEMBER
            "rate_limited" -> MlsJoinRefusal.RATE_LIMITED
            else -> MlsJoinRefusal.UNKNOWN
        }
        return MlsJoinMetadata.Refused(
            reason,
            raw.takeIf { reason == MlsJoinRefusal.UNKNOWN },
            expiredAt = f.optionalUnsigned(params, "expired_at"),
            leafCap = f.optionalUnsigned(params, "leaf_cap"),
            retryAfterSecs = f.optionalUnsigned(params, "retry_after_s"),
            groupId = text(f, params, "group_id", BOUND),
        )
    }

    /** A history row. [envelopeLogSeq] fills a missing `log_seq` of a `post` event. */
    private fun post(f: DisplayFields, row: ByteJson.Node, envelopeLogSeq: Long? = null): MlsPostMetadata {
        val rawKind = token(text(f, row, "kind", 64))
        val kind = postKind(rawKind)
        val logSeq = f.optionalUnsigned(row, "log_seq") ?: envelopeLogSeq
        return when (kind) {
            MlsPostKind.MEMBERSHIP, MlsPostKind.SETTINGS -> serviceRow(f, obj(f, row, "body") ?: row, kind, logSeq).copy(
                postId = text(f, row, "post_id", BOUND).orEmpty(),
                appendedAt = f.optionalUnsigned(row, "appended_at"),
                state = postState(f, row, obj(f, row, "params") ?: row),
            )
            MlsPostKind.VOID -> voidRow(f, obj(f, row, "body") ?: row, logSeq).copy(
                postId = text(f, row, "post_id", BOUND).orEmpty(),
                appendedAt = f.optionalUnsigned(row, "appended_at"),
                state = postState(f, row, obj(f, row, "params") ?: row),
            )
            MlsPostKind.DISSOLVED -> dissolvedRow(f, obj(f, row, "body") ?: row, logSeq).copy(
                postId = text(f, row, "post_id", BOUND).orEmpty(),
                appendedAt = f.optionalUnsigned(row, "appended_at"),
                state = postState(f, row, obj(f, row, "params") ?: row),
            )
            else -> {
                val bodyNode = f.field(row, "body")
                val bodyObject = bodyNode?.takeIf { it.kind == 123 }
                val postText = when {
                    (kind == MlsPostKind.TEXT || kind == MlsPostKind.ATTACHMENT) && bodyNode?.kind == 34 ->
                        text(f, row, "body", BODY)?.takeIf { kind == MlsPostKind.TEXT || it.isNotEmpty() }
                    kind == MlsPostKind.ATTACHMENT && bodyObject != null ->
                        (text(f, bodyObject, "text", BODY) ?: text(f, bodyObject, "caption", BODY))?.takeIf { it.isNotEmpty() }
                    else -> null
                }
                val resolvedState = postState(f, row, obj(f, row, "params") ?: row)
                val rowVoiceTranscript = if (resolvedState != MlsPostState.Deleted) {
                    obj(f, row, "voice_transcript")?.let { MessageHistoryMetadataReader.voiceTranscriptNode(f, it) }
                } else {
                    null
                }
                val parsedAttachments = attachments(f, row, if (resolvedState != MlsPostState.Deleted) rowVoiceTranscript else null)
                val resolvedTranscript = if (resolvedState != MlsPostState.Deleted && parsedAttachments.any { it.voiceNote }) {
                    rowVoiceTranscript ?: parsedAttachments.firstNotNullOfOrNull { if (it.voiceNote) it.voiceTranscript else null }
                } else {
                    null
                }
                MlsPostMetadata(
                    logSeq = logSeq,
                    postId = text(f, row, "post_id", BOUND).orEmpty(),
                    author = obj(f, row, "author")?.let { authorOptionalAnchor(f, it, "anchor") },
                    appendedAt = f.optionalUnsigned(row, "appended_at"),
                    kind = kind,
                    rawKind = rawKind.takeIf { kind == MlsPostKind.UNKNOWN },
                    text = postText,
                    replyTo = text(f, row, "reply_to", BOUND),
                    mentions = strings(f, row, "mentions", MENTIONS),
                    state = resolvedState,
                    changes = emptyList(),
                    settings = null,
                    by = bodyObject?.let { by(f, it) },
                    revision = f.optionalUnsigned(row, "revision")?.takeIf { it >= 1L } ?: 1L,
                    editedAt = f.optionalUnsigned(row, "edited_at"),
                    reactions = reactions(f, row),
                    attachments = parsedAttachments,
                    surfaceRef = if (kind == MlsPostKind.CARD) text(f, row, "surface_ref", BOUND)?.takeIf { it.isNotBlank() } else null,
                    surfaceId = if (kind == MlsPostKind.CARD) text(f, row, "surface_id", BOUND)?.takeIf { it.isNotBlank() } else null,
                    voiceTranscript = resolvedTranscript,
                )
            }
        }
    }

    /** The body of a `membership` or `settings` row: the changes or the settings, and `by`. */
    private fun serviceRow(f: DisplayFields, body: ByteJson.Node, kind: MlsPostKind, logSeq: Long?): MlsPostMetadata {
        val changes = if (kind == MlsPostKind.MEMBERSHIP) {
            val list = f.field(body, "changes")?.takeIf { it.kind == 91 }?.children.orEmpty()
            require(list.size <= CHANGES)
            list.map { change ->
                val who = authorOptionalAnchor(f, change, "anchor")
                MlsMembershipChange(
                    changeKind(token(text(f, change, "change", 64))), who.anchor, who.display, who.aiFlag,
                    if (f.field(change, "role")?.kind == 34) role(f, change, "role") else null,
                    who.isMe,
                )
            }
        } else {
            emptyList()
        }
        val settings = if (kind == MlsPostKind.SETTINGS) {
            val avatarField = f.field(body, "avatar")
            val parsedAvatar = avatar(f, body)
            MlsSettingsChange(
                text(f, body, "name", NAME),
                f.optionalBoolean(body, "approval"),
                avatar = parsedAvatar,
                avatarCleared = avatarField != null && avatarField.kind == 110,
                description = text(f, body, "description", DESCRIPTION),
            )
        } else {
            null
        }
        return MlsPostMetadata(
            logSeq, "", null, null, kind, null, null, null, emptyList(), MlsPostState.Sent(logSeq), changes, settings, by(f, body),
        )
    }

    /** The body of a `void` row or event: `{voided_log_seq, epoch, by}`. Both wire shapes give the same row. */
    private fun voidRow(f: DisplayFields, body: ByteJson.Node, logSeq: Long?): MlsPostMetadata = MlsPostMetadata(
        logSeq, "", null, null, MlsPostKind.VOID, null, null, null, emptyList(), MlsPostState.Sent(logSeq), emptyList(), null, by(f, body),
        voidedLogSeq = requireNotNull(f.optionalUnsigned(body, "voided_log_seq")), epoch = f.optionalUnsigned(body, "epoch"),
    )

    /** The body of a `dissolved` row or event: `{by|null, closer_reason?}`. */
    private fun dissolvedRow(f: DisplayFields, body: ByteJson.Node, logSeq: Long?): MlsPostMetadata = MlsPostMetadata(
        logSeq, "", null, null, MlsPostKind.DISSOLVED, null, null, null, emptyList(), MlsPostState.Sent(logSeq), emptyList(), null, by(f, body),
        closerReason = token(text(f, body, "closer_reason", 64)),
    )

    private fun reactions(f: DisplayFields, row: ByteJson.Node): List<MlsReactionMetadata> {
        val array = f.field(row, "reactions")?.takeIf { it.kind == 91 } ?: return emptyList()
        require(array.children.size <= PAGE)
        return array.children.mapNotNull { item ->
            if (item.kind != 123) return@mapNotNull null
            val tok = text(f, item, "token", 64)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MlsReactionMetadata(
                token = tok,
                count = f.optionalUnsigned(item, "count") ?: 0L,
                mine = f.optionalBoolean(item, "mine") ?: false,
                by = strings(f, item, "by", PAGE).ifEmpty { strings(f, item, "actors", PAGE) },
            )
        }
    }

    private fun attachments(
        f: DisplayFields,
        row: ByteJson.Node,
        rowVoiceTranscript: VoiceTranscriptMetadata? = null,
    ): List<MlsAttachmentMetadata> {
        val array = f.field(row, "attachments")?.takeIf { it.kind == 91 } ?: return emptyList()
        require(array.children.size <= 16)
        val rowVoicePlayed = runCatching { f.optionalBoolean(row, "voice_played") }.getOrNull() == true
        return array.children.mapNotNull { item ->
            if (item.kind != 123) return@mapNotNull null
            val id = text(f, item, "attachment_id", BOUND)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val width = f.optionalUnsigned(item, "width")?.takeIf { it in 1L..16_384L }?.toInt()
            val height = f.optionalUnsigned(item, "height")?.takeIf { it in 1L..16_384L }?.toInt()
            val sized = width != null && height != null
            val animated = runCatching { f.optionalBoolean(item, "animated") }.getOrNull()
            val voiceNote = runCatching { f.optionalBoolean(item, "voice_note") }.getOrNull() == true
            val voicePlayed = rowVoicePlayed || (runCatching { f.optionalBoolean(item, "voice_played") }.getOrNull() == true)
            val durationMs = f.optionalUnsigned(item, "duration_ms")?.takeIf { it in 1L..MAX_DURATION_MS }
            val durationText = text(f, item, "duration_text", 32)?.takeIf { it.isNotEmpty() }
            val waveform = waveformOf(f, item)
            val itemTranscript = if (voiceNote) {
                obj(f, item, "voice_transcript")?.let { MessageHistoryMetadataReader.voiceTranscriptNode(f, it) }
                    ?: rowVoiceTranscript
            } else {
                null
            }
            MlsAttachmentMetadata(
                attachmentId = id,
                name = text(f, item, "name", NAME).orEmpty(),
                mime = (text(f, item, "mime", 128) ?: text(f, item, "mime_type", 128)).orEmpty(),
                size = f.optionalUnsigned(item, "size") ?: 0L,
                expired = token(text(f, item, "state", 64)) == "expired",
                width = width.takeIf { sized && !voiceNote },
                height = height.takeIf { sized && !voiceNote },
                animated = animated.takeUnless { voiceNote },
                durationMs = durationMs,
                durationText = durationText,
                voiceNote = voiceNote,
                voicePlayed = voicePlayed,
                waveform = waveform,
                voiceTranscript = itemTranscript,
            )
        }
    }

    private fun waveformOf(f: DisplayFields, item: ByteJson.Node): List<Int>? {
        val array = f.field(item, "waveform")?.takeIf { it.kind == 91 } ?: return null
        if (array.children.isEmpty() || array.children.size > MAX_WAVEFORM_SAMPLES) return null
        val out = ArrayList<Int>(array.children.size)
        for (child in array.children) {
            if (child.kind !in 48..57) return null
            val parsed = f.raw(child).toLongOrNull() ?: return null
            out += parsed.coerceIn(0L, 100L).toInt()
        }
        return out
    }

    private const val MAX_DURATION_MS = 86_400_000L
    private const val MAX_WAVEFORM_SAMPLES = 100

    /** `by`: an author object (or `{pseudonym}` when the original signer left before join), or a bare anchor. */
    private fun by(f: DisplayFields, body: ByteJson.Node): MlsAuthor? {
        val node = f.field(body, "by") ?: return null
        return when (node.kind) {
            123 -> authorOrPseudonym(f, node)
            34 -> MlsAuthor(requireNotNull(text(f, body, "by", BOUND)), null, false, false)
            else -> null
        }
    }

    private fun authorOrPseudonym(f: DisplayFields, row: ByteJson.Node): MlsAuthor? {
        val anchor = text(f, row, "anchor", BOUND)?.takeIf { it.isNotEmpty() }
        if (anchor != null) {
            return MlsAuthor(
                anchor,
                text(f, row, "display", NAME)?.takeIf { it.isNotEmpty() },
                f.optionalBoolean(row, "ai_flag") ?: false,
                f.optionalBoolean(row, "is_me") ?: false,
            )
        }
        val pseudonym = text(f, row, "pseudonym", NAME)?.takeIf { it.isNotEmpty() } ?: return null
        return MlsAuthor("", pseudonym, false, false)
    }

    private fun postState(f: DisplayFields, row: ByteJson.Node, params: ByteJson.Node): MlsPostState {
        // An own unsent row: `state: pending` and the outbox state in `send{state, params}` (r4 item 8).
        if (text(f, row, "state", 64) == "pending") {
            val send = obj(f, row, "send") ?: return MlsPostState.Queued(MlsQueuedReason.UNKNOWN)
            return postState(f, send, obj(f, send, "params") ?: send)
        }
        if (f.field(row, "state") == null) return MlsPostState.Sent(f.optionalUnsigned(params, "log_seq") ?: f.optionalUnsigned(row, "log_seq"))
        val raw = token(text(f, row, "state", 64)) ?: return MlsPostState.Unknown("")
        return when (raw) {
            "sent", "visible" -> MlsPostState.Sent(f.optionalUnsigned(params, "log_seq") ?: f.optionalUnsigned(row, "log_seq"))
            "queued" -> MlsPostState.Queued(
                when (token(text(f, params, "reason", 64))) {
                    "catching_up" -> MlsQueuedReason.CATCHING_UP
                    "host_unreachable" -> MlsQueuedReason.HOST_UNREACHABLE
                    "fetching_tokens" -> MlsQueuedReason.FETCHING_TOKENS
                    else -> MlsQueuedReason.UNKNOWN
                },
            )
            "delayed_privacy" -> MlsPostState.Delayed(f.optionalUnsigned(params, "send_after"), f.optionalUnsigned(params, "delay_s"))
            "rate_limited" -> MlsPostState.RateLimited(
                if (f.field(params, "limit")?.let { it.kind != 110 } == true) quota(f, params) else null,
                text(f, params, "bucket", 64),
            )
            "failed" -> MlsPostState.Failed(token(text(f, params, "reason", 64)))
            "deleted" -> MlsPostState.Deleted
            else -> MlsPostState.Unknown(raw)
        }
    }

    /** An author object; [anchorKey] names the anchor field (`anchor` in every r3 shape). */
    private fun author(f: DisplayFields, row: ByteJson.Node, anchorKey: String) = MlsAuthor(
        requireNotNull(text(f, row, anchorKey, BOUND)?.takeIf { it.isNotEmpty() }),
        text(f, row, "display", NAME)?.takeIf { it.isNotEmpty() },
        f.optionalBoolean(row, "ai_flag") ?: false,
        f.optionalBoolean(row, "is_me") ?: false,
    )

    /** Author object where Core may emit an empty anchor while the sender is not yet in the local roster. */
    private fun authorOptionalAnchor(f: DisplayFields, row: ByteJson.Node, anchorKey: String) = MlsAuthor(
        text(f, row, anchorKey, BOUND).orEmpty(),
        text(f, row, "display", NAME)?.takeIf { it.isNotEmpty() },
        f.optionalBoolean(row, "ai_flag") ?: false,
        f.optionalBoolean(row, "is_me") ?: false,
    )

    private fun postKind(raw: String?) = when (raw) {
        "text" -> MlsPostKind.TEXT
        "attachment", "voice_note" -> MlsPostKind.ATTACHMENT
        "card" -> MlsPostKind.CARD
        "membership" -> MlsPostKind.MEMBERSHIP
        "settings" -> MlsPostKind.SETTINGS
        "void" -> MlsPostKind.VOID
        "dissolved" -> MlsPostKind.DISSOLVED
        else -> MlsPostKind.UNKNOWN
    }

    private fun role(f: DisplayFields, row: ByteJson.Node, key: String) = when (token(text(f, row, key, 64))) {
        "owner" -> MlsRole.OWNER
        "admin" -> MlsRole.ADMIN
        "member" -> MlsRole.MEMBER
        else -> MlsRole.UNKNOWN
    }

    private fun push(value: String?) = when (token(value)) {
        "mentions_replies" -> MlsPush.MENTIONS_REPLIES
        "all" -> MlsPush.ALL
        "none" -> MlsPush.NONE
        else -> MlsPush.UNKNOWN
    }

    private fun changeKind(value: String?) = when (value) {
        "joined" -> MlsChangeKind.JOINED
        "left" -> MlsChangeKind.LEFT
        "removed" -> MlsChangeKind.REMOVED
        "banned" -> MlsChangeKind.BANNED
        "unbanned" -> MlsChangeKind.UNBANNED
        "role_changed" -> MlsChangeKind.ROLE_CHANGED
        "device_added" -> MlsChangeKind.DEVICE_ADDED
        "device_removed" -> MlsChangeKind.DEVICE_REMOVED
        else -> MlsChangeKind.UNKNOWN
    }

    fun prepareId(reply: SecretReply): CoreResult<String> = decode(reply) { f ->
        requireNotNull(text(f, f.root, "prepare_id", BOUND)?.takeIf { it.isNotEmpty() })
    }

    fun prepareBegin(reply: SecretReply): CoreResult<MlsPrepareBeginMetadata> = decode(reply) { f ->
        val prepareId = requireNotNull(text(f, f.root, "prepare_id", BOUND)?.takeIf { it.isNotEmpty() })
        val generation = requireNotNull(f.optionalUnsigned(f.root, "generation")).also { require(it >= 1L) }
        val state = requireNotNull(token(text(f, f.root, "state", 64)))
        val maxChunk = f.optionalUnsigned(f.root, "max_chunk")?.also { require(it >= 1L) }
        MlsPrepareBeginMetadata(prepareId, generation, state, maxChunk)
    }

    fun importId(reply: SecretReply): CoreResult<String> = decode(reply) { f ->
        requireNotNull(text(f, f.root, "import_id", BOUND)?.takeIf { it.isNotEmpty() })
    }

    fun importBegin(reply: SecretReply): CoreResult<MlsImportBeginMetadata> = decode(reply) { f ->
        val importId = requireNotNull(text(f, f.root, "import_id", BOUND)?.takeIf { it.isNotEmpty() })
        val generation = f.optionalUnsigned(f.root, "generation")?.also { require(it >= 1L) } ?: 1L
        val state = requireNotNull(token(text(f, f.root, "state", 64)))
        val plaintextLength = f.optionalUnsigned(f.root, "plaintext_length")
        val fileName = text(f, f.root, "file_name", NAME)?.takeIf { it.isNotBlank() }
        val mime = text(f, f.root, "mime", 128)?.takeIf { it.isNotBlank() }
        MlsImportBeginMetadata(importId, generation, state, plaintextLength, fileName, mime)
    }

    fun importStatus(reply: SecretReply): CoreResult<MlsImportStatusMetadata> = decode(reply) { f ->
        if (f.field(f.root, "import_id") != null) {
            requireNotNull(text(f, f.root, "import_id", BOUND)?.takeIf { it.isNotEmpty() })
        }
        val state = requireNotNull(token(text(f, f.root, "state", 64)))
        val generation = f.optionalUnsigned(f.root, "generation")?.also { require(it >= 1L) }
        val plaintextLength = f.optionalUnsigned(f.root, "plaintext_length")
        val acceptedThrough = f.optionalUnsigned(f.root, "accepted_through")
        MlsImportStatusMetadata(state, generation, plaintextLength, acceptedThrough)
    }

    fun importRead(reply: SecretReply): CoreResult<MlsImportReadMetadata> = decode(reply) { f ->
        val bytes = f.base64UrlBytes(f.root, "bytes", MAX_IMPORT_READ_ENCODED)
        val eof = f.optionalBoolean(f.root, "eof") ?: false
        val offset = f.optionalUnsigned(f.root, "offset")
        MlsImportReadMetadata(bytes, eof, offset)
    }

    private fun strings(f: DisplayFields, row: ByteJson.Node, key: String, bound: Int): List<String> {
        val array = f.field(row, key)?.takeIf { it.kind == 91 } ?: return emptyList()
        require(array.children.size <= bound)
        return if (array.children.isEmpty()) emptyList() else f.texts(row, key, bound, minimum = 0, maximum = BOUND)
    }

    /** A paging cursor: an opaque string, or an opaque object kept as its raw JSON. Absent and null are the last page. */
    private fun cursor(f: DisplayFields, row: ByteJson.Node): String? {
        val node = f.field(row, "cursor") ?: return null
        return when (node.kind) {
            34 -> text(f, row, "cursor", BOUND)?.takeIf { it.isNotEmpty() }
            123 -> f.raw(node).takeIf { it.length <= BOUND }
            else -> null
        }
    }

    private fun obj(f: DisplayFields, row: ByteJson.Node, key: String): ByteJson.Node? = f.field(row, key)?.takeIf { it.kind == 123 }

    private fun text(f: DisplayFields, row: ByteJson.Node, key: String, bound: Int): String? =
        f.text(row, key)?.also { require(it.length <= bound) }

    /** A lower-case code token (`a-z`, digits, `_`), at most 64 characters; anything else is not a token. */
    private fun token(value: String?): String? =
        value?.takeIf { it.length in 1..64 && it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '_' } }

    private fun <T> decode(reply: SecretReply, body: (DisplayFields) -> T): CoreResult<T> = try {
        reply.useOnce { CoreResult.Success(body(DisplayFields(it))) }
    } catch (_: Exception) { CoreResult.Failure(CoreError.InvalidResponse()) }
    finally { reply.close() }
}
