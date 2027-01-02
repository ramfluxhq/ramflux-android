// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.agents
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
import org.ramflux.designsystem.uiText
import org.ramflux.feature.agents.impl.R

@OptIn(ExperimentalCoroutinesApi::class)
class AgentsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.open(
        repo: FakeAgentDirectory = FakeAgentDirectory(),
        accounts: FakeAgentAccounts = FakeAgentAccounts(),
        session: FakeAgentSession = FakeAgentSession()
    ): AgentsViewModel {
        val vm = AgentsViewModel(repo, accounts, session)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(AgentsAction.Visible(true))
        settle()
        return vm
    }

    /** The filter runs on Dispatchers.Default; wait until its result is published. */
    private fun TestScope.settle() {
        runCurrent()
        Thread.sleep(SETTLE_MS)
        runCurrent()
    }

    @Test fun directoryListsAgentsAndFiltersOnlyLoadedRows() = runTest(timeout = 5.seconds) {
        val vm = open()
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })
        vm.onAction(AgentsAction.Query("at"))
        settle()
        assertEquals(listOf("atlas"), vm.state.value.rows.map { it.id })
        vm.onAction(AgentsAction.Query("zzz"))
        settle()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals(3, vm.state.value.loadedCount)
    }

    @Test fun fiftyThousandAgentSourceStaysWindowedInBothDirections() = runTest(timeout = 60.seconds) {
        val repo = FakeAgentDirectory().apply { records = List(50_000) { agentRecord("agent-$it") } }
        val vm = open(repo)
        val started = System.nanoTime()
        var slowest = 0L
        var pages = 1
        while (vm.state.value.hasMore && pages < 6_250) {
            val before = System.nanoTime()
            vm.onAction(AgentsAction.More())
            runCurrent()
            slowest = maxOf(slowest, System.nanoTime() - before)
            pages++
            assertTrue(vm.state.value.loadedCount <= 96)
        }
        settle()
        val total = (System.nanoTime() - started) / 1_000_000
        println("agents 50k: $pages pages of 8 in $total ms, slowest page ${slowest / 1_000_000} ms, window ${vm.state.value.loadedCount}")
        assertEquals(6_250, pages)
        assertEquals("agent-49999", vm.state.value.rows.last().id)
        assertTrue(vm.state.value.hasBefore)
        vm.onAction(AgentsAction.More(forward = false))
        settle()
        assertEquals("agent-49896", vm.state.value.rows.first().id)
        assertTrue(vm.state.value.loadedCount <= 96)
    }

    @Test fun refreshAsksWatchAndReloadsOnlyWhenSomethingChanged() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory()
        val vm = open(repo)
        val reads = repo.cursors.size
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals(1, repo.watches)
        assertEquals(reads, repo.cursors.size)
        repo.changed = listOf(agentRecord("nova", "Nova renamed"))
        repo.records = listOf(agentRecord("nova", "Nova renamed"))
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals(reads + 1, repo.cursors.size)
        assertEquals("Nova renamed", vm.state.value.rows.single().name)
    }

    @Test fun editAndDeleteNeedHostConfirmationAndDeleteStatesWhatStays() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory()
        val vm = open(repo)
        vm.onAction(AgentsAction.Select("nova"))
        settle()
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        vm.onAction(AgentsAction.Edit)
        vm.onAction(AgentsAction.Name("Nova 2"))
        vm.onAction(AgentsAction.Responsibility(" "))
        vm.onAction(AgentsAction.Save)
        settle()
        assertNotNull(vm.state.value.responsibilityIssue)
        assertNull(vm.state.value.review)
        vm.onAction(AgentsAction.Responsibility("Plans"))
        vm.onAction(AgentsAction.Save)
        settle()
        assertNotNull(vm.state.value.review)
        assertTrue(repo.edits.isEmpty())
        vm.onAction(AgentsAction.Deny)
        settle()
        assertTrue(repo.edits.isEmpty())
        vm.onAction(AgentsAction.Save)
        vm.onAction(AgentsAction.Confirm)
        settle()
        assertEquals("nova" to AgentPersona("Nova 2", "orbit", "Plans"), repo.edits.single())
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        assertEquals("Nova 2", vm.state.value.selected?.row?.name)
        vm.onAction(AgentsAction.Delete)
        settle()
        assertNotNull(vm.state.value.review)
        assertTrue(repo.deletes.isEmpty())
        vm.onAction(AgentsAction.Confirm)
        settle()
        assertEquals(listOf("nova"), repo.deletes)
        assertEquals(AgentsPage.LIST, vm.state.value.page)
        assertFalse(vm.state.value.rows.any { it.id == "nova" })
        assertNotNull(vm.state.value.notice)
    }

    @Test fun aPrxFieldRefusalNamesTheKnownFieldOrSaysAValueWasRejectedNeverTheKey() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory()
        val vm = open(repo)
        vm.onAction(AgentsAction.Select("nova"))
        settle()
        fun refusedWith(cause: String?): UiText? {
            repo.editRefusal = ClientProblem(
                ClientFailureKind.FAILED,
                1,
                ClientOutcome.REFUSED,
                statusName = "field_invalid",
                check = "field_invalid",
                cause = cause
            )
            vm.onAction(AgentsAction.Edit)
            vm.onAction(AgentsAction.Name("Nova 2"))
            vm.onAction(AgentsAction.Responsibility("Plans"))
            vm.onAction(AgentsAction.Save)
            settle()
            vm.onAction(AgentsAction.Confirm)
            settle()
            return vm.state.value.problem
        }
        assertEquals(
            uiText(R.string.agents_field_not_accepted, uiText(R.string.agents_name)),
            refusedWith("field_invalid invalid config value for profile.display_name")
        )
        assertEquals(
            uiText(R.string.agents_field_not_accepted, uiText(R.string.agents_field_instructions)),
            refusedWith("system_prompt is too long")
        )
        assertEquals(uiText(R.string.agents_value_rejected), refusedWith("field_invalid"))
        assertEquals(uiText(R.string.agents_value_rejected), refusedWith(null))
        assertTrue(repo.edits.isEmpty())
    }

    @Test fun messageOpensTheExistingConversationOrExplainsThereIsNone() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory()
        val vm = open(repo)
        val events = mutableListOf<AgentsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(AgentsAction.Select("nova"))
        settle()
        vm.onAction(AgentsAction.Message)
        settle()
        assertEquals(listOf(AgentsEvent.OpenChat("a", "dm:nova")), events)
        repo.dm = null
        vm.onAction(AgentsAction.Message)
        settle()
        assertEquals(1, events.size)
        assertNotNull(vm.state.value.notice)
    }

    @Test fun pendingCreationWithoutHashIsReadOnlyAndFailedReadIsNotAnEmptyDirectory() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory().apply {
            waiting = PendingAgentCreation("request-1", "authorization_pending", "new", "Planner", 2_000_000_000)
        }
        val vm = open(repo)
        assertEquals("Planner", vm.state.value.pending?.name)
        assertEquals(false, vm.state.value.pending?.canDecide)
        repo.listing = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) }
        val failing = open(repo)
        assertFalse(failing.state.value.loaded)
        assertNotNull(failing.state.value.problem)
    }

    @Test fun pendingCreationWithHashCanBeApprovedAndDeclinedAfterConfirmation() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory().apply {
            waiting = PendingAgentCreation("request-1", "authorization_pending", "new", "Planner", 2_000_000_000, "hash-1")
        }
        val vm = open(repo)
        assertEquals(true, vm.state.value.pending?.canDecide)
        vm.onAction(AgentsAction.ApprovePending)
        settle()
        assertNotNull(vm.state.value.review)
        assertTrue(repo.decisions.isEmpty())
        vm.onAction(AgentsAction.Confirm)
        settle()
        assertEquals(listOf(Triple("request-1", "hash-1", true)), repo.decisions)
        assertNull(vm.state.value.pending)
        assertEquals(uiText(R.string.agents_pending_approved), vm.state.value.notice)

        repo.waiting = PendingAgentCreation("request-2", "authorization_pending", "new-2", "Scout", 2_000_000_000, "hash-2")
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals("Scout", vm.state.value.pending?.name)
        vm.onAction(AgentsAction.DeclinePending)
        settle()
        vm.onAction(AgentsAction.Confirm)
        settle()
        assertEquals(Triple("request-2", "hash-2", false), repo.decisions.last())
        assertNull(vm.state.value.pending)
        assertEquals(uiText(R.string.agents_pending_declined), vm.state.value.notice)
    }

    @Test fun lockedAccountAndClosedSessionConcealAgents() = runTest(timeout = 5.seconds) {
        val accounts = FakeAgentAccounts().apply { result = ClientResult.Ready(AccountCatalog(emptyList(), null)) }
        val session = FakeAgentSession()
        val vm = open(accounts = accounts, session = session)
        assertTrue(vm.state.value.accountRequired)
        assertTrue(vm.state.value.rows.isEmpty())
        session.background()
        settle()
        assertTrue(vm.state.value.rows.isEmpty())
        assertNotNull(vm.state.value.problem)
    }

    @Test fun visibleFalsePreservesNavigationStateAndBlankLabelNeverLeaksAccountId() = runTest(timeout = 5.seconds) {
        val accounts = FakeAgentAccounts().apply {
            result = ClientResult.Ready(
                AccountCatalog(listOf(AccountSummary("secret-acct-id", "  ", true, "unlocked")), "secret-acct-id")
            )
        }
        val vm = open(accounts = accounts)
        assertNull(vm.state.value.account)
        vm.onAction(AgentsAction.Select("nova"))
        settle()
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        assertEquals("nova", vm.state.value.selected?.row?.id)

        vm.onAction(AgentsAction.Delete)
        settle()
        assertEquals("", vm.state.value.review?.account)
        vm.onAction(AgentsAction.Deny)
        settle()

        // Visible(false) must cancel background jobs WITHOUT wiping page/selected/rows.
        vm.onAction(AgentsAction.Visible(false))
        settle()
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        assertEquals("nova", vm.state.value.selected?.row?.id)
        assertEquals(3, vm.state.value.rows.size)
    }

    @Test fun unnamedHostedStubDoesNotLeakAnchorAndHandlesAgentNotFoundGracefully() = runTest(timeout = 5.seconds) {
        val rawAnchor = "8RhfVrE9rW-hosted-stub-anchor"
        val hostedStub = AgentSummary(
            anchor = rawAnchor,
            persona = AgentPersona(name = "  ", avatar = "", responsibility = "  "),
            lifecycle = AgentLifecycle.ACTIVE,
            role = "",
            access = AgentAccess(dm = "", groupInviters = "", allowedHumans = 0)
        )
        val namedBlankAccess = AgentSummary(
            anchor = "named-blank-access",
            persona = AgentPersona(name = "Atlas", avatar = "gem", responsibility = "Planner"),
            lifecycle = AgentLifecycle.ACTIVE,
            role = "named",
            access = AgentAccess(dm = "", groupInviters = "", allowedHumans = 0)
        )
        val repo = FakeAgentDirectory().apply {
            records = listOf(hostedStub, namedBlankAccess)
            getFailure = { anchor ->
                if (anchor == rawAnchor) {
                    ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "agent_not_found")
                } else {
                    null
                }
            }
        }
        val vm = open(repo)
        val stubRow = vm.state.value.rows.first { it.id == rawAnchor }
        assertEquals("", stubRow.name)
        assertEquals("", stubRow.responsibility)

        // Selecting a hosted-only row whose agent.get returns agent_not_found keeps selected intact and sets syncing notice.
        vm.onAction(AgentsAction.Select(rawAnchor))
        settle()
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        assertEquals(rawAnchor, vm.state.value.selected?.row?.id)
        assertEquals("", vm.state.value.selected?.row?.name)
        assertTrue(vm.state.value.selectedSyncing)
        assertEquals(uiText(R.string.agents_syncing_details), vm.state.value.notice)
        assertNull(vm.state.value.problem)
        assertEquals(uiText(R.string.agents_status_syncing), vm.state.value.selected?.directMessages)
        assertEquals(uiText(R.string.agents_status_syncing), vm.state.value.selected?.groupInvitations)
        assertEquals(uiText(R.string.agents_status_syncing), vm.state.value.selected?.role)

        // Edit is blocked while syncing; Delete stays available and does not leak raw anchor.
        vm.onAction(AgentsAction.Edit)
        settle()
        assertEquals(AgentsPage.PROFILE, vm.state.value.page)
        assertEquals("", vm.state.value.name)

        vm.onAction(AgentsAction.Delete)
        settle()
        assertEquals("", vm.state.value.review?.target)
        vm.onAction(AgentsAction.Deny)
        settle()

        // Negative control 1: a different agent.get failure sets problem and does not enter syncing notice state.
        vm.onAction(AgentsAction.Back)
        settle()
        assertFalse(vm.state.value.selectedSyncing)
        repo.getFailure = { anchor ->
            if (anchor == rawAnchor) {
                ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = "transport_unavailable")
            } else {
                null
            }
        }
        vm.onAction(AgentsAction.Select(rawAnchor))
        settle()
        assertFalse(vm.state.value.selectedSyncing)
        assertNull(vm.state.value.notice)
        assertNotNull(vm.state.value.problem)

        // Negative control 2: when agent.get succeeds for an unnamed agent, Edit does not prefill raw anchor.
        vm.onAction(AgentsAction.Back)
        repo.getFailure = null
        vm.onAction(AgentsAction.Select(rawAnchor))
        settle()
        assertFalse(vm.state.value.selectedSyncing)
        vm.onAction(AgentsAction.Edit)
        settle()
        assertEquals(AgentsPage.EDIT, vm.state.value.page)
        assertEquals("", vm.state.value.name)

        // Negative control 3: a named agent with blank access still shows unknown rather than syncing.
        vm.onAction(AgentsAction.Back)
        vm.onAction(AgentsAction.Back)
        vm.onAction(AgentsAction.Select("named-blank-access"))
        settle()
        assertEquals(uiText(R.string.agents_status_unknown), vm.state.value.selected?.directMessages)
        assertEquals(uiText(R.string.agents_status_unknown), vm.state.value.selected?.groupInvitations)
    }

    @Test fun pendingCreationPropagatesDecodedModelResponsibilityAndDesktopDeviceId() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory().apply {
            waiting = PendingAgentCreation(
                requestId = "request-meta",
                state = "authorization_pending",
                anchor = "new",
                name = "Planner",
                expiresAt = 2_000_000_000,
                requestHash = "hash-meta",
                responsibility = "Triages PRs",
                provider = "acme",
                model = "reasoner-1",
                desktopDeviceId = "desk-42"
            )
        }
        val vm = open(repo)
        val pending = vm.state.value.pending!!
        assertEquals("acme / reasoner-1", pending.model)
        assertEquals("Triages PRs", pending.responsibility)
        assertEquals("desk-42", pending.desktopDeviceId)

        repo.waiting = repo.waiting?.copy(provider = null, model = "gpt-5")
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals("gpt-5", vm.state.value.pending?.model)
    }

    @Test fun slowOrFailingPendingCreationNeverSticksAgentsOnSkeleton() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<ClientResult<PendingAgentCreation?>>()
        val repo = FakeAgentDirectory().apply {
            pendingHandler = { gate.await() }
        }
        val vm = open(repo)
        // Even while agent.operation.get is still suspended, agent.list rows MUST already be loaded and visible!
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })
        assertNull(vm.state.value.pending)

        // Completing pendingCreation updates pending asynchronously without disturbing the loaded list.
        gate.complete(
            ClientResult.Ready(
                PendingAgentCreation("req-async", "authorization_pending", "a1", "AsyncBot", 2_000_000_000, "hash-async")
            )
        )
        settle()
        assertEquals("AsyncBot", vm.state.value.pending?.name)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })

        // If pendingCreation fails with account_command_backpressure, the loaded agent list stays intact (never reverts to skeleton).
        val failingRepo = FakeAgentDirectory().apply {
            pendingHandler = {
                ClientResult.Failed(
                    ClientProblem(
                        ClientFailureKind.FAILED,
                        15,
                        ClientOutcome.NONE,
                        statusName = "account_command_backpressure",
                        check = "account_command_backpressure"
                    )
                )
            }
        }
        val vmFailedPending = open(failingRepo)
        assertTrue(vmFailedPending.state.value.loaded)
        assertFalse(vmFailedPending.state.value.loading)
        assertNull(vmFailedPending.state.value.problem)
        assertEquals(listOf("nova", "atlas", "mira"), vmFailedPending.state.value.rows.map { it.id })
    }

    @Test fun sameAccountRevisionPreservesLoadedListWhileAccountSwitchOrLockResets() = runTest(timeout = 5.seconds) {
        val repo = FakeAgentDirectory()
        val accounts = FakeAgentAccounts()
        val vm = open(repo, accounts = accounts)
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })

        // Track every intermediate loaded state during a same-account revision emission: must NEVER drop back to loaded=false.
        val observedLoaded = mutableListOf<Boolean>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect { observedLoaded += it.loaded }
        }
        accounts.revisionFeed.tryEmit(2)
        settle()
        assertTrue("same-account revision must never flash back to unloaded skeleton", observedLoaded.all { it })
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })
        assertTrue("same-account revision refreshes via agent.watch", repo.watches >= 1)
        collector.cancel()

        // Sensitivity control 1: switching to a DIFFERENT unlocked account MUST reset and reload that account's agents.
        repo.records = listOf(agentRecord("orion", "Orion"))
        accounts.result = ClientResult.Ready(
            AccountCatalog(
                listOf(
                    AccountSummary("a", "Work", true, "unlocked"),
                    AccountSummary("b", "Personal", true, "unlocked")
                ),
                "b"
            )
        )
        accounts.revisionFeed.tryEmit(3)
        settle()
        assertTrue(vm.state.value.loaded)
        assertEquals("Personal", vm.state.value.account)
        assertEquals(listOf("orion"), vm.state.value.rows.map { it.id })

        // Sensitivity control 2: locking the active account MUST clear all agent rows immediately.
        accounts.result = ClientResult.Ready(
            AccountCatalog(listOf(AccountSummary("b", "Personal", false, "locked")), null)
        )
        accounts.revisionFeed.tryEmit(4)
        settle()
        assertFalse(vm.state.value.loaded)
        assertTrue(vm.state.value.accountRequired)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun refreshReopensFailedSessionAndRecoversAgentList() = runTest(timeout = 5.seconds) {
        val session = FakeAgentSession()
        val vm = open(session = session)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })

        session.status.value = ClientSnapshot(ClientPhase.OPENING, generation = 1)
        settle()
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals(0, session.foregroundCalls)

        session.status.value = ClientSnapshot(ClientPhase.FAILED, generation = 1)
        session.onForeground = { session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 2) }
        settle()
        assertNotNull(vm.state.value.problem)

        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals(1, session.foregroundCalls)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })
    }

    @Test fun suspendResumeRaceSkipsNoClientCallsAndAutoRecoversWhileLiveOpenFailureSurfaces() = runTest(timeout = 5.seconds) {
        val noClient = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, -1, ClientOutcome.NONE))
        val repo = FakeAgentDirectory()
        val accounts = FakeAgentAccounts()
        val session = FakeAgentSession()
        val vm = open(repo, accounts, session)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })

        // Suspend: ON_RESUME -> Refresh during suspend window must not fire account.list or paint error.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        accounts.result = noClient
        settle()
        val readsBeforeWindow = accounts.reads
        val watchesBeforeWindow = repo.watches
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertEquals("must not fire account.list while suspended", readsBeforeWindow, accounts.reads)
        assertEquals("must not fire agent.watch while suspended", watchesBeforeWindow, repo.watches)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("nova", "atlas", "mira"), vm.state.value.rows.map { it.id })

        // Resume completes (suspended: true -> false, same generation): auto-refreshes with ZERO manual Retry.
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        repo.changed = listOf(agentRecord("nova", "Nova resumed"))
        repo.records = listOf(agentRecord("nova", "Nova resumed"))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        settle()
        assertNull(vm.state.value.problem)
        assertEquals(listOf("Nova resumed"), vm.state.value.rows.map { it.name })

        // Negative control: genuine failure while already OPEN && !suspended MUST surface error state.
        accounts.result = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "unexpected_fault")
        )
        repo.changed = listOf(agentRecord("nova", "Trigger read"))
        vm.onAction(AgentsAction.Refresh)
        settle()
        assertNotNull("genuine live error must surface problem on Agents tab", vm.state.value.problem)

        // Recovery after a suspend -> resume cycle clears the prior error automatically without manual Retry.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        settle()
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        repo.changed = emptyList()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        settle()
        assertNull(vm.state.value.problem)
        assertEquals(listOf("Nova resumed"), vm.state.value.rows.map { it.name })
    }

    @Test fun cachedFirstPageRendersImmediatelyBeforeAgentPageCompletes() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        val cachedRecord = agentRecord("nova", "Cached Nova")
        val accounts = object : AccountAccessRepository by FakeAgentAccounts() {
            override fun cachedActiveAccount(): AccountSummary = AccountSummary("a", "Work", true, "unlocked")
        }
        val repo = object : AgentDirectoryRepository by FakeAgentDirectory() {
            override fun cachedFirstPage(account: String): AgentPage? =
                if (account == "a") AgentPage(WindowedPage(listOf(cachedRecord), null, null), "j0") else null

            override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> {
                gate.await()
                return ClientResult.Ready(AgentPage(WindowedPage(listOf(agentRecord("nova", "Fresh Nova")), null, null), "j1"))
            }
        }
        val vm = AgentsViewModel(repo, accounts, FakeAgentSession())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(AgentsAction.Visible(true))
        runCurrent()

        // Frame 0 BEFORE suspended agentPage returns: cached agent row is rendered with zero skeleton flash!
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("Cached Nova"), vm.state.value.rows.map { it.name })

        gate.complete(Unit)
        settle()
        assertEquals(listOf("Fresh Nova"), vm.state.value.rows.map { it.name })
    }

    private companion object {
        const val SETTLE_MS = 30L
    }
}
