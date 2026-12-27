// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.contacts

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ContactAttempt
import org.ramflux.data.ContactChange
import org.ramflux.data.ContactCommand
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactListScope
import org.ramflux.data.ContactOperation
import org.ramflux.data.ContactRequestStatus
import org.ramflux.data.ContactRequestSummary
import org.ramflux.data.ContactSummary
import org.ramflux.data.WindowedPage

@OptIn(ExperimentalCoroutinesApi::class)
class ContactsAgentVoiceCallTest {
    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private class StubContactsRepo(var rows: List<ContactSummary>) : ContactDirectoryRepository {
        val changesFlow = MutableSharedFlow<ClientResult<ContactChange>>(extraBufferCapacity = 4)
        override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> = ClientResult.Ready(rows)
        override suspend fun requests(account: String): ClientResult<List<ContactRequestSummary>> = ClientResult.Ready(emptyList())
        override suspend fun contactPage(
            account: String,
            scope: ContactListScope,
            query: String,
            cursor: String?
        ): ClientResult<WindowedPage<ContactSummary>> = ClientResult.Ready(WindowedPage(rows, null, null))
        override suspend fun conversation(account: String, root: String): ClientResult<String?> = ClientResult.Ready("dm:$root")
        override fun changes(account: String): Flow<ClientResult<ContactChange>> = changesFlow
        override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = ClientResult.Ready(Unit)
        override fun attempts(account: String): List<ContactAttempt> = emptyList()
        override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private class StubAccounts : AccountAccessRepository {
        override suspend fun list() = ClientResult.Ready(
            AccountCatalog(listOf(AccountSummary("a", "Owner", unlocked = true, state = "unlocked")), "a")
        )
        override suspend fun select(id: String) = ClientResult.Ready(Unit)
        override suspend fun setup(action: AccountSetupAction) = ClientResult.Ready(Unit)
    }

    private class StubSession : ClientSessionRepository {
        override val status = MutableStateFlow(
            ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN, shownAccount = "a")
        )
        override suspend fun foreground() = Unit
        override suspend fun background() = Unit
        override suspend fun availability(feature: ClientFeature) = ClientResult.Ready(Unit)
    }

    @Test fun aiContactGatesCallOnVoiceCallCapableAndUpdatesLiveOnContactChange() = runTest(timeout = 5.seconds) {
        val repo = StubContactsRepo(
            listOf(
                ContactSummary(
                    id = "link-silent-ai",
                    principal = "principal-silent",
                    name = "Silent Bot",
                    verified = true,
                    root = "root-silent",
                    ai = true,
                    voiceCallCapable = false
                ),
                ContactSummary(
                    id = "link-voice-ai",
                    principal = "principal-voice",
                    name = "QA-Bot-R4",
                    verified = true,
                    root = "root-voice",
                    ai = true,
                    voiceCallCapable = true
                ),
                ContactSummary(
                    id = "link-pending-ai",
                    principal = "principal-pending",
                    name = "Pending Voice Bot",
                    verified = false,
                    root = "root-pending",
                    ai = true,
                    requestState = ContactRequestStatus.PENDING,
                    voiceCallCapable = true
                )
            )
        )
        val vm = ContactsViewModel(repo, StubAccounts(), StubSession())
        val events = mutableListOf<ContactsEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }

        vm.onAction(ContactsAction.Visible(true))
        runCurrent()

        // Negative control 1: AI contact with voiceCallCapable = false blocks Call, allows Message.
        vm.onAction(ContactsAction.Select("link-silent-ai"))
        runCurrent()
        assertFalse(vm.state.value.selected!!.voiceCallCapable)
        vm.onAction(ContactsAction.Call)
        runCurrent()
        assertTrue("non-voice AI contact must block ContactsAction.Call", events.isEmpty())

        // Live update on DETAIL page: Desktop enables voice_enabled -> ContactChange.CONTACTS unlocks Call in place!
        repo.rows = repo.rows.map {
            if (it.id == "link-silent-ai") it.copy(voiceCallCapable = true) else it
        }
        repo.changesFlow.tryEmit(ClientResult.Ready(ContactChange.CONTACTS))
        runCurrent()
        assertTrue(vm.state.value.selected!!.voiceCallCapable)
        vm.onAction(ContactsAction.Call)
        runCurrent()
        assertEquals(listOf(ContactsEvent.OpenCall("a", "dm:root-silent")), events)

        // Positive control: AI contact with voiceCallCapable = true emits OpenCall.
        events.clear()
        vm.onAction(ContactsAction.Back)
        runCurrent()
        vm.onAction(ContactsAction.Select("link-voice-ai"))
        vm.onAction(ContactsAction.Call)
        runCurrent()
        assertEquals(listOf(ContactsEvent.OpenCall("a", "dm:root-voice")), events)

        // Negative control 2: pending outgoing request still blocks Call even if voiceCallCapable = true.
        events.clear()
        vm.onAction(ContactsAction.Back)
        runCurrent()
        vm.onAction(ContactsAction.Select("link-pending-ai"))
        vm.onAction(ContactsAction.Call)
        runCurrent()
        assertTrue(events.isEmpty())
    }
}
