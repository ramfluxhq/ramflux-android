// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/*
 * The MLS groups module of the app (contract: task/MLS-GUI-M2-common.md as changed by MLS-GUI-M2-r4-deltas.md). It lives beside
 * the frozen old group module and shares nothing with it. Models mirror the SDK readers; no SDK type crosses this file.
 * Every model that holds a link, name, anchor, id or text prints `<redacted>`.
 */

/** Normalization and validation rules for E2EE MLS group descriptions (`0..=512` Unicode scalar values, `\n` allowed). */
object MlsGroupDescription {
    const val MAX_CHARS = 512

    /** Counts Unicode scalar values (code points) in [text], matching Core Rust `str::chars().count()`. */
    fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    /** Normalizes `\r\n` / `\r` line endings to `\n` and strips disallowed control characters for interactive form fields. */
    fun sanitizeDraft(raw: String): String {
        if (raw.isEmpty()) return ""
        val crlfNormalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val out = StringBuilder(crlfNormalized.length)
        var i = 0
        while (i < crlfNormalized.length) {
            val ch = crlfNormalized[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 < crlfNormalized.length && crlfNormalized[i + 1].isLowSurrogate()) {
                    val cp = Character.toCodePoint(ch, crlfNormalized[i + 1])
                    if (!isForbiddenControl(cp)) out.appendCodePoint(cp)
                    i += 2
                } else {
                    i += 1
                }
            } else if (ch.isLowSurrogate()) {
                i += 1
            } else {
                if (!isForbiddenControl(ch.code)) out.append(ch)
                i += 1
            }
        }
        return out.toString()
    }

    /** True when [raw] contains unpaired UTF-16 surrogates or any ISO control character other than `\n`. */
    fun hasInvalidControlChars(raw: String): Boolean {
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= raw.length || !raw[i + 1].isLowSurrogate()) return true
                val cp = Character.toCodePoint(ch, raw[i + 1])
                if (isForbiddenControl(cp)) return true
                i += 2
            } else if (ch.isLowSurrogate()) {
                return true
            } else {
                if (isForbiddenControl(ch.code)) return true
                i += 1
            }
        }
        return false
    }

    /** Trims leading/trailing whitespace while preserving internal `\n` line breaks. */
    fun trimPreservingNewlines(raw: String): String = raw.trim { it.isWhitespace() || it == '\u00A0' }

    /**
     * Validates and trims [raw] for wire submission (`group.create` / `group.settings.set`).
     * Returns trimmed text (`0..=512` Unicode scalar values, `\n` preserved), or `null` when [raw] contains
     * forbidden control bytes / unpaired surrogates or exceeds [MAX_CHARS] scalar values.
     */
    fun normalizeOrNull(raw: String): String? {
        if (hasInvalidControlChars(raw)) return null
        val trimmed = trimPreservingNewlines(raw)
        if (codePoints(trimmed) > MAX_CHARS) return null
        return trimmed
    }

    private fun isForbiddenControl(cp: Int): Boolean = cp != '\n'.code && Character.isISOControl(cp)
}

enum class MlsGroupRole { OWNER, ADMIN, MEMBER, UNKNOWN }

enum class MlsGroupPush { MENTIONS_REPLIES, ALL, NONE, UNKNOWN }

enum class MlsGroupCatchUp { IDLE, RUNNING, REJOINING }

/** The author of a post or a roster row. [display] is null for a non-contact: screens show "Member", never the anchor. */
data class MlsGroupAuthor(val anchor: String, val display: String?, val aiFlag: Boolean, val isMe: Boolean) {
    override fun toString() = "MlsGroupAuthor(<redacted>)"
}

data class MlsGroupQuota(val limit: Long, val remaining: Long, val firstDay: Boolean, val resetsAt: Long?)

enum class MlsGroupRejoinReason { PRUNED, GATE_REJECTED, APPLY_FAILED, WELCOME_EXPIRED, STATE_LOST, UNKNOWN }

enum class MlsGroupHostUnusual { LATE_ROLL, LATE_REPLY, UNKNOWN }

/**
 * One warning of a group with its typed params (M3 contract 2.7). [key] is the wire code; the warnings of a group are a set
 * keyed by it. `host_ip_visible` stays the M2 info row and is never a banner.
 */
sealed interface MlsGroupWarning {
    val key: String

    data class ForkAlarm(val headN: Long?) : MlsGroupWarning {
        override val key get() = "fork_alarm"
    }

