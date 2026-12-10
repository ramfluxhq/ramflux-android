// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MlsMembershipRulesTest {
    private val y = MlsGate.ALLOW
    private val n = MlsGate.DENY
    private val d = MlsGate.DEFER

    @Test fun theReadGateTableIsExactlyTheContract() {
        // Columns: MEMBER, UNKNOWN, PENDING, LEFT, REMOVED, BANNED, NOT_MEMBER. Written out by hand, not derived from the code.
        val states = listOf(
            MlsMembership.MEMBER, MlsMembership.UNKNOWN, MlsMembership.PENDING, MlsMembership.LEFT, MlsMembership.REMOVED,
            MlsMembership.BANNED, MlsMembership.NOT_MEMBER,
        )
        val table = mapOf(
            MlsGroupCall.INFO to listOf(y, y, n, n, n, n, n),
            MlsGroupCall.HISTORY to listOf(y, y, n, n, n, n, n),
            MlsGroupCall.REFRESH to listOf(y, y, n, n, n, n, n),
            MlsGroupCall.MARK_READ to listOf(y, y, n, n, n, n, n),
            MlsGroupCall.MEMBERS to listOf(y, d, n, n, n, n, n),
            MlsGroupCall.INVITES to listOf(y, d, n, n, n, n, n),
            MlsGroupCall.REQUESTS to listOf(y, n, n, n, n, n, n),
            MlsGroupCall.SEND to listOf(y, y, n, n, n, n, n),
            MlsGroupCall.COMMIT to listOf(y, n, n, n, n, n, n),
            MlsGroupCall.ACCOUNT to listOf(y, y, y, y, y, y, y),
        )
        assertEquals(MlsGroupCall.entries.toSet(), table.keys)
        for ((call, row) in table) {
            states.forEachIndexed { i, state -> assertEquals("$call in $state", row[i], MlsMembershipRules.allows(state, call)) }
        }
        // PENDING is derived: a join request naming a group that is not a member, never over MEMBER.
        assertEquals(MlsMembership.PENDING, MlsMembershipRules.effective(MlsMembership.UNKNOWN, pendingJoin = true))
        assertEquals(MlsMembership.PENDING, MlsMembershipRules.effective(MlsMembership.REMOVED, pendingJoin = true))
        assertEquals(MlsMembership.MEMBER, MlsMembershipRules.effective(MlsMembership.MEMBER, pendingJoin = true))
        assertEquals(MlsMembership.UNKNOWN, MlsMembershipRules.effective(MlsMembership.UNKNOWN, pendingJoin = false))
    }

    @Test fun everyInputMovesTheStateAsTheTableSays() {
        val stored = listOf(
            MlsMembership.UNKNOWN, MlsMembership.MEMBER, MlsMembership.LEFT, MlsMembership.REMOVED, MlsMembership.BANNED,
            MlsMembership.NOT_MEMBER,
        )
        val all = stored.toSet()
        val exits = setOf(MlsMembership.LEFT, MlsMembership.REMOVED, MlsMembership.BANNED, MlsMembership.NOT_MEMBER)
        // Input to (the origins it applies from, the state it gives).
        val expected = mapOf(
            MlsMembershipInput.JOIN_REPLY to (all to MlsMembership.MEMBER),
            MlsMembershipInput.JOIN_RESULT to (all to MlsMembership.MEMBER),
            MlsMembershipInput.OWN_JOINED to (all to MlsMembership.MEMBER),
            MlsMembershipInput.ALREADY_MEMBER to (all to MlsMembership.MEMBER),
            MlsMembershipInput.CREATED to (all to MlsMembership.MEMBER),
            MlsMembershipInput.INFO_READY to (setOf(MlsMembership.UNKNOWN) to MlsMembership.MEMBER),
            MlsMembershipInput.LISTED to (setOf(MlsMembership.UNKNOWN) to MlsMembership.MEMBER),
            MlsMembershipInput.LEFT to (setOf(MlsMembership.MEMBER, MlsMembership.UNKNOWN) to MlsMembership.LEFT),
            MlsMembershipInput.REMOVED to (setOf(MlsMembership.MEMBER, MlsMembership.UNKNOWN, MlsMembership.NOT_MEMBER) to MlsMembership.REMOVED),
            MlsMembershipInput.BANNED to
                (setOf(MlsMembership.MEMBER, MlsMembership.UNKNOWN, MlsMembership.NOT_MEMBER, MlsMembership.REMOVED) to MlsMembership.BANNED),
            MlsMembershipInput.NOT_MEMBER_REFUSAL to (setOf(MlsMembership.MEMBER, MlsMembership.UNKNOWN) to MlsMembership.NOT_MEMBER),
        )
        assertEquals(MlsMembershipInput.entries.toSet(), expected.keys)
        for ((input, rule) in expected) {
            val (from, to) = rule
            for (state in stored) {
                val got = MlsMembershipRules.transition(state, input)
                if (state in from) assertEquals("$input from $state", to, got) else assertNull("$input from $state", got)
            }
        }
        // A list row never ends an exit state: a list read can be older than the removal.
        for (state in exits) assertNull("a list row from $state", MlsMembershipRules.transition(state, MlsMembershipInput.LISTED))
    }

    @Test fun anOwnChangeAtOrBelowTheLastOwnLogSeqIsIgnored() = kotlinx.coroutines.test.runTest {
        assertEquals(true, MlsMembershipRules.replayed(11, 12))
        assertEquals(true, MlsMembershipRules.replayed(12, 12))
        assertEquals(false, MlsMembershipRules.replayed(13, 12))
        assertEquals(false, MlsMembershipRules.replayed(null, 12))
        assertEquals(false, MlsMembershipRules.replayed(5, null))
        val fake = MembershipFake()
        val s = MlsGroupSession(fake, kotlinx.coroutines.test.TestScope(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)))
        s.watch("acct")
        fun own(seq: Long, change: MlsGroupChangeKind) = MlsGroupSignal.Service("g1", membershipRow(seq, change, "a-me", me = true))
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        assertEquals(MlsMembership.REMOVED, s.membershipNow("acct", "g1"))
        // A replayed change from before the removal cannot bring the group back.
        fake.events.tryEmit(own(11, MlsGroupChangeKind.JOINED))
        assertEquals(MlsMembership.REMOVED, s.membershipNow("acct", "g1"))
        fake.events.tryEmit(own(12, MlsGroupChangeKind.JOINED))
        assertEquals(MlsMembership.REMOVED, s.membershipNow("acct", "g1"))
        fake.events.tryEmit(own(13, MlsGroupChangeKind.JOINED))
        assertEquals(MlsMembership.MEMBER, s.membershipNow("acct", "g1"))
    }

    @Test fun readOnlyIsDerivedFromMembershipOnly() {
        val expected = mapOf(
            MlsMembership.UNKNOWN to null,
            MlsMembership.MEMBER to null,
            MlsMembership.PENDING to null,
            MlsMembership.LEFT to MlsReadOnly.LEFT,
            MlsMembership.REMOVED to MlsReadOnly.REMOVED,
            MlsMembership.BANNED to MlsReadOnly.BANNED,
            MlsMembership.NOT_MEMBER to MlsReadOnly.NOT_MEMBER,
        )
        assertEquals(MlsMembership.entries.toSet(), expected.keys)
        expected.forEach { (state, reason) -> assertEquals("$state", reason, MlsMembershipRules.readOnlyOf(state)) }
    }
}

/** A repository whose group reads answer at once and whose events the test emits; everything else is unavailable. */
internal class MembershipFake : MlsGroupRepository by UnavailableMlsGroups {
    val events = kotlinx.coroutines.flow.MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 64)
    override fun events(account: String) = events
}

internal fun membershipRow(seq: Long, change: MlsGroupChangeKind, anchor: String, me: Boolean = false) = MlsGroupPost(
    seq, "p$seq", null, 100, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(seq),
    listOf(MlsGroupChange(change, anchor, "M $anchor", false, null, me)), null, null, null,
)

/** The stored membership of [group] (tests only). */
internal fun MlsGroupSession.membershipNow(account: String, group: String): MlsMembership =
    data.value.accounts[account]?.groups?.get(group)?.membership ?: MlsMembership.UNKNOWN
