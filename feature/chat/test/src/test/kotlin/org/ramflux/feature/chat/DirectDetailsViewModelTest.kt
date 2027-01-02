// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.AcceptOutcome
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientResult
import org.ramflux.data.ContactAttempt
import org.ramflux.data.ContactCommand
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactIdentityRepository
import org.ramflux.data.ContactOperation
import org.ramflux.data.ContactRequestSummary
import org.ramflux.data.ContactSummary
import org.ramflux.data.ConversationHeader
import org.ramflux.data.ConversationSecurity
import org.ramflux.data.ConversationUsage
import org.ramflux.data.IdentityChange
import org.ramflux.data.IdentityState
import org.ramflux.data.MediaStorage
import org.ramflux.data.SecurityState
import org.ramflux.data.UnavailableReason

@OptIn(ExperimentalCoroutinesApi::class)
class DirectDetailsViewModelTest {
    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun reset() = Dispatchers.resetMain()

    private class Contacts : ContactDirectoryRepository {
        override suspend fun contacts(account: String) =
            ClientResult.Ready(listOf(ContactSummary("link", "principal-alice", "Alice", false, ROOT)))
        override suspend fun requests(account: String) = ClientResult.Ready(emptyList<ContactRequestSummary>())
        override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = error("unused")
        override fun attempts(account: String): List<ContactAttempt> = emptyList()
        override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = error("unused")
    }

    private class Identity : ContactIdentityRepository {
        override suspend fun identity(account: String, contact: String): ClientResult<Pair<IdentityState, IdentityChange?>> =
            ClientResult.Ready(IdentityState.CHANGED to null)
        override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
            ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
        override suspend fun accept(account: String, contact: String, newAnchor: String): AcceptOutcome = AcceptOutcome.Failed(null)
    }

    private class History : org.ramflux.data.MessageHistoryRepository by FakeChatHistory() {
        var heading: ClientResult<ConversationHeader> = ClientResult.Ready(ConversationHeader(null, peer = ROOT, muted = false))
        val muteCalls = mutableListOf<Boolean>()
        var muteResult: (Boolean) -> ClientResult<Boolean> = { ClientResult.Ready(it) }
        override suspend fun header(account: String, conversation: String) = heading
        override suspend fun setMuted(account: String, conversation: String, muted: Boolean): ClientResult<Boolean> {
            muteCalls += muted
            return muteResult(muted)
        }
    }

    private class Media : org.ramflux.data.MediaRepository by FakeChatMedia() {
        var bytes = 2048L
        val purged = mutableListOf<String>()
        override suspend fun storage(account: String) = MediaStorage(bytes, 0, listOf(ConversationUsage("dm:a", bytes)))
        override suspend fun conversationStorageBytes(account: String, conversation: String): Long =
            if (conversation == "dm:a") bytes else 0L
        override suspend fun purgeConversation(account: String, conversation: String) {
            purged += conversation
            bytes = 0
        }
    }

    @Test fun showsTheContactMuteIdentityAndStorageAndMutesThroughTheSdk() = runTest(timeout = 5.seconds) {
        val history = History()
        val media = Media()
        val vm = DirectDetailsViewModel(history, Contacts(), FakeChatSession(), media, Identity())
        vm.open("a", "dm:a", "b2b2b2b2b2…")
        runCurrent()
        val state = vm.state.value
        assertFalse(state.loading)
        assertEquals("the contact's name replaces the short identifier", "Alice", state.name)
        assertEquals(false, state.muted)
        assertEquals(IdentityState.CHANGED, state.identity)
        assertEquals(2048L, state.storageBytes)
        vm.onAction(DirectDetailsAction.SetMuted(true))
        runCurrent()
        assertEquals(listOf(true), history.muteCalls)
        assertEquals(true, vm.state.value.muted)
        vm.onAction(DirectDetailsAction.ClearConfirmed)
        runCurrent()
        assertTrue("clearing needs the confirmation first", media.purged.isEmpty())
        vm.onAction(DirectDetailsAction.ClearRequested)
        vm.onAction(DirectDetailsAction.ClearConfirmed)
        runCurrent()
        assertEquals(listOf("dm:a"), media.purged)
        assertEquals(0L, vm.state.value.storageBytes)
    }

    @Test fun aRefusedMuteKeepsTheStateAndSaysSo() = runTest(timeout = 5.seconds) {
        val history = History().apply {
            muteResult = {
                refused()
            }
        }
        val vm = DirectDetailsViewModel(history, Contacts(), FakeChatSession(), Media())
        vm.open("a", "dm:a", "Alice")
        runCurrent()
        vm.onAction(DirectDetailsAction.SetMuted(true))
        runCurrent()
        assertEquals(false, vm.state.value.muted)
        assertFalse(vm.state.value.muting)
        assertTrue(vm.state.value.problem != null)
    }

