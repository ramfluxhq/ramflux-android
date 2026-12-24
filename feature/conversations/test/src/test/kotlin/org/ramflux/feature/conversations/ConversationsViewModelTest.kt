// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.conversations
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.designsystem.UiText

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }
    private fun TestScope.observe(vm: ConversationsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }
    private fun failed() = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))

    @Test fun missingActiveAccountNeverFallsBackToFirstAccountOrReadsItsDirectory() = runTest(timeout = 5.seconds) {
        val accounts = FakeConversationAccounts().apply {
            catalog = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), null))
        }
        val directory = FakeConversationDirectory()
        val vm = ConversationsViewModel(
            directory,
            accounts,
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertTrue(directory.requests.isEmpty())
        assertFalse(vm.state.value.loaded)
    }

    @Test fun failedReadIsDifferentFromSuccessfulEmpty() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply { response = { failed() } }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        assertFalse(vm.state.value.loaded)
        assertNotNull(vm.state.value.problem)
        directory.response = { ClientResult.Ready(ConversationPage(emptyList(), null)) }
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertTrue(vm.state.value.rows.isEmpty())
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
    }

    @Test fun paginationKeepsAccountAndSdkUnreadCountsWithoutRecomputation() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply {
            response = { cursor ->
                val id = if (cursor == null) "one" else "two"
                val next = if (cursor == null) "opaque" else null
                ClientResult.Ready(ConversationPage(listOf(ConversationSummary(id, "Title", ULong.MAX_VALUE, false, true)), next))
            }
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        vm.onAction(ConversationsAction.LoadMore)
        runCurrent()
        assertEquals(listOf("one", "two"), vm.state.value.rows.map { it.id })
        assertEquals(ULong.MAX_VALUE.toString(), vm.state.value.rows.first().unread)
        assertEquals(listOf("a" to null, "a" to "opaque"), directory.requests)
        assertFalse(vm.state.value.hasMore)
    }

    @Test fun duplicateRefreshSharesOneRequestAndDuplicatePageCannotCorruptRows() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val directory = FakeConversationDirectory().apply {
            response = {
                barrier.await()
                ClientResult.Ready(ConversationPage(listOf(ConversationSummary("one", "Title", 1u, false, true)), "same"))
            }
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        vm.onAction(ConversationsAction.Refresh)
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertEquals(1, directory.requests.size)
        barrier.complete(Unit)
        runCurrent()
        vm.onAction(ConversationsAction.LoadMore)
        runCurrent()
        assertEquals(1, vm.state.value.rows.size)
        assertNotNull(vm.state.value.problem)
        assertFalse(vm.state.value.hasMore)
    }

    @Test fun accountSwitchDuringReadDiscardsOldAccountRows() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val accounts = FakeConversationAccounts()
        val directory = FakeConversationDirectory().apply {
            response = {
                barrier.await()
                ClientResult.Ready(ConversationPage(listOf(ConversationSummary("private", "Old account", 1u, false, true)), null))
            }
        }
        val vm = ConversationsViewModel(
            directory,
            accounts,
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        accounts.catalog = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("b", "Other", true, "unlocked")), "b"))
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertFalse(vm.state.value.accountRequired)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun sessionCloseDiscardsLateDirectoryEvenWhenRepositoryIgnoresCancellation() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val session = FakeConversationSession()
        val directory = FakeConversationDirectory().apply {
            response = {
                withContext(NonCancellable) { barrier.await() }
                ClientResult.Ready(ConversationPage(listOf(ConversationSummary("private", "Private", 1u, false, true)), null))
            }
        }
        val vm = ConversationsViewModel(
            directory,
            FakeConversationAccounts(),
            session
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        session.background()
        runCurrent()
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertFalse(vm.state.value.loaded)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun unavailableChatDoesNotNavigateAndInstalledChatUsesOneShotEvent() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply {
            response = { ClientResult.Ready(ConversationPage(listOf(ConversationSummary("one", "Title", 1u, false, true)), null)) }
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        val events = mutableListOf<ConversationsEvent>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ConversationsAction.Open("one"))
        runCurrent()
        assertTrue(events.isEmpty())
        assertNotNull(vm.state.value.unavailable)
        directory.canOpen = ClientResult.Ready(Unit)
        vm.onAction(ConversationsAction.Open("one"))
        runCurrent()
        assertEquals(listOf(ConversationsEvent.OpenChat("a", "one", "Title")), events)
        collection.cancel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()
        assertEquals(1, events.size)
    }

    @Test fun manualUnreadActivityAndAccountLabelComeFromAuthoritativeFacts() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply {
            response = {
                val row = ConversationSummary("manual", "Team", 0u, false, true, 1700000000)
                ClientResult.Ready(ConversationPage(listOf(row), null))
            }
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        assertEquals("Work", vm.state.value.accountLabel)
        assertTrue(vm.state.value.rows.single().hasUnread)
        assertEquals("0", vm.state.value.rows.single().unread)
        assertTrue(vm.state.value.rows.single().timestamp is UiText.RelativeTime)
    }

    @Test fun failedOrUnavailableRevalidationNeverClaimsMissingAccountOrKeepsRows() = runTest(timeout = 5.seconds) {
        for (failure in listOf(failed(), ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED))) {
            val accounts = FakeConversationAccounts().apply { listing = { if (reads == 1) catalog else failure } }
            val directory = FakeConversationDirectory().apply {
                response = { ClientResult.Ready(ConversationPage(listOf(ConversationSummary("c", "Private", 0u, false, true)), null)) }
            }
            val vm = ConversationsViewModel(
                directory,
                accounts,
                FakeConversationSession()
            ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
            observe(vm)
            runCurrent()
            assertFalse(vm.state.value.accountRequired)
            assertFalse(vm.state.value.loaded)
            assertTrue(vm.state.value.rows.isEmpty())
            assertTrue(vm.state.value.problem != null || vm.state.value.unavailable != null)
            if (failure is ClientResult.Unavailable) assertEquals(failure.reason, vm.state.value.unavailableReason)
        }
    }

    @Test fun unavailableInitialAccountAndPageFailureHaveVisibleTypedReasons() = runTest(timeout = 5.seconds) {
        val accounts = FakeConversationAccounts().apply {
            catalog = ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)
        }
        val directory = FakeConversationDirectory()
        val vm = ConversationsViewModel(
            directory,
            accounts,
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        assertFalse(vm.state.value.accountRequired)
        assertNotNull(vm.state.value.unavailable)
        assertTrue(directory.requests.isEmpty())
        accounts.catalog = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        directory.response = { failed() }
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertNotNull(vm.state.value.problem)
        assertEquals(ClientFailureKind.STORAGE, vm.state.value.problemKind)
        assertFalse(vm.state.value.accountRequired)
    }

    @Test fun failedOrUnavailableOpenRevalidationClearsRowsWithoutNavigation() = runTest(timeout = 5.seconds) {
        for (failure in listOf(failed(), ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED))) {
            val accounts = FakeConversationAccounts()
            val directory = FakeConversationDirectory().apply {
                canOpen = ClientResult.Ready(Unit)
                response = { ClientResult.Ready(ConversationPage(listOf(ConversationSummary("c", "Private", 0u, false, true)), null)) }
            }
            val vm = ConversationsViewModel(
                directory,
                accounts,
                FakeConversationSession()
            ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
            observe(vm)
            runCurrent()
            val events = mutableListOf<ConversationsEvent>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
            accounts.catalog = failure
            vm.onAction(ConversationsAction.Open("c"))
            runCurrent()
            assertTrue(events.isEmpty())
            assertTrue(vm.state.value.rows.isEmpty())
            assertFalse(vm.state.value.accountRequired)
            assertTrue(vm.state.value.problem != null || vm.state.value.unavailable != null)
        }
    }

    @Test fun groupConversationsOpenWithTheirGroupId() = runTest(timeout = 5.seconds) {
        val directory = FakeConversationDirectory().apply {
            response = {
                ClientResult.Ready(
                    ConversationPage(listOf(ConversationSummary("thread", "Team", 0u, false, false, group = true, groupId = "g")), null)
                )
            }
            canOpen = ClientResult.Ready(Unit)
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        val events = mutableListOf<ConversationsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ConversationsAction.Open("thread"))
        runCurrent()
        assertEquals(listOf(ConversationsEvent.OpenChat("a", "thread", "Team", "g")), events)
    }

    @Test fun refreshingTracksPullRefreshSeparatelyFromOpenLoadMoreAndResume() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        var blockNext = false
        val directory = FakeConversationDirectory().apply {
            response = { cursor ->
                if (blockNext) gate.await()
                val id = if (cursor == null) "one" else "two"
                val next = if (cursor == null) "next-cursor" else null
                ClientResult.Ready(ConversationPage(listOf(ConversationSummary(id, "Title $id", 0u, false, false)), next))
            }
            canOpen = ClientResult.Ready(Unit)
        }
        val vm = ConversationsViewModel(directory, FakeConversationAccounts(), FakeConversationSession()).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.refreshing)

        // LoadMore never raises refreshing.
        blockNext = true
        vm.onAction(ConversationsAction.LoadMore)
        runCurrent()
        assertTrue(vm.state.value.loadingMore)
        assertFalse(vm.state.value.refreshing)
        gate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.loadingMore)
        assertFalse(vm.state.value.refreshing)

        // Resume never raises refreshing; explicit Refresh on a loaded list raises refreshing until done.
        val gate2 = CompletableDeferred<Unit>()
        directory.response = {
            gate2.await()
            ClientResult.Ready(ConversationPage(listOf(ConversationSummary("one", "Title one", 0u, false, false)), null))
        }
        vm.onAction(ConversationsAction.Resume)
        runCurrent()
        assertFalse(vm.state.value.refreshing)
        gate2.complete(Unit)
        runCurrent()

        val gate3 = CompletableDeferred<Unit>()
        directory.response = {
            gate3.await()
            ClientResult.Ready(ConversationPage(listOf(ConversationSummary("one", "Title one", 0u, false, false)), null))
        }
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.refreshing)
        gate3.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.refreshing)
    }

    @Test fun composeAndOpenRequestsEmitNavigationEvents() = runTest(timeout = 5.seconds) {
        val vm = ConversationsViewModel(
            FakeConversationDirectory(),
            FakeConversationAccounts(),
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        val events = mutableListOf<ConversationsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ConversationsAction.Compose)
        vm.onAction(ConversationsAction.OpenRequests)
        runCurrent()
        assertEquals(listOf(ConversationsEvent.Compose, ConversationsEvent.Requests), events)
    }

    @Test fun accountRevisionRefreshesConversationsAfterUnlockOrSwitch() = runTest(timeout = 5.seconds) {
        val accounts = FakeConversationAccounts().apply {
            catalog = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), null))
        }
        val directory = FakeConversationDirectory().apply {
            response = {
                ClientResult.Ready(
                    ConversationPage(listOf(ConversationSummary("c1", "Peer", 0u, false, false)), null)
                )
            }
        }
        val vm = ConversationsViewModel(
            directory,
            accounts,
            FakeConversationSession()
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertTrue(vm.state.value.rows.isEmpty())

        accounts.catalog = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        assertTrue(accounts.revisionsFlow.tryEmit(1))
        runCurrent()
        assertFalse(vm.state.value.accountRequired)
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })
    }

    @Test fun refreshReopensFailedSessionAndDoesNotDuplicateWhileOpeningOrOpen() = runTest(timeout = 5.seconds) {
        val session = FakeConversationSession()
        val directory = FakeConversationDirectory().apply {
            response = {
                ClientResult.Ready(
                    ConversationPage(listOf(ConversationSummary("c1", "Peer", 0u, false, false)), null)
                )
            }
        }
        val vm = ConversationsViewModel(
            directory,
            FakeConversationAccounts(),
            session
        ).also { it.work = UnconfinedTestDispatcher(testScheduler) }
        observe(vm)
        runCurrent()
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })

        // Negative control 1: Refresh while already OPEN reloads directory without calling session.foreground().
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertEquals(0, session.foregroundCalls)

        // Transition session to FAILED -> state shows closed problem, tapping Refresh triggers session.foreground() and recovers.
        session.status.value = ClientSnapshot(ClientPhase.FAILED, generation = 1)
        runCurrent()
        assertNotNull(vm.state.value.problem)
        assertTrue(vm.state.value.rows.isEmpty())

        // Negative control 2: while OPENING, Refresh must not queue a duplicate foreground().
        session.status.value = ClientSnapshot(ClientPhase.OPENING, generation = 1)
        runCurrent()
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertEquals(0, session.foregroundCalls)

        // Back to FAILED: Refresh calls session.foreground() and reloads once OPEN.
        session.status.value = ClientSnapshot(ClientPhase.FAILED, generation = 1)
        session.onForeground = {
            session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 2)
        }
        runCurrent()
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertEquals(1, session.foregroundCalls)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })
    }

    @Test fun backgroundSuspendResumeRaceAutoRecoversWithoutManualRetryWhileLiveOpenErrorStillSurfaces() = runTest(timeout = 5.seconds) {
        val noClient = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, -1, ClientOutcome.NONE))
        val session = FakeConversationSession()
        val accounts = FakeConversationAccounts()
        var rows = listOf(ConversationSummary("c1", "QA-Group-R4", 1u, false, true, group = true, groupId = "g1"))
        val directory = FakeConversationDirectory().apply {
            response = { ClientResult.Ready(ConversationPage(rows, null)) }
        }
        val vm = ConversationsViewModel(directory, accounts, session).also {
            it.work = UnconfinedTestDispatcher(testScheduler)
        }
        observe(vm)
        vm.onAction(ConversationsAction.Visible(true))
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })
        assertEquals(1, directory.watchers)

        // Enter background suspension: watcher stops, loaded rows stay intact, no error painted.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        accounts.listing = { noClient }
        runCurrent()
        assertEquals(0, directory.watchers)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })

        // Return to foreground BEFORE account.resume finishes: ON_START/ON_RESUME fire while suspended=true.
        val accountReadsBeforeWindow = accounts.reads
        val pageReadsBeforeWindow = directory.requests.size
        vm.onAction(ConversationsAction.Visible(true))
        vm.onAction(ConversationsAction.Resume)
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        assertEquals("must not fire account.list while suspended", accountReadsBeforeWindow, accounts.reads)
        assertEquals("must not fire directory.page while suspended", pageReadsBeforeWindow, directory.requests.size)
        assertEquals(0, directory.watchers)
        assertNull("must not paint error screen during suspend/resume window", vm.state.value.problem)
        assertEquals(listOf("c1"), vm.state.value.rows.map { it.id })

        // account.resume completes (suspended: true -> false, same generation): auto-recovers with ZERO manual Retry.
        accounts.listing = { accounts.catalog }
        rows = listOf(
            ConversationSummary("c1", "QA-Group-R4", 1u, false, true, group = true, groupId = "g1"),
            ConversationSummary("c2", "QA-Bot-R4", 0u, false, false)
        )
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertNull(vm.state.value.problem)
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("c1", "c2"), vm.state.value.rows.map { it.id })
        assertEquals(1, directory.watchers)
        val readsAfterRecovery = directory.requests.size

        // Late ON_RESUME after recovery skips redundant reload while watcher is live.
        vm.onAction(ConversationsAction.Resume)
        runCurrent()
        assertEquals(readsAfterRecovery, directory.requests.size)

        // Positive control 2: an in-flight read interrupted by suspend/no_client never paints a sticky error and
        // auto-recovers when the session becomes live again.
        val inFlight = CompletableDeferred<Unit>()
        directory.response = {
            withContext(NonCancellable) { inFlight.await() }
            noClient
        }
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        runCurrent()
        inFlight.complete(Unit)
        runCurrent()
        assertNull("retired suspend-window no_client must not paint error", vm.state.value.problem)

        directory.response = { ClientResult.Ready(ConversationPage(rows, null)) }
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertNull(vm.state.value.problem)
        assertEquals(listOf("c1", "c2"), vm.state.value.rows.map { it.id })

        // Positive control 3: a transient error present before entering suspend clears automatically on resume.
        val realFault = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "unexpected_fault")
        )
        accounts.listing = { realFault }
        vm.onAction(ConversationsAction.Refresh)
        runCurrent()
        // Negative control: genuine persistent error while session IS already OPEN && !suspended MUST surface error state.
        assertFalse("genuine live error must leave loaded=false", vm.state.value.loaded)
        assertNotNull("genuine live error must surface problem for Retry card", vm.state.value.problem)
        assertTrue("genuine live account failure must not retain stale rows", vm.state.value.rows.isEmpty())

        // Once the session later suspends and resumes with Core healthy, recovery is automatic without tapping Retry.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        runCurrent()
        accounts.listing = { accounts.catalog }
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertNull(vm.state.value.problem)
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("c1", "c2"), vm.state.value.rows.map { it.id })
    }
}
