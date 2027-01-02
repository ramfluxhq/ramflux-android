// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/*
 * The state the MLS group session publishes. Everything is in memory only: nothing here is written to storage (S1, S4). Types
 * that hold names, ids, texts or links print `<redacted>`.
 */

/** A failed or unavailable call as the screens need it: a typed code, an optional number, or the unavailable result. */
data class MlsFailure(
    val code: String?,
    val detail: Long? = null,
    val retryAfterSecs: Long? = null,
    val unavailable: Boolean = false,
    val retryable: Boolean = false,
) {
    /** True when the refusal means the group is still joining/syncing/catching up rather than a hard error. */
    val isSyncingRefusal: Boolean
        get() = code == "not_ready" || code == "policy_not_ready" || code == "catch_up_running"

    /** True when Core refused the call due to per-account command queue saturation (`account_command_backpressure`). */
    val isBackpressure: Boolean
        get() = code == ACCOUNT_COMMAND_BACKPRESSURE

    override fun toString() = "MlsFailure(code=$code, unavailable=$unavailable, retryable=$retryable)"

    companion object {
        const val ACCOUNT_COMMAND_BACKPRESSURE = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE

        fun of(problem: ClientProblem) = MlsFailure(
            if (problem.isAccountCommandBackpressure) ACCOUNT_COMMAND_BACKPRESSURE else (problem.statusName ?: problem.check),
            problem.detail,
            problem.retryAfterSecs,
            retryable = problem.retryable,
        )
        val UNAVAILABLE = MlsFailure(null, unavailable = true)
    }
}

/** Account-local sanitized PNG path paired with its confirmed [avatarId] for deterministic cache-busting across UI surfaces. */
data class MlsResolvedAvatar(val avatarId: String, val path: String) {
    override fun toString() = "MlsResolvedAvatar(<redacted>)"
}

/**
 * Live per-group unread and activity snapshot maintained in memory by [MlsGroupSession], unifying
 * `group.list`, `group.info`, and confirmed `group.mark_read` / `group.event{read}` outcomes.
 */
data class MlsGroupLiveState(
    val groupId: String,
    val unread: Long,
    val unreadMentions: Long,
    val readLogSeq: Long,
    val lastLogSeq: Long,
    val lastActivityAt: Long?,
    val muted: Boolean?,
    val dissolved: Boolean,
    val revision: Long,
    val archived: Boolean = false,
    val hidden: Boolean = false,
    val pinned: Boolean = false,
    val pinOrder: Long? = null,
    val avatarId: String? = null,
    val avatarPath: String? = null,
) {
    override fun toString() = "MlsGroupLiveState(unread=$unread, unreadMentions=$unreadMentions, rev=$revision)"
}

data class MlsGroupListState(
    val rows: List<MlsGroup> = emptyList(),
    val cursor: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val loaded: Boolean = false,
    val failure: MlsFailure? = null,
    val ticket: Long = 0,
) {
    override fun toString() = "MlsGroupListState(<redacted>)"
}

/** A join request waiting for approval, kept in memory per `(account, request_id)`. The link is never part of it. */
data class MlsPendingJoinRecord(
    val requestId: String,
    val groupId: String?,
    val reason: MlsGroupPendingReason,
    val expiresAt: Long?,
    val attempt: Int,
) {
    override fun toString() = "MlsPendingJoinRecord(<redacted>)"
}

/** The outcome of one join attempt. */
sealed interface MlsJoinOutcome {
    data class Joined(val groupId: String) : MlsJoinOutcome {
        override fun toString() = "Joined(<redacted>)"
    }

    data class Pending(val record: MlsPendingJoinRecord) : MlsJoinOutcome {
        override fun toString() = "Pending(<redacted>)"
    }

    data class Refused(val refusal: MlsGroupJoin.Refused) : MlsJoinOutcome

    data class Failed(val failure: MlsFailure) : MlsJoinOutcome
}

/**
 * The join owner's state. [attempt] counts taps and sheet sessions; [outcome] is the outcome of the current attempt only, so a
 * late result of an older attempt is recorded (a joined group or a pending record is never lost) but never shown as this
 * attempt's outcome. [inFlight] is true while the one call of the account runs, whichever attempt started it.
 */
data class MlsJoinState(
    val attempt: Int = 0,
    val inFlight: Boolean = false,
    val outcome: MlsJoinOutcome? = null,
    val pending: List<MlsPendingJoinRecord> = emptyList(),
)

enum class MlsNameError { REQUIRED, TOO_LONG }

enum class MlsDescriptionError { TOO_LONG, INVALID }

data class MlsCreateState(
    val creating: Boolean = false,
    val nameError: MlsNameError? = null,
    val descriptionError: MlsDescriptionError? = null,
    val failure: MlsFailure? = null,
    val created: MlsGroupCreated? = null,
    val attempt: Int = 0,
) {
    override fun toString() = "MlsCreateState(<redacted>)"
}

data class MlsInfoState(
    val group: MlsGroup? = null,
    val loading: Boolean = false,
    val failure: MlsFailure? = null,
    /** Mirrors a NOT_MEMBER membership for the screens that read it; written with the membership only. */
    val notMember: Boolean = false,
    /** `group.leave` is running; the group is read-only only after it answers `committed` (S6). */
    val leaving: Boolean = false,
    val leaveFailure: MlsFailure? = null,
    val avatarId: String? = null,
    val avatarPath: String? = null,
) {
    override fun toString() = "MlsInfoState(<redacted>)"
}

