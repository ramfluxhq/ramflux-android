// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class AppLockReaderTest {
    private fun rows(vararg states: String) = buildJsonObject {
        put("account_details", buildJsonArray {
            states.forEachIndexed { i, s -> add(buildJsonObject { put("id", "acc$i"); put("display_name", "A$i"); put("state", s) }) }
        })
        put("active_account_id", JsonNull)
    }
    private fun lock(enabled: Boolean, state: String, reason: String = "authenticated") = buildJsonObject {
        put("enabled", enabled); put("timeout_ms", 0); put("state", state); put("reason", reason)
        put("remaining_ms", JsonNull); put("presence_available", false); put("generation", 1)
    }

    private suspend fun read(list: JsonObject, state: JsonObject?): AppLockReading {
        val abi = FakeAbi().apply {
            bodyFor = { if (it == "account.list") list else state }
            completionBody = state ?: buildJsonObject {}
        }
        val client = (CoreClient.open(abi, "/test/app-lock-reader", "a".repeat(64)) as CoreResult.Success).value
        try { return AppLockReader(SdkRepositoryTransport { client }).read() } finally { client.close() }
    }

    /** Records what the presented-account hook tells the stores. */
    private fun recordingStores(heard: MutableList<String?>) = AccountScopedStores().apply {
        onActivity(object : AccountActivityListener {
            override suspend fun appLocked(account: String?) = Unit
            override suspend fun appUnlocked() = Unit
            override suspend fun accountLocked(account: String) = Unit
            override suspend fun switched(active: String?) { heard += active }
        })
    }

    @Test fun aReadThatShowsAnotherAccountMovesThePresentedOneThroughTheSwitchHook() = runTest(timeout = 5.seconds) {
        val heard = mutableListOf<String?>()
        val presented = PresentedAccount(recordingStores(heard))
        presented.switchTo("acc0")
        // acc0 merely closed (its lock is off) and acc1 is open: the read shows acc1, and the stores hear it like a switch.
        val abi = FakeAbi().apply {
            val list = rows("locked", "unlocked")
            val state = lock(false, "unlocked")
            bodyFor = { if (it == "account.list") list else state }
            completionBody = state
        }
        val client = (CoreClient.open(abi, "/test/app-lock-reader", "a".repeat(64)) as CoreResult.Success).value
        try {
            val reader = AppLockReader(SdkRepositoryTransport { client }, presented)
            assertEquals(AppLockPhase.OPEN, reader.read().phase)
            assertEquals("acc1", presented.id)
            assertEquals(listOf<String?>("acc0", "acc1"), heard)
            // A read that keeps the same account tells nobody.
            reader.read()
            assertEquals(listOf<String?>("acc0", "acc1"), heard)
        } finally { client.close() }
    }

    @Test fun aReadOvertakenByASwitchDoesNotMoveThePresentedAccountBack() = runTest(timeout = 5.seconds) {
        val heard = mutableListOf<String?>()
        val presented = PresentedAccount(recordingStores(heard))
        presented.switchTo("a")
        // A read that started from "a" ends after the user switched to "b": its answer is stale and changes nothing.
        presented.switchTo("b")
        presented.show("a", read = "a")
        assertEquals("b", presented.id)
        // A read from the current value applies; no account shown is a move too; the same value is not.
        presented.show(null, read = "b")
        presented.show(null, read = null)
        assertNull(presented.id)
        // A switch tells the stores even when the account is already presented, so every other account is cleared.
        presented.switchTo("c")
        presented.switchTo("c")
        assertEquals(listOf("a", "b", null, "c", "c"), heard)
    }

    /** The SDK keeps one deadline per account, so each lifecycle state goes to every unlocked account; a locked one gets none. */
    @Test fun lifecycleGoesToEveryUnlockedAccountAndAnswersForTheShownOne() = runTest(timeout = 5.seconds) {
        for (state in listOf(APP_LOCK_BACKGROUND, APP_LOCK_DEVICE_LOCKED, APP_LOCK_FOREGROUND)) {
            val list = rows("unlocked", "unlocked", "locked")
            val abi = FakeAbi().apply {
                bodyFor = { if (it == "account.list") list else lock(true, "unlocked") }
                completionBody = lock(true, "unlocked")
            }
            val client = (CoreClient.open(abi, "/test/app-lock-lifecycle", "a".repeat(64)) as CoreResult.Success).value
            try {
                assertEquals(AppLockState.UNLOCKED, AppLockReader(SdkRepositoryTransport { client }).lifecycle(state))
                val sent = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "account.app_lock.lifecycle" }
                assertEquals(listOf("acc0", "acc1"), sent.map { it["account_id"]?.jsonPrimitive?.content })
                assertTrue(sent.all { it["body"]?.jsonObject?.get("state")?.jsonPrimitive?.content == state })
            } finally { client.close() }
        }
    }

    @Test fun lockedRowWithTheLockOffIsNotCovered() = runTest(timeout = 5.seconds) {
        val reading = read(rows("locked"), lock(false, "unlocked"))
        assertEquals(AppLockPhase.OPEN, reading.phase)
        assertFalse(reading.foreground)
    }

    @Test fun theOnlyLockedRowWithTheLockOnShowsItsOwnLockPage() = runTest(timeout = 5.seconds) {
        val reading = read(rows("locked"), lock(true, "locked", "cold_start"))
        assertEquals(AppLockPhase.LOCKED, reading.phase)
        assertEquals("acc0", reading.account)
        assertTrue(reading.page)
    }

    @Test fun unreadableStateOfALockedRowFailsClosed() = runTest(timeout = 5.seconds) {
        // The only account's lock cannot be read: its lock page asks for its code rather than opening anything.
        val reading = read(rows("locked"), buildJsonObject { put("state", "bogus") })
        assertEquals(AppLockPhase.LOCKED, reading.phase)
        assertTrue(reading.page)
    }

    @Test fun restorePendingRowCoversOnlyWhenItsLockIsOn() = runTest(timeout = 5.seconds) {
        // The pending row never settles in this fake, so the bounded wait ends and the per-row rule applies.
        assertEquals(AppLockPhase.OPEN, read(rows("restore_pending"), lock(false, "unlocked")).phase)
        assertEquals(AppLockPhase.LOCKED, read(rows("restore_pending"), lock(true, "locked", "cold_start")).phase)
    }

    /**
     * Every cell of the state table of the lock rule that this client can tell apart (a closed account with the lock on
     * is held only when it is the presented one and core does not report `engaged` false): two accounts, presented account
     * A, B or none, with the route, the session's reading and the presented account after the read.
     */
    @Test fun theLockRuleHoldsInEveryCellOfItsTable() {
        val open = Cls(true, false, AppLockPhase.OPEN)
        val openLockOn = Cls(true, true, AppLockPhase.OPEN)
        val engaged = Cls(true, true, AppLockPhase.LOCKED)
        val closedLockOn = Cls(false, true, AppLockPhase.LOCKED)
        val closed = Cls(false, false, AppLockPhase.OPEN)
        val closedUnread = Cls(false, null, null)
        // The lock is on but core says the account was never opened since it started (`engaged` false): merely closed.
        val closedColdStart = Cls(false, true, AppLockPhase.LOCKED, engaged = false)
        val closedEngaged = Cls(false, true, AppLockPhase.LOCKED, engaged = true)
        val openUnread = Cls(true, null, null)
        val a = "a"
        val b = "b"
        val cover = { id: String -> Want(LockRoute.Cover(id), AppLockPhase.LOCKED, id, page = false, after = id) }
        val shown = { id: String -> Want(LockRoute.Open(id), AppLockPhase.OPEN, id, page = false, after = id) }
        val unread = { before: String? -> Want(LockRoute.Unread, AppLockPhase.UNKNOWN, null, page = false, after = before) }
        val list = { ids: List<String> -> Want(LockRoute.Closed(ids), AppLockPhase.OPEN, null, page = false, after = null) }
        val page = { id: String -> Want(LockRoute.Closed(listOf(id)), AppLockPhase.LOCKED, id, page = true, after = null) }
        val cells = listOf(
            // Rows 3 and 5: open accounts; nothing closed covers.
            Cell(open, open, presented = a, want = shown(a)),
            Cell(open, open, presented = b, want = shown(b)),
            Cell(open, open, active = b, want = shown(b)),
            Cell(open, open, want = shown(a)),
            Cell(openLockOn, open, presented = a, want = shown(a)),
            // a closed account with its lock on (a cold start, or held and not presented) never covers an open one.
            Cell(closedLockOn, openLockOn, presented = b, want = shown(b)),
            Cell(closedLockOn, openLockOn, want = shown(b)),
            Cell(open, closedLockOn, presented = a, want = shown(a)),
            Cell(open, engaged, presented = a, want = shown(a)),
            Cell(open, closedUnread, presented = a, want = shown(a)),
            // The presented account merely closed (lock off) gives way to the open one.
            Cell(open, closed, presented = b, want = shown(a)),
            // the presented account is held: the cover, bound to it, whatever the other account is.
            Cell(open, closedLockOn, presented = b, want = cover(b)),
            Cell(open, engaged, presented = b, want = cover(b)),
            Cell(engaged, closed, presented = a, want = cover(a)),
            Cell(engaged, engaged, presented = b, want = cover(b)),
            Cell(closedLockOn, closedLockOn, presented = a, want = cover(a)),
            Cell(closedLockOn, closedUnread, presented = a, want = cover(a)),
            Cell(open, closedEngaged, presented = b, want = cover(b)),
            // The presented account merely closed after a core restart (`engaged` false) gives way like a closed one.
            Cell(open, closedColdStart, presented = b, want = shown(a)),
            Cell(closedColdStart, closedColdStart, presented = a, want = list(listOf(a, b))),
            Cell(closedColdStart, null, presented = a, want = page(a)),
            // nothing open and two accounts: the list, never a retry-only cover (two held after a cold start).
            Cell(closedLockOn, closedLockOn, want = list(listOf(a, b))),
            Cell(closedLockOn, closedUnread, want = list(listOf(a, b))),
            Cell(closed, closedLockOn, want = list(listOf(a, b))),
            Cell(closed, closed, presented = a, want = list(listOf(a, b))),
            // one account: its own lock page when its lock is on or unreadable; else the start screens.
            Cell(closedLockOn, null, want = page(a)),
            Cell(closedUnread, null, want = page(a)),
            Cell(closed, null, want = list(listOf(a))),
            Cell(closed, null, presented = a, want = list(listOf(a))),
            // No open account but a session its lock holds: the shell would open on it, so it is presented and covered.
            Cell(engaged, null, want = cover(a)),
            Cell(engaged, closedLockOn, want = cover(a)),
            // an open account's lock is unread, or the presented closed account's lock is unreadable: fail closed.
            Cell(openUnread, closed, want = unread(null)),
            Cell(open, openUnread, presented = a, want = unread(a)),
            Cell(closedUnread, open, presented = a, want = unread(a)),
            // An agent account is not applicable on phones at this core: account.list gives no account kind.
        )
        for (cell in cells) {
            val facts = buildList {
                add(cell.a.facts(a))
                cell.b?.let { add(it.facts(b)) }
            }
            val label = "A ${cell.a}, B ${cell.b}, presented ${cell.presented}, active ${cell.active}"
            assertEquals(label, cell.want.route, lockRoute(facts, cell.presented, cell.active))
            val (reading, after) = lockReading(facts, cell.presented, cell.active)
            assertEquals("phase: $label", cell.want.phase, reading.phase)
            assertEquals("account: $label", cell.want.account, reading.account)
            assertEquals("page: $label", cell.want.page, reading.page)
            assertEquals("presented after: $label", cell.want.after, after)
        }
        // no account.
        assertEquals(LockRoute.NoAccount, lockRoute(emptyList(), "a", null))
    }

    /** A class of account for the table: session open, app lock on (null: unreadable) and the phase its state gives. */
    private data class Cls(val sessionOpen: Boolean, val lockOn: Boolean?, val phase: AppLockPhase?, val engaged: Boolean? = null) {
        fun facts(id: String) = LockFacts(id, sessionOpen, lockOn, phase, engaged)
    }

    private data class Want(val route: LockRoute, val phase: AppLockPhase, val account: String?, val page: Boolean, val after: String?)

    private data class Cell(
        val a: Cls,
        val b: Cls?,
        val presented: String? = null,
        val active: String? = null,
        val want: Want,
    )

    @Test fun foregroundIsNeededOnlyAfterAnUnlockedAccountWasRead() = runTest(timeout = 5.seconds) {
        assertTrue(read(rows("unlocked"), lock(false, "unlocked")).foreground)
        assertFalse(read(buildJsonObject { put("account_details", buildJsonArray {}); put("active_account_id", JsonNull) }, null).foreground)
    }
}
