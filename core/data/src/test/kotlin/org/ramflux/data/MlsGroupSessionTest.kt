// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MlsGroupSessionTest {
    private val account = "acct"
    private val group = "g1"

    private class Fake : MlsGroupRepository {
        val calls = mutableMapOf<String, Int>()
        val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 64)
        var joinGate: CompletableDeferred<ClientResult<MlsGroupJoin>>? = null
        var sendGate: CompletableDeferred<ClientResult<MlsGroupSend>>? = null
        var historyGate: CompletableDeferred<ClientResult<MlsGroupHistory>>? = null
        var history: (Long?, Long?) -> ClientResult<MlsGroupHistory> = { _, _ -> ClientResult.Ready(MlsGroupHistory(emptyList(), 0, 0, false)) }
        var running = 0
        var olderGate: CompletableDeferred<ClientResult<MlsGroupHistory>>? = null
        var maxRunning = 0
        /** A history call that cannot be cancelled (a native call already under way): its page arrives after a clear. */
        var historyIgnoresCancel = false
        var membersGate: CompletableDeferred<Unit>? = null
        var memberCursor: String? = null

        private fun hit(name: String) {
            calls[name] = (calls[name] ?: 0) + 1
        }

        fun count(name: String) = calls[name] ?: 0

        /** The groups `group.list` lists: a listed group is a member without an info read. */
        var listRows: List<MlsGroup> = emptyList()
        override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> {
            hit("list")
            return ClientResult.Ready(MlsGroupPage(listRows, null))
        }

        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
            hit("info")
            return ClientResult.Unavailable(ClientFeature.GROUPS)
        }

        override suspend fun create(account: String, name: String, approval: Boolean): ClientResult<MlsGroupCreated> {
            hit("create")
            return ClientResult.Unavailable(ClientFeature.GROUPS)
        }

        override suspend fun createInvite(account: String, groupId: String, maxUses: Int, ttlSecs: Long): ClientResult<MlsGroupInvite> {
            hit("createInvite")
            return ClientResult.Unavailable(ClientFeature.GROUPS)
        }

        override suspend fun invites(account: String, groupId: String): ClientResult<List<MlsGroupInvite>> {
            hit("invites")
            return ClientResult.Ready(emptyList())
        }

        override suspend fun revokeInvite(account: String, groupId: String, inviteId: String): ClientResult<Unit> {
            hit("revoke")
            return ClientResult.Ready(Unit)
        }

        override suspend fun join(account: String, link: String): ClientResult<MlsGroupJoin> {
            hit("join")
            return joinGate?.await() ?: ClientResult.Ready(MlsGroupJoin.Refused(MlsGroupRefusal.INVITE_INVALID))
        }

        var memberRows: List<MlsGroupMember> = emptyList()
        var pendingGate: CompletableDeferred<ClientResult<List<MlsGroupPending>>>? = null
        override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> {
            hit("pending")
            return pendingGate?.await() ?: ClientResult.Ready(emptyList())
        }

        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
            hit("members")
            membersGate?.let { g -> membersGate = null; g.await() }
            return ClientResult.Ready(MlsGroupPage(memberRows, memberCursor))
        }

        override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int): ClientResult<MlsGroupHistory> {
            hit("history")
            running += 1
            maxRunning = maxOf(maxRunning, running)
            try {
                if (beforeLogSeq != null) olderGate?.let { g -> olderGate = null; return g.await() }
                val gate = historyGate
                if (gate != null && historyIgnoresCancel) return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                return gate?.await() ?: history(afterLogSeq, beforeLogSeq)
            } finally {
                running -= 1
            }
        }

        override suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>): ClientResult<MlsGroupSend> {
            hit("send")
            return sendGate?.await() ?: ClientResult.Ready(MlsGroupSend("p-$text", MlsGroupPostState.Sent(1)))
        }

        override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
            hit("refresh")
            return ClientResult.Ready(Unit)
        }

        override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
            hit("markRead")
            return ClientResult.Ready(MlsGroupRead(logSeq, 0, 0))
        }

        override suspend fun delete(account: String, groupId: String, postId: String): ClientResult<MlsGroupSend> {
            hit("delete")
            return ClientResult.Ready(MlsGroupSend(postId, MlsGroupPostState.Deleted))
        }

        override suspend fun leave(account: String, groupId: String): ClientResult<Unit> {
            hit("leave")
            return ClientResult.Ready(Unit)
        }

        override fun events(account: String): Flow<MlsGroupSignal> = events

        // M3: this fake drives no admin call; the admin owner has its own tests in MlsGroupAdminTest.
        override suspend fun requests(account: String, groupId: String, cursor: String?, limit: Int) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun approveRequest(account: String, groupId: String, requestId: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun declineRequest(account: String, groupId: String, requestId: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun setRole(account: String, groupId: String, anchor: String, role: MlsGroupRole) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun removeMember(account: String, groupId: String, anchor: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun banMember(account: String, groupId: String, anchor: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun setName(account: String, groupId: String, name: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun setApproval(account: String, groupId: String, approval: Boolean) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun setPush(account: String, groupId: String, push: MlsGroupPush) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun skipCatchUp(account: String, groupId: String) = ClientResult.Unavailable(ClientFeature.GROUPS)
        override suspend fun voidCommit(account: String, groupId: String, logSeq: Long) = ClientResult.Unavailable(ClientFeature.GROUPS)
    }

    private fun post(logSeq: Long?, id: String = "p$logSeq", anchor: String = "a1", ai: Boolean = false, me: Boolean = false, text: String = "t$logSeq") =
        MlsGroupPost(
            logSeq, id, MlsGroupAuthor(anchor, "Ana", ai, me), 100L + (logSeq ?: 0), MlsGroupPostKind.TEXT, text, null, emptyList(),
            MlsGroupPostState.Sent(logSeq), emptyList(), null, null, null,
        )

    private fun page(vararg rows: MlsGroupPost, more: Boolean = false) = ClientResult.Ready(MlsGroupHistory(rows.toList(), 1, rows.maxOfOrNull { it.logSeq ?: 0 } ?: 0, more))

    private suspend fun MlsGroupSession.timelineNow(): MlsTimelineState = timeline(account, group).first()
    private suspend fun MlsGroupSession.joinNow(): MlsJoinState = join(account).first()

    private fun scope(test: TestScope) = TestScope(UnconfinedTestDispatcher(test.testScheduler))

    @Test fun anOlderAttemptsResultIsRecordedButNotShownAsTheCurrentOutcome() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<ClientResult<MlsGroupJoin>>()
        fake.joinGate = gate
        val s = MlsGroupSession(fake, scope(this))
        s.submitJoin(account, "rfinv-pending-0001")
        assertTrue(s.joinNow().inFlight)
        // The sheet is closed and opened again: a new attempt, the call is still running.
        s.joinSheetChanged(account)
        gate.complete(ClientResult.Ready(MlsGroupJoin.Pending("req1", "g9", MlsGroupPendingReason.AWAITING_ADMIN, 5_000_000L)))
        runCurrent()
        val state = s.joinNow()
        assertFalse(state.inFlight)
        assertNull(state.outcome)
        assertEquals(listOf("req1"), state.pending.map { it.requestId })
    }

    @Test fun noCallFollowsAnyJoinOutcome() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.submitJoin(account, "rfinv-x")
        runCurrent()
        assertEquals(1, fake.count("join"))
        assertTrue(s.joinNow().outcome is MlsJoinOutcome.Refused)
        // Nothing runs again by itself: no timer, no retry.
        testScheduler.advanceTimeBy(600_000)
        runCurrent()
        assertEquals(1, fake.count("join"))
        for (failure in listOf(
            ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "host_unreachable")),
            ClientResult.Unavailable(ClientFeature.GROUPS),
        )) {
            fake.joinGate = CompletableDeferred(failure)
            s.submitJoin(account, "rfinv-x")
            runCurrent()
        }
        assertEquals(3, fake.count("join"))
        testScheduler.advanceTimeBy(600_000)
        runCurrent()
        assertEquals(3, fake.count("join"))
    }

    @Test fun aSecondTapWhileAJoinIsInFlightIsIgnoredAndBadLinksMakeNoCall() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<ClientResult<MlsGroupJoin>>()
        fake.joinGate = gate
        val s = MlsGroupSession(fake, scope(this))
        s.submitJoin(account, "  rfinv-slow  ")
        s.submitJoin(account, "rfinv-slow")
        assertEquals(1, fake.count("join"))
        gate.complete(ClientResult.Ready(MlsGroupJoin.Joined("g1")))
        runCurrent()
        s.submitJoin(account, "x".repeat(MlsJoinLink.MAX + 1))
        s.submitJoin(account, "rfinv has space")
        assertEquals(1, fake.count("join"))
        val outcome = s.joinNow().outcome as MlsJoinOutcome.Refused
        assertTrue(outcome.refusal.local)
        assertEquals(MlsGroupRefusal.LINK_INVALID, outcome.refusal.reason)
        assertEquals("rfinv-a", MlsJoinLink.check(" \trfinv-a\n"))
    }

    @Test fun aCancelledCallerStillHasItsOutcomeRecorded() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<ClientResult<MlsGroupJoin>>()
        fake.joinGate = gate
        val s = MlsGroupSession(fake, scope(this))
        val caller = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { s.submitJoin(account, "rfinv-gone") }
        caller.cancelAndJoin()
        gate.complete(ClientResult.Ready(MlsGroupJoin.Joined("g7")))
        runCurrent()
        assertEquals(MlsJoinOutcome.Joined("g7"), s.joinNow().outcome)
    }

    @Test fun anEventAndAHistoryRowWithTheSameLogSeqAreOneItem() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1), post(2)) }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(2, text = "from the event")))
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(3)))
        runCurrent()
        val posts = s.timelineNow().window.posts
        assertEquals(listOf(1L, 2L, 3L), posts.map { it.logSeq })
        assertEquals("from the event", posts[1].text)
    }

    @Test fun sentAfterAnEventMovesTheItemWithoutDuplicatingIt() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1)) }
        val gate = CompletableDeferred<ClientResult<MlsGroupSend>>()
        fake.sendGate = gate
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        s.send(account, group, "hello", null, emptyList())
        assertEquals(1, s.timelineNow().locals.size)
        // The event with the post arrives before the reply.
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(2, id = "p-hello", me = true, text = "hello")))
        runCurrent()
        gate.complete(ClientResult.Ready(MlsGroupSend("p-hello", MlsGroupPostState.Sent(2))))
        runCurrent()
        val t = s.timelineNow()
        assertEquals(listOf(1L, 2L), t.window.posts.map { it.logSeq })
        assertTrue(t.locals.isEmpty())
        // A queued post whose state event says sent moves to its slot too.
        gate.let { fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p-two", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP)))) }
        s.send(account, group, "two", null, emptyList())
        runCurrent()
        assertEquals(MlsLocalPhase.QUEUED, s.timelineNow().locals.single().phase)
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "p-two", MlsGroupPostState.Sent(3), 3))
        runCurrent()
        val after = s.timelineNow()
        assertTrue(after.locals.isEmpty())
        assertEquals(listOf(1L, 2L, 3L), after.window.posts.map { it.logSeq })
    }

    @Test fun aFailedSendIsKeptAndOnlyAnExplicitRetrySendsAgain() = runTest {
        val fake = Fake()
        fake.sendGate = CompletableDeferred(ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "too_large", detail = 65536)))
        val s = MlsGroupSession(fake, scope(this))
        s.send(account, group, "big", null, emptyList())
        runCurrent()
        val local = s.timelineNow().locals.single()
        assertEquals(MlsLocalPhase.NOT_SENT, local.phase)
        assertEquals(65536L, local.failure?.detail)
        testScheduler.advanceTimeBy(600_000)
        runCurrent()
        assertEquals(1, fake.count("send"))
        fake.sendGate = null
        s.retry(account, group, local.localId)
        runCurrent()
        assertEquals(2, fake.count("send"))
    }

    @Test fun onlyOneGapFillRunsAtATime() = runTest {
        val fake = Fake()
        fake.history = { after, _ -> if (after == null) page(post(1), post(2)) else page(post((after) + 1)) }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.historyGate = gate
        // An event two ahead opens a gap; a second jump while the fill runs only queues one more round.
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(5)))
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(9)))
        runCurrent()
        assertEquals(1, fake.maxRunning)
        gate.complete(page(post(3), post(4), more = false))
        runCurrent()
        assertEquals(1, fake.maxRunning)
    }

    @Test fun theAiFlagStaysTrueAfterAFalseRow() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1, anchor = "bot", ai = true)) }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(2, anchor = "bot", ai = false)))
        runCurrent()
        val posts = s.timelineNow().window.posts
        assertTrue(posts[0].author?.aiFlag == true)
        assertTrue(posts[1].author?.aiFlag == true)
    }

    @Test fun clearAccountDropsLateResultsUntilAdmit() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<ClientResult<MlsGroupJoin>>()
        fake.joinGate = gate
        val s = MlsGroupSession(fake, scope(this))
        s.submitJoin(account, "rfinv-late")
        s.clearAccount(account)
        gate.complete(ClientResult.Ready(MlsGroupJoin.Joined("g1")))
        runCurrent()
        assertEquals(MlsJoinState(), s.joinNow())
        // A new call is refused while purged.
        s.submitJoin(account, "rfinv-new")
        runCurrent()
        assertEquals(1, fake.count("join"))
        s.admit(account)
        fake.joinGate = null
        s.submitJoin(account, "rfinv-new")
        runCurrent()
        assertEquals(2, fake.count("join"))
        // The late result of the first epoch still did not land.
        assertTrue(s.joinNow().outcome is MlsJoinOutcome.Refused)
    }

    @Test fun aGroupThatBecameReadOnlyNeverCallsSend() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1)) }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        val removed = MlsGroupPost(
            2, "", null, 5, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(2),
            listOf(MlsGroupChange(MlsGroupChangeKind.REMOVED, "me", null, false, null, true)), null, null, null,
        )
        fake.events.tryEmit(MlsGroupSignal.Service(group, removed))
        runCurrent()
        assertEquals(MlsReadOnly.REMOVED, s.timelineNow().readOnly)
        s.send(account, group, "hi", null, emptyList())
        s.refreshGroup(account, group)
        runCurrent()
        assertEquals(0, fake.count("send"))
    }

    @Test fun evictingATimelineKeepsItsNotSentPostsAndInFlightResults() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1)) }
        val s = MlsGroupSession(fake, scope(this))
        s.openGroup(account, "a")
        s.openGroup(account, "b")
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "too_large")))
        s.send(account, "a", "kept", null, emptyList())
        val gate = CompletableDeferred<ClientResult<MlsGroupSend>>()
        fake.sendGate = gate
        s.send(account, "b", "in flight", null, emptyList())
        s.openGroup(account, "c")
        s.openGroup(account, "d")
        runCurrent()
        assertEquals(MlsLocalPhase.NOT_SENT, s.timeline(account, "a").first().locals.single().phase)
        gate.complete(ClientResult.Ready(MlsGroupSend("pb", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        runCurrent()
        assertEquals(MlsLocalPhase.QUEUED, s.timeline(account, "b").first().locals.single().phase)
    }

    @Test fun anSdkPendingRowArrivingDuringTheSubmitIsOneItem() = runTest {
        val fake = Fake()
        fake.history = { _, _ -> page(post(1)) }
        val gate = CompletableDeferred<ClientResult<MlsGroupSend>>()
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        fake.sendGate = gate
        s.send(account, group, "hello", null, emptyList())
        val pending = post(null, id = "p-pending", me = true, text = "hello").copy(state = MlsGroupPostState.Queued(MlsGroupQueuedReason.UNKNOWN))
        fake.events.tryEmit(MlsGroupSignal.Post(group, pending))
        runCurrent()
        gate.complete(ClientResult.Ready(MlsGroupSend("p-pending", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        runCurrent()
        assertEquals(1, s.timelineNow().locals.size)
    }

    @Test fun theLimitLockLiftsAtTheResetTimeWithoutSendingAndALockCancelsIt() = runTest {
        val fake = Fake()
        val base = 5_000_000L
        val s = MlsGroupSession(fake, scope(this), { base + testScheduler.currentTime })
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 10_000)))))
        s.send(account, group, "x", null, emptyList())
        runCurrent()
        assertEquals(base + 10_000, s.timelineNow().limitedUntil)
        val local = s.timelineNow().locals.single()
        // Retry while locked keeps the bubble and sends nothing.
        s.retry(account, group, local.localId)
        runCurrent()
        assertEquals(1, fake.count("send"))
        assertEquals(1, s.timelineNow().locals.size)
        testScheduler.advanceTimeBy(10_001)
        runCurrent()
        assertNull(s.timelineNow().limitedUntil)
        assertEquals(1, fake.count("send"))
        // A second lock is cancelled by clearAccount: nothing lands afterwards.
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p2", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 50_000)))))
        s.send(account, group, "y", null, emptyList())
        runCurrent()
        s.clearAccount(account)
        s.admit(account)
        testScheduler.advanceTimeBy(60_000)
        runCurrent()
        assertNull(s.timelineNow().limitedUntil)
        assertEquals(2, fake.count("send"))
    }

    @Test fun membershipRowsCollapseAsTheContractSays() {
        fun joined(seq: Long, vararg names: String) = MlsGroupPost(
            seq, "", null, null, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(seq),
            names.map { MlsGroupChange(MlsGroupChangeKind.JOINED, it, it, false, null, false) }, null, null, null,
        )
        val lines = MlsLines.collapse(listOf(joined(1, "a", "b", "c"), joined(2, "d"), post(3), joined(4, "e")))
        assertEquals(3, lines.size)
        assertEquals(4, (lines[0] as MlsLine.Group).count)
        assertEquals(1, (lines[2] as MlsLine.Group).count)
    }

    // ---- audit round 1 regressions ----

    @Test fun aTrimmedWindowKeepsAnOwnPostThatBecomesSentAndRefreshReloadsTheNewestPage() = runTest {
        val fake = Fake()
        fake.history = { after, before ->
            when {
                before != null -> page(*((before - 50) until before).map { post(it) }.toTypedArray(), more = true)
                after != null -> page()
                else -> page(*(951L..1000L).map { post(it) }.toTypedArray(), more = true)
            }
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        repeat(12) { s.loadOlder(account, group); runCurrent() }
        val t0 = s.timelineNow()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p-mine", MlsGroupPostState.Sent(1001))))
        s.send(account, group, "mine", null, emptyList())
        runCurrent()
        val t1 = s.timelineNow()
        val visible = t1.locals.any { it.text == "mine" } || t1.window.posts.any { it.postId == "p-mine" }
        // Another member's post event also held.
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(1002, id = "other")))
        runCurrent()
        // What the chat's Refresh does when loaded and no problem: only refreshGroup. And reopening.
        testScheduler.advanceTimeBy(6_000)
        s.refreshGroup(account, group)
        s.openGroup(account, group)
        runCurrent()
        val t2 = s.timelineNow()
        assertTrue("own sent post stays visible while trimmed", visible)
        assertFalse(t2.window.trimmedNewest)
        assertTrue(t2.window.posts.any { it.logSeq == 1001L })
    }

    @Test fun refreshAndReopenReloadTheNewestPageOfATrimmedWindow() = runTest {
        val fake = Fake()
        var newest = 1000L
        fake.history = { _, before ->
            when {
                before != null -> page(*((before - 50) until before).map { post(it) }.toTypedArray(), more = true)
                else -> page(*((newest - 49)..newest).map { post(it) }.toTypedArray(), more = true)
            }
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        repeat(12) { s.loadOlder(account, group); runCurrent() }
        assertTrue(s.timelineNow().window.trimmedNewest)
        newest = 1010L
        testScheduler.advanceTimeBy(6_000)
        s.refreshGroup(account, group)
        runCurrent()
        val refreshed = s.timelineNow().window
        assertFalse(refreshed.trimmedNewest)
        assertEquals(1010L, refreshed.newest)
        repeat(12) { s.loadOlder(account, group); runCurrent() }
        assertTrue(s.timelineNow().window.trimmedNewest)
        newest = 1020L
        s.openGroup(account, group)
        runCurrent()
        val reopened = s.timelineNow().window
        assertFalse(reopened.trimmedNewest)
        assertEquals(1020L, reopened.newest)
    }

    @Test fun anOwnPostOfATrimmedWindowThatArrivesByEventRestartsTheWindowThere() = runTest {
        val fake = Fake()
        fake.history = { after, before ->
            when {
                before != null -> page(*((before - 50) until before).map { post(it) }.toTypedArray(), more = true)
                after != null -> page()
                else -> page(*(951L..1000L).map { post(it) }.toTypedArray(), more = true)
            }
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        repeat(12) { s.loadOlder(account, group); runCurrent() }
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p-mine", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "mine", null, emptyList())
        runCurrent()
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(1001, id = "p-mine", me = true)))
        runCurrent()
        val t = s.timelineNow()
        assertTrue(t.window.posts.any { it.postId == "p-mine" })
        assertTrue(t.locals.none { it.postId == "p-mine" })
        assertFalse(t.window.trimmedNewest)
    }

    @Test fun anEvictedGroupHoldsNoWindowAndStillBumpsItsListRow() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        for (g in listOf("g1", "g2", "g3", "g4")) {
            s.openGroup(account, g)
            runCurrent()
        }
        for (i in 1L..700L) {
            fake.events.tryEmit(MlsGroupSignal.Post("g1", post(i)))
            if (i % 50 == 0L) runCurrent()
        }
        runCurrent()
        assertEquals(0, s.timeline(account, "g1").first().window.posts.size)
    }

    @Test fun theLimitTimerSendsNothingAndAClearCancelsIt() = runTest {
        val fake = Fake()
        val base = 5_000_000L
        val s = MlsGroupSession(fake, scope(this), { base + testScheduler.currentTime })
        s.watch(account)
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 10_000)))))
        s.send(account, group, "x", null, emptyList())
        runCurrent()
        assertEquals(1, fake.count("send"))
        s.clearAccount(account)
        s.admit(account)
        testScheduler.advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, fake.count("send"))
        assertNull(s.timelineNow().limitedUntil)
    }

    @Test fun eventsForGroupsThatWereNeverOpenedHoldNoRows() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        runCurrent()
        for (g in listOf("x", "y", "z", "w", "v")) for (i in 1L..700L) fake.events.tryEmit(MlsGroupSignal.Post(g, post(i))).also { if (i % 50 == 0L) runCurrent() }
        runCurrent()
        val total = listOf("x", "y", "z", "w", "v").sumOf { s.timeline(account, it).first().window.posts.size }
        assertTrue("rows of never-opened groups are held: $total", total == 0)
    }

    @Test fun theLimitLockLiftsAtTheLatestResetWhenItMovesLater() = runTest {
        val fake = Fake()
        val base = 5_000_000L
        val s = MlsGroupSession(fake, scope(this), { base + testScheduler.currentTime })
        s.watch(account)
        runCurrent()
        // A queued post first.
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("pq", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "q", null, emptyList())
        runCurrent()
        // Then a send hits the limit with reset T1.
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 10_000)))))
        s.send(account, group, "x", null, emptyList())
        runCurrent()
        // The queued post is refused later by event with a later reset T2.
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "pq", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 30_000)), null))
        runCurrent()
        testScheduler.advanceTimeBy(40_000)
        runCurrent()
        assertNull("lock never lifts", s.timelineNow().limitedUntil)
    }

    @Test fun aPendingJoinRebuildKeepsARecordMadeDuringTheRead() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        val gate = CompletableDeferred<ClientResult<List<MlsGroupPending>>>()
        fake.pendingGate = gate
        s.loadGroups(account)
        runCurrent()
        fake.joinGate = CompletableDeferred(ClientResult.Ready(MlsGroupJoin.Pending("req1", "g9", MlsGroupPendingReason.AWAITING_ADMIN, 9_000_000_000_000L)))
        s.submitJoin(account, "rfinv-admin")
        runCurrent()
        assertEquals(listOf("req1"), s.joinNow().pending.map { it.requestId })
        gate.complete(ClientResult.Ready(emptyList()))
        runCurrent()
        assertEquals(listOf("req1"), s.joinNow().pending.map { it.requestId })
    }

    @Test fun aReopenedSheetSeesJoiningAndASecondJoinIsRefused() = runTest {
        val fake = Fake()
        val gate = CompletableDeferred<ClientResult<MlsGroupJoin>>()
        fake.joinGate = gate
        val s = MlsGroupSession(fake, scope(this))
        s.submitJoin(account, "rfinv-a")
        s.joinSheetChanged(account)
        s.joinSheetChanged(account)
        assertTrue(s.joinNow().inFlight)
        s.submitJoin(account, "rfinv-b")
        s.submitJoin(account, "bad link")
        runCurrent()
        assertEquals(1, fake.count("join"))
        assertNull(s.joinNow().outcome)
        gate.complete(ClientResult.Ready(MlsGroupJoin.Joined("g1")))
        runCurrent()
        assertNull(s.joinNow().outcome)
    }

    @Test fun admitOfOneAccountNeverUndoesTheClearOfAnother() {
        val repo = Fake()
        var lost = 0
        var lostAdmit = 0
        repeat(3000) {
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            val s = MlsGroupSession(repo, scope)
            kotlinx.coroutines.runBlocking {
                s.clearAccount("A")
                val a = launch(kotlinx.coroutines.Dispatchers.Default) { s.clearAccount("B") }
                val b = launch(kotlinx.coroutines.Dispatchers.Default) { s.admit("A") }
                a.join(); b.join()
            }
            val f = MlsGroupSession::class.java.getDeclaredField("data").also { it.isAccessible = true }
            val flow = f.get(s) as kotlinx.coroutines.flow.MutableStateFlow<*>
            val purged = flow.value!!.javaClass.getDeclaredMethod("getPurged").invoke(flow.value) as Set<*>
            if ("B" !in purged) lost += 1 else if ("A" in purged) lostAdmit += 1
        }
        assertEquals(0, lost + lostAdmit)
    }

    @Test fun theAiMarkerSurvivesARejoinWithAiFlagFalseInTheMembers() = runTest {
        val fake = Fake()
        fake.memberRows = listOf(MlsGroupMember("bot", "Scout", MlsGroupRole.MEMBER, true, 1, false))
        fake.listRows = listOf(testGroup(group))
        val s = MlsGroupSession(fake, scope(this))
        s.loadGroups(account)
        s.watch(account)
        s.openGroup(account, group)
        s.loadMembers(account, group)
        runCurrent()
        fun svc(seq: Long, kind: MlsGroupChangeKind) = MlsGroupPost(
            seq, "", null, 5, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(seq),
            listOf(MlsGroupChange(kind, "bot", "Scout", false, null, false)), null, null, null,
        )
        fake.events.tryEmit(MlsGroupSignal.Service(group, svc(1, MlsGroupChangeKind.LEFT)))
        fake.events.tryEmit(MlsGroupSignal.Service(group, svc(2, MlsGroupChangeKind.JOINED)))
        runCurrent()
        val row = s.members(account, group).first().rows.single { it.anchor == "bot" }
        assertTrue(row.aiFlag)
    }

    // ---- reviewer round 2 probes ----
    private fun olderPage(before: Long) = page(*((before - 50) until before).map { post(it) }.toTypedArray(), more = true)
    private fun seqs(w: MlsTimelineWindow) = w.posts.mapNotNull { it.logSeq }
    private fun holes(w: MlsTimelineWindow): Int { val s = seqs(w); return s.zipWithNext().count { (a, b) -> b != a + 1 } }

    private suspend fun kotlinx.coroutines.test.TestScope.trimmed(fake: Fake): MlsGroupSession {
        fake.history = { after, before ->
            when {
                before != null -> olderPage(before)
                after != null -> page()
                else -> page(*(951L..1000L).map { post(it) }.toTypedArray(), more = true)
            }
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        repeat(12) { s.loadOlder(account, group); runCurrent() }
        return s
    }

    @Test fun regressionR2RestartThenStaleOlderPageLeavesAHole() = runTest {
        val fake = Fake()
        val s = trimmed(fake)
        val w0 = s.timelineNow().window
        assertTrue(w0.trimmedNewest)
        val oldest = w0.oldest!!
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.olderGate = gate
        s.loadOlder(account, group)
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p-mine", MlsGroupPostState.Sent(1001))))
        s.send(account, group, "mine", null, emptyList())
        runCurrent()
        gate.complete(olderPage(oldest))
        runCurrent()
        testScheduler.advanceTimeBy(6_000)
        s.refreshGroup(account, group)
        s.openGroup(account, group)
        runCurrent()
        val w = s.timelineNow().window
        assertEquals("rows between the stale older page and the own post are hidden", 0, holes(w))
    }

    @Test fun regressionR2RefreshThenStaleOlderPageLeavesAHole() = runTest {
        val fake = Fake()
        val s = trimmed(fake)
        val oldest = s.timelineNow().window.oldest!!
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.olderGate = gate
        s.loadOlder(account, group)
        runCurrent()
        testScheduler.advanceTimeBy(6_000)
        s.refreshGroup(account, group)
        runCurrent()
        gate.complete(olderPage(oldest))
        runCurrent()
        val w = s.timelineNow().window
        assertEquals(0, holes(w))
    }

    @Test fun regressionR2EvictedGroupRefilledByStaleOlderPage() = runTest {
        val fake = Fake()
        fake.history = { after, before ->
            when {
                before != null -> olderPage(before)
                after != null -> page()
                else -> page(*(951L..1000L).map { post(it) }.toTypedArray(), more = true)
            }
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        repeat(4) { s.loadOlder(account, group); runCurrent() }
        val oldest = s.timelineNow().window.oldest!!
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.olderGate = gate
        s.loadOlder(account, group)
        runCurrent()
        for (g in listOf("g2", "g3", "g4")) { s.openGroup(account, g); runCurrent() }
        gate.complete(olderPage(oldest))
        runCurrent()
        val evicted = s.timelineNow()
        s.openGroup(account, group)
        runCurrent()
        val w = s.timelineNow().window
        assertEquals(0, evicted.window.posts.size)
        assertEquals(0, holes(w))
    }

    @Test fun regressionR2UnopenedGroupKeepsOwnItemsMembershipAndDeleting() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("pq1", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "one", null, emptyList())
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("pq2", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "two", null, emptyList())
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("pq3", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "three", null, emptyList())
        runCurrent()
        for (g in listOf("g2", "g3", "g4")) { s.openGroup(account, g); runCurrent() }
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "pq1", MlsGroupPostState.Failed("too_large"), null))
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(7, id = "pq2", me = true)))
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "pq3", MlsGroupPostState.Sent(8), 8))
        runCurrent()
        val t = s.timelineNow()
        assertTrue(t.locals.any { it.postId == "pq1" && it.phase == MlsLocalPhase.NOT_SENT })
        assertTrue(t.locals.none { it.postId == "pq2" || it.postId == "pq3" })
        val removed = MlsGroupPost(
            9, "", null, 5, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(9),
            listOf(MlsGroupChange(MlsGroupChangeKind.REMOVED, "me", "Me", false, null, true)), null, null, null,
        )
        fake.events.tryEmit(MlsGroupSignal.Service(group, removed))
        runCurrent()
        assertEquals(MlsReadOnly.REMOVED, s.timelineNow().readOnly)
        assertEquals(0, s.timelineNow().window.posts.size)
    }

    @Test fun regressionR2StaleTimerAfterReArmDoesNotClearNewerLock() = runTest {
        val fake = Fake()
        val base = 5_000_000L
        val s = MlsGroupSession(fake, scope(this), { base + testScheduler.currentTime })
        s.watch(account)
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("pq", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP))))
        s.send(account, group, "q", null, emptyList())
        runCurrent()
        fake.sendGate = CompletableDeferred(ClientResult.Ready(MlsGroupSend("p", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 10_000)))))
        s.send(account, group, "x", null, emptyList())
        runCurrent()
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "pq", MlsGroupPostState.RateLimited(MlsGroupQuota(20, 0, false, base + 30_000)), null))
        runCurrent()
        testScheduler.advanceTimeBy(15_000)
        runCurrent()
        val mid = s.timelineNow().limitedUntil
        val sendsMid = fake.count("send")
        testScheduler.advanceTimeBy(20_000)
        runCurrent()
        assertEquals(base + 30_000, mid)
        assertNull(s.timelineNow().limitedUntil)
        assertEquals(2, fake.count("send"))
    }

    @Test fun theNewestVisibleRowOfATrimmedWindowReloadsTheNewestPage() = runTest {
        val fake = Fake()
        val s = trimmed(fake)
        assertTrue(s.timelineNow().window.trimmedNewest)
        val newest = s.timelineNow().window.newest
        // A row above the newest of the window is not "newest on screen": nothing reloads.
        s.markRead(account, group, newest - 10)
        runCurrent()
        assertTrue(s.timelineNow().window.trimmedNewest)
        s.markRead(account, group, newest)
        runCurrent()
        val w = s.timelineNow().window
        assertFalse(w.trimmedNewest)
        assertEquals(1000L, w.newest)
        assertEquals(0, holes(w))
    }

    @Test fun returningToTheForegroundReloadsATrimmedWindow() = runTest {
        val fake = Fake()
        val s = trimmed(fake)
        assertTrue(s.timelineNow().window.trimmedNewest)
        s.onForeground(account, group)
        runCurrent()
        val w = s.timelineNow().window
        assertFalse(w.trimmedNewest)
        assertEquals(1000L, w.newest)
    }

    @Test fun aResyncReloadsATrimmedWindow() = runTest {
        val fake = Fake()
        val s = trimmed(fake)
        fake.events.tryEmit(MlsGroupSignal.Resync)
        runCurrent()
        assertFalse(s.timelineNow().window.trimmedNewest)
    }

    @Test fun aFillPageThatLandsAfterTheWindowWasResetIsDropped() = runTest {
        val fake = Fake()
        fake.history = { after, _ -> if (after != null) page(post(2)) else page(post(1)) }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.historyGate = gate
        s.onForeground(account, group)
        runCurrent()
        fake.historyGate = null
        testScheduler.advanceTimeBy(6_000)
        s.reloadGroup(account, group)
        runCurrent()
        gate.complete(page(post(500)))
        runCurrent()
        assertTrue(seqs(s.timelineNow().window).none { it == 500L })
    }

    @Test fun anAdmitStartedBeforeALaterLockNeverRunsAfterIt() {
        val repo = Fake()
        var wrong = 0
        repeat(2000) {
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            val s = MlsGroupSession(repo, scope)
            kotlinx.coroutines.runBlocking {
                s.clearAccount("A")
                s.admitInOrder("A")
                s.clearAccount("A")
            }
            val f = MlsGroupSession::class.java.getDeclaredField("data").also { it.isAccessible = true }
            val flow = f.get(s) as kotlinx.coroutines.flow.MutableStateFlow<*>
            val purged = flow.value!!.javaClass.getDeclaredMethod("getPurged").invoke(flow.value) as Set<*>
            if ("A" !in purged) wrong += 1
        }
        assertEquals(0, wrong)
    }

    private val GAP_PAGES_MAX = 60L

    // ---- jobs that call again stop when their account is cleared ---------------------------------------------------

    /** Opens [group], then lets an event open a gap; the fill waits on the returned gate for its first page. */
    private fun TestScope.gapFillWaiting(fake: Fake, s: MlsGroupSession): CompletableDeferred<ClientResult<MlsGroupHistory>> {
        // Bounded, so a fill that does not stop fails the count instead of paging forever.
        fake.history = { after, _ -> if (after == null) page(post(1), post(2)) else page(post(after + 1), more = after < GAP_PAGES_MAX) }
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        val gate = CompletableDeferred<ClientResult<MlsGroupHistory>>()
        fake.historyGate = gate
        fake.events.tryEmit(MlsGroupSignal.Post(group, post(500)))
        runCurrent()
        assertEquals("the gap fill waits on its first page", 1, fake.running)
        return gate
    }

    @Test fun aSwitchAwayCancelsARunningGapFill() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        val gate = gapFillWaiting(fake, s)
        val before = fake.count("history")
        s.switched("other")
        assertEquals("the waiting page call was cancelled", 0, fake.running)
        fake.historyGate = null
        gate.complete(page(post(3), more = true))
        runCurrent()
        assertEquals("history calls after the clear", 0, fake.count("history") - before)
    }

    @Test fun aGapFillWhosePageArrivesAfterAClearReadsNoFurtherPage() = runTest {
        val fake = Fake()
        fake.historyIgnoresCancel = true
        val s = MlsGroupSession(fake, scope(this))
        val gate = gapFillWaiting(fake, s)
        val before = fake.count("history")
        s.clearAccount(account)
        fake.historyGate = null
        // The page was already under way: it arrives with more = true, lands nowhere, and the loop stops.
        gate.complete(page(post(3), more = true))
        runCurrent()
        assertEquals("history calls after the clear", 0, fake.count("history") - before)
        assertEquals(0, fake.running)
    }

    @Test fun aClearCancelsTheDelayedInfoReadAndTheMemberSearch() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this), clock = { 0L })
        fake.listRows = listOf(testGroup(group))
        s.loadGroups(account)
        // The info was read at time 0, so the next read waits for the one-second gap.
        s.scheduleInfo(account, 0L, group)
        val infos = fake.count("info")
        fake.memberCursor = "next"
        fake.memberRows = listOf(MlsGroupMember("m1", "Ana", MlsGroupRole.MEMBER, false, 1, false))
        s.loadMembers(account, group)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        fake.membersGate = gate
        s.loadAllMembers(account, group)
        runCurrent()
        val pages = fake.count("members")
        s.switched("other")
        gate.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("no info read after the clear", infos, fake.count("info"))
        assertEquals("no member page after the clear", pages, fake.count("members"))
    }

    // ---- the lock, account and admit triggers -------------------------------------------------------------------

    @Test fun theAppLockClearsEverySeenAccountAndItsReleaseAdmitsOnlyThoseStillHeld() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.loadGroups("a")
        s.groups("b")
        assertEquals(1, fake.count("list"))
        // The refusal named no account: every account this process has seen is cleared.
        s.appLocked(null)
        assertEquals(1L, s.epoch("a").first())
        assertEquals(1L, s.epoch("b").first())
        s.loadGroups("a")
        assertEquals("a purged account makes no call", 1, fake.count("list"))
        // b signs out while the lock is up: the release must not admit it.
        s.clearAccount("b")
        s.appUnlocked()
        assertEquals("the admit moves the epoch once more", 2L, s.epoch("a").first())
        assertEquals(2L, s.epoch("b").first())
        s.loadGroups("a")
        assertEquals(2, fake.count("list"))
        s.loadGroups("b")
        assertEquals(2, fake.count("list"))
    }

    @Test fun theAppLockOfOneAccountLeavesTheOthersAlone() = runTest {
        val s = MlsGroupSession(Fake(), scope(this))
        s.groups("a")
        s.groups("b")
        s.appLocked("a")
        assertEquals(1L, s.epoch("a").first())
        assertEquals(0L, s.epoch("b").first())
        s.appUnlocked()
        assertEquals(2L, s.epoch("a").first())
        // A second release has nothing left to admit.
        s.appUnlocked()
        assertEquals(2L, s.epoch("a").first())
    }

    @Test fun aSwitchClearsEveryOtherAccountAndAnAdmitMovesOnlyAPurgedOne() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.groups("a")
        s.loadGroups("b")
        s.switched("a")
        assertEquals(0L, s.epoch("a").first())
        assertEquals(1L, s.epoch("b").first())
        // Switching to the active account again changes nothing; an admit of an account that is not purged moves nothing.
        s.switched("a")
        s.admit("a")
        assertEquals(0L, s.epoch("a").first())
        assertEquals(1L, s.epoch("b").first())
        // Back to b: a screen of b opened while it was purged sees the epoch move and closes.
        s.admit("b")
        assertEquals(2L, s.epoch("b").first())
        s.loadGroups("b")
        assertEquals(2, fake.count("list"))
    }

    @Test fun aSwitchToNoAccountClearsEveryAccountAndLeavesNothingForTheReleaseToAdmit() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.loadGroups("a")
        s.loadGroups("b")
        assertEquals(2, fake.count("list"))
        // The app lock holds a; then no account is presented any more.
        s.appLocked("a")
        s.switched(null)
        assertTrue("every account is cleared", setOf("a", "b").all { it in s.data.value.purged })
        // The app lock held nothing any more: its release admits no account.
        s.appUnlocked()
        s.loadGroups("a")
        s.loadGroups("b")
        assertEquals("no call for a cleared account", 2, fake.count("list"))
    }

    @Test fun anAppLockedAccountSwitchedAwayFromIsNotAdmittedByTheRelease() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        s.groups("a")
        s.groups("b")
        s.appLocked(null)
        s.switched("b")
        s.appUnlocked()
        s.loadGroups("a")
        assertEquals(0, fake.count("list"))
        s.loadGroups("b")
        assertEquals(1, fake.count("list"))
    }

    @Test fun attachRegistersEveryAccountTrigger() = runTest {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        val stores = AccountScopedStores()
        s.attach(stores)
        s.groups("a")
        // Sign-out and removal purge the account before it closes.
        assertTrue(stores.purgeBeforeClose("a"))
        assertEquals(1L, s.epoch("a").first())
        s.loadGroups("a")
        assertEquals(0, fake.count("list"))
        // An unlock or a switch admits it.
        stores.admit("a")
        runCurrent()
        assertEquals(2L, s.epoch("a").first())
        s.loadGroups("a")
        assertEquals(1, fake.count("list"))
        stores.accountLocked("a")
        assertEquals(3L, s.epoch("a").first())
        stores.admit("a")
        runCurrent()
        stores.switched("b")
        assertEquals(5L, s.epoch("a").first())
        stores.appLocked("b")
        assertEquals(1L, s.epoch("b").first())
        stores.appUnlocked()
        assertEquals(2L, s.epoch("b").first())
    }

    // ---- the app lock's release admits exactly what that lock cleared --------------------------------------------

    private enum class Kind { SWITCH, ACCOUNT_LOCK, SIGN_OUT, REMOVAL, APP_LOCK_NAMED, APP_LOCK_UNNAMED, UNLOCK }

    /** One trigger as the host fires it through [AccountScopedStores]; [account] is null only for the unnamed lock and the unlock. */
    private data class Trigger(val kind: Kind, val account: String? = null) {
        override fun toString() = account?.let { "$kind($it)" } ?: kind.name
    }

    /** What the MLS state of an account must be: shown, cleared by the app lock (the release admits it), or cleared by anything else. */
    private enum class Expected { OPEN, HELD, CLEARED }

    private val walkAccounts = listOf("a", "b")

    /** Fires [t] the way the host does: a switch is `switched` then `admit`, sign-out and removal are `purgeBeforeClose`. */
    private suspend fun TestScope.fire(stores: AccountScopedStores, t: Trigger) {
        val id = t.account.orEmpty()
        when (t.kind) {
            Kind.SWITCH -> {
                stores.switched(id)
                stores.admit(id)
            }
            Kind.ACCOUNT_LOCK -> stores.accountLocked(id)
            Kind.SIGN_OUT, Kind.REMOVAL -> assertTrue(stores.purgeBeforeClose(id))
            Kind.APP_LOCK_NAMED -> stores.appLocked(id)
            Kind.APP_LOCK_UNNAMED -> stores.appLocked(null)
            Kind.UNLOCK -> stores.appUnlocked()
        }
        runCurrent()
    }

    /** The rule: only the app lock holds an account, it never holds one cleared by anything else, and its release admits only what it held. */
    private fun MutableMap<String, Expected>.step(t: Trigger) {
        when (t.kind) {
            Kind.SWITCH -> keys.forEach { this[it] = if (it == t.account) Expected.OPEN else Expected.CLEARED }
            Kind.ACCOUNT_LOCK, Kind.SIGN_OUT, Kind.REMOVAL -> this[t.account.orEmpty()] = Expected.CLEARED
            Kind.APP_LOCK_NAMED -> if (this[t.account] == Expected.OPEN) this[t.account.orEmpty()] = Expected.HELD
            Kind.APP_LOCK_UNNAMED -> keys.forEach { if (this[it] == Expected.OPEN) this[it] = Expected.HELD }
            Kind.UNLOCK -> keys.forEach { if (this[it] == Expected.HELD) this[it] = Expected.OPEN }
        }
    }

    /**
     * Runs [triggers] on a fresh session with both accounts seen, checks the purge mark against the rule after every trigger,
     * and returns the accounts a call is made for afterwards (the ones the session admits).
     */
    private suspend fun TestScope.walk(triggers: List<Trigger>): Set<String> {
        val fake = Fake()
        val s = MlsGroupSession(fake, scope(this))
        val stores = AccountScopedStores()
        s.attach(stores)
        walkAccounts.forEach { s.groups(it) }
        val expected = walkAccounts.associateWith { Expected.OPEN }.toMutableMap()
        for ((index, t) in triggers.withIndex()) {
            fire(stores, t)
            expected.step(t)
            for (name in walkAccounts) {
                assertEquals("$triggers, after step ${index + 1}: purge mark of $name", expected[name] != Expected.OPEN, name in s.data.value.purged)
            }
        }
        val admitted = walkAccounts.filter { name ->
            val before = fake.count("list")
            s.loadGroups(name)
            fake.count("list") > before
        }.toSet()
        assertEquals("$triggers: accounts a call is made for", expected.filterValues { it == Expected.OPEN }.keys, admitted)
        return admitted
    }

    private fun t(kind: Kind, account: String? = null) = Trigger(kind, account)

    @Test fun anAccountClearedByAnythingButTheAppLockIsNeverAdmittedByItsRelease() = runTest {
        val rows = listOf(
            // Two orderings that once failed: a clear first, an app lock that names no account second.
            Triple("switch, then an unnamed lock", listOf(t(Kind.SWITCH, "b"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("b")),
            Triple("sign-out, then an unnamed lock", listOf(t(Kind.SIGN_OUT, "b"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("a")),
            Triple("removal, then an unnamed lock", listOf(t(Kind.REMOVAL, "b"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("a")),
            Triple("account lock, then an unnamed lock", listOf(t(Kind.ACCOUNT_LOCK, "a"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("b")),
            Triple("switch, then a lock naming the account left", listOf(t(Kind.SWITCH, "b"), t(Kind.APP_LOCK_NAMED, "a"), t(Kind.UNLOCK)), setOf("b")),
            Triple("sign-out, then a lock naming that account", listOf(t(Kind.SIGN_OUT, "a"), t(Kind.APP_LOCK_NAMED, "a"), t(Kind.UNLOCK)), setOf("b")),
            Triple("removal, then a lock naming that account", listOf(t(Kind.REMOVAL, "a"), t(Kind.APP_LOCK_NAMED, "a"), t(Kind.UNLOCK)), setOf("b")),
            Triple("account lock, then a lock naming that account", listOf(t(Kind.ACCOUNT_LOCK, "a"), t(Kind.APP_LOCK_NAMED, "a"), t(Kind.UNLOCK)), setOf("b")),
            // The opposite order, covered before: the clear while the lock is up removes the account from what the release admits.
            Triple("unnamed lock, then a switch", listOf(t(Kind.APP_LOCK_UNNAMED), t(Kind.SWITCH, "b"), t(Kind.UNLOCK)), setOf("b")),
            Triple("unnamed lock, then a sign-out", listOf(t(Kind.APP_LOCK_UNNAMED), t(Kind.SIGN_OUT, "a"), t(Kind.UNLOCK)), setOf("b")),
            Triple("unnamed lock, then an account lock", listOf(t(Kind.APP_LOCK_UNNAMED), t(Kind.ACCOUNT_LOCK, "a"), t(Kind.UNLOCK)), setOf("b")),
            // A second lock while the first is up keeps what the first held, and still skips what something else cleared.
            Triple("named lock, then an unnamed lock", listOf(t(Kind.APP_LOCK_NAMED, "a"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("a", "b")),
            Triple(
                "unnamed lock, account lock, unnamed lock again",
                listOf(t(Kind.APP_LOCK_UNNAMED), t(Kind.ACCOUNT_LOCK, "a"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)),
                setOf("b"),
            ),
            Triple("unnamed lock alone", listOf(t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK)), setOf("a", "b")),
            // Only a deliberate switch back admits the account left behind.
            Triple(
                "switch, unnamed lock, unlock, switch back",
                listOf(t(Kind.SWITCH, "b"), t(Kind.APP_LOCK_UNNAMED), t(Kind.UNLOCK), t(Kind.SWITCH, "a")),
                setOf("a"),
            ),
        )
        for ((name, triggers, admitted) in rows) assertEquals(name, admitted, walk(triggers))
    }

    @Test fun everyOrderingOfTheAccountTriggersAdmitsOnlyWhatTheAppLockCleared() = runTest {
        // Every ordering of the seven kinds once each, for each choice of the switch target and of the account the others name.
        fun permutations(rest: List<Kind>): List<List<Kind>> =
            if (rest.isEmpty()) listOf(emptyList()) else rest.flatMap { k -> permutations(rest - k).map { listOf(k) + it } }
        val orderings = permutations(Kind.entries)
        assertEquals(5040, orderings.size)
        var walked = 0
        for (target in walkAccounts) for (named in walkAccounts) for (order in orderings) {
            val triggers = order.map { kind ->
                when (kind) {
                    Kind.SWITCH -> t(kind, target)
                    Kind.APP_LOCK_UNNAMED, Kind.UNLOCK -> t(kind)
                    else -> t(kind, named)
                }
            }
            walk(triggers + t(Kind.UNLOCK))
            walked += 1
        }
        // Every sequence of up to three triggers over both accounts, so repeats and mixed accounts are walked too.
        val alphabet = Kind.entries.flatMap { kind ->
            if (kind == Kind.APP_LOCK_UNNAMED || kind == Kind.UNLOCK) listOf(t(kind)) else walkAccounts.map { t(kind, it) }
        }
        assertEquals(12, alphabet.size)
        var sequences = listOf(emptyList<Trigger>())
        repeat(3) {
            sequences = sequences.flatMap { prefix -> alphabet.map { prefix + it } }
            sequences.forEach { walk(it + t(Kind.UNLOCK)) }
            walked += sequences.size
        }
        assertEquals(4 * 5040 + 12 + 12 * 12 + 12 * 12 * 12, walked)
    }

    // ---- own membership: the read gate, re-entry, refusals as a non-member, the pending action ---------------------------

    /** A repository whose answers the test sets, with gates for the calls a test holds; each method counts its calls. */
    private class Member : MlsGroupRepository by UnavailableMlsGroups {
        val calls = mutableMapOf<String, Int>()
        val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 64)
        var listRows: List<MlsGroup> = emptyList()
        var info: ClientResult<MlsGroup> = ClientResult.Ready(testGroup("g1"))
        var infoGate: CompletableDeferred<ClientResult<MlsGroup>>? = null
        var memberRows = listOf(
            MlsGroupMember("a-me", "Sam", MlsGroupRole.OWNER, false, 1, true),
            MlsGroupMember("a-dana", "Dana", MlsGroupRole.MEMBER, false, 1, false),
        )
        var members: (String?) -> ClientResult<MlsGroupPage<MlsGroupMember>> = { ClientResult.Ready(MlsGroupPage(memberRows, null)) }
        var membersGate: CompletableDeferred<ClientResult<MlsGroupPage<MlsGroupMember>>>? = null
        var invites: ClientResult<List<MlsGroupInvite>> = ClientResult.Ready(listOf(MlsGroupInvite("i1", "rfinv-1", 10, null, null, false)))
        var history: ClientResult<MlsGroupHistory> = ClientResult.Ready(MlsGroupHistory(emptyList(), 1, 0, false))
        var send: ClientResult<MlsGroupSend> = ClientResult.Ready(MlsGroupSend("p-1", MlsGroupPostState.Sent(1)))
        var join: ClientResult<MlsGroupJoin> = ClientResult.Ready(MlsGroupJoin.Joined("g1"))
        var commit: ClientResult<MlsGroupCommit> = ClientResult.Ready(MlsGroupCommit(10))
        var commitGate: CompletableDeferred<ClientResult<MlsGroupCommit>>? = null
        var requestRows = listOf(MlsJoinRequest("rq-1", "a-req", "Ivy", false, 1L, null))

        private fun hit(name: String) {
            calls[name] = (calls[name] ?: 0) + 1
        }

        fun count(name: String) = calls[name] ?: 0
        private suspend fun committed(name: String): ClientResult<MlsGroupCommit> {
            hit(name)
            return commitGate?.let { g -> commitGate = null; g.await() } ?: commit
        }

        override fun events(account: String) = events
        override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> {
            hit("list")
            return ClientResult.Ready(MlsGroupPage(listRows, null))
        }
        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
            hit("info")
            return infoGate?.let { g -> infoGate = null; g.await() } ?: info
        }
        override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> {
            hit("members")
            return membersGate?.let { g -> membersGate = null; g.await() } ?: members(cursor)
        }
        override suspend fun invites(account: String, groupId: String): ClientResult<List<MlsGroupInvite>> {
            hit("invites")
            return invites
        }
        override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int): ClientResult<MlsGroupHistory> {
            hit("history")
            return history
        }
        override suspend fun send(account: String, groupId: String, text: String, replyTo: String?, mentions: List<String>): ClientResult<MlsGroupSend> {
            hit("send")
            return send
        }
        override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
            hit("refresh")
            return ClientResult.Ready(Unit)
        }
        override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
            hit("markRead")
            return ClientResult.Ready(MlsGroupRead(logSeq, 0, 0))
        }
        override suspend fun join(account: String, link: String): ClientResult<MlsGroupJoin> {
            hit("join")
            return join
        }
        override suspend fun pendingJoins(account: String): ClientResult<List<MlsGroupPending>> = ClientResult.Ready(emptyList())
        override suspend fun leave(account: String, groupId: String): ClientResult<Unit> {
            hit("leave")
            return ClientResult.Ready(Unit)
        }
        override suspend fun requests(account: String, groupId: String, cursor: String?, limit: Int): ClientResult<MlsGroupPage<MlsJoinRequest>> {
            hit("requests")
            return ClientResult.Ready(MlsGroupPage(requestRows, null))
        }
        override suspend fun removeMember(account: String, groupId: String, anchor: String) = committed("remove")
        override suspend fun banMember(account: String, groupId: String, anchor: String) = committed("ban")
        override suspend fun setRole(account: String, groupId: String, anchor: String, role: MlsGroupRole) = committed("role")
        override suspend fun approveRequest(account: String, groupId: String, requestId: String) = committed("approve")
        override suspend fun setName(account: String, groupId: String, name: String) = committed("name")
    }

    private fun notMember() = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "not_member"))
    private fun refusedWith(code: String, detail: Long? = null) =
        ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = code, detail = detail))

    private fun own(seq: Long, change: MlsGroupChangeKind) = MlsGroupSignal.Service(group, membershipRow(seq, change, "a-me", me = true))

    private fun MlsGroupSession.groupNow(): MlsGroupData = data.value.accounts[account]?.groups?.get(group) ?: MlsGroupData()

    /** A session whose group is a member (its info read), with the member list loaded and the event watcher running. */
    private fun TestScope.memberSession(fake: Member): MlsGroupSession {
        val s = MlsGroupSession(fake, scope(this), { testScheduler.currentTime })
        s.watch(account)
        s.loadInfo(account, group)
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        return s
    }

    /** Every group-scoped entry of the session is called once; the counters of [fake] must not move. */
    private fun TestScope.callEveryGroupScopedEntry(s: MlsGroupSession) {
        s.loadInfo(account, group)
        s.loadMembers(account, group)
        s.loadMoreMembers(account, group)
        s.loadAllMembers(account, group)
        s.loadInvites(account, group)
        s.loadRequests(account, group)
        s.openGroup(account, group)
        s.loadOlder(account, group)
        s.fillGap(account, group, force = true)
        s.markRead(account, group, 99)
        s.send(account, group, "hi", null, emptyList())
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
    }

    private fun assertNoGroupCall(fake: Member, before: Map<String, Int>) {
        for (name in listOf("info", "members", "invites", "requests", "history", "markRead", "send", "refresh")) {
            assertEquals("$name calls", before[name] ?: 0, fake.count(name))
        }
    }

    /** The member group with the chat open on a window that has older rows, the requests and invites loaded. */
    private fun TestScope.loadedSession(fake: Member): MlsGroupSession {
        fake.history = page(post(5), post(6), more = true)
        val s = memberSession(fake)
        s.openGroup(account, group)
        s.loadInvites(account, group)
        s.loadRequests(account, group)
        runCurrent()
        return s
    }

    @Test fun aRemovedMemberSendsNoGroupScopedCall() = runTest {
        val fake = Member()
        val s = loadedSession(fake)
        // A removal is in flight when the own removal arrives; its late not_admin answer must not re-read the member list.
        val gate = CompletableDeferred<ClientResult<MlsGroupCommit>>()
        fake.commitGate = gate
        s.removeMember(account, group, "a-dana", "x1")
        fake.events.tryEmit(own(20, MlsGroupChangeKind.REMOVED))
        runCurrent()
        assertEquals(MlsMembership.REMOVED, s.membershipNow(account, group))
        val before = fake.calls.toMap()
        gate.complete(refusedWith("not_admin"))
        callEveryGroupScopedEntry(s)
        assertNoGroupCall(fake, before)
    }

    @Test fun aLeftGroupSendsNoGroupScopedCall() = runTest {
        val fake = Member()
        fake.info = ClientResult.Ready(testGroup(group, role = MlsGroupRole.MEMBER))
        val s = loadedSession(fake)
        s.leaveGroup(account, group)
        runCurrent()
        assertEquals(MlsMembership.LEFT, s.membershipNow(account, group))
        assertEquals(MlsReadOnly.LEFT, s.timelineNow().readOnly)
        val before = fake.calls.toMap()
        callEveryGroupScopedEntry(s)
        assertNoGroupCall(fake, before)
    }

    @Test fun aJoinedReplyLiftsTheBlockAndReadsTheGroupAgain() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        val infos = fake.count("info")
        val members = fake.count("members")
        fake.join = ClientResult.Ready(MlsGroupJoin.Joined(group))
        s.submitJoin(account, "rfinv-again")
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertNull(s.timelineNow().readOnly)
        assertEquals("exactly one more info read", infos + 1, fake.count("info"))
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
    }

    @Test fun aJoinResultEventLiftsTheBlock() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        fake.join = ClientResult.Ready(MlsGroupJoin.Pending("req-9", group, MlsGroupPendingReason.AWAITING_ADMIN, null))
        s.submitJoin(account, "rfinv-ask")
        runCurrent()
        val infos = fake.count("info")
        val members = fake.count("members")
        fake.events.tryEmit(MlsGroupSignal.JoinResult(group, "req-9", joined = true, refusal = null))
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertNull(s.timelineNow().readOnly)
        assertEquals(infos + 1, fake.count("info"))
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
    }

    @Test fun anOwnJoinedEventLiftsTheBlock() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        val infos = fake.count("info")
        val members = fake.count("members")
        fake.events.tryEmit(own(13, MlsGroupChangeKind.JOINED))
        runCurrent()
        advanceTimeBy(MlsGroupSession.INFO_MIN_GAP + 1)
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertNull(s.timelineNow().readOnly)
        assertEquals(infos + 1, fake.count("info"))
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
    }

    @Test fun anAlreadyMemberRefusalMarksTheGroupAsMember() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        fake.join = ClientResult.Ready(MlsGroupJoin.Refused(MlsGroupRefusal.ALREADY_MEMBER, groupId = group))
        s.submitJoin(account, "rfinv-mine")
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertNull(s.timelineNow().readOnly)
    }

    @Test fun reEntryResetsTheRosterTheSlotAndThePending() = runTest {
        val fake = Member()
        val s = loadedSession(fake)
        fake.commit = refusedWith("owner_protected")
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        assertEquals("x1", s.groupNow().admin.lastFailure?.actionId)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        fake.join = ClientResult.Ready(MlsGroupJoin.Joined(group))
        fake.membersGate = CompletableDeferred()
        s.submitJoin(account, "rfinv-again")
        runCurrent()
        val g = s.groupNow()
        assertEquals(MlsMembersState(), g.members)
        assertTrue(g.invites.invites.isEmpty())
        assertTrue(g.admin.requests.rows.isEmpty())
        assertNull(g.admin.slot)
        assertNull(g.admin.pending)
        assertNull(g.admin.outcome)
        assertNull(g.admin.lastFailure)
    }

    @Test fun aNotMemberRefusalOnInfoBlocksEveryMemberScopedRead() = runTest {
        val fake = Member()
        fake.info = notMember()
        val s = MlsGroupSession(fake, scope(this), { testScheduler.currentTime })
        s.loadInfo(account, group)
        runCurrent()
        assertEquals(MlsMembership.NOT_MEMBER, s.membershipNow(account, group))
        assertEquals(MlsReadOnly.NOT_MEMBER, s.timelineNow().readOnly)
        assertTrue(s.info(account, group).first().notMember)
        assertNull("the notice replaces the error line", s.info(account, group).first().failure)
        s.loadMembers(account, group)
        s.loadInvites(account, group)
        s.loadAllMembers(account, group)
        s.loadInfo(account, group)
        runCurrent()
        assertEquals(0, fake.count("members"))
        assertEquals(0, fake.count("invites"))
        assertEquals(1, fake.count("info"))
    }

    @Test fun aNotMemberRefusalOnAMemberPageBlocksTheRest() = runTest {
        val fake = Member()
        fake.members = { cursor -> if (cursor == null) ClientResult.Ready(MlsGroupPage(fake.memberRows, "c2")) else notMember() }
        val s = memberSession(fake)
        s.loadMoreMembers(account, group)
        runCurrent()
        assertEquals(MlsMembership.NOT_MEMBER, s.membershipNow(account, group))
        assertNull(s.members(account, group).first().failure)
        s.loadMoreMembers(account, group)
        s.loadAllMembers(account, group)
        s.loadMembers(account, group)
        runCurrent()
        assertEquals("page 1 and the refused page 2 only", 2, fake.count("members"))
    }

    @Test fun aNotMemberRefusalOnASendOrHistoryMovesTheState() = runTest {
        val sender = Member().apply { send = notMember() }
        val s1 = MlsGroupSession(sender, scope(this), { testScheduler.currentTime })
        s1.send(account, group, "hi", null, emptyList())
        runCurrent()
        assertEquals(MlsMembership.NOT_MEMBER, s1.membershipNow(account, group))
        val reader = Member().apply { history = notMember(); info = ClientResult.Unavailable(ClientFeature.GROUPS) }
        val s2 = MlsGroupSession(reader, scope(this), { testScheduler.currentTime })
        s2.openGroup(account, group)
        runCurrent()
        assertEquals(MlsMembership.NOT_MEMBER, s2.membershipNow(account, group))
        assertNull(s2.timelineNow().failure)
    }

    @Test fun aRefusalIssuedBeforeAnOwnJoinedEventIsIgnored() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        val gate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = gate
        s.loadInfo(account, group)
        fake.events.tryEmit(own(5, MlsGroupChangeKind.JOINED))
        runCurrent()
        gate.complete(notMember())
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertNull(s.timelineNow().readOnly)
    }

    @Test fun anInfoReadyIssuedBeforeAnOwnRemovalLandsNothing() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        val gate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = gate
        s.loadInfo(account, group)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        gate.complete(ClientResult.Ready(testGroup(group).copy(name = "Renamed", members = 40)))
        runCurrent()
        assertEquals(MlsMembership.REMOVED, s.membershipNow(account, group))
        assertEquals("Design", s.info(account, group).first().group?.name)
        assertFalse(s.info(account, group).first().loading)
    }

    @Test fun aStaleMemberPageAfterTheRemovalBringsNoRowBack() = runTest {
        val fake = Member()
        val s = MlsGroupSession(fake, scope(this), { testScheduler.currentTime })
        s.watch(account)
        s.loadInfo(account, group)
        runCurrent()
        val gate = CompletableDeferred<ClientResult<MlsGroupPage<MlsGroupMember>>>()
        fake.membersGate = gate
        s.loadMembers(account, group)
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        gate.complete(ClientResult.Ready(MlsGroupPage(fake.memberRows, null)))
        runCurrent()
        assertTrue(s.members(account, group).first().rows.isEmpty())
    }

    @Test fun afterAClearMemberReadsWaitForTheInfoProbe() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.clearAccount(account)
        s.admit(account)
        assertEquals(MlsMembership.UNKNOWN, s.membershipNow(account, group))
        val infos = fake.count("info")
        val members = fake.count("members")
        val gate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = gate
        // The members screen's order: info first, then members.
        s.loadInfo(account, group)
        s.loadMembers(account, group)
        runCurrent()
        assertEquals("one info probe", infos + 1, fake.count("info"))
        assertEquals("no member read before it answers", members, fake.count("members"))
        gate.complete(ClientResult.Ready(testGroup(group)))
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertEquals(members + 1, fake.count("members"))
        assertEquals(infos + 1, fake.count("info"))
    }

    @Test fun afterAClearANotMemberProbeDropsTheDeferredReads() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.clearAccount(account)
        s.admit(account)
        val members = fake.count("members")
        val gate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = gate
        s.loadInfo(account, group)
        s.loadMembers(account, group)
        s.loadInvites(account, group)
        runCurrent()
        gate.complete(notMember())
        runCurrent()
        assertEquals(MlsMembership.NOT_MEMBER, s.membershipNow(account, group))
        assertTrue(s.groupNow().wanted.isEmpty())
        assertEquals(members, fake.count("members"))
        assertEquals(0, fake.count("invites"))
    }

    @Test fun aFailedInfoProbeHandsItsFailureToTheWaitingReads() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.clearAccount(account)
        s.admit(account)
        val members = fake.count("members")
        fake.info = ClientResult.Unavailable(ClientFeature.GROUPS)
        s.loadMembers(account, group)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        val g = s.groupNow()
        assertEquals(MlsMembership.UNKNOWN, g.membership)
        assertTrue("nothing stays queued", g.wanted.isEmpty())
        assertFalse(g.members.loading)
        assertFalse(g.members.loaded)
        assertTrue("the member read shows the probe's failure", g.members.failure != null)
        assertEquals(members, fake.count("members"))
    }

    @Test fun aFailedInfoProbeHandsItsFailureToTheWaitingInviteRead() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.clearAccount(account)
        s.admit(account)
        fake.info = refusedWith("host_unreachable")
        s.loadInvites(account, group)
        runCurrent()
        val g = s.groupNow()
        assertTrue(g.wanted.isEmpty())
        assertFalse(g.invites.loaded)
        assertEquals("host_unreachable", g.invites.failure?.code)
        assertEquals(0, fake.count("invites"))
    }

    @Test fun aRetryAfterAFailedProbeSendsOneInfoReadAndThenTheQueuedReadsOnce() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.clearAccount(account)
        s.admit(account)
        fake.info = ClientResult.Unavailable(ClientFeature.GROUPS)
        s.loadMembers(account, group)
        s.loadInvites(account, group)
        runCurrent()
        val infos = fake.count("info")
        val members = fake.count("members")
        val invites = fake.count("invites")
        fake.info = ClientResult.Ready(testGroup(group))
        val gate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = gate
        // Both screens tap "Try again" while the one new probe is out.
        s.loadMembers(account, group)
        s.loadInvites(account, group)
        runCurrent()
        assertEquals("exactly one new info read", infos + 1, fake.count("info"))
        assertTrue("the retried reads wait again, their failure cleared", s.groupNow().members.failure == null && s.groupNow().invites.failure == null)
        assertEquals(members, fake.count("members"))
        gate.complete(ClientResult.Ready(testGroup(group)))
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        assertEquals(infos + 1, fake.count("info"))
        assertEquals("the queued member read goes out once", members + 1, fake.count("members"))
        assertEquals("the queued invite read goes out once", invites + 1, fake.count("invites"))
        assertTrue(s.groupNow().members.loaded)
    }

    @Test fun anExitStateKeepsATrimmedWindowInMemory() = runTest {
        val fake = Member()
        fake.history = page(*(951L..1000L).map { post(it) }.toTypedArray(), more = true)
        val s = memberSession(fake)
        s.openGroup(account, group)
        runCurrent()
        repeat(12) {
            val oldest = s.timelineNow().window.oldest ?: return@repeat
            fake.history = olderPage(oldest)
            s.loadOlder(account, group)
            runCurrent()
        }
        val before = s.timelineNow().window
        assertTrue(before.trimmedNewest)
        assertEquals(600, before.posts.size)
        fake.events.tryEmit(own(2000, MlsGroupChangeKind.REMOVED))
        runCurrent()
        assertEquals(MlsMembership.REMOVED, s.membershipNow(account, group))
        val history = fake.count("history")
        advanceTimeBy(6_000)
        s.onForeground(account, group)
        runCurrent()
        assertEquals("the window in memory stays on screen", 600, s.timelineNow().window.posts.size)
        s.refreshGroup(account, group)
        runCurrent()
        assertEquals("Refresh and Jump to newest keep it", 600, s.timelineNow().window.posts.size)
        s.markRead(account, group, before.newest)
        runCurrent()
        assertEquals("marking the newest row read keeps it", 600, s.timelineNow().window.posts.size)
        fake.events.tryEmit(MlsGroupSignal.Resync)
        runCurrent()
        val after = s.timelineNow()
        assertEquals("a resync keeps it", 600, after.window.posts.size)
        assertEquals(before.posts, after.window.posts)
        assertTrue(after.loaded)
        assertFalse(after.loading)
        assertEquals("no history read went out", history, fake.count("history"))
    }

    @Test fun aGroupInTheListIsAMemberWithoutAProbe() = runTest {
        val fake = Member()
        fake.listRows = listOf(testGroup(group))
        val s = MlsGroupSession(fake, scope(this), { testScheduler.currentTime })
        s.loadGroups(account)
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s.membershipNow(account, group))
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(1, fake.count("members"))
        assertEquals(0, fake.count("info"))
    }

    @Test fun anOwnRemovalDropsOtherMembersInvitesAndRequests() = runTest {
        val fake = Member()
        fake.history = page(post(5, anchor = "bot", ai = true), post(6))
        val s = memberSession(fake)
        s.openGroup(account, group)
        s.loadInvites(account, group)
        s.loadRequests(account, group)
        runCurrent()
        val before = s.groupNow()
        assertTrue(before.members.rows.size == 2 && before.invites.invites.isNotEmpty() && before.admin.requests.rows.isNotEmpty())
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        val after = s.groupNow()
        assertTrue(after.members.rows.isEmpty())
        assertTrue(after.invites.invites.isEmpty())
        assertTrue(after.admin.requests.rows.isEmpty())
        assertEquals("the history window stays", listOf(5L, 6L, 12L), after.timeline.window.posts.mapNotNull { it.logSeq })
        assertTrue("the AI marker set stays", "bot" in after.aiAnchors)
    }

    @Test fun aNotAdminRefusalReadsTheFirstMemberPageAndInfoOnce() = runTest {
        val fake = Member()
        fake.commit = refusedWith("not_admin")
        val s = memberSession(fake)
        val infos = fake.count("info")
        val members = fake.count("members")
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        advanceTimeBy(MlsGroupSession.INFO_MIN_GAP + 1)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
        assertEquals(infos + 1, fake.count("info"))
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
        assertEquals(infos + 1, fake.count("info"))
    }

    @Test fun aNotOwnerRefusalReadsAgainToo() = runTest {
        val fake = Member()
        fake.commit = refusedWith("not_owner")
        val s = memberSession(fake)
        val infos = fake.count("info")
        val members = fake.count("members")
        s.setRole(account, group, "a-dana", MlsGroupRole.ADMIN, "x1")
        runCurrent()
        advanceTimeBy(MlsGroupSession.INFO_MIN_GAP + 1)
        runCurrent()
        assertEquals(members + 1, fake.count("members"))
        assertEquals(infos + 1, fake.count("info"))
    }

    @Test fun noReReadWhenTheListWasNeverLoaded() = runTest {
        val fake = Member()
        fake.commit = refusedWith("not_admin")
        val s = MlsGroupSession(fake, scope(this), { testScheduler.currentTime })
        s.loadInfo(account, group)
        runCurrent()
        s.setName(account, group, "Another name")
        runCurrent()
        assertEquals(1, fake.count("name"))
        assertEquals(0, fake.count("members"))
    }

    @Test fun aCommitTheSessionRefusesRecordsNotStarted() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.commit = refusedWith("paced", testScheduler.currentTime + 60_000)
        s.setName(account, group, "Another name")
        runCurrent()
        assertTrue(s.groupNow().admin.pacedUntil != null)
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        assertEquals(MlsAdminOutcome("x1", MlsAdminKind.REMOVE, "a-dana", MlsAdminResult.NOT_STARTED), s.groupNow().admin.outcome)
        assertEquals(0, fake.count("remove"))
    }

    @Test fun aRefusalRecordsRefusedForItsActionId() = runTest {
        val fake = Member()
        fake.commit = refusedWith("owner_protected")
        val s = memberSession(fake)
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        val admin = s.groupNow().admin
        assertEquals("x1", admin.lastFailure?.actionId)
        assertEquals("x1", admin.outcome?.actionId)
        assertEquals(MlsAdminResult.REFUSED, admin.outcome?.result)
    }

    @Test fun theEventAtTheReplysLogSeqRecordsApplied() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        assertEquals(10L, s.groupNow().admin.pending?.logSeq)
        assertNull(s.groupNow().admin.outcome)
        fake.events.tryEmit(MlsGroupSignal.Service(group, membershipRow(10, MlsGroupChangeKind.REMOVED, "a-dana")))
        runCurrent()
        assertEquals(MlsAdminOutcome("x1", MlsAdminKind.REMOVE, "a-dana", MlsAdminResult.APPLIED), s.groupNow().admin.outcome)
    }

    @Test fun aCompleteMemberReadShowingTheChangeRecordsApplied() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        assertTrue(s.groupNow().admin.pending != null)
        fake.memberRows = fake.memberRows.filterNot { it.anchor == "a-dana" }
        s.loadMembers(account, group)
        runCurrent()
        assertNull(s.groupNow().admin.pending)
        assertEquals(MlsAdminResult.APPLIED, s.groupNow().admin.outcome?.result)
        assertEquals("x1", s.groupNow().admin.outcome?.actionId)
    }

    @Test fun aPendingActionExpiresAtTheBoundWithoutACall() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.removeMember(account, group, "a-dana", "x1")
        runCurrent()
        // The coalesced info read after the reply goes first; nothing may follow it.
        advanceTimeBy(MlsGroupSession.INFO_MIN_GAP + 1)
        runCurrent()
        assertTrue(s.groupNow().admin.busy)
        val calls = fake.calls.toMap()
        advanceTimeBy(MlsAdminRules.PENDING_BOUND_MS)
        runCurrent()
        val admin = s.groupNow().admin
        assertNull(admin.pending)
        assertFalse(admin.busy)
        assertEquals(MlsAdminOutcome("x1", MlsAdminKind.REMOVE, "a-dana", MlsAdminResult.EXPIRED), admin.outcome)
        assertEquals("no call at the expiry", calls, fake.calls.toMap())
    }

    @Test fun anExpiredApprovalLeavesTheRequests() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.loadRequests(account, group)
        runCurrent()
        s.approveRequest(account, group, "rq-1", "x1")
        runCurrent()
        assertEquals(MlsRequestPhase.ADDING, s.groupNow().admin.requests.rows.single().phase)
        advanceTimeBy(MlsAdminRules.PENDING_BOUND_MS + 1)
        runCurrent()
        assertTrue(s.groupNow().admin.requests.rows.isEmpty())
        assertEquals(MlsAdminResult.EXPIRED, s.groupNow().admin.outcome?.result)
    }

    @Test fun anOwnRemovalDuringAnActionRecordsExited() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        fake.commitGate = CompletableDeferred()
        s.removeMember(account, group, "a-dana", "x1")
        fake.events.tryEmit(own(12, MlsGroupChangeKind.REMOVED))
        runCurrent()
        assertEquals(MlsAdminOutcome("x1", MlsAdminKind.REMOVE, "a-dana", MlsAdminResult.EXITED), s.groupNow().admin.outcome)
        assertFalse(s.groupNow().admin.busy)
    }

    @Test fun mutationRefusedClearsPendingMutationAndSetsNotice() = runTest {
        val fake = Member()
        val s = memberSession(fake)
        s.openGroup(account, group)
        runCurrent()
        s.update(account, s.epochOf(account)) { a ->
            with(s) { a.withGroup(group) { it.copy(timeline = it.timeline.copy(pendingMutations = setOf("p-1"))) } }
        }
        assertTrue("p-1" in s.groupNow().timeline.pendingMutations)
        fake.events.tryEmit(MlsGroupSignal.MutationRefused(group, "p-1", "op-1", "reaction_capacity"))
        runCurrent()
        assertFalse("p-1" in s.groupNow().timeline.pendingMutations)
        assertEquals("reaction_capacity", s.groupNow().timeline.mutationNotice?.code)
        s.mutationNoticeShown(account, group)
        runCurrent()
        assertNull(s.groupNow().timeline.mutationNotice)
    }

    @Test fun unsentHistoryRowsKeepOriginalTimestampAndLocalsAnchorToNewestLogSeq() = runTest {
        val now = 50_000L
        val fake = Fake()
        fake.history = { _, _ ->
            ClientResult.Ready(
                MlsGroupHistory(
                    posts = listOf(
                        post(10L, "p-10", "older").copy(appendedAt = 10_000L),
                        MlsGroupPost(
                            logSeq = null,
                            postId = "p-pending",
                            author = MlsGroupAuthor("a-me", "Me", aiFlag = false, isMe = true),
                            appendedAt = 15_000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "still queued",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Queued(MlsGroupQueuedReason.HOST_UNREACHABLE),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null,
                        ),
                        post(11L, "p-11", "newer").copy(appendedAt = 20_000L),
                    ),
                    floorLogSeq = 1L,
                    lastLogSeq = 11L,
                    more = false,
                )
            )
        }
        fake.sendGate = CompletableDeferred(
            ClientResult.Ready(MlsGroupSend("p-new", MlsGroupPostState.Queued(MlsGroupQueuedReason.HOST_UNREACHABLE)))
        )
        val s = MlsGroupSession(fake, scope(this), clock = { now })
        s.openGroup(account, group)
        runCurrent()
        val pendingFromHistory = s.timeline(account, group).first().locals.single { it.postId == "p-pending" }
        assertEquals(15_000L, pendingFromHistory.createdAt)
        s.send(account, group, "fresh queued", null, emptyList())
        runCurrent()
        val freshLocal = s.timeline(account, group).first().locals.single { it.postId == "p-new" }
        assertEquals(11L, freshLocal.anchorLogSeq)
        assertEquals(50_000L, freshLocal.createdAt)
    }

    @Test fun committedSendAndPostStateRefreshGroupQuotaWhileQueuedAndFailedDoNot() = runTest {
        var now = 10_000L
        fun groupWithQuota(remaining: Long) = testGroup(group).copy(
            quotaPost = MlsGroupQuota(limit = 20L, remaining = remaining, firstDay = true, resetsAt = null)
        )
        val fake = Member()
        fake.info = ClientResult.Ready(groupWithQuota(20L))
        val s = MlsGroupSession(fake, scope(this), clock = { now })
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        assertEquals(20L, s.info(account, group).first().group?.quotaPost?.remaining)
        val infoAfterOpen = fake.count("info")

        // Negative control 1: a queued send does not refresh group.info yet.
        fake.send = ClientResult.Ready(MlsGroupSend("p-queued", MlsGroupPostState.Queued(MlsGroupQueuedReason.CATCHING_UP)))
        s.send(account, group, "queued msg", null, emptyList())
        runCurrent()
        assertEquals(infoAfterOpen, fake.count("info"))
        assertEquals(20L, s.info(account, group).first().group?.quotaPost?.remaining)

        // Negative control 2: a failed send does not trigger an extra group.info read.
        fake.send = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "host_unreachable"))
        s.send(account, group, "failed msg", null, emptyList())
        runCurrent()
        assertEquals(infoAfterOpen, fake.count("info"))

        // Positive control 1: a committed Sent send refreshes group.info and updates remaining quota immediately.
        fake.info = ClientResult.Ready(groupWithQuota(19L))
        fake.send = ClientResult.Ready(MlsGroupSend("p-sent", MlsGroupPostState.Sent(5L)))
        s.send(account, group, "hello", null, emptyList())
        runCurrent()
        assertEquals(infoAfterOpen + 1, fake.count("info"))
        assertEquals(19L, s.info(account, group).first().group?.quotaPost?.remaining)

        // Positive control 2: a queued post completing via PostState(Sent) refreshes group.info after INFO_MIN_GAP.
        now += MlsGroupSession.INFO_MIN_GAP
        fake.info = ClientResult.Ready(groupWithQuota(18L))
        fake.events.tryEmit(MlsGroupSignal.PostState(group, "p-queued", MlsGroupPostState.Sent(6L), 6L))
        runCurrent()
        assertEquals(infoAfterOpen + 2, fake.count("info"))
        assertEquals(18L, s.info(account, group).first().group?.quotaPost?.remaining)
    }

    @Test fun livePostEventsUpdateGroupListLastPostForAttachmentAndTextWithoutOverwritingOnServiceRows() = runTest {
        val fake = Fake()
        fake.listRows = listOf(
            testGroup(group).copy(
                lastActivityAt = 1_797_940_500_000L,
                lastLogSeq = 10L,
                lastPost = MlsGroupLastPost(10L, MlsGroupPostKind.TEXT, null, "Earlier text", 1_797_940_500_000L),
            )
        )
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.loadGroups(account)
        runCurrent()

        val author = MlsGroupAuthor("a1", "Alice", aiFlag = false, isMe = false)
        fake.events.tryEmit(
            MlsGroupSignal.Post(
                group,
                MlsGroupPost(
                    logSeq = 11L,
                    postId = "att-11",
                    author = author,
                    appendedAt = 1_797_940_620_000L,
                    kind = MlsGroupPostKind.ATTACHMENT,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(11L),
                    changes = emptyList(),
                    settingsName = null,
                    settingsApproval = null,
                    by = null,
                ),
            )
        )
        runCurrent()
        val afterAttachment = s.groups(account).first().rows.single()
        assertEquals(1_797_940_620_000L, afterAttachment.lastActivityAt)
        assertEquals(MlsGroupPostKind.ATTACHMENT, afterAttachment.lastPost?.kind)
        assertNull(afterAttachment.lastPost?.snippet)

        // Service row bumps activity time but preserves the last content post preview.
        fake.events.tryEmit(
            MlsGroupSignal.Service(
                group,
                MlsGroupPost(
                    logSeq = 12L,
                    postId = "",
                    author = null,
                    appendedAt = 1_797_940_630_000L,
                    kind = MlsGroupPostKind.SETTINGS,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(12L),
                    changes = emptyList(),
                    settingsName = "Renamed",
                    settingsApproval = null,
                    by = author,
                ),
            )
        )
        runCurrent()
        val afterService = s.groups(account).first().rows.single()
        assertEquals(MlsGroupPostKind.ATTACHMENT, afterService.lastPost?.kind)

        // Subsequent text post replaces preview cleanly.
        fake.events.tryEmit(
            MlsGroupSignal.Post(
                group,
                MlsGroupPost(
                    logSeq = 13L,
                    postId = "txt-13",
                    author = author,
                    appendedAt = 1_797_940_640_000L,
                    kind = MlsGroupPostKind.TEXT,
                    text = "Latest text",
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(13L),
                    changes = emptyList(),
                    settingsName = null,
                    settingsApproval = null,
                    by = null,
                ),
            )
        )
        runCurrent()
        val afterText = s.groups(account).first().rows.single()
        assertEquals(MlsGroupPostKind.TEXT, afterText.lastPost?.kind)
        assertEquals("Latest text", afterText.lastPost?.snippet)
    }

    @Test fun openGroupRunsInfoBeforeSlowOrFailingRefreshSoMembersLoadImmediately() = runTest {
        val callOrder = mutableListOf<String>()
        val hungRefresh = CompletableDeferred<ClientResult<Unit>>()
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            var refreshResult: suspend () -> ClientResult<Unit> = { hungRefresh.await() }

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int,
            ): ClientResult<MlsGroupHistory> {
                callOrder += "history"
                return ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 0L, false))
            }

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> {
                callOrder += "info"
                return ClientResult.Ready(testGroup(groupId))
            }

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
                callOrder += "refresh"
                return refreshResult()
            }

            override suspend fun members(
                account: String,
                groupId: String,
                cursor: String?,
            ): ClientResult<MlsGroupPage<MlsGroupMember>> {
                callOrder += "members"
                return ClientResult.Ready(
                    MlsGroupPage(
                        listOf(
                            MlsGroupMember("a-me", "Me", MlsGroupRole.OWNER, false, 1L, true),
                            MlsGroupMember("a-bob", "Bob", MlsGroupRole.MEMBER, false, 1L, false),
                        ),
                        null,
                    ),
                )
            }
        }

        // Positive 1: openGroup launches group.info before awaiting a hung group.refresh, so loadMembers resolves immediately.
        val s1 = MlsGroupSession(repo, scope(this))
        assertEquals(MlsMembership.UNKNOWN, s1.membershipNow(account, group))
        s1.openGroup(account, group)
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s1.membershipNow(account, group))
        assertEquals(testGroup(group).name, s1.info(account, group).first().group?.name)
        assertTrue(
            "group.info must be issued before group.refresh: $callOrder",
            callOrder.indexOf("info") in 0 until callOrder.indexOf("refresh"),
        )
        s1.loadMembers(account, group)
        runCurrent()
        assertEquals(listOf("a-me", "a-bob"), s1.members(account, group).first().rows.map { it.anchor })
        hungRefresh.complete(ClientResult.Ready(Unit))
        runCurrent()

        // Positive 2: group.refresh failing with account_command_backpressure still lets info + members succeed cleanly.
        callOrder.clear()
        repo.refreshResult = {
            ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    15,
                    ClientOutcome.NONE,
                    statusName = ThrottledRepositoryTransport.ACCOUNT_COMMAND_BACKPRESSURE,
                    check = ThrottledRepositoryTransport.ACCOUNT_COMMAND_BACKPRESSURE,
                ),
            )
        }
        val s2 = MlsGroupSession(repo, scope(this))
        s2.openGroup(account, group)
        s2.loadMembers(account, group)
        runCurrent()
        assertEquals(MlsMembership.MEMBER, s2.membershipNow(account, group))
        assertEquals(listOf("a-me", "a-bob"), s2.members(account, group).first().rows.map { it.anchor })
    }

    @Test fun markReadFailureRollsBackWithoutFakeZeroingAndCoalescesInFlightHigherLogSeq() = runTest {
        val backpressure = ClientProblem(
            ClientFailureKind.FAILED,
            15,
            ClientOutcome.NONE,
            statusName = "RateLimited",
            check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE,
        )
        var failFirst = true
        val calls = mutableListOf<Long>()
        val inFlightGate = CompletableDeferred<ClientResult<MlsGroupRead>>()
        var blockNext = false
        val unreadGroup = testGroup(group).copy(lastLogSeq = 10L, unread = 2L, unreadMentions = 1L, readLogSeq = 8L)
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun list(account: String, cursor: String?) = ClientResult.Ready(MlsGroupPage(listOf(unreadGroup), null))
            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(unreadGroup)
            override suspend fun pendingJoins(account: String) = ClientResult.Ready(emptyList<MlsGroupPending>())
            override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                calls += logSeq
                if (failFirst) {
                    failFirst = false
                    return ClientResult.Failed(backpressure)
                }
                if (blockNext) {
                    blockNext = false
                    return inFlightGate.await()
                }
                return ClientResult.Ready(MlsGroupRead(logSeq, unread = if (logSeq >= 10L) 0L else 1L, unreadMentions = 0L))
            }
        }
        val s = MlsGroupSession(repo, scope(this))
        s.loadGroups(account)
        s.loadInfo(account, group)
        runCurrent()
        assertEquals(2L, s.groups(account).first().rows.single().unread)
        assertEquals(2L, s.liveStates(account).first().getValue(group).unread)

        // Negative control: first markRead fails with account_command_backpressure -> unread stays 2 (zero fake clear)
        // and markingRead/lastMarkedRead roll back cleanly so retry succeeds.
        s.markRead(account, group, 10L)
        runCurrent()
        assertEquals(listOf(10L), calls)
        assertEquals(2L, s.groups(account).first().rows.single().unread)
        assertEquals(1L, s.groups(account).first().rows.single().unreadMentions)
        assertEquals(2L, s.info(account, group).first().group?.unread)
        assertEquals(2L, s.liveStates(account).first().getValue(group).unread)

        // Positive control 1: in-flight markRead(9) coalesces concurrent markRead(10) and drains follow-up markRead(10).
        blockNext = true
        s.markRead(account, group, 9L)
        runCurrent()
        s.markRead(account, group, 10L)
        runCurrent()
        assertEquals(listOf(10L, 9L), calls)
        inFlightGate.complete(ClientResult.Ready(MlsGroupRead(9L, unread = 1L, unreadMentions = 0L)))
        runCurrent()
        assertEquals(listOf(10L, 9L, 10L), calls)
        assertEquals(0L, s.groups(account).first().rows.single().unread)
        assertEquals(0L, s.groups(account).first().rows.single().unreadMentions)
        assertEquals(0L, s.info(account, group).first().group?.unread)
        assertEquals(0L, s.liveStates(account).first().getValue(group).unread)
        assertEquals(10L, s.liveStates(account).first().getValue(group).readLogSeq)

        // Duplicate markRead(10) after confirmation is a no-op.
        s.markRead(account, group, 10L)
        runCurrent()
        assertEquals(listOf(10L, 9L, 10L), calls)
    }

    @Test fun sendAttachmentAndRefreshGroupPullHostUnthrottledBeforeHydratingOpenTimeline() = runTest {
        val meAuthor = MlsGroupAuthor("a-me", "Sam", aiFlag = false, isMe = true)
        val peerAuthor = MlsGroupAuthor("a-peer", "Dana", aiFlag = false, isMe = false)
        // Crucial ordering oracle: sendWithPrepares commits onto remote host (`hostNewestSeq`), while local SQLite
        // (`localSyncedSeq`) only sees the new `log_seq` AFTER `repository.refresh` completes!
        var hostNewestSeq = 1L
        var localSyncedSeq = 1L
        var hostPreview: MlsGroupLastPost? = MlsGroupLastPost(1L, MlsGroupPostKind.TEXT, meAuthor, "hello", 1_000L)
        var failSend = false
        val postSendTrace = mutableListOf<String>()
        var recordTrace = false
        val voicePost = MlsGroupPost(
            logSeq = 2L,
            postId = "post-vn-2",
            author = meAuthor,
            appendedAt = 2_000L,
            kind = MlsGroupPostKind.ATTACHMENT,
            text = null,
            replyTo = null,
            mentions = emptyList(),
            state = MlsGroupPostState.Sent(2L),
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            attachments = listOf(
                MlsGroupAttachment(
                    attachmentId = "obj-vn-2",
                    name = "voice.m4a",
                    mime = "audio/mp4",
                    size = 4_096L,
                    expired = false,
                    durationMs = 2_400L,
                    durationText = "0:03",
                    voiceNote = true,
                    voicePlayed = true,
                    waveform = List(64) { 42 }
                )
            )
        )
        val peerVoicePost = MlsGroupPost(
            logSeq = 3L,
            postId = "post-vn-3",
            author = peerAuthor,
            appendedAt = 3_000L,
            kind = MlsGroupPostKind.ATTACHMENT,
            text = null,
            replyTo = null,
            mentions = emptyList(),
            state = MlsGroupPostState.Sent(3L),
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            attachments = listOf(
                MlsGroupAttachment(
                    attachmentId = "obj-vn-3",
                    name = "peer.ogg",
                    mime = "audio/ogg",
                    size = 3_072L,
                    expired = false,
                    durationMs = 950L,
                    durationText = "0:01",
                    voiceNote = true,
                    voicePlayed = false,
                    waveform = List(64) { 30 }
                )
            )
        )
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override fun events(account: String) = MutableSharedFlow<MlsGroupSignal>()

            override suspend fun list(account: String, cursor: String?) = ClientResult.Ready(
                MlsGroupPage(
                    listOf(testGroup(group).copy(lastLogSeq = localSyncedSeq, lastPost = hostPreview)),
                    null
                )
            )

            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(
                testGroup(group).copy(lastLogSeq = localSyncedSeq, lastPost = hostPreview)
            )

            override suspend fun pendingJoins(account: String) = ClientResult.Ready(emptyList<MlsGroupPending>())

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> {
                if (recordTrace) postSendTrace += "history"
                // Local storage only knows rows up to `localSyncedSeq` (updated exclusively by `refresh`).
                val all = buildList {
                    add(post(1, id = "p1", me = true))
                    if (localSyncedSeq >= 2L) add(voicePost)
                    if (localSyncedSeq >= 3L) add(peerVoicePost)
                }
                val filtered = when {
                    afterLogSeq != null -> all.filter { (it.logSeq ?: 0L) > afterLogSeq }
                    beforeLogSeq != null -> all.filter { (it.logSeq ?: 0L) < beforeLogSeq }
                    else -> all
                }
                return ClientResult.Ready(MlsGroupHistory(filtered, 1L, localSyncedSeq, false))
            }

            override suspend fun prepareGroupFile(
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
                waveform: List<Int>?
            ): ClientResult<String> = ClientResult.Ready("prep-vn-2")

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> {
                if (failSend) {
                    return ClientResult.Failed(
                        ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "file_too_large")
                    )
                }
                if (recordTrace) postSendTrace += "send"
                // Remote host commits log_seq 2, but `localSyncedSeq` remains 1 until `refresh` runs!
                hostNewestSeq = 2L
                hostPreview = MlsGroupLastPost(
                    logSeq = 2L,
                    kind = MlsGroupPostKind.ATTACHMENT,
                    author = meAuthor,
                    snippet = null,
                    appendedAt = 2_000L,
                    voiceNote = true,
                    durationMs = 2_400L,
                    durationText = "0:03"
                )
                return ClientResult.Ready(MlsGroupSend("post-vn-2", MlsGroupPostState.Sent(null)))
            }

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
                if (recordTrace) postSendTrace += "refresh"
                localSyncedSeq = hostNewestSeq
                return ClientResult.Ready(Unit)
            }
        }

        val s = MlsGroupSession(repo, scope(this), { 10_000L + testScheduler.currentTime })
        s.loadGroups(account)
        s.openGroup(account, group)
        runCurrent()
        assertEquals(1L, s.timelineNow().window.newest)
        assertFalse(s.groups(account).first().rows.single().lastPost?.voiceNote == true)

        // Advance only 400 ms (< 5,000 ms REFRESH_MIN_GAP) to prove unthrottled host refresh right after openGroup!
        advanceTimeBy(400L)

        // Negative control 1: failed sendAttachment neither refreshes host nor mutates timeline/preview.
        failSend = true
        recordTrace = true
        val failed = s.sendAttachment(
            account = account,
            groupId = group,
            fileName = "voice.m4a",
            mime = "audio/mp4",
            bytes = byteArrayOf(1, 2, 3),
            durationMs = 2_400L,
            voiceNote = true,
            waveform = List(64) { 42 }
        )
        runCurrent()
        assertTrue(failed is ClientResult.Failed)
        assertTrue(postSendTrace.isEmpty())
        assertEquals(1L, s.timelineNow().window.newest)

        // Positive control A: successful sendAttachment within REFRESH_MIN_GAP forces `refresh` BEFORE `history` reads,
        // hydrating `post-vn-2` into the open untrimmed window in-place and updating the group list preview.
        failSend = false
        postSendTrace.clear()
        val ready = s.sendAttachment(
            account = account,
            groupId = group,
            fileName = "voice.m4a",
            mime = "audio/mp4",
            bytes = byteArrayOf(1, 2, 3),
            durationMs = 2_400L,
            voiceNote = true,
            waveform = List(64) { 42 }
        )
        runCurrent()
        val refreshIdx = postSendTrace.indexOf("refresh")
        val firstHistoryIdx = postSendTrace.indexOf("history")
        assertTrue("refresh must execute after sendWithPrepares, trace=$postSendTrace", refreshIdx > 0)
        assertTrue("history read must run strictly AFTER refresh pulls committed log_seq, trace=$postSendTrace", firstHistoryIdx > refreshIdx)
        assertTrue(ready is ClientResult.Ready)
        assertEquals("live open timeline must advance in-place without leaving group", 2L, s.timelineNow().window.newest)
        assertTrue(s.timelineNow().window.posts.any { it.postId == "post-vn-2" && it.attachments.single().voiceNote })

        advanceTimeBy(1_100L)
        runCurrent()
        val updatedRow = s.groups(account).first().rows.single()
        assertTrue(updatedRow.lastPost?.voiceNote == true)
        assertEquals("0:03", updatedRow.lastPost?.durationText)

        // Negative control 2 -> Positive control B: remote host commits `log_seq = 3` only 300 ms later (< REFRESH_MIN_GAP).
        // Before `refreshGroup`, local timeline stays at 2L; calling `refreshGroup` forces `refresh` first and hydrates 3L!
        advanceTimeBy(300L)
        hostNewestSeq = 3L
        hostPreview = MlsGroupLastPost(
            logSeq = 3L,
            kind = MlsGroupPostKind.ATTACHMENT,
            author = peerAuthor,
            snippet = null,
            appendedAt = 3_000L,
            voiceNote = true,
            durationMs = 950L,
            durationText = "0:01"
        )
        assertEquals("before refreshGroup, unpulled remote log_seq 3 must not appear", 2L, s.timelineNow().window.newest)

        postSendTrace.clear()
        s.refreshGroup(account, group)
        runCurrent()
        assertTrue(
            "refreshGroup within REFRESH_MIN_GAP must run refresh strictly before history, trace=$postSendTrace",
            postSendTrace.indexOf("refresh") in 0 until postSendTrace.indexOf("history")
        )
        assertEquals("refreshGroup must hydrate log_seq 3 in-place", 3L, s.timelineNow().window.newest)
        assertTrue(s.timelineNow().window.posts.any { it.postId == "post-vn-3" })
    }

    @Test fun refreshGroupPullsNewestLoadedAndGapFillWhenWindowIsUntrimmed() = runTest {
        val fake = Fake()
        var includeSecond = false
        fake.history = { after, _ ->
            val all = buildList {
                add(post(1, id = "p1"))
                if (includeSecond) add(post(2, id = "p2"))
            }
            val rows = if (after != null) all.filter { (it.logSeq ?: 0L) > after } else all
            page(*rows.toTypedArray())
        }
        val s = MlsGroupSession(fake, scope(this))
        s.watch(account)
        s.openGroup(account, group)
        runCurrent()
        assertFalse(s.timelineNow().window.trimmedNewest)
        assertEquals(1L, s.timelineNow().window.newest)

        includeSecond = true
        s.refreshGroup(account, group)
        runCurrent()
        assertEquals("untrimmed refreshGroup must immediately ingest new post(2)", 2L, s.timelineNow().window.newest)
    }

    @Test fun asyncPostStateSentForQueuedAttachmentHydratesOpenTimelineInPlace() = runTest {
        val ownAuthor = MlsGroupAuthor("a-me", "Me", aiFlag = false, isMe = true)
        var hostCommitted296 = false
        var hostCommitted297 = false
        var localSynced296 = false
        var localSynced297 = false
        var exposeQueued297BeforeCommit = false
        val callTrace = mutableListOf<String>()
        val signalBus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)

        fun voiceAttachmentPost(seq: Long?, postId: String, durMs: Long, durText: String) = MlsGroupPost(
            logSeq = seq,
            postId = postId,
            author = ownAuthor,
            appendedAt = (seq ?: 297L) * 1_000L,
            kind = MlsGroupPostKind.ATTACHMENT,
            text = null,
            replyTo = null,
            mentions = emptyList(),
            state = if (seq != null) {
                MlsGroupPostState.Sent(seq)
            } else {
                MlsGroupPostState.Queued(MlsGroupQueuedReason.UNKNOWN)
            },
            changes = emptyList(),
            settingsName = null,
            settingsApproval = null,
            by = null,
            attachments = listOf(
                MlsGroupAttachment(
                    attachmentId = "obj-$postId",
                    name = "voice.m4a",
                    mime = "audio/mp4",
                    size = 4_096L,
                    expired = false,
                    durationMs = durMs,
                    durationText = durText,
                    voiceNote = true,
                    voicePlayed = true,
                    waveform = List(64) { 38 }
                )
            )
        )

        var nextQueuedPostId = "p-296"
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override fun events(account: String) = signalBus

            private fun currentGroupRow(): MlsGroup {
                val last = when {
                    localSynced297 -> MlsGroupLastPost(
                        297L,
                        MlsGroupPostKind.ATTACHMENT,
                        ownAuthor,
                        null,
                        297_000L,
                        voiceNote = true,
                        durationMs = 1_500L,
                        durationText = "0:02"
                    )
                    localSynced296 -> MlsGroupLastPost(
                        296L,
                        MlsGroupPostKind.ATTACHMENT,
                        ownAuthor,
                        null,
                        296_000L,
                        voiceNote = true,
                        durationMs = 3_000L,
                        durationText = "0:03"
                    )
                    else -> null
                }
                val seq = when {
                    localSynced297 -> 297L
                    localSynced296 -> 296L
                    else -> 295L
                }
                return testGroup(group).copy(lastLogSeq = seq, readLogSeq = seq, lastPost = last)
            }

            override suspend fun list(account: String, cursor: String?) =
                ClientResult.Ready(MlsGroupPage(listOf(currentGroupRow()), null))

            override suspend fun info(account: String, groupId: String) = ClientResult.Ready(currentGroupRow())

            override suspend fun pendingJoins(account: String) = ClientResult.Ready(emptyList<MlsGroupPending>())

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> {
                callTrace += "history"
                val committed = buildList {
                    add(post(295, id = "p-295"))
                    if (localSynced296) add(voiceAttachmentPost(296L, "p-296", 3_000L, "0:03"))
                    if (localSynced297) {
                        add(voiceAttachmentPost(297L, "p-297", 1_500L, "0:02"))
                    } else if (exposeQueued297BeforeCommit) {
                        add(voiceAttachmentPost(null, "p-297", 1_500L, "0:02"))
                    }
                }
                val filtered = committed.filter { row ->
                    val seq = row.logSeq
                    if (seq == null) {
                        afterLogSeq == null && beforeLogSeq == null
                    } else {
                        (afterLogSeq == null || seq > afterLogSeq) && (beforeLogSeq == null || seq < beforeLogSeq)
                    }
                }
                val lastSeq = when {
                    localSynced297 -> 297L
                    localSynced296 -> 296L
                    else -> 295L
                }
                return ClientResult.Ready(MlsGroupHistory(filtered, 295L, lastSeq, false))
            }

            override suspend fun prepareGroupFile(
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
                waveform: List<Int>?
            ): ClientResult<String> = ClientResult.Ready("prep-$nextQueuedPostId")

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> = ClientResult.Ready(
                MlsGroupSend(nextQueuedPostId, MlsGroupPostState.Queued(MlsGroupQueuedReason.UNKNOWN))
            )

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> {
                callTrace += "refresh"
                if (hostCommitted296) localSynced296 = true
                if (hostCommitted297) localSynced297 = true
                return ClientResult.Ready(Unit)
            }
        }

        val s = MlsGroupSession(repo, scope(this), { 20_000L + testScheduler.currentTime })
        s.watch(account)
        s.loadGroups(account)
        s.openGroup(account, group)
        runCurrent()
        assertEquals(295L, s.timelineNow().window.newest)

        // Case A: sendAttachment returns Queued (`logSeq = null`, not yet in history).
        advanceTimeBy(300L)
        val queuedSend = s.sendAttachment(
            account = account,
            groupId = group,
            fileName = "voice.m4a",
            mime = "audio/mp4",
            bytes = byteArrayOf(9, 8, 7),
            durationMs = 3_000L,
            voiceNote = true,
            waveform = List(64) { 38 }
        )
        runCurrent()
        assertTrue(queuedSend is ClientResult.Ready)
        // Negative control: before Core commits `log_seq = 296`, open timeline stays at 295L.
        assertEquals(295L, s.timelineNow().window.newest)
        assertFalse(s.timelineNow().window.contains("p-296"))

        // 1.2s later (< REFRESH_MIN_GAP), Core commits `log_seq = 296` and emits `PostState(Sent(296))`.
        advanceTimeBy(1_200L)
        hostCommitted296 = true
        callTrace.clear()
        signalBus.tryEmit(
            MlsGroupSignal.PostState(
                groupId = group,
                postId = "p-296",
                logSeq = 296L,
                state = MlsGroupPostState.Sent(296L)
            )
        )
        runCurrent()
        assertTrue(
            "async PostState(Sent) must run unthrottled refresh before history, trace=$callTrace",
            callTrace.indexOf("refresh") in 0 until callTrace.indexOf("history")
        )
        assertEquals("open timeline must hydrate log_seq 296 in-place without leaving screen", 296L, s.timelineNow().window.newest)
        val hydrated296 = s.timelineNow().window.posts.single { it.postId == "p-296" }
        assertEquals(MlsGroupPostKind.ATTACHMENT, hydrated296.kind)
        assertTrue(hydrated296.attachments.single().voiceNote)

        // Case B: history initially exposes queued `logSeq = null` row (creating `post:p-297` in `locals`),
        // then `PostState(Sent(297))` arrives within REFRESH_MIN_GAP — must hydrate the real ATTACHMENT voice bubble!
        advanceTimeBy(500L)
        nextQueuedPostId = "p-297"
        exposeQueued297BeforeCommit = true
        s.sendAttachment(
            account = account,
            groupId = group,
            fileName = "voice2.m4a",
            mime = "audio/mp4",
            bytes = byteArrayOf(4, 5, 6),
            durationMs = 1_500L,
            voiceNote = true,
            waveform = List(64) { 50 }
        )
        runCurrent()
        assertTrue(s.timelineNow().locals.any { it.localId == "post:p-297" })

        advanceTimeBy(800L)
        hostCommitted297 = true
        callTrace.clear()
        signalBus.tryEmit(
            MlsGroupSignal.PostState(
                groupId = group,
                postId = "p-297",
                logSeq = 297L,
                state = MlsGroupPostState.Sent(297L)
            )
        )
        runCurrent()
        assertEquals(297L, s.timelineNow().window.newest)
        val hydrated297 = s.timelineNow().window.posts.single { it.postId == "p-297" }
        assertEquals("must replace synthetic local stub with real ATTACHMENT voice post", MlsGroupPostKind.ATTACHMENT, hydrated297.kind)
        assertEquals("0:02", hydrated297.attachments.single().durationText)
    }

    @Test fun cachedInfoSummaryMembersAndBansSurviveRefreshAndClearOnAccountPurge() = runTest {
        val fake = object : MlsGroupRepository by UnavailableMlsGroups {
            var infoGate: CompletableDeferred<ClientResult<MlsGroup>>? = null
            var membersGate: CompletableDeferred<ClientResult<MlsGroupPage<MlsGroupMember>>>? = null
            var banRows = listOf(MlsBanEntry("anchor-banned", "Mallory", aiFlag = false, bannedAt = 1_700_000_000L, by = null))
            override suspend fun list(account: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroup>> =
                ClientResult.Ready(MlsGroupPage(listOf(testGroup(group).copy(name = "Cached Design", members = 9)), null))

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
                infoGate?.await() ?: ClientResult.Ready(testGroup(groupId).copy(name = "Fresh Design", members = 10))

            override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> =
                membersGate?.await() ?: ClientResult.Ready(
                    MlsGroupPage(listOf(MlsGroupMember("a-owner", "Owner", MlsGroupRole.OWNER, false, 1, isMe = true)), null)
                )

            override suspend fun bans(account: String, groupId: String, cursor: String?, limit: Int): ClientResult<MlsGroupPage<MlsBanEntry>> =
                ClientResult.Ready(MlsGroupPage(banRows, null))

            override suspend fun unbanMember(account: String, groupId: String, anchor: String): ClientResult<MlsUnbanResult> =
                ClientResult.Ready(MlsUnbanResult(applied = true, logSeq = 42L))
        }
        val s = MlsGroupSession(fake, scope(this))

        // 1. loadGroups seeds infoSnapshot & info() immediately BEFORE slow loadInfo returns.
        s.loadGroups(account)
        runCurrent()
        assertEquals("Cached Design", s.infoSnapshot(account, group).group?.name)
        assertEquals("Cached Design", s.info(account, group).first().group?.name)
        val infoGate = CompletableDeferred<ClientResult<MlsGroup>>()
        fake.infoGate = infoGate
        s.loadInfo(account, group)
        runCurrent()
        assertEquals("cached summary must stay visible while loadInfo is in flight", "Cached Design", s.info(account, group).first().group?.name)
        infoGate.complete(ClientResult.Ready(testGroup(group).copy(name = "Fresh Design", members = 10)))
        runCurrent()
        assertEquals("Fresh Design", s.info(account, group).first().group?.name)

        // 2. loadMembers preserves cached member rows during subsequent refresh instead of wiping to empty/skeleton.
        s.loadMembers(account, group)
        runCurrent()
        assertEquals(listOf("a-owner"), s.membersSnapshot(account, group).rows.map { it.anchor })
        val membersGate = CompletableDeferred<ClientResult<MlsGroupPage<MlsGroupMember>>>()
        fake.membersGate = membersGate
        s.loadMembers(account, group)
        runCurrent()
        assertTrue(s.membersSnapshot(account, group).loaded)
        assertEquals(listOf("a-owner"), s.membersSnapshot(account, group).rows.map { it.anchor })
        membersGate.complete(
            ClientResult.Ready(
                MlsGroupPage(
                    listOf(
                        MlsGroupMember("a-owner", "Owner", MlsGroupRole.OWNER, false, 1, isMe = true),
                        MlsGroupMember("a-member", "Bob", MlsGroupRole.MEMBER, false, 1, isMe = false)
                    ),
                    null
                )
            )
        )
        runCurrent()
        assertEquals(listOf("a-owner", "a-member"), s.membersSnapshot(account, group).rows.map { it.anchor })

        // 3. loadBans caches page 1 in bansSnapshot and unbanMember updates cached snapshot.
        assertTrue(s.loadBans(account, group) is ClientResult.Ready)
        assertTrue(s.bansSnapshot(account, group).loaded)
        assertEquals(listOf("anchor-banned"), s.bansSnapshot(account, group).items.map { it.anchor })
        assertTrue(s.unbanMember(account, group, "anchor-banned") is ClientResult.Ready)
        assertTrue(s.bansSnapshot(account, group).items.isEmpty())

        // 4. Negative control: clearAccount wipes all cached info, members, and bans.
        s.clearAccount(account)
        assertNull(s.infoSnapshot(account, group).group)
        assertFalse(s.membersSnapshot(account, group).loaded)
        assertFalse(s.bansSnapshot(account, group).loaded)
    }
}

/** A group row of [id]: an owner of an approval group unless told otherwise. */
internal fun testGroup(id: String, role: MlsGroupRole = MlsGroupRole.OWNER, approval: Boolean = true) = MlsGroup(
    id, "Design", 5, 0, approval, role, null, false, MlsGroupPush.MENTIONS_REPLIES, MlsGroupCatchUp.IDLE, 0, 0, false, null, null, null,
    1, 1, 0, 0, 0, null,
)