data class MlsInvitesState(
    val invites: List<MlsGroupInvite> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val creating: Boolean = false,
    /** The invite `group.create` or `group.invite.create` just returned: the only place that knows `usesLeft`. */
    val fresh: MlsGroupInvite? = null,
    val revoking: Set<String> = emptySet(),
    val failure: MlsFailure? = null,
) {
    override fun toString() = "MlsInvitesState(<redacted>)"
}

data class MlsMembersState(
    val rows: List<MlsGroupMember> = emptyList(),
    val cursor: String? = null,
    val loaded: Boolean = false,
    val loading: Boolean = false,
    /** A failed page: the error row with "Try again"; nothing loads again by itself. */
    val failure: MlsFailure? = null,
    /** Pages read while a search loads the remaining ones. */
    val searchPages: Int = 0,
) {
    override fun toString() = "MlsMembersState(<redacted>)"
}

data class MlsBansState(
    val items: List<MlsBanEntry> = emptyList(),
    val loaded: Boolean = false,
) {
    override fun toString() = "MlsBansState(<redacted>)"
}

data class MlsTimelineState(
    val window: MlsTimelineWindow = MlsTimelineWindow(),
    val locals: List<MlsLocalSend> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val loadingOlder: Boolean = false,
    val failure: MlsFailure? = null,
    val readOnly: MlsReadOnly? = null,
    /** Post ids whose delete call is running or queued: they show "Deleting…". */
    val deleting: Set<String> = emptySet(),
    val deleteFailure: MlsFailure? = null,
    /** Post ids with an in-flight or queued edit/reaction mutation. */
    val pendingMutations: Set<String> = emptySet(),
    /** Subtle notice when a queued or in-flight edit/reaction mutation is refused. */
    val mutationNotice: MlsFailure? = null,
    /** The composer is off until this unix-ms time (rate limit with `remaining == 0`). */
    val limitedUntil: Long? = null,
    /** Live or settled voice-note transcription UI states keyed by `postId`. */
    val transcriptStates: Map<String, VoiceTranscriptUiState> = emptyMap(),
) {
    override fun toString() = "MlsTimelineState(<redacted>)"
}

/** Everything the session knows of one group. [timelineOrder] is for the LRU of three kept windows. */
internal data class MlsGroupData(
    val info: MlsInfoState = MlsInfoState(),
    val invites: MlsInvitesState = MlsInvitesState(),
    val members: MlsMembersState = MlsMembersState(),
    val bans: MlsBansState = MlsBansState(),
    val timeline: MlsTimelineState = MlsTimelineState(),
    val aiAnchors: Set<String> = emptySet(),
    val gapRunning: Boolean = false,
    val gapQueued: Boolean = false,
    val lastRefreshAt: Long = 0,
    val lastMarkedRead: Long = 0,
    val markingRead: Boolean = false,
    val markingReadSeq: Long = 0,
    val pendingMarkRead: Long? = null,
    /** Last confirmed read outcome (`group.mark_read` Ready or `group.event{read}`), preserved before `list`/`info` load. */
    val confirmedRead: MlsGroupRead? = null,
    /** Account-local cached avatar PNG path keyed by its exact [MlsResolvedAvatar.avatarId]; invalidated on `avatarId` change. */
    val resolvedAvatar: MlsResolvedAvatar? = null,
    /** Account [MlsAccountData.stateRevision] when this group's unread/read/activity summary last changed. */
    val summaryRevision: Long = 0L,
    val infoRefreshAt: Long = 0,
    val infoRefreshQueued: Boolean = false,
    /** The M3 admin owner of this group: the slot, the requests, the catch-up record and the warning set. */
    val admin: MlsAdminState = MlsAdminState(),
    /** This account's own membership of the group; written only by `withMembership`, never stored as PENDING. */
    val membership: MlsMembership = MlsMembership.UNKNOWN,
    /** Bumped by every membership transition: a call result moves the state only when it is unchanged since the call went out. */
    val membershipVersion: Long = 0,
    /** The `log_seq` of the last applied own membership change: an own change at or below it is a replay and is ignored. */
    val ownLogSeq: Long? = null,
    /** Reads that wait for the info read that settles an UNKNOWN state. */
    val wanted: Set<MlsDeferredRead> = emptySet(),
)

internal data class MlsAccountData(
    val list: MlsGroupListState = MlsGroupListState(),
    val join: MlsJoinState = MlsJoinState(),
    val create: MlsCreateState = MlsCreateState(),
    val groups: Map<String, MlsGroupData> = emptyMap(),
    /** Most recently opened first. */
    val opened: List<String> = emptyList(),
    /** Monotonic revision bumped whenever group read or summary state changes for this account. */
    val stateRevision: Long = 0L,
)

internal data class MlsSessionData(
    val accounts: Map<String, MlsAccountData> = emptyMap(),
    /** An account is purged between `clearAccount` and `admit`: late results are dropped. */
    val purged: Set<String> = emptySet(),
    val epochs: Map<String, Long> = emptyMap(),
)