    data class RejoinNeeded(val reason: MlsGroupRejoinReason) : MlsGroupWarning {
        override val key get() = "rejoin_needed"
    }

    data class Undecryptable(val count: Long, val fromLogSeq: Long?) : MlsGroupWarning {
        override val key get() = "undecryptable"
    }

    data object AdmissionNeedsOnline : MlsGroupWarning {
        override val key get() = "admission_needs_online"
    }

    data class HostUnusual(val kind: MlsGroupHostUnusual) : MlsGroupWarning {
        override val key get() = "host_unusual"
    }

    data object MembershipUnconfirmed : MlsGroupWarning {
        override val key get() = "membership_unconfirmed"
    }

    data class HeadCommitRejected(val logSeq: Long?) : MlsGroupWarning {
        override val key get() = "head_commit_rejected"
    }

    data class HostIpVisible(val hostNode: String?) : MlsGroupWarning {
        override val key get() = "host_ip_visible"
        override fun toString() = "HostIpVisible(<redacted>)"
    }

    /** A code this version does not know: a generic row in group info only. */
    data class Unknown(val code: String) : MlsGroupWarning {
        override val key get() = code
    }
}

/** One pending join request of an approval group. [display] is null for a non-contact: screens show "this member". */
data class MlsJoinRequest(
    val requestId: String,
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val requestedAt: Long?,
    val expiresAt: Long?,
) {
    override fun toString() = "MlsJoinRequest(<redacted>)"
}

/** Group avatar metadata (`avatar: {avatar_id, updated_at}`). */
data class MlsGroupAvatar(val avatarId: String, val updatedAt: Long?) {
    override fun toString() = "MlsGroupAvatar(<redacted>)"
}

data class MlsGroupAvatarFile(val avatar: MlsGroupAvatar?, val path: String?) {
    override fun toString() = "MlsGroupAvatarFile(<redacted>)"
}

data class MlsGroupAvatarSet(val logSeq: Long?, val avatar: MlsGroupAvatar?) {
    override fun toString() = "MlsGroupAvatarSet(<redacted>)"
}

data class MlsBanEntry(
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val bannedAt: Long?,
    val by: MlsGroupAuthor?,
) {
    override fun toString() = "MlsBanEntry(<redacted>)"
}

data class MlsGroupAttachment(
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
    val voiceTranscript: VoiceTranscriptRecord? = null,
) {
    override fun toString() = "MlsGroupAttachment(size=$size, expired=$expired)"
}

data class MlsGroupReaction(val token: String, val count: Long, val mine: Boolean, val by: List<String>) {
    override fun toString() = "MlsGroupReaction(count=$count, mine=$mine)"
}

data class MlsGroupEdit(
    val postId: String,
    val revision: Long?,
    val editedAt: Long?,
    val logSeq: Long?,
    val queued: Boolean = false,
) {
    override fun toString() = "MlsGroupEdit(<redacted>)"
}

data class MlsGroupReact(
    val postId: String,
    val token: String?,
    val remove: Boolean,
    val changed: Boolean,
    val reactions: List<MlsGroupReaction>,
    val logSeq: Long?,
    val queued: Boolean = false,
) {
    override fun toString() = "MlsGroupReact(<redacted>)"
}

/** Readiness of a group (`readiness: {ready, reasons[]}` on `group.info` / `group.list`). */
data class MlsGroupReadiness(val ready: Boolean, val reasons: List<String> = emptyList())

sealed interface MlsJoinCancel {
    data class Pending(val requestId: String) : MlsJoinCancel {
        override fun toString() = "Pending(<redacted>)"
    }
    data class Cancelled(val requestId: String) : MlsJoinCancel {
        override fun toString() = "Cancelled(<redacted>)"
    }
    data class Joined(val groupId: String) : MlsJoinCancel {
        override fun toString() = "Joined(<redacted>)"
    }
    data class Refused(val groupId: String?, val refusal: MlsGroupJoin.Refused) : MlsJoinCancel {
        override fun toString() = "Refused(reason=${refusal.reason})"
    }
}

data class MlsUnbanResult(val applied: Boolean, val logSeq: Long?)

data class MlsOwnerTransferResult(
    val committed: Boolean,
    val unchanged: Boolean,
    val logSeq: Long?,
    val epoch: Long?,
    val ownerAnchor: String?,
    val previousOwnerAnchor: String?,
) {
    override fun toString() = "MlsOwnerTransferResult(<redacted>)"
}

data class MlsAgentGroupResult(val state: String, val groupId: String?) {
    override fun toString() = "MlsAgentGroupResult(state=$state)"
}

