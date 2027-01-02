// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts
import java.util.Base64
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
import org.ramflux.designsystem.*
import org.ramflux.designsystem.kit.ContactCardQrKind
import org.ramflux.feature.contacts.impl.R
@OptIn(ExperimentalCoroutinesApi::class)
class ContactsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }
    private fun TestScope.observe(vm: ContactsViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    private fun TestScope.requestVm(
        repo: FakeContactDirectory,
        accounts: FakeContactsAccounts = FakeContactsAccounts(),
        session: FakeContactsSession = FakeContactsSession()
    ): ContactsViewModel {
        repo.capability = ClientResult.Ready(Unit)
        repo.requestReading = { ClientResult.Ready(listOf(inbound())) }
        val vm = ContactsViewModel(repo, accounts, session)
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
        runCurrent()
        vm.onAction(ContactsAction.Select("request"))
        return vm
    }

    @Test fun removeBlockAndUnblockActOnTheLinkAfterConfirmationAndReturnToTheList() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(ContactSummary("link", "peer", "Name", false, "root"))) }
            blockedReading = { ClientResult.Ready(listOf(ContactSummary("gone", "other", "Other", false, "root2"))) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Select("link"))
        vm.onAction(ContactsAction.Operate(ContactOperation.UNBLOCK))
        runCurrent()
        assertNull(vm.state.value.approval)
        vm.onAction(ContactsAction.Operate(ContactOperation.REMOVE))
        runCurrent()
        assertEquals(listOf("Name"), vm.state.value.approval?.targets)
        assertEquals(uiText(R.string.contacts_remove_explanation), vm.state.value.approval?.explanation)
        vm.onAction(ContactsAction.Confirm)
        runCurrent()
        assertEquals(
            ContactCommand("a", repo.submitted.single().operationId, ContactOperation.REMOVE, "link", "peer"),
            repo.submitted.single()
        )
        assertEquals(ContactsPage.LIST, vm.state.value.page)
        vm.onAction(ContactsAction.Tab(ContactsTab.BLOCKED))
        runCurrent()
        vm.onAction(ContactsAction.Select("gone"))
        vm.onAction(ContactsAction.Operate(ContactOperation.REMOVE))
        runCurrent()
        assertNull(vm.state.value.approval)
        vm.onAction(ContactsAction.Operate(ContactOperation.UNBLOCK))
        runCurrent()
        vm.onAction(ContactsAction.Confirm)
        runCurrent()
        assertEquals(ContactOperation.UNBLOCK to "gone", repo.submitted.last().let { it.operation to it.target })
    }

    @Test fun fiftyThousandRowSourceStaysWindowedAndLiveChangesReloadWhileVisible() = runTest(timeout = 20.seconds) {
        val rows = List(50_000) { ContactSummary("link-$it", "peer-$it", "Name $it", it % 3 == 0, "root-$it") }
        val repo = FakeContactDirectory().apply { reading = { ClientResult.Ready(rows) } }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        val started = System.nanoTime()
        var slowest = 0L
        repeat(499) {
            val before = System.nanoTime()
            vm.onAction(ContactsAction.LoadMore)
            runCurrent()
            slowest = maxOf(slowest, System.nanoTime() - before)
            assertTrue(vm.state.value.rows.size <= 600)
        }
        val total = (System.nanoTime() - started) / 1_000_000
        println("contacts 50k: 500 pages in $total ms, slowest page ${slowest / 1_000_000} ms, window ${vm.state.value.rows.size}")
        assertEquals("link-49999", vm.state.value.rows.last().id)
        assertFalse(vm.state.value.hasMore)
        assertTrue(vm.state.value.hasBefore)
        vm.onAction(ContactsAction.LoadPrevious)
        runCurrent()
        assertEquals("link-49300", vm.state.value.rows.first().id)
        assertTrue(vm.state.value.rows.size <= 600)
        assertEquals(0, repo.watchers)
        vm.onAction(ContactsAction.Visible(true))
        runCurrent()
        assertEquals(1, repo.watchers)
        val reads = repo.reads
        repo.live.emit(ClientResult.Ready(ContactChange.CONTACTS))
        runCurrent()
        assertEquals(reads + 1, repo.reads)
        assertEquals(null, repo.cursors.last())
        repo.live.emit(ClientResult.Ready(ContactChange.RELOAD))
        runCurrent()
        vm.onAction(ContactsAction.Visible(false))
        runCurrent()
        assertEquals(0, repo.watchers)
    }

    @Test fun hostDenialNeverSubmitsAndSingleConfirmationBindsExactTarget() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory()
        val vm = requestVm(repo)
        vm.onAction(ContactsAction.Operate(ContactOperation.ACCEPT))
        runCurrent()
        assertEquals(listOf("Name"), vm.state.value.approval?.targets)
        vm.onAction(ContactsAction.Deny)
        runCurrent()
        assertTrue(repo.submitted.isEmpty())
        vm.onAction(ContactsAction.Operate(ContactOperation.ACCEPT))
        runCurrent()
        assertTrue(repo.submitted.isEmpty())
        runCurrent()
        assertTrue(repo.submitted.isEmpty())
        vm.onAction(ContactsAction.Confirm)
        runCurrent()
        val command = repo.submitted.single()
        assertEquals("a", command.account)
        assertEquals("request", command.target)
        assertEquals("peer", command.principal)
        assertFalse(command.operationId.isBlank())
        assertNotNull(vm.state.value.operationNotice)
        assertEquals(listOf("request"), vm.state.value.rows.map { it.id })
    }

    @Test fun unknownOutcomeDoesNotRemoveRequestOrGrantConversationAndShowsOriginalOperationIdentity() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            submitting = { ClientResult.Failed(ClientProblem(ClientFailureKind.SHUTDOWN_PENDING, 10, ClientOutcome.UNKNOWN)) }
        }
        val vm = requestVm(repo)
        vm.onAction(ContactsAction.Operate(ContactOperation.DECLINE))
        runCurrent()
        runCurrent()
        vm.onAction(ContactsAction.Confirm)
        runCurrent()
        assertEquals(listOf("request"), vm.state.value.rows.map { it.id })
        assertNull(vm.state.value.operationNotice)
        assertEquals(uiText(R.string.contacts_unknown_operation, UiText.Data(repo.submitted.single().operationId)), vm.state.value.problem)
    }

    @Test fun accountChangeOrSessionCloseInvalidatesPreparedApprovalBeforeAnyNativeSubmission() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory()
        val accounts = FakeContactsAccounts()
        val session = FakeContactsSession()
        val vm = requestVm(repo, accounts, session)
        vm.onAction(ContactsAction.Operate(ContactOperation.BLOCK))
        runCurrent()
        runCurrent()
        accounts.result = ClientResult.Ready(AccountCatalog(emptyList(), null))
        vm.onAction(ContactsAction.Confirm)
        runCurrent()
        assertTrue(repo.submitted.isEmpty())
        assertNull(vm.state.value.approval)
        session.background()
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun filteringIsDebouncedAndReadThroughTheWindowedSource() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply { reading = { ClientResult.Ready(listOf(ContactSummary("one", "peer", "Name", false))) } }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        val reads = repo.reads
        vm.onAction(ContactsAction.Query("mis"))
        vm.onAction(ContactsAction.Query("missing"))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(reads, repo.reads)
        advanceTimeBy(300)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals(reads + 1, repo.reads)
        vm.onAction(ContactsAction.Query(""))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("one"), vm.state.value.rows.map { it.id })
    }

    @Test fun failedReadIsDistinctFromEmptyAndRefreshRecovers() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            reading = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        assertFalse(vm.state.value.loaded)
        assertNotNull(vm.state.value.problem)
        repo.reading = { ClientResult.Ready(emptyList()) }
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertNull(vm.state.value.problem)
    }

    @Test fun requestsKeepDirectionExactCountExpiryAndNoAutomaticContactOrChat() = runTest(timeout = 5.seconds) {
        val request = inbound()
        val repo = FakeContactDirectory().apply {
            requestReading = {
                ClientResult.Ready(
                    listOf(
                        request,
                        request.copy(id = "sent", direction = RequestDirection.OUTBOUND, status = ContactRequestStatus.ACCEPTED)
                    )
                )
            }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
        runCurrent()
        assertEquals(listOf("request"), vm.state.value.rows.map { it.id })
        assertEquals(UiText.Quantity(R.plurals.contacts_messages, ULong.MAX_VALUE), vm.state.value.rows.single().count)
        assertEquals(UiText.DateTime(1700000000), vm.state.value.rows.single().expires)
        vm.onAction(ContactsAction.Tab(ContactsTab.SENT))
        runCurrent()
        assertEquals(listOf("sent"), vm.state.value.rows.map { it.id })
        assertEquals(uiText(R.string.contacts_accepted), vm.state.value.rows.single().status)
    }

    @Test fun unavailableActionsDoNotRemoveRequestsOrInventSuccessAndKeepAddDraft() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply { requestReading = { ClientResult.Ready(listOf(inbound())) } }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
        runCurrent()
        vm.onAction(ContactsAction.Select("request"))
        for (operation in listOf(
            ContactOperation.ACCEPT,
            ContactOperation.DECLINE,
            ContactOperation.BLOCK,
            ContactOperation.REPORT,
            ContactOperation.REPLY
        )) {
            vm.onAction(ContactsAction.Operate(operation))
            runCurrent()
            assertNotNull(vm.state.value.unavailable)
            assertEquals(1, vm.state.value.rows.size)
        }
        vm.onAction(ContactsAction.Page(ContactsPage.ADD))
        vm.onAction(ContactsAction.Address("Peer draft"))
        vm.onAction(ContactsAction.Operate(ContactOperation.ADD))
        runCurrent()
        assertEquals("Peer draft", vm.state.value.address)
        assertFalse(vm.state.value.toString().contains("Peer draft"))
    }

    @Test fun accountChangeDuringReadDiscardsPrivateRowsAndNeverSelectsFirstAccount() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val accounts = FakeContactsAccounts()
        val repo = FakeContactDirectory().apply {
            reading = {
                barrier.await()
                ClientResult.Ready(listOf(ContactSummary("private", "peer", "Name", false)))
            }
        }
        val vm = ContactsViewModel(repo, accounts, FakeContactsSession())
        observe(vm)
        runCurrent()
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("other", "Other", true, "unlocked")), "other"))
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertNotNull(vm.state.value.problem)
        assertNull(vm.state.value.accountLabel)
    }

    @Test fun failedAccountReadIsNotMissingAccountAndStopsDirectoryReads() = runTest(timeout = 5.seconds) {
        val accounts = FakeContactsAccounts().apply {
            result = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        }
        val repo = FakeContactDirectory()
        val vm = ContactsViewModel(repo, accounts, FakeContactsSession())
        observe(vm)
        runCurrent()
        assertNotNull(vm.state.value.problem)
        assertFalse(vm.state.value.accountRequired)
        assertEquals(0, repo.reads)
        accounts.result = ClientResult.Ready(AccountCatalog(emptyList(), null))
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.accountRequired)
        assertEquals(0, repo.reads)
    }

    @Test fun lateOldTabAndSessionCloseCannotRevealRowsAndRefreshIsDeduplicated() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val session = FakeContactsSession()
        val repo = FakeContactDirectory().apply {
            reading = {
                withContext(NonCancellable) { barrier.await() }
                ClientResult.Ready(listOf(ContactSummary("old", "peer", "Name", false)))
            }
            requestReading = { ClientResult.Ready(listOf(inbound())) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), session)
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertEquals(1, repo.reads)
        vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
        runCurrent()
        barrier.complete(Unit)
        runCurrent()
        assertEquals(listOf("request"), vm.state.value.rows.map { it.id })
        session.background()
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertNull(vm.state.value.selected)
    }

    @Test fun batchOnlySelectsRealInboundRowsAndNavigationIsOneShot() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply { requestReading = { ClientResult.Ready(listOf(inbound())) } }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        vm.onAction(ContactsAction.Tab(ContactsTab.STRANGERS))
        runCurrent()
        vm.onAction(ContactsAction.Page(ContactsPage.BATCH))
        vm.onAction(ContactsAction.Toggle("invented"))
        assertTrue(vm.state.value.selectedIds.isEmpty())
        vm.onAction(ContactsAction.Toggle("request"))
        vm.onAction(ContactsAction.Operate(ContactOperation.BATCH_DECLINE))
        runCurrent()
        assertEquals(setOf("request"), vm.state.value.selectedIds)
        assertNotNull(vm.state.value.unavailable)
        val events = mutableListOf<ContactsEvent>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ContactsAction.Back)
        vm.onAction(ContactsAction.Back)
        runCurrent()
        assertEquals(listOf(ContactsEvent.Back), events)
        collector.cancel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()
        assertEquals(1, events.size)
    }

    @Test fun messageOpensTheContactsDirectConversationAndKeepsTheProfile() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(ContactSummary("link", "peer", "Name", false, "root"))) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        val events = mutableListOf<ContactsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ContactsAction.Select("link"))
        vm.onAction(ContactsAction.Message)
        runCurrent()
        assertEquals(listOf("root"), repo.conversationRoots)
        assertEquals(1, events.size)
        assertTrue(events.single() is ContactsEvent.OpenChat)
        assertEquals("dm:peer", (events.single() as ContactsEvent.OpenChat).conversation)
        assertEquals(ContactsPage.DETAIL, vm.state.value.page)
        repo.conversationResult = ClientResult.Ready(null)
        vm.onAction(ContactsAction.Message)
        runCurrent()
        assertEquals(1, events.size)
        assertEquals(uiText(R.string.contacts_no_conversation), vm.state.value.unavailable)
    }

    @Test fun myCardPageEncodesCompactPrincipalForLargeV3CardAndUpgradesWhenUsernameClaimed() = runTest(timeout = 5.seconds) {
        val principal = "principal-AbCdEf0123456789_-AbCdEf0123456789_-AbCdEf0"
        val json = """{"body":{"principal_id":"$principal","cert":"${"K".repeat(9_500)}"}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val repo = FakeContactDirectory().apply {
            ownCardResult = ClientResult.Ready(OwnContactCard("ramflux-card:v3:$encoded", "ramflux://contact/v3/$encoded"))
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()

        vm.onAction(ContactsAction.Page(ContactsPage.MY_CARD))
        runCurrent()
        val card = vm.state.value.myCard
        assertFalse(card.loading)
        assertFalse(card.failed)
        assertEquals(ContactCardQrKind.PRINCIPAL_ID, card.qrKind)
        assertEquals(principal, card.qrPayload)
        assertTrue(card.qrModules > 0)

        val security = object : AccountSecurityRepository by UnavailableAccountSecurityRepository {
            override suspend fun usernameStatus(account: String) = ClientResult.Ready(UsernameState("alice"))
        }
        val vmWithUsername = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession(), security = security)
        observe(vmWithUsername)
        runCurrent()
        vmWithUsername.onAction(ContactsAction.Page(ContactsPage.MY_CARD))
        runCurrent()
        val cardWithUsername = vmWithUsername.state.value.myCard
        assertEquals(ContactCardQrKind.USERNAME, cardWithUsername.qrKind)
        assertEquals("@alice", cardWithUsername.qrPayload)
        assertEquals("alice", cardWithUsername.username)
        assertEquals("ramflux://contact/v3/$encoded", cardWithUsername.cardLink)
        assertTrue(cardWithUsername.qrModules > 0)

        val pendingSecurity = object : AccountSecurityRepository by UnavailableAccountSecurityRepository {
            override suspend fun usernameStatus(account: String) = ClientResult.Ready(UsernameState("alice", state = "pending"))
        }
        val vmPending = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession(), security = pendingSecurity)
        observe(vmPending)
        runCurrent()
        vmPending.onAction(ContactsAction.Page(ContactsPage.MY_CARD))
        runCurrent()
        assertEquals(null, vmPending.state.value.myCard.username)
        assertEquals(ContactCardQrKind.PRINCIPAL_ID, vmPending.state.value.myCard.qrKind)
    }

    @Test fun callActionEmitsOpenCallForAcceptedContact() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(ContactSummary("link", "peer", "Name", false, "root"))) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        runCurrent()
        val events = mutableListOf<ContactsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ContactsAction.Select("link"))
        vm.onAction(ContactsAction.Call)
        runCurrent()
        assertEquals(listOf(ContactsEvent.OpenCall("a", "dm:peer")), events)
    }

    @Test fun refreshReopensFailedSessionAndRecoversContactList() = runTest(timeout = 5.seconds) {
        val repo = FakeContactDirectory().apply {
            reading = { ClientResult.Ready(listOf(ContactSummary("link", "peer", "Name", false, "root"))) }
        }
        val session = FakeContactsSession()
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), session)
        observe(vm)
        runCurrent()
        assertEquals(listOf("link"), vm.state.value.rows.map { it.id })

        session.status.value = ClientSnapshot(ClientPhase.OPENING, generation = 1)
        runCurrent()
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertEquals(0, session.foregroundCalls)

        session.status.value = ClientSnapshot(ClientPhase.FAILED, generation = 1)
        session.onForeground = { session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 2) }
        runCurrent()
        assertNotNull(vm.state.value.problem)

        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertEquals(1, session.foregroundCalls)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("link"), vm.state.value.rows.map { it.id })
    }

    @Test fun suspendResumeRaceSkipsNoClientCallsAndAutoRecoversWhileLiveOpenFailureSurfaces() = runTest(timeout = 5.seconds) {
        val noClient = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, -1, ClientOutcome.NONE))
        var contacts = listOf(ContactSummary("link", "peer", "Name", false, "root"))
        val repo = FakeContactDirectory().apply {
            reading = { ClientResult.Ready(contacts) }
        }
        val accounts = FakeContactsAccounts()
        val session = FakeContactsSession()
        val vm = ContactsViewModel(repo, accounts, session)
        observe(vm)
        vm.onAction(ContactsAction.Visible(true))
        runCurrent()
        assertEquals(listOf("link"), vm.state.value.rows.map { it.id })
        assertEquals(1, repo.watchers)

        // Suspend: watcher stops, ON_START/ON_RESUME during suspend window must not call account.list or paint error.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        accounts.result = noClient
        runCurrent()
        assertEquals(0, repo.watchers)
        val accountReadsBeforeWindow = accounts.reads
        val repoReadsBeforeWindow = repo.reads
        vm.onAction(ContactsAction.Visible(true))
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertEquals("must not call account.list while suspended", accountReadsBeforeWindow, accounts.reads)
        assertEquals("must not call contactPage while suspended", repoReadsBeforeWindow, repo.reads)
        assertEquals(0, repo.watchers)
        assertNull(vm.state.value.problem)
        assertEquals(listOf("link"), vm.state.value.rows.map { it.id })

        // Resume completes (suspended: true -> false, same generation): auto-reloads with ZERO manual Retry.
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        contacts = listOf(
            ContactSummary("link", "peer", "Name", false, "root"),
            ContactSummary("link2", "peer2", "Second", false, "root2")
        )
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertNull(vm.state.value.problem)
        assertEquals(listOf("link", "link2"), vm.state.value.rows.map { it.id })
        assertEquals(1, repo.watchers)

        // Negative control: genuine failure while already OPEN && !suspended MUST surface error state.
        accounts.result = ClientResult.Failed(
            ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "unexpected_fault")
        )
        vm.onAction(ContactsAction.Refresh)
        runCurrent()
        assertNotNull("genuine live error must surface problem on Contacts tab", vm.state.value.problem)

        // Subsequent suspend -> resume clears the prior error automatically once Core is healthy.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        runCurrent()
        accounts.result = ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertNull(vm.state.value.problem)
        assertEquals(listOf("link", "link2"), vm.state.value.rows.map { it.id })
    }

    @Test fun hiddenWatchStopRefreshesContactsWhenReturningVisible() = runTest(timeout = 5.seconds) {
        var contacts = listOf(ContactSummary("link", "peer", "Name", false, "root"))
        val repo = FakeContactDirectory().apply {
            reading = { ClientResult.Ready(contacts) }
        }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession())
        observe(vm)
        vm.onAction(ContactsAction.Visible(true))
        runCurrent()
        assertEquals(listOf("link"), vm.state.value.rows.map { it.id })
        assertEquals(1, repo.watchers)
        val readsBeforeHide = repo.reads

        vm.onAction(ContactsAction.Visible(false))
        runCurrent()
        assertEquals(0, repo.watchers)
        contacts = listOf(
            ContactSummary("link", "peer", "Name", false, "root"),
            ContactSummary("link2", "peer2", "Added While Hidden", false, "root2")
        )

        vm.onAction(ContactsAction.Visible(true))
        runCurrent()
        assertEquals(1, repo.watchers)
        assertEquals(readsBeforeHide + 1, repo.reads)
        assertEquals(listOf("link", "link2"), vm.state.value.rows.map { it.id })
    }

    @Test fun loadAvatarsUsesBoundedConcurrencyAndUpdatesProgressivelyBeforeAllComplete() = runTest(timeout = 5.seconds) {
        val count = 12
        val contacts = List(count) { i -> ContactSummary("link-$i", "peer-$i", "User $i", false, "root-$i") }
        val gates = List(count) { CompletableDeferred<Unit>() }
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrent = java.util.concurrent.atomic.AtomicInteger(0)
        val avatars = object : AvatarRepository by NoOpAvatarRepository {
            override suspend fun getContact(account: String, contact: String, includeBytes: Boolean): ClientResult<ContactAvatarState> {
                val idx = contact.removePrefix("peer-").toInt()
                val cur = active.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                try {
                    gates[idx].await()
                } finally {
                    active.decrementAndGet()
                }
                return ClientResult.Ready(
                    ContactAvatarState(
                        contact = contact,
                        revision = AvatarRevision("1", 1uL),
                        hasAvatar = true,
                        availability = AvatarAvailability.READY,
                        localPath = "/cache/$contact.png"
                    )
                )
            }
        }
        val repo = FakeContactDirectory().apply { reading = { ClientResult.Ready(contacts) } }
        val vm = ContactsViewModel(repo, FakeContactsAccounts(), FakeContactsSession(), avatars = avatars)
        observe(vm)
        runCurrent()

        // Bounded concurrency proof: more than 1 in flight (not serial), at most 6 in flight (not unbounded 12).
        assertTrue("must run concurrently (>1), got ${maxConcurrent.get()}", maxConcurrent.get() > 1)
        assertTrue("must cap concurrency (<=6), got ${maxConcurrent.get()}", maxConcurrent.get() <= 6)
        assertTrue("no avatar settled yet while all gates held", vm.state.value.avatarPaths.isEmpty())

        // Progressive UI update proof: releasing ONLY peer-0 makes peer-0 appear immediately while peer-1..11 remain blocked!
        gates[0].complete(Unit)
        runCurrent()
        assertEquals("/cache/peer-0.png", vm.state.value.avatarPaths["peer-0"])
        assertNull(vm.state.value.avatarPaths["peer-1"])

        gates.drop(1).forEach { it.complete(Unit) }
        runCurrent()
        assertEquals(count, vm.state.value.avatarPaths.size)
        assertTrue("concurrency never exceeded 6 across full run, got ${maxConcurrent.get()}", maxConcurrent.get() <= 6)
    }

    @Test fun cachedContactsRenderOnFirstFrameBeforeDirectoryReadCompletes() = runTest(timeout = 5.seconds) {
        val gate = CompletableDeferred<Unit>()
        val cachedSummary = ContactSummary("link-c", "peer-c", "Cached Alice", false, "root-c")
        val accounts = object : AccountAccessRepository by FakeContactsAccounts() {
            override fun cachedActiveAccount(): AccountSummary = AccountSummary("a", "Work", true, "unlocked")
        }
        val repo = object : ContactDirectoryRepository by FakeContactDirectory() {
            override fun cachedContacts(account: String, scope: ContactListScope): List<ContactSummary>? =
                if (account == "a" && scope == ContactListScope.ACCEPTED) listOf(cachedSummary) else null

            override suspend fun contactPage(
                account: String,
                scope: ContactListScope,
                query: String,
                cursor: String?
            ): ClientResult<WindowedPage<ContactSummary>> {
                gate.await()
                return ClientResult.Ready(
                    WindowedPage(
                        listOf(cachedSummary, ContactSummary("link-new", "peer-new", "Fresh Bob", false, "root-new")),
                        null,
                        null
                    )
                )
            }
        }
        val vm = ContactsViewModel(repo, accounts, FakeContactsSession())
        observe(vm)
        runCurrent()
        // Before gate completes: cached row is already visible with loading == false (zero skeleton flash)!
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("Cached Alice"), vm.state.value.rows.map { it.label })

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Cached Alice", "Fresh Bob"), vm.state.value.rows.map { it.label })
    }
}
