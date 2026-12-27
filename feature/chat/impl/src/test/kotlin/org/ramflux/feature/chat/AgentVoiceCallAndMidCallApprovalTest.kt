// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.ActiveCallGuard
import org.ramflux.data.AgentAccess
import org.ramflux.data.AgentChanges
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.AgentLifecycle
import org.ramflux.data.AgentPage
import org.ramflux.data.AgentPersona
import org.ramflux.data.AgentSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ChatDraftRepository
import org.ramflux.data.ChatSignal
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ContactAttempt
import org.ramflux.data.ContactCommand
import org.ramflux.data.ContactDirectoryRepository
import org.ramflux.data.ContactOperation
import org.ramflux.data.ContactRequestSummary
import org.ramflux.data.ContactSummary
import org.ramflux.data.ConversationHeader
import org.ramflux.data.IdentityDirectoryPage
import org.ramflux.data.IdentityDirectoryRepository
import org.ramflux.data.IdentitySummary
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageSummary
import org.ramflux.data.NoMediaStager
import org.ramflux.data.PendingAgentCreation
import org.ramflux.data.SendReceipt
import org.ramflux.data.TaskAttempt
import org.ramflux.data.TaskContext
import org.ramflux.data.TaskDirectoryRepository
import org.ramflux.data.TaskOutcome
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskTopic
import org.ramflux.data.TimelinePage
import org.ramflux.data.TimelineSummary
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.data.WindowedPage
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardStamp
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfacePage
import org.ramflux.data.cards.CardSurfaceRef
import org.ramflux.data.cards.UnavailableCardSessionRepository