/** An admin call the SDK committed (or queued when [pending] is true): the group log position the matching event will carry. */
data class MlsGroupCommit(val logSeq: Long, val pending: Boolean = false) {
    override fun toString() = "MlsGroupCommit(<redacted>)"
}

/** The result of `group.catch_up{skip: true}`. */
sealed interface MlsCatchUpResult {
    data object Rejoining : MlsCatchUpResult
    data class Running(val done: Long, val total: Long) : MlsCatchUpResult
}

data class MlsGroupLastPost(
    val logSeq: Long?,
    val kind: MlsGroupPostKind,
    val author: MlsGroupAuthor?,
    val snippet: String?,
    val appendedAt: Long?,
    val voiceNote: Boolean = false,
    val durationMs: Long? = null,
    val durationText: String? = null,
) {
    override fun toString() = "MlsGroupLastPost(<redacted>)"
}

/** One group of the list or the info read. */
data class MlsGroup(
    val groupId: String,
    val name: String,
    val members: Long,
    val agents: Long,
    val approval: Boolean,
    val myRole: MlsGroupRole,
    val hostNode: String?,
    val hostIpVisible: Boolean,
    val push: MlsGroupPush,
    val catchUp: MlsGroupCatchUp,
    val catchUpDone: Long,
    val catchUpTotal: Long,
    val privacyDelayArmed: Boolean,
    val privacySendAfter: Long?,
    val quotaPost: MlsGroupQuota?,
    val quotaCommit: MlsGroupQuota?,
    val lastLogSeq: Long,
    val lastActivityAt: Long?,
    val unread: Long,
    val unreadMentions: Long,
    val readLogSeq: Long,
    val lastPost: MlsGroupLastPost?,
    /** The warnings the info read listed (cleared ones are left out). */
    val warnings: List<MlsGroupWarning> = emptyList(),
    /** The size tier of the group (1000 for a large group); shown under "Technical details" of the member list. */
    val tier: Long = 0L,
    val dissolved: Boolean = false,
    val dissolvedAtLogSeq: Long? = null,
    val owner: MlsGroupAuthor? = null,
    val closerReason: String? = null,
    val pendingRequests: Long? = null,
    val headCommitLogSeq: Long? = null,
    val avatar: MlsGroupAvatar? = null,
    val rosterReady: Boolean = true,
    val readiness: MlsGroupReadiness? = null,
    val archived: Boolean = false,
    val hidden: Boolean = false,
    val pinned: Boolean = false,
    val pinOrder: Long? = null,
    val description: String = "",
) {
    /** True while the SDK is still joining, catching up, or resolving initial group state. */
    val isSyncing: Boolean get() = !rosterReady || readiness?.ready == false
    override fun toString() = "MlsGroup(<redacted>)"
}

data class MlsGroupPage<T>(val items: List<T>, val cursor: String?) {
    override fun toString() = "MlsGroupPage(<redacted>)"
}

/** One invite of this account. [usesLeft] is known only right after create; the link is held in memory and never stored. */
data class MlsGroupInvite(
    val inviteId: String,
    val link: String,
    val maxUses: Long?,
    val usesLeft: Long?,
    val expiresAt: Long?,
    val revoked: Boolean,
) {
    override fun toString() = "MlsGroupInvite(link=<redacted>)"
}

data class MlsGroupCreated(val groupId: String, val invite: MlsGroupInvite) {
    override fun toString() = "MlsGroupCreated(<redacted>)"
}

data class MlsGroupMember(
    val anchor: String,
    val display: String?,
    val role: MlsGroupRole,
    val aiFlag: Boolean,
    val devices: Long,
    val isMe: Boolean,
) {
    override fun toString() = "MlsGroupMember(<redacted>)"
}

enum class MlsGroupRefusal {
    LINK_INVALID, INVITE_EXPIRED, INVITE_INVALID, GROUP_FULL, QUEUE_FULL, REQUEST_EXPIRED, ALREADY_MEMBER, RATE_LIMITED, UNKNOWN
}

enum class MlsGroupPendingReason { AWAITING_ADMIN, AWAITING_MEMBER_ONLINE, UNKNOWN }

/** The result of `group.join`. */
sealed interface MlsGroupJoin {
    data class Joined(val groupId: String) : MlsGroupJoin {
        override fun toString() = "Joined(<redacted>)"
    }

    data class Pending(val requestId: String, val groupId: String?, val reason: MlsGroupPendingReason, val expiresAt: Long?) : MlsGroupJoin {
        override fun toString() = "Pending(<redacted>)"
    }

