// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlinx.coroutines.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.data.cards.CardLifecycleHooks
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ClientSessionRepositoryTest {
    @Test fun queuedBackgroundWaitsForStartupAndSuspendsWithoutClosing() = runTest(timeout = 5.seconds) {
        val opened = CompletableDeferred<Unit>(); val suspended = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> { calls.add("open"); opened.await(); return ClientResult.Ready(Unit) }
            override suspend fun suspend(): ClientResult<Unit> { calls.add("suspend"); suspended.await(); return ClientResult.Ready(Unit) }
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        val foreground = launch { repository.foreground() }; runCurrent()
        val background = launch { repository.background() }; runCurrent()
        assertEquals(listOf("open"), calls)
        opened.complete(Unit); runCurrent()
        assertEquals(listOf("open", "suspend"), calls)
        assertFalse(background.isCompleted)
        suspended.complete(Unit); foreground.join(); background.join()
        val generation = repository.status.value.generation
        assertEquals(ClientPhase.OPEN, repository.status.value.phase); assertTrue(repository.status.value.suspended)
        repository.foreground()
        assertEquals(listOf("open", "suspend", "open"), calls)
        assertEquals(ClientPhase.OPEN, repository.status.value.phase); assertFalse(repository.status.value.suspended)
        assertEquals(generation, repository.status.value.generation)
    }
    @Test fun deviceLockedArmsTheLocksOnlyWhileTheClientIsOpenAndRunning() = runTest(timeout = 5.seconds) {
        val sent = mutableListOf<String>()
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> { sent.add("suspend"); return ClientResult.Ready(Unit) }
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = true)
            override suspend fun appLockLifecycle(state: String): AppLockState? { sent.add(state); return AppLockState.UNLOCKED }
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        // Not open yet: nothing to arm.
        repository.deviceLocked()
        assertEquals(emptyList<String>(), sent)
        repository.foreground()
        assertEquals(listOf("foreground"), sent)
        repository.deviceLocked()
        assertEquals(listOf("foreground", "device_locked"), sent)
        repository.background()
        assertEquals(listOf("foreground", "device_locked", "background", "suspend"), sent)
        // Suspended: the suspend armed the locks, and the client refuses calls.
        repository.deviceLocked()
        assertEquals(listOf("foreground", "device_locked", "background", "suspend"), sent)
        repository.foreground()
        assertEquals("foreground", sent.last())
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
    }
    @Test fun pendingShutdownIsNotReportedClosedOrAvailable() = runTest(timeout = 5.seconds) {
        val problem = ClientProblem(ClientFailureKind.SHUTDOWN_PENDING, 24, ClientOutcome.UNKNOWN)
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Failed(problem)
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground(); repository.background()
        assertEquals(ClientPhase.FAILED, repository.status.value.phase); assertEquals(problem, repository.status.value.problem)
        assertTrue(repository.availability(ClientFeature.ONBOARDING) is ClientResult.Failed)
    }
    @Test fun releasingTheAppLockStartsANewGenerationSoOpenScreensReadAgain() = runTest(timeout = 5.seconds) {
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        val locked = repository.status.value.generation
        repository.recheckAppLock()
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertEquals(locked + 1, repository.status.value.generation)
        // A later read that finds the lock open changes nothing.
        repository.recheckAppLock()
        assertEquals(locked + 1, repository.status.value.generation)
    }
    @Test fun aFailedResumeAfterALockedReadKeepsTheCoverUpAndRetryReopens() = runTest(timeout = 5.seconds) {
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
        ))
        var opens = 0
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> {
                opens++
                return if (opens == 2) ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE)) else ClientResult.Ready(Unit)
            }
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        assertTrue(repository.status.value.appLockCovers())
        repository.background()
        repository.foreground()
        assertEquals(ClientPhase.FAILED, repository.status.value.phase)
        assertTrue(repository.status.value.appLockCovers())
        // The cover's retry is a full reopen; the lock read that follows releases it.
        repository.foreground()
        assertEquals(ClientPhase.OPEN, repository.status.value.phase)
        assertFalse(repository.status.value.appLockCovers())
    }
    @Test fun aFailedOpenWithoutALockShowsNoCover() = runTest(timeout = 5.seconds) {
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        assertEquals(ClientPhase.FAILED, repository.status.value.phase)
        assertFalse(repository.status.value.appLockCovers())
    }
    @Test fun cardsStayDownBehindTheLockAndResumeOnRelease() = runTest(timeout = 5.seconds) {
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
        }
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards)
        cards.repository = repository
        repository.foreground()
        repository.background()
        assertEquals(listOf("background"), cards.calls)
        // Back in the foreground the lock covers the screens: the cards must not resume behind it.
        repository.foreground()
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        // The lock read drops the card handles (core dropped the sessions) although the cards are already down: a card opened meanwhile must not run.
        assertEquals(listOf("background", "locked"), cards.calls)
        repository.recheckAppLock()
        assertEquals(listOf("background", "locked", "foreground"), cards.calls)
    }
    @Test fun aLockRefusalCoversTheScreensAtOnceAndSuspendsTheCardsAfterwards() = runTest(timeout = 5.seconds) {
        var refused: (() -> Unit)? = null
        // The refusal is followed by a read: it finds the presented account held.
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
            override fun onAppLockRefused(listener: () -> Unit) {
                refused = listener
            }
        }
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards)
        cards.repository = repository
        repository.foreground()
        refused?.invoke()
        advanceUntilIdle()
        // Dropped at the refusal, and again by the read that names the held account.
        assertEquals(listOf("locked", "locked"), cards.calls)
        assertEquals(AppLockPhase.LOCKED, cards.appLockAtBackground)
        assertEquals("acct", repository.status.value.appLockAccount)
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
    }
    @Test fun theCoverRisesImmediatelyWhileACardCallHoldsItsLock() = runTest(timeout = 5.seconds) {
        var refused: (() -> Unit)? = null
        // The refusal is followed by a read: it finds the presented account held.
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
            override fun onAppLockRefused(listener: () -> Unit) {
                refused = listener
            }
        }
        val release = CompletableDeferred<Unit>()
        val cards = object : CardLifecycleHooks {
            override suspend fun background() {
                release.await()
            }
            override suspend fun foreground() = Unit
            override suspend fun locked(account: String?) {
                release.await()
            }
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards)
        repository.foreground()
        refused?.invoke()
        // The card suspend is stuck behind a card call; the cover is already published and no step was needed.
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
    }
    @Test fun aRecheckThatReadsOpenAfterAFailedReadResumesTheCards() = runTest(timeout = 5.seconds) {
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.UNKNOWN, enabled = true),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
        }
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards)
        repository.foreground()
        repository.background()
        repository.foreground()
        assertEquals(listOf("background"), cards.calls)
        repository.recheckAppLock()
        assertEquals(listOf("background", "foreground"), cards.calls)
    }
    @Test fun aRefusalDuringAReadThatEndsOpenIsFollowedByOneMoreRead() = runTest(timeout = 5.seconds) {
        var refused: (() -> Unit)? = null
        var reads = 0
        // The first read's answer predates a refusal that arrives while it runs; the read after it finds P held.
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading {
                reads++
                if (reads == 1) refused?.invoke()
                return readings.removeFirst()
            }
            override fun onAppLockRefused(listener: () -> Unit) {
                refused = listener
            }
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        advanceUntilIdle()
        assertEquals(2, reads)
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        assertEquals("acct", repository.status.value.appLockAccount)
    }
    @Test fun aRefusalDuringEveryReadReadsAtMostOnceMore() = runTest(timeout = 5.seconds) {
        var refused: (() -> Unit)? = null
        var reads = 0
        // Every read meets a refusal and ends OPEN (the refusal loop of the cold start): one extra read, then nothing.
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading {
                reads++
                refused?.invoke()
                return AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false)
            }
            override fun onAppLockRefused(listener: () -> Unit) {
                refused = listener
            }
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        advanceUntilIdle()
        assertEquals(2, reads)
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
    }
    @Test fun theAppLockEngagingAndOpeningReachesTheAccountScopedHostState() = runTest(timeout = 5.seconds) {
        var refused: (() -> Unit)? = null
        val readings = ArrayDeque(listOf(
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            AppLockReading(AppLockPhase.OPEN, enabled = true, foreground = false),
            // The read that follows the refusal below names the account the lock holds.
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct"),
        ))
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = readings.removeFirst()
            override fun onAppLockRefused(listener: () -> Unit) {
                refused = listener
            }
        }
        val heard = mutableListOf<String>()
        val stores = AccountScopedStores().apply {
            onActivity(object : AccountActivityListener {
                override suspend fun appLocked(account: String?) { heard += "locked:$account" }
                override suspend fun appUnlocked() { heard += "unlocked" }
                override suspend fun accountLocked(account: String) { heard += "account:$account" }
                override suspend fun switched(active: String?) { heard += "switched:$active" }
            })
        }
        val mls = MlsGroupSession(UnavailableMlsGroups, backgroundScope).also { it.attach(stores) }
        mls.groups("acct")
        mls.groups("other")
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), stores = stores)
        // The lock read engages the lock for the named account: next to the cards, the MLS state of that account is dropped.
        repository.foreground()
        assertEquals(listOf("locked:acct"), heard)
        assertEquals(1L, mls.epoch("acct").first())
        assertEquals(0L, mls.epoch("other").first())
        // The release admits it again (and moves the epoch, so a screen opened under the cover closes).
        repository.recheckAppLock()
        assertEquals(listOf("locked:acct", "unlocked"), heard)
        assertEquals(2L, mls.epoch("acct").first())
        // A later open read is no release.
        repository.recheckAppLock()
        assertEquals(listOf("locked:acct", "unlocked"), heard)
        // A refusal alone clears nothing: the read that follows it names the account the lock holds, and only that account
        // is cleared; the other one stays as it was.
        refused?.invoke()
        advanceUntilIdle()
        assertEquals(listOf("locked:acct", "unlocked", "locked:acct"), heard)
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        assertEquals(3L, mls.epoch("acct").first())
        assertEquals(0L, mls.epoch("other").first())
    }

    /** A driver whose reads come from [reads] in order (the last one repeats) and whose refusal listener is kept in [refused]. */
    private class ScriptedLock(vararg reads: AppLockReading) : ClientLifecycleDriver {
        val script = ArrayDeque(reads.toList())
        var refused: (() -> Unit)? = null
        /** Called inside every read, before it answers (a refusal that meets the read). */
        var duringRead: () -> Unit = {}
        var reads = 0
        override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun appLockRead(): AppLockReading {
            reads++
            duringRead()
            return if (script.size > 1) script.removeFirst() else script.first()
        }
        override fun onAppLockRefused(listener: () -> Unit) {
            refused = listener
        }
    }

    private fun openRead() = AppLockReading(AppLockPhase.OPEN, enabled = true, account = "acct", foreground = false)
    private fun lockedRead() = AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "acct")

    private fun TestScope.attachedMls(stores: AccountScopedStores) =
        MlsGroupSession(UnavailableMlsGroups, backgroundScope).also { it.attach(stores); it.groups("acct"); it.groups("other") }

    @Test fun aRefusalWhoseReadEndsOpenLeavesTheMlsStateOfThePresentedAccountIntact() = runTest(timeout = 5.seconds) {
        // A refusal for an account that does not cover: the cover rises at once, the read that follows finds the lock open.
        val driver = ScriptedLock(openRead(), openRead())
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards, stores)
        cards.repository = repository
        repository.foreground()
        driver.refused?.invoke()
        assertEquals("the cover rises at once", AppLockPhase.LOCKED, repository.status.value.appLock)
        advanceUntilIdle()
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertEquals(emptySet<String>(), mls.data.value.purged)
        assertEquals("no epoch moved, so no open MLS screen closed", 0L, mls.epoch("acct").first())
        // The cards dropped at the refusal come back with the open read.
        assertEquals(listOf("locked", "foreground"), cards.calls)
    }

    @Test fun aRefusalWhoseReadFindsTheAccountHeldClearsItUntilAReadOpens() = runTest(timeout = 5.seconds) {
        val driver = ScriptedLock(openRead(), lockedRead(), openRead())
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), stores = stores)
        repository.foreground()
        driver.refused?.invoke()
        advanceUntilIdle()
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        assertEquals(setOf("acct"), mls.data.value.purged)
        assertEquals("only the held account is cleared", 0L, mls.epoch("other").first())
        repository.recheckAppLock()
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertEquals(emptySet<String>(), mls.data.value.purged)
        assertEquals(2L, mls.epoch("acct").first())
    }

    @Test fun aRefusalDuringEveryReadAtColdStartClearsNothingWhileTheReadsEndOpen() = runTest(timeout = 5.seconds) {
        // The cold start refusal loop: every read meets a refusal and ends OPEN; each refusal is settled by the read it met.
        val driver = ScriptedLock(openRead())
        driver.duringRead = { driver.refused?.invoke() }
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), cards, stores)
        cards.repository = repository
        repository.foreground()
        advanceUntilIdle()
        assertEquals(2, driver.reads)
        assertEquals(ClientPhase.OPEN, repository.status.value.phase)
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertEquals(emptySet<String>(), mls.data.value.purged)
        assertEquals(0L, mls.epoch("acct").first())
        // The cards each queued refusal dropped are resumed after it, not left down under an open phase.
        assertEquals("foreground", cards.calls.last())
        // A second foreground after a background repeats the loop with the same result.
        repository.background()
        repository.foreground()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), mls.data.value.purged)
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
    }

    @Test fun aRefusalDuringAReadThatFindsTheAccountHeldClearsIt() = runTest(timeout = 5.seconds) {
        val driver = ScriptedLock(openRead(), lockedRead())
        driver.duringRead = { if (driver.reads == 1) driver.refused?.invoke() }
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), stores = stores)
        repository.foreground()
        advanceUntilIdle()
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        assertEquals(setOf("acct"), mls.data.value.purged)
    }

    @Test fun anUnreadableLockHoldsEveryAccountUntilAReadOpens() = runTest(timeout = 5.seconds) {
        // Fail closed: nobody can tell which account is held.
        val driver = ScriptedLock(AppLockReading(AppLockPhase.UNKNOWN, enabled = true), openRead())
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), stores = stores)
        repository.foreground()
        assertEquals(setOf("acct", "other"), mls.data.value.purged)
        repository.recheckAppLock()
        assertEquals(emptySet<String>(), mls.data.value.purged)
    }

    @Test fun aReadThatFailsHoldsEveryAccount() = runTest(timeout = 5.seconds) {
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = throw IllegalStateException("read failed")
        }
        val stores = AccountScopedStores()
        val mls = attachedMls(stores)
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler), stores = stores)
        assertTrue(runCatching { repository.foreground() }.isFailure)
        assertEquals(setOf("acct", "other"), mls.data.value.purged)
    }

    /** A driver whose event subscription the core can close for good, with scripted lock reads. */
    private class TerminatingDriver(readings: List<AppLockReading>) : ClientLifecycleDriver {
        val readings = ArrayDeque(readings)
        var reads = 0
        var terminated: ((String) -> Unit)? = null
        val resubscribed = mutableListOf<String>()
        override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun appLockRead(): AppLockReading { reads++; return readings.removeFirst() }
        override fun onSubscriptionTerminated(listener: (String) -> Unit) { terminated = listener }
        override fun resubscribeAfterUnlock(account: String) { resubscribed += account }
    }

    @Test fun aTerminalCloseOfTheShownAccountCoversItAndResubscribesOnlyAfterTheUnlock() = runTest(timeout = 5.seconds) {
        val driver = TerminatingDriver(listOf(
            AppLockReading(AppLockPhase.OPEN, enabled = true, account = "a"),
            // The read that follows the close finds A held.
            AppLockReading(AppLockPhase.LOCKED, enabled = true, account = "a"),
            // The account code opened A: the cover's recheck reads it open.
            AppLockReading(AppLockPhase.OPEN, enabled = true, account = "a"),
        ))
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        // An open read with no termination held is harmless: the hub ignores it.
        assertEquals(listOf("a"), driver.resubscribed)
        driver.resubscribed.clear()
        driver.terminated?.invoke("a")
        // The cover rises at once, before the read.
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        advanceUntilIdle()
        assertEquals(2, driver.reads)
        assertEquals(AppLockPhase.LOCKED, repository.status.value.appLock)
        assertEquals("a", repository.status.value.appLockAccount)
        assertTrue("no resubscription while A is locked", driver.resubscribed.isEmpty())
        repository.recheckAppLock()
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertEquals(listOf("a"), driver.resubscribed)
    }

    @Test fun aTerminalCloseOfAnotherAccountLeavesTheShownAccountOpen() = runTest(timeout = 5.seconds) {
        val driver = TerminatingDriver(listOf(AppLockReading(AppLockPhase.OPEN, enabled = true, account = "a")))
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        val before = repository.status.value
        driver.terminated?.invoke("b")
        advanceUntilIdle()
        assertEquals(before, repository.status.value)
        assertEquals("no read for another account's close", 1, driver.reads)
    }

    @Test fun freshInstallBackgroundAndResumeNeverRaisesAppLockCoverOrBumpsGeneration() = runTest(timeout = 5.seconds) {
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = false, account = null)
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))
        repository.foreground()
        val generation = repository.status.value.generation
        assertFalse(repository.status.value.appLockCovers())

        // Calling foreground while already open & running (e.g. after transient OS prompt) keeps generation unchanged.
        repository.foreground()
        assertEquals(generation, repository.status.value.generation)
        assertFalse(repository.status.value.appLockCovers())

        // Background + resume with zero accounts keeps appLock OPEN (never flashes cover over onboarding).
        repository.background()
        assertFalse(repository.status.value.appLockCovers())
        repository.foreground()
        assertEquals(generation, repository.status.value.generation)
        assertFalse(repository.status.value.appLockCovers())
    }

    @Test fun backgroundDuringLiveCallOrAccountBusyDoesNotRaiseAppLockCover() = runTest(timeout = 5.seconds) {
        var suspends = 0
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> {
                suspends++
                return ClientResult.Failed(ClientProblem(ClientFailureKind.SHUTDOWN_PENDING, 18, ClientOutcome.REFUSED))
            }
            override suspend fun appLockRead(): AppLockReading =
                AppLockReading(AppLockPhase.OPEN, enabled = true, account = "acct", foreground = false)
        }
        val cards = RecordingCards()
        val repository = DefaultClientSessionRepository(
            driver,
            StandardTestDispatcher(testScheduler),
            cards,
            busyWaits = listOf(1L),
            wait = {}
        )
        repository.foreground()
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)

        // When ActiveCallGuard is active, background() returns without touching suspend or raising cover.
        ActiveCallGuard.setActive(true)
        try {
            repository.background()
            assertEquals(0, suspends)
            assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
            assertFalse(repository.status.value.appLockCovers())
        } finally {
            ActiveCallGuard.setActive(false)
        }

        // Even if ActiveCallGuard was false and Core rejects suspend with ACCOUNT_BUSY (18), cover is restored OPEN.
        repository.background()
        assertTrue(suspends > 0)
        assertEquals(AppLockPhase.OPEN, repository.status.value.appLock)
        assertFalse(repository.status.value.appLockCovers())
        assertFalse(repository.status.value.suspended)
    }

    @Test fun foregroundForwardsPreResumeNetworkOnlyWhenResumingFromSuspend() = runTest(timeout = 5.seconds) {
        val opens = mutableListOf<NetworkChange?>()
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = open(null)
            override suspend fun open(networkBeforeResume: NetworkChange?): ClientResult<Unit> {
                opens += networkBeforeResume
                return ClientResult.Ready(Unit)
            }
            override suspend fun suspend(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun appLockRead(): AppLockReading = AppLockReading(AppLockPhase.OPEN, enabled = false, account = "acct")
        }
        val repository = DefaultClientSessionRepository(driver, StandardTestDispatcher(testScheduler))

        // Cold start ignores pre-resume network hint so open() is not perturbed before Core starts.
        repository.foreground(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"))
        assertEquals(listOf<NetworkChange?>(null), opens)

        // Already running: foreground() does not re-open or pass a pre-resume network hint.
        repository.foreground(NetworkChange(NetworkChangeKind.AVAILABLE, "wifi"))
        assertEquals(listOf<NetworkChange?>(null), opens)

        // Suspended -> resume: forwards AVAILABLE before resume().
        repository.background()
        assertTrue(repository.status.value.suspended)
        repository.foreground(NetworkChange(NetworkChangeKind.AVAILABLE, "cellular"))
        assertEquals(
            listOf<NetworkChange?>(null, NetworkChange(NetworkChangeKind.AVAILABLE, "cellular")),
            opens
        )
        assertFalse(repository.status.value.suspended)
    }
}

/** Records the card lifecycle calls and the app lock phase the screens showed when the cards were suspended. */
private class RecordingCards : CardLifecycleHooks {
    val calls = mutableListOf<String>()
    var repository: DefaultClientSessionRepository? = null
    var appLockAtBackground: AppLockPhase? = null
    override suspend fun background() {
        calls += "background"
        appLockAtBackground = repository?.status?.value?.appLock
    }
    override suspend fun foreground() {
        calls += "foreground"
    }
    override suspend fun locked(account: String?) {
        calls += "locked"
        appLockAtBackground = repository?.status?.value?.appLock
    }
}
