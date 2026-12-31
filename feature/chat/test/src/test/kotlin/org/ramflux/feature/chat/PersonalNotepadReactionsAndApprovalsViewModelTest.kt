// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AccountAccessRepository
import org.ramflux.data.AccountCatalog
import org.ramflux.data.AccountSetupAction
import org.ramflux.data.AccountSummary
import org.ramflux.data.AgentChanges
import org.ramflux.data.AgentDirectoryRepository
import org.ramflux.data.AgentPage
import org.ramflux.data.AgentPersona
import org.ramflux.data.AgentRunApproval
import org.ramflux.data.AgentSummary
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ChatDraftRepository
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatOutboxRepository
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientPhase
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ClientSessionRepository
import org.ramflux.data.ClientSnapshot
import org.ramflux.data.ConversationHeader
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.NoMediaStager
import org.ramflux.data.PendingAgentCreation
import org.ramflux.data.QueuedSend
import org.ramflux.data.SavedNoteReceipt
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
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.WindowedPage
import org.ramflux.data.cards.CardEvent
import org.ramflux.data.cards.CardImageSource
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardReply
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardSlotOutcome
import org.ramflux.data.cards.CardStamp
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfacePage
import org.ramflux.data.cards.CardSurfaceRef
import org.ramflux.data.cards.UnavailableCardSessionRepository

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalNotepadReactionsAndApprovalsViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private val notepadId = "notepad:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val stamp = 1_775_644_800L

    private fun TestScope.makeSessionAndAccounts(): Pair<ClientSessionRepository, AccountAccessRepository> {
        val session = object : ClientSessionRepository {
            override val status: StateFlow<ClientSnapshot> =
                MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, generation = 1, appLock = AppLockPhase.OPEN))
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        val accounts = object : AccountAccessRepository {
            override val revisions: Flow<Int> = MutableSharedFlow()
            override suspend fun list(): ClientResult<AccountCatalog> =
                ClientResult.Ready(AccountCatalog(listOf(AccountSummary("a", "Work", true, "unlocked")), "a"))
            override suspend fun select(id: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun setup(action: AccountSetupAction): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        return session to accounts
    }

    @Test
    fun saveToNotepadWorksAcrossDmAgentCardAndMlsGroupWhileClearNotepadEmptiesTimelineInPlace() = runTest(timeout = 5.seconds) {
        val (session, accounts) = makeSessionAndAccounts()
        val savedCalls = mutableListOf<Triple<String?, String?, String?>>()
        val clearedNotepads = mutableListOf<String>()
        var currentRows = listOf<TimelineSummary>(
            MessageSummary("m-1", "peer-dev", own = false, deleted = false, text = "Save me", createdAt = stamp),
            MessageSummary("m-deleted", "peer-dev", own = false, deleted = true, text = null, createdAt = stamp + 5L)
        )
        var currentHeader = ConversationHeader(title = "QA-Bot-R4", peer = "agent-root", ai = true)
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> =
                ClientResult.Ready(currentRows)
            override suspend fun page(account: String, conversation: String, before: String?): ClientResult<TimelinePage> =
                ClientResult.Ready(TimelinePage(currentRows, null))
            override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> =
                ClientResult.Ready(currentHeader)
            override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> =
                ClientResult.Ready(SendReceipt("sent-1"))

            override suspend fun saveToNotepad(
                account: String,
                sourceConversationId: String?,
                sourceMessageId: String?,
                groupId: String?,
                postId: String?,
                sourceLabel: String?,
                operationId: String
            ): ClientResult<SavedNoteReceipt> {
                savedCalls += Triple(sourceConversationId, sourceMessageId, sourceLabel)
                return ClientResult.Ready(SavedNoteReceipt(notepadId, "saved-1", 0))
            }

            override suspend fun clearNotepad(account: String, conversation: String, operationId: String): ClientResult<Unit> {
                clearedNotepads += conversation
                currentRows = emptyList()
                return ClientResult.Ready(Unit)
            }

            private val liveUpdates = MutableSharedFlow<ClientResult<org.ramflux.data.ChatSignal>>()
            override fun updates(account: String): Flow<ClientResult<org.ramflux.data.ChatSignal>> = liveUpdates
        }
        val cards = object : CardSessionRepository {
            override val revision = MutableStateFlow(0L)
            override suspend fun availability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun page(account: String, conversation: String, cursor: String?): ClientResult<CardSurfacePage> =
                ClientResult.Ready(
                    CardSurfacePage(
                        listOf(
                            CardSurfaceRef(
                                ref = "surf-agent",
                                version = 1L,
                                hash = "h1",
                                closed = false,
                                outOfSync = false,
                                createdAt = stamp + 10L,
                                messageId = "wire-agent-card-1",
                                own = false
                            )
                        ),
                        null
                    )
                )
            override suspend fun show(account: String, ref: String, locale: String, dark: Boolean): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override fun state(account: String, ref: String): CardState = CardState(
                ref = ref,
                lifecycle = CardLifecycle.UNAVAILABLE,
                fallback = "Agent output card",
                renderAllowed = true,
                tree = null,
                resumed = true,
                hostRequest = null,
                awaitingDecision = false,
                draftConflict = false
            )
            override fun images(account: String): CardImageSource = CardImageSource.None
            override suspend fun event(
                account: String,
                ref: String,
                key: String,
                event: CardEvent,
                seen: CardStamp
            ): ClientResult<CardReply> = ClientResult.Ready(CardReply("applied", 1L, true, "", null, null, null, false))
            override suspend fun submit(account: String, ref: String): ClientResult<CardReply> =
                ClientResult.Ready(CardReply("submitted", 1L, true, "", null, null, null, false))
            override suspend fun slot(
                account: String,
                ref: String,
                slotId: String,
                requestId: String,
                token: JsonObject,
                outcome: CardSlotOutcome
            ): ClientResult<CardReply> = ClientResult.Ready(CardReply("applied", 1L, true, "", null, null, null, false))
            override suspend fun present(account: String, locale: String, dark: Boolean): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun dispose(account: String, ref: String) = Unit
        }
        val drafts = object : ChatDraftRepository {
            override suspend fun load(account: String, conversation: String): String? = null
            override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun clear(account: String, conversation: String) = Unit
            override suspend fun clearAccount(account: String) = Unit
        }
        val outboxRepo = object : ChatOutboxRepository {
            override fun readable(account: String): Boolean = true
            override suspend fun load(account: String, conversation: String): List<QueuedSend> = emptyList()
            override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override suspend fun clearAccount(account: String) = Unit
        }
        val media: MediaRepository = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = accounts,
            session = session,
            drafts = drafts,
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = cards,
            store = ChatOutboxCoordinator(outboxRepo, backgroundScope)
        )
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect(events::add) }

        // 1. Save text message + Agent CardItem from Agent DM -> passes raw "QA-Bot-R4" label and emits SavedToNotepad.
        vm.onAction(ChatAction.Load("a", "dm:agent"))
        runCurrent()
        vm.onAction(ChatAction.SaveToNotepad("m-1"))
        vm.onAction(ChatAction.SaveToNotepad("card:surf-agent"))
        // Negative control: tombstone emits zero saveToNotepad RPCs.
        vm.onAction(ChatAction.SaveToNotepad("m-deleted"))
        runCurrent()
        assertEquals(
            listOf(
                Triple("dm:agent", "m-1", "QA-Bot-R4"),
                Triple("dm:agent", "wire-agent-card-1", "QA-Bot-R4")
            ),
            savedCalls
        )
        assertEquals(listOf(ChatEvent.SavedToNotepad, ChatEvent.SavedToNotepad), events)

        // 2. Inside Notepad: Call/VideoCall and SaveToNotepad fail closed, and ConfirmClearNotepad clears timeline in-place.
        events.clear()
        savedCalls.clear()
        currentHeader = ConversationHeader(title = null, isNotepad = true)
        currentRows = listOf(
            MessageSummary(
                "note-1",
                null,
                own = true,
                deleted = false,
                text = "Secret note",
                createdAt = stamp,
                sourceLabel = "QA-Bot-R4"
            )
        )
        vm.onAction(ChatAction.Load("a", notepadId))
        runCurrent()
        assertTrue(vm.state.value.isNotepad)
        assertFalse(vm.state.value.agentVoiceCallCapable)
        assertEquals(1, vm.state.value.rows.size)

        vm.onAction(ChatAction.Call)
        vm.onAction(ChatAction.VideoCall)
        vm.onAction(ChatAction.SaveToNotepad("note-1"))
        runCurrent()
        assertTrue("Notepad must never emit Call/VideoCall or self-SaveToNotepad", events.isEmpty() && savedCalls.isEmpty())

        vm.onAction(ChatAction.AskClearNotepad)
        runCurrent()
        assertTrue(vm.state.value.confirmClearNotepad)
        vm.onAction(ChatAction.ConfirmClearNotepad)
        runCurrent()
        assertEquals(listOf(notepadId), clearedNotepads)
        assertFalse(vm.state.value.confirmClearNotepad)
        assertTrue("Clear Notepad must leave user inside empty Notepad timeline", vm.state.value.rows.isEmpty())
        assertEquals(notepadId, vm.state.value.conversationId)

        // 3. MLS group SaveToNotepad passes raw group title "QA-Group-R4" and emits ChatEvent.SavedToNotepad.
        val mlsSavedCalls = mutableListOf<Triple<String, String, String?>>()
        val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA-Group-R4",
                    members = 3L,
                    agents = 1L,
                    approval = false,
                    myRole = MlsGroupRole.MEMBER,
                    hostNode = null,
                    hostIpVisible = false,
                    push = MlsGroupPush.ALL,
                    catchUp = MlsGroupCatchUp.IDLE,
                    catchUpDone = 0L,
                    catchUpTotal = 0L,
                    privacyDelayArmed = false,
                    privacySendAfter = null,
                    quotaPost = null,
                    quotaCommit = null,
                    lastLogSeq = 7L,
                    lastActivityAt = stamp * 1000L,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 7L,
                    lastPost = null
                )
            )

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                MlsGroupHistory(
                    posts = listOf(
                        MlsGroupPost(
                            logSeq = 7L,
                            postId = "post-7",
                            author = MlsGroupAuthor("peer-a", "Peer A", aiFlag = false, isMe = false),
                            appendedAt = stamp * 1000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Important group update",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(7L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                    ),
                    floorLogSeq = 1L,
                    lastLogSeq = 7L,
                    more = false
                )
            )

            override suspend fun savePostToNotepad(
                account: String,
                groupId: String,
                postId: String,
                sourceLabel: String?,
                operationId: String
            ): ClientResult<SavedNoteReceipt> {
                mlsSavedCalls += Triple(groupId, postId, sourceLabel)
                return ClientResult.Ready(SavedNoteReceipt(notepadId, "saved-mls-1", 0))
            }

            override fun events(account: String): Flow<MlsGroupSignal> = MutableSharedFlow()
        }
        val mlsVm = MlsGroupChatViewModel(MlsGroupSession(mlsRepo, backgroundScope), InMemoryMlsGroupNotices())
        val mlsEvents = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { mlsVm.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { mlsVm.events.collect(mlsEvents::add) }
        mlsVm.onAction(ChatAction.Load("a", "mls:g-r4", "g-r4"))
        runCurrent()
        mlsVm.onAction(ChatAction.SaveToNotepad("l7"))
        runCurrent()
        assertEquals(listOf(Triple("g-r4", "post-7", "QA-Group-R4")), mlsSavedCalls)
        assertEquals(listOf(ChatEvent.SavedToNotepad), mlsEvents)
    }

    @Test
    fun inlineAgentRunApprovalsDismissOptimisticallyFilterAlreadyDecidedAndEvictStaleRefusals() = runTest(timeout = 5.seconds) {
        val (session, accounts) = makeSessionAndAccounts()
        var listCalls = 0
        var currentApprovals = listOf(
            AgentRunApproval(
                approvalId = "appr-live-1",
                conversationId = "dm:agent",
                agent = "bot-1",
                status = "pending",
                tool = "shell",
                preview = "cargo test",
                expiresAt = "1999999999",
                decision = null,
                outcome = null
            ),
            AgentRunApproval(
                approvalId = "appr-stale-1",
                conversationId = "dm:agent",
                agent = "bot-1",
                status = "pending",
                tool = "fs.write",
                preview = "write report.md",
                expiresAt = "1999999999",
                decision = null,
                outcome = null
            ),
            AgentRunApproval(
                approvalId = "appr-ghost-denied",
                conversationId = "dm:agent",
                agent = "bot-1",
                status = "pending",
                tool = "rm",
                preview = "rm -rf",
                expiresAt = "1999999999",
                decision = "denied",
                outcome = null
            )
        )
        val gate = CompletableDeferred<ClientResult<AgentRunApproval>>()
        var decideHandler: suspend (String, Boolean) -> ClientResult<AgentRunApproval> = { _, _ -> gate.await() }
        val agentsRepo = object : AgentDirectoryRepository {
            override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> =
                ClientResult.Ready(AgentPage(WindowedPage(emptyList(), null, null), "0"))
            override suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun changes(account: String, journal: String): ClientResult<AgentChanges> =
                ClientResult.Ready(AgentChanges(emptyList(), journal, false))
            override suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?> = ClientResult.Ready(null)
            override suspend fun decideCreation(
                account: String,
                requestId: String,
                requestHash: String,
                approved: Boolean
            ): ClientResult<PendingAgentCreation> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun editPersona(
                account: String,
                anchor: String,
                persona: AgentPersona,
                confirmed: Boolean
            ): ClientResult<AgentSummary> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun delete(account: String, anchor: String, confirmed: Boolean): ClientResult<AgentSummary> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun conversation(account: String, anchor: String): ClientResult<String?> = ClientResult.Ready("dm:agent")

            override suspend fun listApprovals(account: String, includeDecided: Boolean): ClientResult<List<AgentRunApproval>> {
                listCalls++
                return ClientResult.Ready(if (includeDecided) currentApprovals else currentApprovals.filter { it.pending })
            }

            override suspend fun decideApproval(account: String, approvalId: String, approved: Boolean): ClientResult<AgentRunApproval> =
                decideHandler(approvalId, approved)
        }
        val tasksRepo = object : TaskDirectoryRepository {
            override suspend fun contextPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskContext>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))
            override suspend fun taskPage(account: String, conversation: String, cursor: String?): ClientResult<WindowedPage<TaskRecord>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))
            override suspend fun detail(account: String, conversation: String, task: String): ClientResult<TaskRecord> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
            override suspend fun permissionPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskPermission>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))
            override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String): ClientResult<TaskPermission> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
            override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> =
                ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))
            override fun pending(account: String): TaskAttempt? = null
            override suspend fun contextualAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String, topics: Set<TaskTopic>): Flow<ClientResult<Unit>> = MutableSharedFlow()
        }
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> =
                ClientResult.Ready(emptyList())
            override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> =
                ClientResult.Ready(ConversationHeader("Bot", ai = true))
            override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> =
                ClientResult.Ready(SendReceipt("m-1"))

            private val liveUpdates = MutableSharedFlow<ClientResult<org.ramflux.data.ChatSignal>>()
            override fun updates(account: String): Flow<ClientResult<org.ramflux.data.ChatSignal>> = liveUpdates
        }
        val drafts = object : ChatDraftRepository {
            override suspend fun load(account: String, conversation: String): String? = null
            override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun clear(account: String, conversation: String) = Unit
            override suspend fun clearAccount(account: String) = Unit
        }
        val outboxRepo = object : ChatOutboxRepository {
            override fun readable(account: String): Boolean = true
            override suspend fun load(account: String, conversation: String): List<QueuedSend> = emptyList()
            override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override suspend fun clearAccount(account: String) = Unit
        }
        val media: MediaRepository = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = accounts,
            session = session,
            drafts = drafts,
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            store = ChatOutboxCoordinator(outboxRepo, backgroundScope),
            agents = agentsRepo,
            tasks = tasksRepo
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "dm:agent"))
        runCurrent()

        // 1. Ghost row with decision == "denied" is filtered out immediately.
        assertEquals(listOf("appr-live-1", "appr-stale-1"), vm.state.value.agentApprovals.map { it.approvalId })

        // 2. Single-tap Approve optimistically dismisses appr-live-1 immediately EVEN BEFORE the RPC completes!
        vm.onAction(ChatAction.AgentApprovalDecide("appr-live-1", approve = true))
        runCurrent()
        assertEquals(listOf("appr-stale-1"), vm.state.value.agentApprovals.map { it.approvalId })
        assertNull(vm.state.value.pendingTaskConfirm)

        currentApprovals = currentApprovals.filterNot { it.approvalId == "appr-live-1" }
        gate.complete(
            ClientResult.Ready(
                AgentRunApproval(
                    approvalId = "appr-live-1",
                    conversationId = "dm:agent",
                    agent = "bot-1",
                    status = "approved",
                    tool = "shell",
                    preview = "cargo test",
                    expiresAt = "1999999999",
                    decision = "approved"
                )
            )
        )
        runCurrent()
        assertEquals(listOf("appr-stale-1"), vm.state.value.agentApprovals.map { it.approvalId })

        // 3. Stale refusal (approval_expired) permanently evicts ghost banner + refreshes agent.approval.list!
        val listBeforeStale = listCalls
        decideHandler = { _, _ ->
            currentApprovals = emptyList()
            ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    1,
                    ClientOutcome.REFUSED,
                    statusName = "approval_expired",
                    check = "approval_expired"
                )
            )
        }
        vm.onAction(ChatAction.AgentApprovalDecide("appr-stale-1", approve = false))
        runCurrent()
        assertTrue("stale approval_expired banner must be permanently evicted", vm.state.value.agentApprovals.isEmpty())
        assertTrue("stale refusal must refresh agent.approval.list", listCalls > listBeforeStale)
        assertNull("stale eviction must not paint a blocking error banner", vm.state.value.problem)
    }

    @Test
    fun pendingInlineApprovalSuppressesPrxWrapperTaskAndTypingProgressAndResumesAfterDecision() = runTest(timeout = 5.seconds) {
        val (session, accounts) = makeSessionAndAccounts()
        var currentApprovals = listOf(
            AgentRunApproval(
                approvalId = "appr-shell-1",
                conversationId = "dm:agent",
                agent = "bot-1",
                status = "pending",
                tool = "shell",
                preview = "echo R21-OPPO-ALLOW-OK",
                expiresAt = "1999999999",
                decision = null,
                outcome = null
            )
        )
        val liveSignals = MutableSharedFlow<ClientResult<org.ramflux.data.ChatSignal>>(extraBufferCapacity = 8)
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String): ClientResult<List<TimelineSummary>> =
                ClientResult.Ready(emptyList())
            override suspend fun header(account: String, conversation: String): ClientResult<ConversationHeader> =
                ClientResult.Ready(ConversationHeader("QA-Bot-R4", ai = true))
            override suspend fun sendAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> =
                ClientResult.Ready(SendReceipt("m-1"))
            override fun updates(account: String): Flow<ClientResult<org.ramflux.data.ChatSignal>> = liveSignals
        }
        val agentsRepo = object : AgentDirectoryRepository {
            override suspend fun agentPage(account: String, cursor: String?): ClientResult<AgentPage> =
                ClientResult.Ready(AgentPage(WindowedPage(emptyList(), null, null), "0"))
            override suspend fun agent(account: String, anchor: String): ClientResult<AgentSummary> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun changes(account: String, journal: String): ClientResult<AgentChanges> =
                ClientResult.Ready(AgentChanges(emptyList(), journal, false))
            override suspend fun pendingCreation(account: String): ClientResult<PendingAgentCreation?> = ClientResult.Ready(null)
            override suspend fun decideCreation(
                account: String,
                requestId: String,
                requestHash: String,
                approved: Boolean
            ): ClientResult<PendingAgentCreation> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun editPersona(
                account: String,
                anchor: String,
                persona: AgentPersona,
                confirmed: Boolean
            ): ClientResult<AgentSummary> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun delete(account: String, anchor: String, confirmed: Boolean): ClientResult<AgentSummary> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
            override suspend fun conversation(account: String, anchor: String): ClientResult<String?> = ClientResult.Ready("dm:agent")
            override suspend fun listApprovals(account: String, includeDecided: Boolean): ClientResult<List<AgentRunApproval>> =
                ClientResult.Ready(if (includeDecided) currentApprovals else currentApprovals.filter { it.pending })
            override suspend fun decideApproval(account: String, approvalId: String, approved: Boolean): ClientResult<AgentRunApproval> {
                currentApprovals = emptyList()
                return ClientResult.Ready(
                    AgentRunApproval(
                        approvalId = approvalId,
                        conversationId = "dm:agent",
                        agent = "bot-1",
                        status = "approved",
                        tool = "shell",
                        preview = "echo R21-OPPO-ALLOW-OK",
                        expiresAt = "1999999999",
                        decision = "approved"
                    )
                )
            }
        }
        val taskList = listOf(
            TaskRecord(
                id = "prx-wrapper-proposed",
                conversation = "dm:agent",
                version = 1uL,
                title = "shell",
                state = "proposed",
                requester = "bot-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false,
                createdAt = stamp
            ),
            TaskRecord(
                id = "prx-wrapper-needs-me",
                conversation = "dm:agent",
                version = 1uL,
                title = "shell",
                state = "needs_me",
                requester = "bot-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false,
                createdAt = stamp + 1L
            ),
            TaskRecord(
                id = "task-regular-human",
                conversation = "dm:agent",
                version = 1uL,
                title = "Review PR #42",
                state = "proposed",
                requester = "peer-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false,
                createdAt = stamp + 2L
            ),
            TaskRecord(
                id = "prx-done-history",
                conversation = "dm:agent",
                version = 2uL,
                title = "Completed tool",
                state = "done",
                requester = "bot-1",
                assignee = "a",
                steps = emptyList(),
                result = null,
                pendingResolution = false,
                stalled = false,
                createdAt = stamp + 3L
            )
        )
        val tasksRepo = object : TaskDirectoryRepository {
            override suspend fun contextPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskContext>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))
            override suspend fun taskPage(account: String, conversation: String, cursor: String?): ClientResult<WindowedPage<TaskRecord>> =
                ClientResult.Ready(WindowedPage(taskList, null, null))
            override suspend fun detail(account: String, conversation: String, task: String): ClientResult<TaskRecord> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
            override suspend fun permissionPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskPermission>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))
            override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String): ClientResult<TaskPermission> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
            override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> =
                ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))
            override fun pending(account: String): TaskAttempt? = null
            override suspend fun contextualAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String, topics: Set<TaskTopic>): Flow<ClientResult<Unit>> = MutableSharedFlow()
        }
        val drafts = object : ChatDraftRepository {
            override suspend fun load(account: String, conversation: String): String? = null
            override suspend fun save(account: String, conversation: String, text: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun clear(account: String, conversation: String) = Unit
            override suspend fun clearAccount(account: String) = Unit
        }
        val outboxRepo = object : ChatOutboxRepository {
            override fun readable(account: String): Boolean = true
            override suspend fun load(account: String, conversation: String): List<QueuedSend> = emptyList()
            override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> =
                ClientResult.Ready(Unit)
            override suspend fun clearAccount(account: String) = Unit
        }
        val media: MediaRepository = UnavailableMediaRepository()
        val vm = ChatViewModel(
            history = history,
            accounts = accounts,
            session = session,
            drafts = drafts,
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            store = ChatOutboxCoordinator(outboxRepo, backgroundScope),
            agents = agentsRepo,
            tasks = tasksRepo
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "dm:agent"))
        runCurrent()

        // Emit live agent.progress while approval is pending -> peerTyping must stay suppressed while awaiting approval!
        liveSignals.emit(
            ClientResult.Ready(
                org.ramflux.data.ChatSignal(
                    refresh = false,
                    agentProgress = org.ramflux.data.AgentProgressSignal(
                        conversationId = "dm:agent",
                        runId = "run-77",
                        kind = "tool",
                        turnId = "turn-77"
                    ),
                    conversationId = "dm:agent"
                )
            )
        )
        runCurrent()

        assertEquals(listOf("appr-shell-1"), vm.state.value.agentApprovals.map { it.approvalId })
        assertFalse("peerTyping/agentProgress banner must be suppressed while inline approval is active", vm.state.value.peerTyping)
        val visibleTaskIdsWhilePending = vm.state.value.rows.filterIsInstance<TaskItem>().map { it.task.id }
        assertEquals(
            "prx-* proposed/needs_me wrappers must be suppressed while non-prx & completed tasks remain visible",
            listOf("task-regular-human", "prx-done-history"),
            visibleTaskIdsWhilePending
        )

        // Once user taps Approve and inlineAgentApprovals becomes empty, live agentProgress resumes immediately
        // AND the lagging prx-* proposed/needs_me wrapper tasks stay suppressed during post-approval execution!
        vm.onAction(ChatAction.AgentApprovalDecide("appr-shell-1", approve = true))
        runCurrent()
        assertTrue(vm.state.value.agentApprovals.isEmpty())
        assertTrue("live agentProgress must resume automatically once inline approval clears", vm.state.value.peerTyping)
        val visibleTaskIdsAfterApprove = vm.state.value.rows.filterIsInstance<TaskItem>().map { it.task.id }
        assertEquals(
            "lagging prx-* proposed/needs_me wrappers must not flash right after inline approval decision",
            listOf("task-regular-human", "prx-done-history"),
            visibleTaskIdsAfterApprove
        )
    }

    @Test
    fun mlsGroupChatViewModelNormalizesBothBareAndPrefixedMemberAnchorIntoSelfPrincipals() = runTest(timeout = 5.seconds) {
        val bareOwnAnchor = "ABg155OwnBareAnchor000000000000000000000000"
        val prefixedOwnAnchor = "principal-$bareOwnAnchor"
        val mlsRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA-Group-R4",
                    members = 2L,
                    agents = 1L,
                    approval = false,
                    myRole = MlsGroupRole.ADMIN,
                    hostNode = null,
                    hostIpVisible = false,
                    push = MlsGroupPush.ALL,
                    catchUp = MlsGroupCatchUp.IDLE,
                    catchUpDone = 0L,
                    catchUpTotal = 0L,
                    privacyDelayArmed = false,
                    privacySendAfter = null,
                    quotaPost = null,
                    quotaCommit = null,
                    lastLogSeq = 1L,
                    lastActivityAt = stamp,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 1L,
                    lastPost = null
                )
            )
            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(
                MlsGroupHistory(
                    listOf(
                        MlsGroupPost(
                            logSeq = 1L,
                            postId = "p-sibling-leaf",
                            author = org.ramflux.data.MlsGroupAuthor(
                                anchor = bareOwnAnchor,
                                display = "QA-iOS-H1",
                                aiFlag = false,
                                isMe = true
                            ),
                            appendedAt = stamp * 1000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Sibling device post",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(1L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                    ),
                    1L,
                    1L,
                    false
                )
            )
            override suspend fun members(
                account: String,
                groupId: String,
                cursor: String?
            ): ClientResult<org.ramflux.data.MlsGroupPage<org.ramflux.data.MlsGroupMember>> = ClientResult.Ready(
                org.ramflux.data.MlsGroupPage(
                    listOf(
                        org.ramflux.data.MlsGroupMember(
                            anchor = prefixedOwnAnchor,
                            display = "QA-iOS-H1",
                            role = MlsGroupRole.ADMIN,
                            aiFlag = false,
                            devices = 2L,
                            // Simulates paired secondary device where aggregated member row carries primary leaf `isMe = false`.
                            isMe = false
                        ),
                        org.ramflux.data.MlsGroupMember(
                            anchor = "principal-CDx999BotBareAnchor000000000000000000000000",
                            display = "QA-Bot-R4",
                            role = MlsGroupRole.MEMBER,
                            aiFlag = true,
                            devices = 1L,
                            isMe = false
                        )
                    ),
                    null
                )
            )
            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        }
        val mlsSession = MlsGroupSession(mlsRepo, backgroundScope)
        val mlsVm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { mlsVm.state.collect() }
        mlsVm.onAction(ChatAction.Load("local-acct-uuid", "g-r4", "g-r4", "QA-Group-R4"))
        runCurrent()

        val selfPrincipals = mlsVm.state.value.selfPrincipals
        assertTrue("bare 43-char own anchor must be in selfPrincipals", bareOwnAnchor in selfPrincipals)
        assertTrue("principal-prefixed own anchor must be in selfPrincipals", prefixedOwnAnchor in selfPrincipals)
        assertFalse("peer anchor must not be in selfPrincipals", "CDx999BotBareAnchor000000000000000000000000" in selfPrincipals)
    }

    @Test
    fun mlsGroupChatHeaderUpdatesPeerAvatarCacheKeyImmediatelyWhenAvatarIdReplacesSameFilePath() = runTest(timeout = 5.seconds) {
        val samePath = "/tmp/group-g-r4-avatar.png"
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)
        var currentAvatar: org.ramflux.data.MlsGroupAvatar? = org.ramflux.data.MlsGroupAvatar("av-1", 10L)
        var avatarGets = 0
        val mlsRepo = object : org.ramflux.data.MlsGroupRepository by org.ramflux.data.UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA-Group-R4",
                    members = 3L,
                    agents = 0L,
                    approval = false,
                    myRole = MlsGroupRole.OWNER,
                    hostNode = null,
                    hostIpVisible = false,
                    push = MlsGroupPush.ALL,
                    catchUp = MlsGroupCatchUp.IDLE,
                    catchUpDone = 0L,
                    catchUpTotal = 0L,
                    privacyDelayArmed = false,
                    privacySendAfter = null,
                    quotaPost = null,
                    quotaCommit = null,
                    lastLogSeq = 5L,
                    lastActivityAt = 1_798_000_000L,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 5L,
                    lastPost = null,
                    avatar = currentAvatar
                )
            )
            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> = ClientResult.Ready(MlsGroupHistory(emptyList(), 1L, 5L, false))
            override suspend fun members(
                account: String,
                groupId: String,
                cursor: String?
            ): ClientResult<org.ramflux.data.MlsGroupPage<org.ramflux.data.MlsGroupMember>> =
                ClientResult.Ready(org.ramflux.data.MlsGroupPage(emptyList(), null))
            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun avatarGet(account: String, groupId: String): ClientResult<org.ramflux.data.MlsGroupAvatarFile> {
                avatarGets += 1
                return ClientResult.Ready(org.ramflux.data.MlsGroupAvatarFile(currentAvatar, samePath))
            }
            override fun events(account: String): Flow<MlsGroupSignal> = bus
        }
        val mlsSession = MlsGroupSession(mlsRepo, backgroundScope)
        val mlsVm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { mlsVm.state.collect() }
        mlsVm.onAction(ChatAction.Load("a", "mls:g-r4", "g-r4", "QA-Group-R4"))
        runCurrent()

        assertEquals(samePath, mlsVm.state.value.peerAvatarPath)
        assertEquals("av-1", mlsVm.state.value.peerAvatarCacheKey)

        // Replace avatar via incoming E2EE `settings` event (`av-1` -> `av-2`) with identical file path.
        val getsBefore = avatarGets
        val nextAv = org.ramflux.data.MlsGroupAvatar("av-2", 20L)
        currentAvatar = nextAv
        bus.emit(
            MlsGroupSignal.Service(
                "g-r4",
                MlsGroupPost(
                    logSeq = 6L,
                    postId = "",
                    author = null,
                    appendedAt = 1_798_000_050_000L,
                    kind = MlsGroupPostKind.SETTINGS,
                    text = null,
                    replyTo = null,
                    mentions = emptyList(),
                    state = MlsGroupPostState.Sent(6L),
                    changes = emptyList(),
                    settingsName = null,
                    settingsApproval = null,
                    by = null,
                    settingsAvatar = nextAv
                )
            )
        )
        runCurrent()

        assertTrue("group.avatar.get must re-run on avatarId change", avatarGets > getsBefore)
        assertEquals(samePath, mlsVm.state.value.peerAvatarPath)
        assertEquals("av-2", mlsVm.state.value.peerAvatarCacheKey)
    }
}