    data class Refused(
        val reason: MlsGroupRefusal,
        val expiredAt: Long? = null,
        val leafCap: Long? = null,
        val retryAfterSecs: Long? = null,
        val groupId: String? = null,
        /** True when the app refused the link itself and no call was made. */
        val local: Boolean = false,
    ) : MlsGroupJoin {
        override fun toString() = "Refused(reason=$reason, local=$local)"
    }
}

/** A pending join record as `group.join.pending` returns it. The link is never part of it. */
data class MlsGroupPending(
    val requestId: String,
    val groupId: String?,
    val reason: MlsGroupPendingReason,
    val expiresAt: Long?,
) {
    override fun toString() = "MlsGroupPending(<redacted>)"
}

enum class MlsGroupPostKind { TEXT, ATTACHMENT, CARD, MEMBERSHIP, SETTINGS, VOID, DISSOLVED, UNKNOWN }

enum class MlsGroupChangeKind { JOINED, LEFT, REMOVED, BANNED, UNBANNED, ROLE_CHANGED, DEVICE_ADDED, DEVICE_REMOVED, UNKNOWN }

enum class MlsGroupQueuedReason { CATCHING_UP, HOST_UNREACHABLE, FETCHING_TOKENS, UNKNOWN }

/** The state of a post (history row, send result or `post_state` event). */
sealed interface MlsGroupPostState {
    data class Sent(val logSeq: Long?) : MlsGroupPostState
    data class Queued(val reason: MlsGroupQueuedReason) : MlsGroupPostState
    data class Delayed(val sendAfter: Long?) : MlsGroupPostState
    data class RateLimited(val quota: MlsGroupQuota?) : MlsGroupPostState
    data class Failed(val reason: String?) : MlsGroupPostState
    data object Deleted : MlsGroupPostState
    data class Unknown(val raw: String) : MlsGroupPostState
}

data class MlsGroupChange(
    val change: MlsGroupChangeKind,
    val anchor: String,
    val display: String?,
    val aiFlag: Boolean,
    val role: MlsGroupRole?,
    val isMe: Boolean,
) {
    override fun toString() = "MlsGroupChange(change=$change)"
}

/** One history row, or the row an event carries. Service rows have no [author]; [by] names the actor (r4 item 11). */
data class MlsGroupPost(
    val logSeq: Long?,
    val postId: String,
    val author: MlsGroupAuthor?,
    val appendedAt: Long?,
    val kind: MlsGroupPostKind,
    val text: String?,
    val replyTo: String?,
    val mentions: List<String>,
    val state: MlsGroupPostState,
    val changes: List<MlsGroupChange>,
    val settingsName: String?,
    val settingsApproval: Boolean?,
    val by: MlsGroupAuthor?,
    /** `void` rows only: the commit the row undoes. */
    val voidedLogSeq: Long? = null,
    val revision: Long = 1L,
    val editedAt: Long? = null,
    val reactions: List<MlsGroupReaction> = emptyList(),
    val attachments: List<MlsGroupAttachment> = emptyList(),
    val closerReason: String? = null,
    val surfaceRef: String? = null,
    val surfaceId: String? = null,
    val voiceTranscript: VoiceTranscriptRecord? = null,
    val settingsDescription: String? = null,
    val settingsAvatar: MlsGroupAvatar? = null,
    val settingsAvatarCleared: Boolean = false,
) {
    override fun toString() = "MlsGroupPost(<redacted>)"
}

data class MlsGroupHistory(val posts: List<MlsGroupPost>, val floorLogSeq: Long, val lastLogSeq: Long, val more: Boolean) {
    override fun toString() = "MlsGroupHistory(<redacted>)"
}

/** `group.send` and `group.message.delete` results: the post and its state. */
data class MlsGroupSend(val postId: String, val state: MlsGroupPostState) {
    override fun toString() = "MlsGroupSend(<redacted>)"
}

data class MlsGroupRead(val readLogSeq: Long, val unread: Long, val unreadMentions: Long)

/** One live signal of the `group.event` topic. A void arrives as [Service] with a `void` row, like the history row. */
sealed interface MlsGroupSignal {
    val groupId: String?

    data class Post(override val groupId: String?, val post: MlsGroupPost) : MlsGroupSignal {
        override fun toString() = "Post(<redacted>)"
    }

    data class PostState(override val groupId: String?, val postId: String, val state: MlsGroupPostState, val logSeq: Long?) : MlsGroupSignal {
        override fun toString() = "PostState(<redacted>)"
    }

