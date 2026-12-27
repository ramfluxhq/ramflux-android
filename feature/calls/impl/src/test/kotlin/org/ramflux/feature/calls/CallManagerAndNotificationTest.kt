// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.CallDirection
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallPhase
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.ClientResult

@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerAndNotificationTest {
    @Before fun setUpMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun clearGuard() {
        ActiveCallGuard.setActive(false)
        Dispatchers.resetMain()
    }

    @Test fun callManagerKeepsActiveCallAliveAcrossUiDetachAndTearsDownWhenRemoteEnds() = runTest(timeout = 5.seconds) {
        val updates = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 4)
        var currentRecord = CallRecord(
            id = "call-9",
            conversation = "conv-9",
            peer = "Dana",
            direction = CallDirection.OUTGOING,
            phase = CallPhase.ACTIVE,
            sequence = 2uL,
            mediaGeneration = 1uL,
            created = 100L,
            answered = 101L,
            ended = null,
            endReason = null,
            failure = null,
            peerReason = null
        )
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(listOf(currentRecord))
            override fun pending(account: String): CallSignal? = null
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                ClientResult.Ready(currentRecord.copy(phase = CallPhase.ENDED))
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = updates
        }
        var engineStops = 0
        val engine = object : CallMediaEngine by RefusingCallMediaEngine() {
            override fun stop() {
                engineStops++
            }
        }
        var systemStops = 0
        val system = object : CallSystemController {
            override fun onCallState(
                accountId: String,
                callId: String,
                stage: CallStage,
                localVideoActive: Boolean,
                videoOffered: Boolean
            ) = Unit
            override fun stop() {
                systemStops++
            }
        }
        val manager = CallManager(calls, engine, system, backgroundScope)
        val snapshot = ActiveCallSnapshot(
            accountId = "acct-1",
            callId = "call-9",
            conversationId = "conv-9",
            peer = "Dana",
            stage = CallStage.IN_CALL,
            mediaStarted = true
        )
        manager.syncFromSession(snapshot)
        manager.detachUiKeepAlive(snapshot)
        runCurrent()

        // Active call survives UI detach without stopping engine or foreground controller.
        assertEquals(0, engineStops)
        assertEquals(0, systemStops)
        assertEquals("call-9", manager.activeCall.value?.callId)

        // When remote peer ends the call, detached watcher tears down cleanly.
        currentRecord = currentRecord.copy(phase = CallPhase.ENDED)
        advanceTimeBy(2_500L)
        runCurrent()
        assertNull(manager.activeCall.value)
        assertEquals(1, engineStops)
        assertEquals(1, systemStops)
        assertFalse(ActiveCallGuard.isActive)
    }

    @Test fun returnBarExcludesIncomingAndToggleMuteUpdatesSnapshot() = runTest(timeout = 5.seconds) {
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(emptyList())
            override fun pending(account: String): CallSignal? = null
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                ClientResult.Unavailable(org.ramflux.data.ClientFeature.CALLS, org.ramflux.data.UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = MutableSharedFlow()
        }
        var lastMuted: Boolean? = null
        val engine = object : CallMediaEngine by RefusingCallMediaEngine() {
            override fun setMuted(muted: Boolean) {
                lastMuted = muted
            }
        }
        val system = object : CallSystemController {
            override fun onCallState(
                accountId: String,
                callId: String,
                stage: CallStage,
                localVideoActive: Boolean,
                videoOffered: Boolean
            ) = Unit
            override fun stop() = Unit
        }
        val manager = CallManager(calls, engine, system, backgroundScope)
        assertFalse(ActiveCallSnapshot("a", "c1", stage = CallStage.INCOMING).showReturnBar)
        assertFalse(ActiveCallSnapshot("a", "c1", stage = CallStage.ENDED).showReturnBar)
        val live = ActiveCallSnapshot("a", "c1", peer = "Alice", stage = CallStage.IN_CALL)
        assertTrue(live.showReturnBar)
        manager.syncFromSession(live)
        manager.toggleMute()
        assertEquals(true, lastMuted)
        assertEquals(true, manager.activeCall.value?.muted)
    }

    @Test fun minimizedAgentCallReattachesByConversationIdWithoutDuplicateInviteOrUnownedTeardown() = runTest(timeout = 5.seconds) {
        var inviteCount = 0
        val activeRecord = CallRecord(
            id = "call-agent-1",
            conversation = "dm:agent-1",
            peer = "QA-Bot-R4",
            direction = CallDirection.OUTGOING,
            phase = CallPhase.ACTIVE,
            sequence = 2uL,
            mediaGeneration = 1uL,
            created = 100L,
            answered = 102L,
            ended = null,
            endReason = null,
            failure = null,
            peerReason = null
        )
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(listOf(activeRecord))
            override fun pending(account: String): CallSignal? = null
            override suspend fun invite(
                account: String,
                conversation: String,
                operationId: String,
                video: Boolean
            ): ClientResult<CallRecord> {
                inviteCount++
                return ClientResult.Failed(
                    org.ramflux.data.ClientProblem(
                        org.ramflux.data.ClientFailureKind.FAILED,
                        18,
                        org.ramflux.data.ClientOutcome.REFUSED,
                        statusName = "call_already_active"
                    )
                )
            }
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> {
                return ClientResult.Ready(activeRecord.copy(phase = CallPhase.ENDED))
            }
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = MutableSharedFlow()
        }
        val session = object : org.ramflux.data.ClientSessionRepository {
            override val status = kotlinx.coroutines.flow.MutableStateFlow(
                org.ramflux.data.ClientSnapshot(
                    org.ramflux.data.ClientPhase.OPEN,
                    generation = 1,
                    appLock = org.ramflux.data.AppLockPhase.OPEN,
                    shownAccount = "a"
                )
            )
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: org.ramflux.data.ClientFeature) = ClientResult.Ready(Unit)
        }
        val manager = CallManager(calls, RefusingCallMediaEngine(), NoOpCallSystemController, backgroundScope)
        ActiveCallGuard.setActive(true)
        manager.detachUiKeepAlive(
            ActiveCallSnapshot(
                accountId = "a",
                callId = "call-agent-1",
                conversationId = "dm:agent-1",
                peer = "QA-Bot-R4",
                stage = CallStage.IN_CALL,
                answeredAtMonotonicMs = 1_000L
            )
        )
        assertTrue(manager.activeCall.value?.showReturnBar == true)

        // Re-opening from the Agent DM header (callId = null, conversationId = "dm:agent-1") must reattach, not re-invite.
        val reattachedVm = CallSessionViewModel(
            calls,
            session,
            RefusingCallMediaEngine(),
            org.ramflux.data.NoOpAvatarRepository,
            NoOpCallSystemController,
            manager
        )
        val collectReattached = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            reattachedVm.state.collect {}
        }
        reattachedVm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "dm:agent-1",
                callId = null,
                microphoneGranted = true
            )
        )
        runCurrent()
        assertEquals(0, inviteCount)
        assertEquals(CallStage.IN_CALL, reattachedVm.state.value.stage)
        collectReattached.cancel()

        // Negative control: if a second unattached dial to a different conversation fails and closes,
        // it must NOT tear down the minimized active call on dm:agent-1.
        manager.detachUiKeepAlive(
            ActiveCallSnapshot(
                accountId = "a",
                callId = "call-agent-1",
                conversationId = "dm:agent-1",
                peer = "QA-Bot-R4",
                stage = CallStage.IN_CALL,
                answeredAtMonotonicMs = 1_000L
            )
        )
        val secondVm = CallSessionViewModel(
            calls,
            session,
            RefusingCallMediaEngine(),
            org.ramflux.data.NoOpAvatarRepository,
            NoOpCallSystemController,
            manager
        )
        val collectSecond = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            secondVm.state.collect {}
        }
        secondVm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "dm:other-peer",
                callId = null,
                microphoneGranted = true
            )
        )
        runCurrent()
        assertEquals(1, inviteCount)
        assertEquals(CallStage.FAILED, secondVm.state.value.stage)
        secondVm.onAction(CallSessionAction.Close)
        runCurrent()
        assertEquals("call-agent-1", manager.activeCall.value?.callId)
        assertTrue(ActiveCallGuard.isActive)
        collectSecond.cancel()
    }

    @Test
    fun aiAgentCallResolvesDisplayNameBlocksCameraAndPreservesMinimizedReturnBarName() = runTest(timeout = 5.seconds) {
        val rawAgentPrincipal = "principal-g_nn_agent_r4"
        val outgoingRecord = CallRecord(
            id = "call-bot-42",
            conversation = "dm:bot-42",
            peer = rawAgentPrincipal,
            direction = CallDirection.OUTGOING,
            phase = CallPhase.OUTGOING_RINGING,
            sequence = 1uL,
            mediaGeneration = 1uL,
            created = 100L,
            answered = null,
            ended = null,
            endReason = null,
            failure = null,
            peerReason = null
        )
        var currentRecord = outgoingRecord
        var setVideoCalls = 0
        val callUpdates = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 4)
        val calls = object : CallDirectoryRepository {
            override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(listOf(currentRecord))
            override fun pending(account: String): CallSignal? = null
            override suspend fun invite(
                account: String,
                conversation: String,
                operationId: String,
                video: Boolean
            ): ClientResult<CallRecord> = ClientResult.Ready(currentRecord)
            override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
                ClientResult.Ready(currentRecord.copy(phase = CallPhase.ENDED, sequence = currentRecord.sequence + 1uL))
            override suspend fun setVideo(account: String, callId: String, enabled: Boolean): ClientResult<CallRecord> {
                setVideoCalls++
                return ClientResult.Ready(currentRecord)
            }
            override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String): Flow<ClientResult<Unit>> = callUpdates
        }
        val session = object : org.ramflux.data.ClientSessionRepository {
            override val status = kotlinx.coroutines.flow.MutableStateFlow(
                org.ramflux.data.ClientSnapshot(
                    org.ramflux.data.ClientPhase.OPEN,
                    generation = 1,
                    appLock = org.ramflux.data.AppLockPhase.OPEN,
                    shownAccount = "a"
                )
            )
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: org.ramflux.data.ClientFeature) = ClientResult.Ready(Unit)
        }
        val botAgent = org.ramflux.data.AgentSummary(
            anchor = "g_nn_agent_r4",
            persona = org.ramflux.data.AgentPersona("QA-Bot-R4", "orbit", "Voice assistant"),
            lifecycle = org.ramflux.data.AgentLifecycle.ACTIVE,
            role = "named",
            access = org.ramflux.data.AgentAccess("owner", "owner", 0),
            voiceCallCapable = true
        )
        val agents = object : org.ramflux.data.AgentDirectoryRepository by org.ramflux.data.UnavailableAgentDirectory {
            override suspend fun agentPage(account: String, cursor: String?): ClientResult<org.ramflux.data.AgentPage> = ClientResult.Ready(
                org.ramflux.data.AgentPage(
                    org.ramflux.data.WindowedPage(listOf(botAgent), previous = null, next = null),
                    "1"
                )
            )
            override suspend fun agent(account: String, anchor: String): ClientResult<org.ramflux.data.AgentSummary> =
                if (anchor == botAgent.anchor) {
                    ClientResult.Ready(botAgent)
                } else {
                    ClientResult.Unavailable(
                        org.ramflux.data.ClientFeature.AGENTS,
                        org.ramflux.data.UnavailableReason.UNSUPPORTED_BY_CORE
                    )
                }
        }
        val contacts = object : org.ramflux.data.ContactDirectoryRepository {
            override suspend fun contacts(account: String) = ClientResult.Ready(emptyList<org.ramflux.data.ContactSummary>())
            override suspend fun requests(account: String) = ClientResult.Ready(emptyList<org.ramflux.data.ContactRequestSummary>())
            override suspend fun submit(command: org.ramflux.data.ContactCommand, confirmed: Boolean) = ClientResult.Unavailable(
                org.ramflux.data.ClientFeature.CONTACTS,
                org.ramflux.data.UnavailableReason.UNSUPPORTED_BY_CORE
            )
            override fun attempts(account: String): List<org.ramflux.data.ContactAttempt> = emptyList()
            override suspend fun availability(operation: org.ramflux.data.ContactOperation) = ClientResult.Ready(Unit)
        }
        val identities = object : org.ramflux.data.IdentityDirectoryRepository {
            override suspend fun page(account: String, cursor: String?, limit: Int) =
                ClientResult.Ready(org.ramflux.data.IdentityDirectoryPage(emptyList(), null))
        }
        val history = object : org.ramflux.data.MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String) =
                ClientResult.Ready(emptyList<org.ramflux.data.TimelineSummary>())
            override suspend fun header(account: String, conversation: String) =
                ClientResult.Ready(org.ramflux.data.ConversationHeader("QA-Bot-R4", ai = true, voiceCallCapable = true))
            override suspend fun sendAvailability() = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String) = ClientResult.Unavailable(
                org.ramflux.data.ClientFeature.CHAT,
                org.ramflux.data.UnavailableReason.UNSUPPORTED_BY_CORE
            )
        }

        val engine = object : CallMediaEngine by RefusingCallMediaEngine() {
            override suspend fun start(account: String, call: CallRecord, video: Boolean): CallMediaResult = CallMediaResult.Started
        }
        val manager = CallManager(
            calls,
            engine,
            NoOpCallSystemController,
            backgroundScope,
            peerLookup = CallPeerLookup(contacts, agents, identities, history)
        )
        val vm = CallSessionViewModel(
            calls = calls,
            session = session,
            engine = engine,
            avatars = org.ramflux.data.NoOpAvatarRepository,
            system = NoOpCallSystemController,
            callManager = manager,
            contacts = contacts,
            agents = agents,
            identities = identities,
            history = history
        )
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }

        vm.onAction(
            CallSessionAction.Load(
                accountId = "a",
                conversationId = "dm:bot-42",
                callId = null,
                microphoneGranted = true,
                cameraGranted = true
            )
        )
        runCurrent()
        assertEquals(CallStage.OUTGOING, vm.state.value.stage)
        assertEquals("QA-Bot-R4", vm.state.value.peer)
        assertTrue(vm.state.value.peerAi)
        assertFalse(vm.state.value.canToggleVideo)
        assertEquals("QA-Bot-R4", manager.activeCall.value?.peer)

        // Transition to IN_CALL with healthy media (`mediaUnavailable == false`) and verify ToggleCamera
        // is strictly blocked by `peerAi == true` with zero `setVideo` RPCs.
        currentRecord = outgoingRecord.copy(phase = CallPhase.ACTIVE, answered = 101L, sequence = 2uL)
        callUpdates.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals(CallStage.IN_CALL, vm.state.value.stage)
        assertFalse(vm.state.value.mediaUnavailable)
        assertEquals("QA-Bot-R4", vm.state.value.peer)
        assertTrue(vm.state.value.peerAi)
        assertFalse(vm.state.value.canToggleVideo)

        vm.onAction(CallSessionAction.ToggleCamera)
        runCurrent()
        assertEquals(0, setVideoCalls)
        assertFalse(vm.state.value.localVideoEnabled)

        // Minimize / detach and emit a detached poll where `calls.list` returns raw `principal-...`:
        // `CallReturnBar` (`manager.activeCall`) MUST keep `"QA-Bot-R4"` and never revert to raw principal!
        manager.detachUiKeepAlive(manager.activeCall.value!!)
        currentRecord = currentRecord.copy(sequence = 3uL)
        callUpdates.tryEmit(ClientResult.Ready(Unit))
        runCurrent()
        assertEquals("QA-Bot-R4", manager.activeCall.value?.peer)
        assertTrue(manager.activeCall.value?.peerAi == true)

        collectJob.cancel()
        manager.teardown()
    }
}