@OptIn(ExperimentalCoroutinesApi::class)
class AgentVoiceCallAndMidCallApprovalTest {
    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ActiveCallGuard.setActive(false)
    }

    @After fun tearDown() {
        ActiveCallGuard.setActive(false)
        Dispatchers.resetMain()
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

    private class StubDrafts : ChatDraftRepository {
        override suspend fun load(account: String, conversation: String): String? = null
        override suspend fun save(account: String, conversation: String, text: String) = ClientResult.Ready(Unit)
        override suspend fun clear(account: String, conversation: String) = Unit
        override suspend fun clearAccount(account: String) = Unit
    }

    private class MutableHistory(
        var headerValue: ConversationHeader
    ) : MessageHistoryRepository {
        val signals = MutableSharedFlow<ClientResult<ChatSignal>>(extraBufferCapacity = 8)
        var refreshHeaderCalls = 0
        override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> {
            return ClientResult.Ready(listOf(MessageSummary("m1", "peer", own = false, deleted = false, text = "Ready", createdAt = 100L)))
        }
        override suspend fun page(account: String, conversation: String, before: String?): ClientResult<TimelinePage> {
            return ClientResult.Ready(
                TimelinePage(listOf(MessageSummary("m1", "peer", own = false, deleted = false, text = "Ready", createdAt = 100L)), null)
            )
        }
        override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> {
            return ClientResult.Ready(headerValue)
        }
        override suspend fun refreshHeader(account: String, conversation: String): ClientResult<ConversationHeader> {
            refreshHeaderCalls++
            return ClientResult.Ready(headerValue)
        }
        override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
        override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
            return ClientResult.Ready(SendReceipt("m2"))
        }
        override fun updates(account: String): Flow<ClientResult<ChatSignal>> = signals
    }

    private class MutableAgentDirectory(var summary: AgentSummary?) : AgentDirectoryRepository {
        override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> {
            return ClientResult.Ready(AgentPage(WindowedPage(listOfNotNull(summary), null, null), "1"))
        }
        override suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary> {
            return summary?.takeIf { it.anchor == anchor }?.let { ClientResult.Ready(it) }
                ?: ClientResult.Failed(
                    org.ramflux.data.ClientProblem(
                        org.ramflux.data.ClientFailureKind.FAILED,
                        18,
                        org.ramflux.data.ClientOutcome.NONE
                    )
                )
        }
        override suspend fun changes(account: String, journal: String): ClientResult<AgentChanges> {
            return ClientResult.Ready(AgentChanges(listOfNotNull(summary), "2", false))
        }
        override suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?> = ClientResult.Ready(null)
        override suspend fun editPersona(account: String, anchor: String, persona: AgentPersona, confirmed: Boolean) = error("unused")
        override suspend fun delete(account: String, anchor: String, confirmed: Boolean) = error("unused")
        override suspend fun conversation(account: String, anchor: String): ClientResult<String?> = ClientResult.Ready("dm:bot")
    }

    private fun agentSummary(anchor: String, voiceCapable: Boolean) = AgentSummary(
        anchor = anchor,
        persona = AgentPersona("QA-Bot-R4", "orbit", "Assistant"),
        lifecycle = AgentLifecycle.ACTIVE,
        role = "named",
        access = AgentAccess("owner", "owner", 0),
        voiceCallCapable = voiceCapable
    )

    @Test fun nonVoiceAgentBlocksBothCallsWhileVoiceCapableAgentUnlocksAudioOnlyAndReactsLive() = runTest(timeout = 5.seconds) {
        val history = MutableHistory(
            ConversationHeader(title = "QA-Bot-R4", peer = "principal-bot-1", ai = true, voiceCallCapable = false)
        )
        val agents = MutableAgentDirectory(agentSummary("bot-1", voiceCapable = false))
        val session = StubSession()
        val media = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = StubAccounts(),
            session = session,
            drafts = StubDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            agents = agents
        )
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }

        vm.onAction(ChatAction.Load("a", "dm:bot"))
        runCurrent()

        // Negative control: AI agent with voice_call_capable = false blocks BOTH Call and VideoCall.
        assertTrue(vm.state.value.titleAi)
        assertFalse(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertTrue(events.isEmpty())

        // Positive control A (secondary device stale contact header=false, hosted agent directory=true):
        // live signal updates agentVoiceCallCapable = true and unlocks ChatAction.Call while STILL blocking VideoCall!
        agents.summary = agentSummary("bot-1", voiceCapable = true)
        history.signals.tryEmit(ClientResult.Ready(ChatSignal(refresh = true)))
        runCurrent()
        assertTrue(vm.state.value.titleAi)
        assertTrue(vm.state.value.agentVoiceCallCapable)

        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertTrue("video call must remain strictly blocked for AI agents", events.isEmpty())

        vm.onAction(ChatAction.Call)
        runCurrent()
        assertEquals(listOf(ChatEvent.Call), events)

        // Positive control B (peer-owned agent: agent directory empty, contact/header voiceCallCapable = true).
        events.clear()
        agents.summary = null
        history.headerValue = ConversationHeader(title = "QA-Bot-R4", peer = "principal-bot-1", ai = true, voiceCallCapable = true)
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(2, history.refreshHeaderCalls)
        assertTrue(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertEquals(listOf(ChatEvent.Call), events)

        // Live toggle off control: Desktop disables voice_enabled -> Refresh transitions agentVoiceCallCapable back to false.
        events.clear()
        history.headerValue = ConversationHeader(title = "QA-Bot-R4", peer = "principal-bot-1", ai = true, voiceCallCapable = false)
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertFalse(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        runCurrent()
        assertTrue(events.isEmpty())
    }

    @Test fun midCallMinimizedActiveGuardAllowsNeedsMeApprovalAndCardInteractWithoutEndingCall() = runTest(timeout = 5.seconds) {
        var endCallCount = 0
        ActiveCallGuard.registerEndCallHandler {
            endCallCount++
            ActiveCallGuard.setActive(false)
        }
        ActiveCallGuard.setActive(true)

        val history = MutableHistory(
            ConversationHeader(title = "QA-Bot-R4", peer = "principal-bot-1", ai = true, voiceCallCapable = true)
        )
        val decided = mutableListOf<Pair<String, Boolean>>()
        val taskPerm = TaskPermission(
            id = "perm-1",
            reference = "ref-midcall-1",
            kind = TaskPermissionKind.APPROVAL,
            server = "workspace-mcp",
            tool = "deploy.status",
            status = "pending",
            expires = 1_900_000_000L,
            scope = "prod:read",
            revoked = false,
            fullDelegation = false,
            capabilities = listOf("deploy.status"),
            registryHash = null,
            manifestHash = null,
            argumentsHash = "hash-1",
            decision = null,
            grant = null,
            conversation = "dm:bot",
            task = "task-midcall",
            step = "step-1",
            openingRevision = 1uL,
            requester = "owner",
            assignee = "bot-1",
            executor = "bot-1",
            delivery = null,
            reason = "Inspect live deployment status during voice call",
            confirmation = "host"
        )
        val taskRecord = TaskRecord(
            id = "task-midcall",
            conversation = "dm:bot",
            version = 1uL,
            title = "Check deployment",
            state = "needs_me",
            requester = "owner",
            assignee = "bot-1",
            steps = emptyList(),
            result = null,
            pendingResolution = true,
            stalled = false,
            createdAt = 120L
        )
        val tasks = object : TaskDirectoryRepository {
            private var permissions = listOf(taskPerm)
            override suspend fun contextualAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun contextPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskContext>> {
                return ClientResult.Ready(WindowedPage(emptyList(), null, null))
            }
            override suspend fun taskPage(account: String, conversation: String, cursor: String?): ClientResult<WindowedPage<TaskRecord>> {
                return ClientResult.Ready(WindowedPage(listOf(taskRecord), null, null))
            }
            override suspend fun detail(account: String, conversation: String, task: String): ClientResult<TaskRecord> {
                return ClientResult.Ready(taskRecord)
            }
            override suspend fun permissionPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskPermission>> {
                return ClientResult.Ready(WindowedPage(permissions, null, null))
            }
            override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String): ClientResult<TaskPermission> {
                return ClientResult.Ready(permissions.first())
            }
            override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> {
                decided += expected.reference to approve
                permissions = permissions.map {
                    if (it.reference == expected.reference) it.copy(status = if (approve) "approved" else "denied") else it
                }
                return ClientResult.Ready(Unit)
            }
            override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> {
                return ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))
            }
            override fun pending(account: String): TaskAttempt? = null
            override fun updates(account: String, topics: Set<TaskTopic>): Flow<ClientResult<Unit>> = emptyFlow()
        }
        val cardEvents = mutableListOf<String>()
        val cards = object : CardSessionRepository by UnavailableCardSessionRepository() {
            private val cardState = CardState(
                ref = "surf-1",
                lifecycle = CardLifecycle.READY,
                fallback = "",
                renderAllowed = true,
                tree = null,
                resumed = true,
                hostRequest = null,
                awaitingDecision = false,
                draftConflict = false
            )
            override suspend fun page(account: String, conversation: String, cursor: String?): ClientResult<CardSurfacePage> {
                val ref = CardSurfaceRef("surf-1", 1L, "h1", closed = false, outOfSync = false, createdAt = 130L)
                return ClientResult.Ready(CardSurfacePage(listOf(ref), null))
            }
            override fun state(account: String, ref: String): CardState = cardState
            override suspend fun show(account: String, ref: String, locale: String, dark: Boolean): ClientResult<Unit> {
                return ClientResult.Ready(Unit)
            }
            override suspend fun event(
                account: String,
                ref: String,
                key: String,
                event: CardEvent,
                seen: CardStamp
            ): ClientResult<CardReply> {
                cardEvents += "$ref:$key"
                return ClientResult.Ready(CardReply("updated", 1L, true, "", null, null, null, false))
            }
        }

        val session = StubSession()
        val media = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = StubAccounts(),
            session = session,
            drafts = StubDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = cards,
            tasks = tasks
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }

        vm.onAction(ChatAction.Load("a", "dm:bot"))
        runCurrent()

        val taskItem = vm.state.value.rows.filterIsInstance<TaskItem>().single()
        assertEquals("needs_me", taskItem.task.state)
        assertTrue(taskItem.approvals.single().decidable)

        // Request and confirm approval while the 1:1 Agent voice call remains active in the background.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("task-midcall", "ref-midcall-1", approve = true))
        runCurrent()
        assertNotNull(vm.state.value.pendingTaskConfirm)
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()

        assertNull(vm.state.value.pendingTaskConfirm)
        assertEquals(listOf("ref-midcall-1" to true), decided)

        // Interact with an inline agent card surface during the same active call.
        vm.onAction(ChatAction.CardInteract("surf-1", "btn-approve", CardEvent.Activate, seen = CardStamp(1L, 1L, 1L, 0L)))
        runCurrent()
        assertEquals(listOf("surf-1:btn-approve"), cardEvents)

        // Call must stay untouched and active throughout both interactions.
        assertTrue(ActiveCallGuard.isActive)
        assertEquals(0, endCallCount)
    }

    @Test
    fun secondaryDevicePrincipalToRootCommitmentBridgeUnlocksAudioCallOnlyAndReactsLive() = runTest(timeout = 5.seconds) {
        val peerPrincipal = "principal-g_nnUTvSsM3bjVwrKvIjC_DiAa3Ue2vycKoZB86boyY"
        val agentRootAnchor = "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"

        val history = MutableHistory(
            ConversationHeader(
                title = "QA-Bot-R4",
                peer = peerPrincipal,
                ai = true,
                voiceCallCapable = false
            )
        )
        val agents = MutableAgentDirectory(agentSummary(agentRootAnchor, voiceCapable = false))
        var contactRows: List<ContactSummary> = emptyList()
        val contacts = object : ContactDirectoryRepository {
            override suspend fun contacts(account: String) = ClientResult.Ready(contactRows)
            override suspend fun requests(account: String) = ClientResult.Ready(emptyList<ContactRequestSummary>())
            override suspend fun submit(command: ContactCommand, confirmed: Boolean) = ClientResult.Unavailable(ClientFeature.CONTACTS)
            override fun attempts(account: String): List<ContactAttempt> = emptyList()
            override suspend fun availability(operation: ContactOperation) = ClientResult.Ready(Unit)
        }
        var identityRows: List<IdentitySummary> = listOf(
            IdentitySummary(
                id = peerPrincipal,
                principal = peerPrincipal,
                name = "QA-Bot-R4",
                root = agentRootAnchor,
                ai = true,
                voiceCallCapable = false
            )
        )
        val identities = object : IdentityDirectoryRepository {
            override suspend fun page(account: String, cursor: String?, limit: Int) =
                ClientResult.Ready(IdentityDirectoryPage(identityRows, null))
        }

        val session = StubSession()
        val media = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = StubAccounts(),
            session = session,
            drafts = StubDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            agents = agents,
            contacts = contacts,
            identities = identities
        )
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events += it } }

        vm.onAction(ChatAction.Load("a", "dm:bot"))
        runCurrent()

        // Negative control: bridged agent has voiceCallCapable = false -> both Call and VideoCall stay blocked.
        assertTrue(vm.state.value.titleAi)
        assertFalse(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertTrue(events.isEmpty())

        // Positive control 1: bridged via `identity.directory` `contact_identity_commitment` (`peerPrincipal` -> `agentRootAnchor`).
        agents.summary = agentSummary(agentRootAnchor, voiceCapable = true)
        history.signals.tryEmit(ClientResult.Ready(ChatSignal(refresh = true)))
        runCurrent()
        assertTrue("directory-level live signal must force header refresh", history.refreshHeaderCalls >= 1)
        assertTrue(vm.state.value.titleAi)
        assertTrue(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertTrue("video call must stay disabled for AI agents", events.isEmpty())
        vm.onAction(ChatAction.Call)
        runCurrent()
        assertEquals(listOf(ChatEvent.Call), events)

        // Positive control 2: bridged via `contact.list` `root_commitment` when `identity.directory` has not hydrated yet.
        events.clear()
        identityRows = emptyList()
        contactRows = listOf(
            ContactSummary(
                id = "link-bot",
                principal = peerPrincipal,
                name = "QA-Bot-R4",
                verified = true,
                root = agentRootAnchor,
                ai = true,
                voiceCallCapable = false
            )
        )
        history.signals.tryEmit(ClientResult.Ready(ChatSignal(refresh = true)))
        runCurrent()
        assertTrue(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertEquals(listOf(ChatEvent.Call), events)

        // Positive control 3: `conversation.list` directly projects `voice_call_capable = true` on `ConversationHeader`.
        events.clear()
        agents.summary = null
        contactRows = emptyList()
        history.headerValue = ConversationHeader(
            title = "QA-Bot-R4",
            peer = peerPrincipal,
            ai = true,
            voiceCallCapable = true
        )
        history.signals.tryEmit(ClientResult.Ready(ChatSignal(refresh = true, conversationId = "dm:bot")))
        runCurrent()
        assertTrue(vm.state.value.agentVoiceCallCapable)
        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        runCurrent()
        assertEquals(listOf(ChatEvent.Call), events)
    }
}