    data class PostDeleted(override val groupId: String?, val postId: String, val postLogSeq: Long?, val logSeq: Long?) : MlsGroupSignal {
        override fun toString() = "PostDeleted(<redacted>)"
    }

    /** A `membership` or `settings` row. */
    data class Service(override val groupId: String?, val post: MlsGroupPost) : MlsGroupSignal {
        override fun toString() = "Service(<redacted>)"
    }

    data class JoinResult(override val groupId: String?, val requestId: String, val joined: Boolean, val refusal: MlsGroupJoin.Refused?) : MlsGroupSignal {
        override fun toString() = "JoinResult(<redacted>)"
    }

    data class Read(override val groupId: String?, val read: MlsGroupRead) : MlsGroupSignal {
        override fun toString() = "Read(<redacted>)"
    }

    /** `pending_join`: a new request, for an admin of an approval group. */
    data class PendingJoin(override val groupId: String?, val request: MlsJoinRequest) : MlsGroupSignal {
        override fun toString() = "PendingJoin(<redacted>)"
    }

    /** `catch_up`: [seq] is the envelope position the session dedupes by. */
    data class CatchUp(override val groupId: String?, val seq: Long?, val state: MlsGroupCatchUp, val done: Long, val total: Long) : MlsGroupSignal {
        override fun toString() = "CatchUp(state=$state)"
    }

    data class Warning(override val groupId: String?, val warning: MlsGroupWarning, val cleared: Boolean) : MlsGroupSignal {
        override fun toString() = "Warning(code=${warning.key}, cleared=$cleared)"
    }

    data class PostEdited(
        override val groupId: String?,
        val postId: String,
        val text: String?,
        val revision: Long?,
        val editedAt: Long?,
        val logSeq: Long?,
    ) : MlsGroupSignal {
        override fun toString() = "PostEdited(<redacted>)"
    }

    data class Reaction(
        override val groupId: String?,
        val postId: String,
        val token: String?,
        val remove: Boolean,
        val reactions: List<MlsGroupReaction>,
        val logSeq: Long?,
        val actor: String? = null,
    ) : MlsGroupSignal {
        override fun toString() = "Reaction(<redacted>)"
    }

    data class MutationRefused(
        override val groupId: String?,
        val postId: String,
        val operationId: String?,
        val reason: String?,
    ) : MlsGroupSignal {
        override fun toString() = "MutationRefused(reason=$reason)"
    }

    /** Real-time `voice.transcript.updated` bus event for an MLS group voice-note post. */
    data class VoiceTranscript(
        override val groupId: String?,
        val postId: String,
        val update: VoiceTranscriptSignal,
    ) : MlsGroupSignal {
        override fun toString() = "VoiceTranscript(<redacted>)"
    }

    /** The subscription lost events: re-read what is on screen. */
    data object Resync : MlsGroupSignal {
        override val groupId: String? = null
    }
}

/**
 * The MLS groups calls, one suspend function per method. Every call is made once per explicit user action and is never
 * retried here or by the session. Until the pin batch (W) the default implementation answers every call with the typed
 * unavailable result.
 */
interface MlsGroupRepository {
    /**
     * Whether the core this app is built against offers ownership transfer (the method is in its method table). It decides what
     * the refusal of an owner's leave tells the owner to do; nothing is called because of it.
     */
    val ownerTransfer: Boolean get() = false

    /** `group.list`. */
    suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>>

    /** `group.info`. */
    suspend fun info(account: String, groupId: String): ClientResult<MlsGroup>

    /** `group.create` with tier 1000. */
    suspend fun create(account: String, name: String, approval: Boolean): ClientResult<MlsGroupCreated>

    /** `group.create` with tier 1000 and optional E2EE group [description] (`0..=512` Unicode scalar values, `\n` allowed). */
    suspend fun create(
        account: String,
        name: String,
        approval: Boolean,
        description: String,
    ): ClientResult<MlsGroupCreated> = create(account, name, approval)

    /** `group.invite.create`. */
    suspend fun createInvite(account: String, groupId: String, maxUses: Int, ttlSecs: Long): ClientResult<MlsGroupInvite>

    /** `group.invite.list`: the invites this account created. */
    suspend fun invites(account: String, groupId: String): ClientResult<List<MlsGroupInvite>>

    /** `group.invite.revoke`. */
    suspend fun revokeInvite(account: String, groupId: String, inviteId: String): ClientResult<Unit>