    @Test fun identityEventsUpdateTheOpenDetailsAndStopOnClose() = runTest(timeout = 5.seconds) {
        class Live : ContactIdentityRepository {
            val signals = kotlinx.coroutines.flow.MutableSharedFlow<org.ramflux.data.IdentitySignal>(extraBufferCapacity = 4)
            var state = IdentityState.VERIFIED
            override suspend fun identity(account: String, contact: String): ClientResult<Pair<IdentityState, IdentityChange?>> =
                ClientResult.Ready(state to null)
            override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
                ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun accept(account: String, contact: String, newAnchor: String): AcceptOutcome = AcceptOutcome.Failed(null)
            override fun changes(account: String) = signals
        }
        val live = Live()
        val vm = DirectDetailsViewModel(History(), Contacts(), FakeChatSession(), Media(), live)
        vm.open("a", "dm:a", "x")
        runCurrent()
        assertEquals(IdentityState.VERIFIED, vm.state.value.identity)
        live.signals.emit(org.ramflux.data.IdentitySignal.Changed(IdentityChange("someone-else", null, null, "n0", false, 0L)))
        runCurrent()
        assertEquals("another contact's change is ignored", IdentityState.VERIFIED, vm.state.value.identity)
        live.signals.emit(org.ramflux.data.IdentitySignal.Changed(IdentityChange(ROOT, null, "p", "n", false, 0L)))
        runCurrent()
        assertEquals(IdentityState.CHANGED, vm.state.value.identity)
        vm.close()
        live.signals.emit(org.ramflux.data.IdentitySignal.Changed(IdentityChange(ROOT, null, "p", "n2", false, 0L)))
        runCurrent()
        assertEquals(IdentityState.UNKNOWN, vm.state.value.identity)
    }

    @Test fun aConversationWithoutARouteHasNoPeerIdentity() = runTest(timeout = 5.seconds) {
        val history = History().apply { heading = ClientResult.Ready(ConversationHeader(null)) }
        val contacts = Contacts()
        val vm = DirectDetailsViewModel(history, contacts, FakeChatSession(), Media())
        vm.open("a", "dm:a", "Agent")
        runCurrent()
        assertFalse(vm.state.value.peerKnown)
        assertEquals(IdentityState.UNKNOWN, vm.state.value.identity)
        assertEquals("Agent", vm.state.value.name)
    }

    @Test fun anUnreadableRowIsAnHonestFailure() = runTest(timeout = 5.seconds) {
        val history = History().apply {
            heading = refused()
        }
        val vm = DirectDetailsViewModel(history, Contacts(), FakeChatSession(), Media())
        vm.open("a", "dm:a", "Alice")
        runCurrent()
        assertTrue(vm.state.value.problem != null)
        assertNull(vm.state.value.muted)
    }

    @Test fun loadsPeerAvatarAiMarkerAndConversationId() = runTest(timeout = 5.seconds) {
        val history = History().apply {
            heading = ClientResult.Ready(ConversationHeader("Helper", peer = ROOT, muted = false, ai = true))
        }
        val avatars = object : org.ramflux.data.AvatarRepository by org.ramflux.data.NoOpAvatarRepository {
            override suspend fun getContact(account: String, contact: String, includeBytes: Boolean) = ClientResult.Ready(
                org.ramflux.data.ContactAvatarState(
                    contact = contact,
                    revision = org.ramflux.data.AvatarRevision("e1", 1uL),
                    hasAvatar = true,
                    availability = org.ramflux.data.AvatarAvailability.READY,
                    localPath = "/tmp/helper.png"
                )
            )
        }
        val vm = DirectDetailsViewModel(history, Contacts(), FakeChatSession(), Media(), Identity(), avatars)
        vm.open("a", "dm:helper", "Helper")
        runCurrent()
        assertEquals("dm:helper", vm.state.value.conversationId)
        assertEquals("/tmp/helper.png", vm.state.value.peerAvatarPath)
        assertTrue(vm.state.value.ai)
    }

