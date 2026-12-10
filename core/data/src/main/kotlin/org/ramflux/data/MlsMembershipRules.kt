// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/*
 * The own membership of one `(account, group)`: its states, the inputs that move it, the read gate that decides which calls
 * may go out in each state and the read-only reason a state shows. Pure: no coroutine, no repository, no clock. The session
 * applies every transition inside the update that carries its input, and nothing here is ever persisted.
 */

/**
 * What this process knows about the account's membership of a group. [UNKNOWN] is the start (a fresh process, or a cleared and
 * admitted account). [PENDING] is never stored: it is derived from a pending join request naming the group while the state is
 * not [MEMBER]. [LEFT], [REMOVED], [BANNED] and [NOT_MEMBER] are the exit states.
 */
enum class MlsMembership { UNKNOWN, MEMBER, PENDING, LEFT, REMOVED, BANNED, NOT_MEMBER }

/** A read asked for while the state is [MlsMembership.UNKNOWN]: it waits for the one info read that settles the state. */
enum class MlsDeferredRead { MEMBERS, INVITES }

/** The kinds of call the read gate decides on. */
enum class MlsGroupCall {
    /** `group.info`. */
    INFO,

    /** `group.history`: the newest page, older pages and the gap fill. */
    HISTORY,

    /** `group.refresh`. */
    REFRESH,

    /** `group.mark_read`. */
    MARK_READ,

    /** `group.members`: the first page, later pages, the search pages and the re-read. */
    MEMBERS,

    /** `group.invite.list`. */
    INVITES,

    /** `group.requests.list`, first and later pages (the caller also checks that the requests are for this account). */
    REQUESTS,

    /** `group.send`, its retry and `group.message.delete`. */
    SEND,

    /**
     * Commits (approve, role, remove, ban, settings, void), decline, the push mode, the catch-up skip, invite create and revoke,
     * and leave.
     */
    COMMIT,

    /** `group.join` and `group.list`: account level. */
    ACCOUNT,
}

/** What the read gate says about one call. */
enum class MlsGate {
    ALLOW,

    /** The call waits until the state is settled by an info read. */
    DEFER,
    DENY,
}

/** The inputs that move the own membership. */
enum class MlsMembershipInput {
    /** The `group.join` reply `{state: joined}`. */
    JOIN_REPLY,

    /** The `join_result{state: joined}` event. */
    JOIN_RESULT,

    /** An own `joined` membership change. */
    OWN_JOINED,

    /** A join refusal `already_member` naming the group. */
    ALREADY_MEMBER,

    /** The `group.create` reply. */
    CREATED,

    /** A `group.info` read that answered while the state did not move since it was issued. */
    INFO_READY,

    /** A `group.list` page that lists the group. */
    LISTED,

    /** An own `left` change, or the `group.leave` reply. */
    LEFT,

    /** An own `removed` change. */
    REMOVED,

    /** An own `banned` change. */
    BANNED,

    /** A `not_member` refusal of a call issued while the state did not move since. */
    NOT_MEMBER_REFUSAL,
}

object MlsMembershipRules {
    /** The exit states: the group is read-only and nothing group-scoped is asked for. */
    val EXITS: Set<MlsMembership> = setOf(MlsMembership.LEFT, MlsMembership.REMOVED, MlsMembership.BANNED, MlsMembership.NOT_MEMBER)

    fun isExit(state: MlsMembership) = state in EXITS

    /** The state the gate and the screens see: [stored], or [MlsMembership.PENDING] while a join request names the group. */
    fun effective(stored: MlsMembership, pendingJoin: Boolean): MlsMembership =
        if (stored != MlsMembership.MEMBER && pendingJoin) MlsMembership.PENDING else stored

    /** The read gate: which calls may go out in [state] (the effective state). */
    fun allows(state: MlsMembership, call: MlsGroupCall): MlsGate {
        if (call == MlsGroupCall.ACCOUNT) return MlsGate.ALLOW
        return when (state) {
            MlsMembership.MEMBER -> MlsGate.ALLOW
            MlsMembership.UNKNOWN -> when (call) {
                MlsGroupCall.INFO, MlsGroupCall.HISTORY, MlsGroupCall.REFRESH, MlsGroupCall.MARK_READ, MlsGroupCall.SEND -> MlsGate.ALLOW
                MlsGroupCall.MEMBERS, MlsGroupCall.INVITES -> MlsGate.DEFER
                else -> MlsGate.DENY
            }
            else -> MlsGate.DENY
        }
    }

    /**
     * The state [input] moves [from] to, or null when the input does not apply from there. A non-null result is a transition
     * even when it names the same state (it bumps the version). A join result is positive evidence of a new membership and applies
     * from any state; a list row only promotes [MlsMembership.UNKNOWN], because a list read can be older than a removal.
     */
    fun transition(from: MlsMembership, input: MlsMembershipInput): MlsMembership? = when (input) {
        MlsMembershipInput.JOIN_REPLY, MlsMembershipInput.JOIN_RESULT, MlsMembershipInput.OWN_JOINED,
        MlsMembershipInput.ALREADY_MEMBER, MlsMembershipInput.CREATED,
        -> MlsMembership.MEMBER
        MlsMembershipInput.INFO_READY, MlsMembershipInput.LISTED ->
            MlsMembership.MEMBER.takeIf { from == MlsMembership.UNKNOWN }
        MlsMembershipInput.LEFT ->
            MlsMembership.LEFT.takeIf { from == MlsMembership.MEMBER || from == MlsMembership.UNKNOWN }
        MlsMembershipInput.REMOVED ->
            MlsMembership.REMOVED.takeIf { from == MlsMembership.MEMBER || from == MlsMembership.UNKNOWN || from == MlsMembership.NOT_MEMBER }
        MlsMembershipInput.BANNED -> MlsMembership.BANNED.takeIf {
            from == MlsMembership.MEMBER || from == MlsMembership.UNKNOWN || from == MlsMembership.NOT_MEMBER || from == MlsMembership.REMOVED
        }
        MlsMembershipInput.NOT_MEMBER_REFUSAL ->
            MlsMembership.NOT_MEMBER.takeIf { from == MlsMembership.MEMBER || from == MlsMembership.UNKNOWN }
    }

    /**
     * Own membership changes apply in arrival order, and one whose [logSeq] is not above the last applied own change ([last]) is a
     * replay or a duplicate: it changes nothing. A change without a position applies.
     */
    fun replayed(logSeq: Long?, last: Long?): Boolean = logSeq != null && last != null && logSeq <= last

    /** The read-only reason of [state]; null while the group is not read-only. */
    fun readOnlyOf(state: MlsMembership): MlsReadOnly? = when (state) {
        MlsMembership.LEFT -> MlsReadOnly.LEFT
        MlsMembership.REMOVED -> MlsReadOnly.REMOVED
        MlsMembership.BANNED -> MlsReadOnly.BANNED
        MlsMembership.NOT_MEMBER -> MlsReadOnly.NOT_MEMBER
        else -> null
    }

    /** The own membership change that is an input, if [change] is one. */
    fun inputOf(change: MlsGroupChangeKind): MlsMembershipInput? = when (change) {
        MlsGroupChangeKind.JOINED -> MlsMembershipInput.OWN_JOINED
        MlsGroupChangeKind.LEFT -> MlsMembershipInput.LEFT
        MlsGroupChangeKind.REMOVED -> MlsMembershipInput.REMOVED
        MlsGroupChangeKind.BANNED -> MlsMembershipInput.BANNED
        else -> null
    }
}