    /** `group.join` with [link] passed verbatim (S2: the session has checked it). */
    suspend fun join(account: String, link: String): ClientResult<MlsGroupJoin>

    /** `group.join.pending`. */
    suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>>

    /** `group.members`. */
    suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>>

    /** `group.history`: newest page when both are null. */
    suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int): ClientResult<MlsGroupHistory>

    /** `group.send`, text only. */
    suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>): ClientResult<MlsGroupSend>

    /** `group.refresh`: fetch from the host now; the results arrive as events. */
    suspend fun refresh(account: String, groupId: String): ClientResult<Unit>

    /** `group.mark_read`. */
    suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead>

    /** `group.message.delete` for an own post. */
    suspend fun delete(account: String, groupId: String, postId: String): ClientResult<MlsGroupSend>

    /** `group.leave`. */
    suspend fun leave(account: String, groupId: String): ClientResult<Unit>

    // ---- M3: admin and edge states. Every call is made once per confirmed tap; none is retried or sent automatically. ----

    /** `group.requests.list`; the client sends [limit] 200. */
    suspend fun requests(account: String, groupId: String, cursor: String?, limit: Int): ClientResult<MlsGroupPage<MlsJoinRequest>>

    /** `group.requests.approve`: an admin commit. */
    suspend fun approveRequest(account: String, groupId: String, requestId: String): ClientResult<MlsGroupCommit>

    /** `group.requests.decline`: nothing is committed. */
    suspend fun declineRequest(account: String, groupId: String, requestId: String): ClientResult<Unit>

    /** `group.role.set`; [role] is ADMIN or MEMBER only. */
    suspend fun setRole(account: String, groupId: String, anchor: String, role: MlsGroupRole): ClientResult<MlsGroupCommit>

    /** `group.member.remove`. */
    suspend fun removeMember(account: String, groupId: String, anchor: String): ClientResult<MlsGroupCommit>

    /** `group.member.ban`. */
    suspend fun banMember(account: String, groupId: String, anchor: String): ClientResult<MlsGroupCommit>

    /** `group.settings.set{name}`: one field per call, so a settings call can never carry the push mode. */
    suspend fun setName(account: String, groupId: String, name: String): ClientResult<MlsGroupCommit>

    /** `group.settings.set{description}`: one field per call (`0..=512` Unicode scalar values, `\n` allowed, `""` clears). */
    suspend fun setDescription(account: String, groupId: String, description: String): ClientResult<MlsGroupCommit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.settings.set{approval}`. */
    suspend fun setApproval(account: String, groupId: String, approval: Boolean): ClientResult<MlsGroupCommit>

    /** The per-device push mode (Q1): local to this device, no commit, no event. */
    suspend fun setPush(account: String, groupId: String, push: MlsGroupPush): ClientResult<MlsGroupPush>

    /** `group.catch_up{skip: true}`: the only form the app sends. */
    suspend fun skipCatchUp(account: String, groupId: String): ClientResult<MlsCatchUpResult>

    /** `group.void` on the head commit at [logSeq]. */
    suspend fun voidCommit(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupCommit>

    /** `group.refresh {}` for all groups of [account] (foreground and group wake). */
    suspend fun refreshAll(account: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.join.cancel` with persisted [operationId] and 30 s deadline. */
    suspend fun cancelJoin(account: String, requestId: String, operationId: String = java.util.UUID.randomUUID().toString()): ClientResult<MlsJoinCancel> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.member.unban`. */
    suspend fun unbanMember(account: String, groupId: String, anchor: String): ClientResult<MlsUnbanResult> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.bans.list` (admin/owner only). */
    suspend fun bans(account: String, groupId: String, cursor: String?, limit: Int = 200): ClientResult<MlsGroupPage<MlsBanEntry>> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.owner.transfer` with persisted [operationId] and 30 s deadline. */
    suspend fun transferOwner(
        account: String,
        groupId: String,
        toAnchor: String,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<MlsOwnerTransferResult> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.dissolve` with persisted [operationId] and 30 s deadline. */
    suspend fun dissolve(account: String, groupId: String, operationId: String = java.util.UUID.randomUUID().toString()): ClientResult<MlsGroupCommit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.avatar.get`. */
    suspend fun avatarGet(account: String, groupId: String): ClientResult<MlsGroupAvatarFile> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.avatar.set` using a finished `attachment.prepare.*` id (`kind: "group"`). */
    suspend fun avatarSet(account: String, groupId: String, prepareId: String): ClientResult<MlsGroupAvatarSet> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.avatar.clear`. */
    suspend fun avatarClear(account: String, groupId: String): ClientResult<MlsGroupAvatarSet> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.message.edit` (author only, sent text posts). */
    suspend fun editPost(account: String, groupId: String, postId: String, text: String, expectedRevision: Long): ClientResult<MlsGroupEdit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.message.react`. */
    suspend fun reactPost(account: String, groupId: String, postId: String, token: String, remove: Boolean = false): ClientResult<MlsGroupReact> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `agent.group.join` (custodian owner only, with [operationId] and 30 s deadline). */
    suspend fun agentJoin(
        account: String,
        agentId: String,
        invite: String,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<MlsAgentGroupResult> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `agent.group.leave` (custodian owner only). */
    suspend fun agentLeave(account: String, agentId: String, groupId: String): ClientResult<MlsAgentGroupResult> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Uploads a group file via `attachment.prepare.begin/chunk/finish` (`kind: "group"`), returning `prepare_id`. */
    suspend fun prepareGroupFile(
        account: String,
        groupId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        width: Int? = null,
        height: Int? = null,
        animated: Boolean? = null,
        thumbnail: MediaThumbnail? = null,
    ): ClientResult<String> = ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Uploads a group file or voice note (`voiceNote = true`, `durationMs`, `waveform`) via `attachment.prepare.*`. */
    suspend fun prepareGroupFile(
        account: String,
        groupId: String,
        fileName: String,
        mime: String,
        bytes: ByteArray,
        width: Int?,
        height: Int?,
        animated: Boolean?,
        thumbnail: MediaThumbnail?,
        durationMs: Long?,
        voiceNote: Boolean,
        waveform: List<Int>?,
    ): ClientResult<String> = prepareGroupFile(account, groupId, fileName, mime, bytes, width, height, animated, thumbnail)

    /** Marks an incoming group voice-note post played monotonically (`group.voice_played`). */
    suspend fun markVoicePlayed(account: String, groupId: String, postId: String): ClientResult<Unit> = ClientResult.Ready(Unit)

    /** Runs or reads local on-device TinyASR speech-to-text on a group voice-note post (`conversation.transcribe_voice`). */
    suspend fun transcribeVoiceNote(
        account: String,
        groupId: String,
        postId: String,
        uiLocale: String = java.util.Locale.getDefault().toLanguageTag(),
        languageHint: String = "auto",
        force: Boolean = false,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<VoiceTranscriptRecord> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Runs or reads local on-device TinyASR speech-to-text on a group voice-note post, passing an optional verified local audio path. */
    suspend fun transcribeVoiceNote(
        account: String,
        groupId: String,
        postId: String,
        uiLocale: String = java.util.Locale.getDefault().toLanguageTag(),
        languageHint: String = "auto",
        force: Boolean = false,
        operationId: String = java.util.UUID.randomUUID().toString(),
        localAudioPath: String? = null,
    ): ClientResult<VoiceTranscriptRecord> =
        transcribeVoiceNote(account, groupId, postId, uiLocale, languageHint, force, operationId)

    /** Archives or unarchives [groupId] (`group.archive`). */
    suspend fun setArchived(account: String, groupId: String, archived: Boolean): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Hides or unhides [groupId] (`group.hide`) while preserving 100% of stored group history. */
    suspend fun setHidden(account: String, groupId: String, hidden: Boolean): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Permanently erases local group history, media cache, and search index (`group.purge`). */
    suspend fun purgeGroup(account: String, groupId: String): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Pins or unpins [groupId] (`group.pin`). */
    suspend fun setPinned(account: String, groupId: String, pinned: Boolean): ClientResult<Unit> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Saves a group post to the account's Personal E2EE Notepad (`conversation.save_to_notepad`). */
    suspend fun savePostToNotepad(
        account: String,
        groupId: String,
        postId: String,
        sourceLabel: String? = null,
        operationId: String = java.util.UUID.randomUUID().toString(),
    ): ClientResult<SavedNoteReceipt> =
        ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** `group.send` with prepared attachment ids (`prepares: [{prepare_id}]`) and optional text/reply/mentions. */
    suspend fun sendWithPrepares(
        account: String,
        groupId: String,
        prepareIds: List<String>,
        text: String? = null,
        replyTo: String? = null,
        mentions: List<String> = emptyList(),
    ): ClientResult<MlsGroupSend> = ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Downloads a group attachment via `attachment.import.*` into local app-private storage and returns its absolute file path. */
    suspend fun importGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String? = null,
        mime: String? = null,
        expectedSize: Long? = null,
    ): ClientResult<String> = ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** Downloads a group attachment or voice note into local app-private storage with integrity & audio header verification. */
    suspend fun importGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
        voiceNote: Boolean,
    ): ClientResult<String> = importGroupAttachment(account, groupId, postId, index, fileName, mime, expectedSize)

    /** Returns the absolute local path of an already-downloaded group attachment if present and valid on disk. */
    fun cachedGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String? = null,
        mime: String? = null,
        expectedSize: Long? = null,
    ): String? = null

    /** Returns the absolute local path of an already-cached group attachment or voice note if present and verified on disk. */
    fun cachedGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        expectedSize: Long?,
        voiceNote: Boolean,
    ): String? = cachedGroupAttachment(account, groupId, postId, index, fileName, mime, expectedSize)

    /** Atomically persists sent group attachment bytes into the local MLS group attachment cache once `postId` is settled. */
    suspend fun cacheSentGroupAttachment(
        account: String,
        groupId: String,
        postId: String,
        index: Int,
        fileName: String?,
        mime: String?,
        bytes: ByteArray,
        voiceNote: Boolean = false,
    ): ClientResult<String> = ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)

    /** The `group.event` topic of [account]. */
    fun events(account: String): Flow<MlsGroupSignal> = emptyFlow()
}

/** For hosts that do not drive MLS groups: every call is the typed unavailable result. */
object UnavailableMlsGroups : MlsGroupRepository {
    private fun <T> unavailable(): ClientResult<T> = ClientResult.Unavailable(ClientFeature.GROUPS, UnavailableReason.UNSUPPORTED_BY_CORE)
    override suspend fun list(account: String, cursor: String?) = unavailable<MlsGroupPage<MlsGroup>>()
    override suspend fun info(account: String, groupId: String) = unavailable<MlsGroup>()
    override suspend fun create(account: String, name: String, approval: Boolean) = unavailable<MlsGroupCreated>()
    override suspend fun createInvite(account: String, groupId: String, maxUses: Int, ttlSecs: Long) = unavailable<MlsGroupInvite>()
    override suspend fun invites(account: String, groupId: String) = unavailable<List<MlsGroupInvite>>()
    override suspend fun revokeInvite(account: String, groupId: String, inviteId: String) = unavailable<Unit>()
    override suspend fun join(account: String, link: String) = unavailable<MlsGroupJoin>()
    override suspend fun pendingJoins(account: String) = unavailable<List<MlsGroupPending>>()
    override suspend fun members(account: String, groupId: String, cursor: String?) = unavailable<MlsGroupPage<MlsGroupMember>>()
    override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) = unavailable<MlsGroupHistory>()
    override suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>) = unavailable<MlsGroupSend>()
    override suspend fun refresh(account: String, groupId: String) = unavailable<Unit>()
    override suspend fun markRead(account: String, groupId: String, logSeq: Long) = unavailable<MlsGroupRead>()
    override suspend fun delete(account: String, groupId: String, postId: String) = unavailable<MlsGroupSend>()
    override suspend fun leave(account: String, groupId: String) = unavailable<Unit>()
    override suspend fun requests(account: String, groupId: String, cursor: String?, limit: Int) = unavailable<MlsGroupPage<MlsJoinRequest>>()
    override suspend fun approveRequest(account: String, groupId: String, requestId: String) = unavailable<MlsGroupCommit>()
    override suspend fun declineRequest(account: String, groupId: String, requestId: String) = unavailable<Unit>()
    override suspend fun setRole(account: String, groupId: String, anchor: String, role: MlsGroupRole) = unavailable<MlsGroupCommit>()
    override suspend fun removeMember(account: String, groupId: String, anchor: String) = unavailable<MlsGroupCommit>()
    override suspend fun banMember(account: String, groupId: String, anchor: String) = unavailable<MlsGroupCommit>()
    override suspend fun setName(account: String, groupId: String, name: String) = unavailable<MlsGroupCommit>()
    override suspend fun setApproval(account: String, groupId: String, approval: Boolean) = unavailable<MlsGroupCommit>()
    override suspend fun setPush(account: String, groupId: String, push: MlsGroupPush) = unavailable<MlsGroupPush>()
    override suspend fun skipCatchUp(account: String, groupId: String) = unavailable<MlsCatchUpResult>()
    override suspend fun voidCommit(account: String, groupId: String, logSeq: Long) = unavailable<MlsGroupCommit>()
}