    @Test fun firstFrameRendersImmediatelyFromCacheAndFetchesConcurrentlyWithoutFullStorageScan() = runTest(timeout = 5.seconds) {
        val gateContacts = CompletableDeferred<Unit>()
        val gateAvatar = CompletableDeferred<Unit>()
        val gateIdentity = CompletableDeferred<Unit>()
        val gateSecurity = CompletableDeferred<Unit>()
        val gateStorage = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val fullStorageCalls = AtomicInteger(0)
        val singleConvStorageCalls = AtomicInteger(0)

        suspend fun track(gate: CompletableDeferred<Unit>) {
            val now = active.incrementAndGet()
            maxConcurrent.accumulateAndGet(now, ::maxOf)
            try {
                gate.await()
            } finally {
                active.decrementAndGet()
            }
        }

        val cachedHeader = ConversationHeader(
            title = "QA-Bot-R4",
            peer = ROOT,
            muted = true,
            ai = true
        )
        val history = object : org.ramflux.data.MessageHistoryRepository by FakeChatHistory() {
            override fun cachedHeader(account: String, conversation: String): ConversationHeader = cachedHeader
            override suspend fun header(account: String, conversation: String) = ClientResult.Ready(cachedHeader)
        }
        val contacts = object : ContactDirectoryRepository {
            override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> {
                track(gateContacts)
                return ClientResult.Ready(listOf(ContactSummary("link", "principal-bot", "QA-Bot-R4", false, ROOT, ai = true)))
            }
            override suspend fun requests(account: String) = ClientResult.Ready(emptyList<ContactRequestSummary>())
            override suspend fun submit(command: ContactCommand, confirmed: Boolean): ClientResult<Unit> = error("unused")
            override fun attempts(account: String): List<ContactAttempt> = emptyList()
            override suspend fun availability(operation: ContactOperation): ClientResult<Unit> = error("unused")
        }
        val avatars = object : org.ramflux.data.AvatarRepository by org.ramflux.data.NoOpAvatarRepository {
            override fun cachedContactPath(account: String, contact: String): String = "/cache/qa-bot.png"
            override suspend fun getContact(
                account: String,
                contact: String,
                includeBytes: Boolean
            ): ClientResult<org.ramflux.data.ContactAvatarState> {
                track(gateAvatar)
                return ClientResult.Ready(
                    org.ramflux.data.ContactAvatarState(
                        contact = contact,
                        revision = org.ramflux.data.AvatarRevision("e1", 2uL),
                        hasAvatar = true,
                        availability = org.ramflux.data.AvatarAvailability.READY,
                        localPath = "/cache/qa-bot-v2.png"
                    )
                )
            }
        }
        val identity = object : ContactIdentityRepository {
            override suspend fun identity(account: String, contact: String): ClientResult<Pair<IdentityState, IdentityChange?>> {
                track(gateIdentity)
                return ClientResult.Ready(IdentityState.VERIFIED to null)
            }
            override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> {
                track(gateSecurity)
                return ClientResult.Ready(ConversationSecurity(SecurityState.OK, 3L, 2, anyAi = true))
            }
            override suspend fun accept(account: String, contact: String, newAnchor: String): AcceptOutcome = AcceptOutcome.Failed(null)
        }
        val media = object : org.ramflux.data.MediaRepository by FakeChatMedia() {
            override suspend fun storage(account: String): MediaStorage {
                fullStorageCalls.incrementAndGet()
                error("DirectDetails must use single-conversation storage scan, not full-account storage()")
            }
            override suspend fun conversationStorageBytes(account: String, conversation: String): Long {
                singleConvStorageCalls.incrementAndGet()
                track(gateStorage)
                return 4096L
            }
        }

        val vm = DirectDetailsViewModel(history, contacts, FakeChatSession(), media, identity, avatars)
        vm.open("a", "dm:qa-bot", "QA-Bot-R4")

        // Frame 0 BEFORE any coroutine even runs: loading is false, AI badge + cached avatar + title + muted are visible!
        val frame0 = vm.state.value
        assertFalse("Frame 0 must not block behind full-screen skeleton", frame0.loading)
        assertTrue(frame0.refreshing)
        assertEquals("QA-Bot-R4", frame0.name)
        assertTrue("Frame 0 must preserve AI squircle/badge immediately", frame0.ai)
        assertEquals("/cache/qa-bot.png", frame0.peerAvatarPath)
        assertEquals(true, frame0.muted)
        assertTrue(frame0.peerKnown)

        // Advance coroutine launch up to the suspended gates — ALL 5 fetches must be in flight concurrently!
        runCurrent()
        assertEquals("all 5 detail fetches must run concurrently, not serially", 5, maxConcurrent.get())
        assertEquals(0, fullStorageCalls.get())
        assertEquals(1, singleConvStorageCalls.get())
        assertFalse(vm.state.value.loading)

        // Progressive settlement: completing storage updates storageBytes while identity/security are still pending.
        gateStorage.complete(Unit)
        runCurrent()
        assertEquals(4096L, vm.state.value.storageBytes)
        assertNull(vm.state.value.security)
        assertTrue(vm.state.value.refreshing)

        gateContacts.complete(Unit)
        gateAvatar.complete(Unit)
        gateIdentity.complete(Unit)
        gateSecurity.complete(Unit)
        runCurrent()
        val settled = vm.state.value
        assertFalse(settled.loading)
        assertFalse(settled.refreshing)
        assertEquals("/cache/qa-bot-v2.png", settled.peerAvatarPath)
        assertEquals(IdentityState.VERIFIED, settled.identity)
        assertEquals(2, settled.security?.peerDevices)
        assertEquals(4096L, settled.storageBytes)
        assertEquals(0, fullStorageCalls.get())
    }

    private companion object {
        const val ROOT = "a1a1"

        fun refused() = ClientResult.Failed(
            org.ramflux.data.ClientProblem(org.ramflux.data.ClientFailureKind.FAILED, 1, org.ramflux.data.ClientOutcome.NONE)
        )
    }
}
