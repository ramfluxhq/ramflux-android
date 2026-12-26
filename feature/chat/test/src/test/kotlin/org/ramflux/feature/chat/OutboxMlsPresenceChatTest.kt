// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ChatSignal
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ConversationHeader
import org.ramflux.data.InMemoryMlsGroupNotices
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageSummary
import org.ramflux.data.MlsGroup
import org.ramflux.data.MlsGroupAuthor
import org.ramflux.data.MlsGroupCatchUp
import org.ramflux.data.MlsGroupEdit
import org.ramflux.data.MlsGroupHistory
import org.ramflux.data.MlsGroupMember
import org.ramflux.data.MlsGroupPage
import org.ramflux.data.MlsGroupPost
import org.ramflux.data.MlsGroupPostKind
import org.ramflux.data.MlsGroupPostState
import org.ramflux.data.MlsGroupPush
import org.ramflux.data.MlsGroupReact
import org.ramflux.data.MlsGroupReaction
import org.ramflux.data.MlsGroupRepository
import org.ramflux.data.MlsGroupRole
import org.ramflux.data.MlsGroupSend
import org.ramflux.data.MlsGroupSession
import org.ramflux.data.MlsGroupSignal
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.NoMediaStager
import org.ramflux.data.SendChangedSignal
import org.ramflux.data.SendDeliveryState
import org.ramflux.data.SendReceipt
import org.ramflux.data.SendStatusSummary
import org.ramflux.data.TaskAttempt
import org.ramflux.data.TaskContext
import org.ramflux.data.TaskDirectoryRepository
import org.ramflux.data.TaskOutcome
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskStep
import org.ramflux.data.TaskTopic
import org.ramflux.data.TimelinePage
import org.ramflux.data.UnavailableMediaRepository
import org.ramflux.data.UnavailableMlsGroups
import org.ramflux.data.WindowedPage
import org.ramflux.data.cards.UnavailableCardSessionRepository

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxMlsPresenceChatTest {

    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.observe(vm: ChatViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    private fun TestScope.observeMls(vm: MlsGroupChatViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }

    @Test
    fun fiveBurstUnderContactRequestPendingDeterministicallyFailsAllFiveAndRetriesInPlace() = runTest(timeout = 10.seconds) {
        // Covers mixed realistic burst completions:
        // - items 0..1 fail synchronously with ContactRequestPending (even while online = true & outcome = UNKNOWN on item 1),
        // - items 2..3 return pending = true and settle via conversation.send.changed(FAILED, ContactRequestPending),
        // - item 4 returns pending = true with its event dropped, settling deterministically via sendStatus(phase = "failed")!
        var allowRetrySuccess = false
        val persistedRows = mutableListOf<MessageSummary>()
        val opIndex = LinkedHashMap<String, Int>()
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("Pending Bob", peer = "root-bob"))
            reading = { ClientResult.Ready(persistedRows.toList()) }
            paging = { ClientResult.Ready(TimelinePage(rows = persistedRows.toList(), older = null)) }
            sendStatusFor = { op ->
                val idx = opIndex[op]
                if (idx == 4 && !allowRetrySuccess) {
                    ClientResult.Ready(
                        SendStatusSummary(
                            phase = "failed",
                            delivered = false,
                            effects = "none",
                            cancelled = false,
                            messageId = null,
                            errorCode = "ContactRequestPending"
                        )
                    )
                } else {
                    ClientResult.Ready(
                        SendStatusSummary(
                            phase = "pending",
                            delivered = null,
                            effects = null,
                            cancelled = false,
                            messageId = null
                        )
                    )
                }
            }
        }
        val sendingHistory = object : org.ramflux.data.MessageHistoryRepository by history {
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                history.sentOperations += operationId
                if (allowRetrySuccess) {
                    val wireId = "wire-$operationId"
                    persistedRows += MessageSummary(
                        wireId,
                        "me",
                        own = true,
                        deleted = false,
                        text = text,
                        createdAt = 500L,
                        receipts = listOf(org.ramflux.data.MessageReceipt("bob-dev", "sent"))
                    )
                    return ClientResult.Ready(SendReceipt(messageId = wireId, pending = false))
                }
                val idx = opIndex.getOrPut(operationId) { opIndex.size }
                return when (idx) {
                    0 -> ClientResult.Failed(
                        ClientProblem(
                            ClientFailureKind.FAILED,
                            1,
                            ClientOutcome.REFUSED,
                            statusName = "ContactRequestPending",
                            check = "ContactRequestPending"
                        )
                    )
                    1 -> ClientResult.Failed(
                        ClientProblem(
                            ClientFailureKind.FAILED,
                            16,
                            ClientOutcome.UNKNOWN,
                            statusName = "ContactRequestPending",
                            check = "ContactRequestPending"
                        )
                    )
                    else -> ClientResult.Ready(
                        SendReceipt(
                            messageId = null,
                            pending = true,
                            clientMessageId = "cmi-$idx"
                        )
                    )
                }
            }
        }
        val session = FakeChatSession().apply {
            status.value = status.value.copy(appLock = AppLockPhase.OPEN)
        }
        val vm = ChatViewModel(
            history = sendingHistory,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            network = NetworkConnectivity { true }
        )
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:bob", null, "Pending Bob"))
        advanceUntilIdle()

        // Fire rapid 5-message burst!
        for (i in 1..5) {
            vm.onAction(ChatAction.Draft("BURST-MSG-$i"))
            vm.onAction(ChatAction.Send)
        }
        runCurrent()

        // Emit async conversation.send.changed(FAILED) for items 2 and 3 (leaving item 4 to sendStatus reconciliation).
        val ops = opIndex.entries.toList()
        assertEquals(5, ops.size)
        for (idx in listOf(2, 3)) {
            val opId = ops[idx].key
            history.signal(
                ChatSignal(
                    refresh = false,
                    sendChanged = SendChangedSignal(
                        operationId = opId,
                        clientMessageId = "cmi-$idx",
                        conversationId = "dm:bob",
                        deliveryState = SendDeliveryState.FAILED,
                        errorCode = "ContactRequestPending"
                    ),
                    conversationId = "dm:bob"
                )
            )
        }
        advanceUntilIdle()

        val burstRows = vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }
        assertEquals("must render exactly 5 bubbles with zero duplicates", 5, burstRows.size)
        assertTrue(
            "all 5 burst entries must deterministically settle to FAILED, got ${burstRows.map { it.delivery }}",
            burstRows.all { it.delivery == LocalDelivery.FAILED }
        )

        // Retry item 5 after peer accepts -> mints fresh operationId and updates in-place with zero duplicate bubbles!
        allowRetrySuccess = true
        val fifthLocalId = burstRows[4].id
        val oldFifthOp = ops[4].key
        vm.onAction(ChatAction.Retry(fifthLocalId))
        advanceUntilIdle()

        val afterRetryRows = vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }
        assertEquals("retry must update in-place with zero duplicate bubbles", 5, afterRetryRows.size)
        assertEquals(4, afterRetryRows.count { it.delivery == LocalDelivery.FAILED })
        val deliveredRetryRow = afterRetryRows.single { it.delivery == null }
        assertEquals(Receipt.SENT, deliveredRetryRow.receipt)
        assertNotEquals("definite failure retry must mint a fresh operationId", oldFifthOp, history.sentOperations.last())
    }

    @Test
    fun trailingTaskAndSurfaceRowsMarkReadAtTailWithoutPrematureOffscreenRead() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("QA-Bot-R4", unread = 3, peer = "root-bot", ai = true))
        }
        val session = FakeChatSession().apply {
            status.value = status.value.copy(appLock = AppLockPhase.OPEN)
        }

        // Case 1 (Negative + Positive): Two visible incoming messages ("m1", "m2") followed by hidden trailing "task-3".
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("m1", "bot", own = false, deleted = false, text = "First", createdAt = 100L),
                        MessageSummary("m2", "bot", own = false, deleted = false, text = "Second", createdAt = 101L)
                    ),
                    older = null,
                    trailingPeerReadId = "task-row-3"
                )
            )
        }
        val vm = ChatViewModel(
            history = history,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository()
        )
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:bot", null, "QA-Bot-R4"))
        advanceUntilIdle()

        // Negative control: user has only scrolled to "m1" while "m2" is still below -> marks "m1", NOT "task-row-3"!
        assertTrue("must not mark trailing row while visible incoming rows exist and aren't shown", history.marked.isEmpty())
        vm.onAction(ChatAction.Shown("m1"))
        advanceUntilIdle()
        assertEquals(listOf("m1"), history.marked)

        // Positive: user scrolls to newest visible row "m2" -> advances read receipt to "task-row-3"!
        vm.onAction(ChatAction.Shown("m2"))
        advanceUntilIdle()
        assertEquals(listOf("m1", "task-row-3"), history.marked)

        // Live 3-burst trailing `task`/`surface` updates arriving while chat is already open at tail (with transient backpressure once):
        // Compose `list` does not change (`rows` stays ["m1", "m2"]), yet `read()` immediately advances to "task-row-6" and retries backpressure!
        var backpressureAttempts = 0
        history.marking = { id ->
            if (id == "task-row-6" && backpressureAttempts == 0) {
                backpressureAttempts++
                ClientResult.Failed(
                    ClientProblem(
                        ClientFailureKind.FAILED,
                        15,
                        ClientOutcome.NONE,
                        statusName = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE,
                        check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE
                    )
                )
            } else {
                ClientResult.Ready(Unit)
            }
        }
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("m1", "bot", own = false, deleted = false, text = "First", createdAt = 100L),
                        MessageSummary("m2", "bot", own = false, deleted = false, text = "Second", createdAt = 101L)
                    ),
                    older = null,
                    trailingPeerReadId = "task-row-6",
                    allVisibleIncomingRead = true
                )
            )
        }
        vm.onAction(ChatAction.Refresh)
        advanceUntilIdle()
        assertEquals(1, backpressureAttempts)
        assertEquals(listOf("m1", "task-row-3", "task-row-6", "task-row-6"), history.marked)
        history.marking = null

        // Negative control on reopen: when `allVisibleIncomingRead == false` (genuine unread visible message "m4" below "m3"),
        // reopening the DM and viewing only "m3" + live Refresh with "task-row-8" MUST NOT mark "m4" or "task-row-8"!
        history.marked.clear()
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("m3", "bot", own = false, deleted = false, text = "Read head", createdAt = 150L),
                        MessageSummary("m4", "bot", own = false, deleted = false, text = "Unread tail", createdAt = 151L)
                    ),
                    older = null,
                    trailingPeerReadId = "task-row-7",
                    allVisibleIncomingRead = false
                )
            )
        }
        vm.onAction(ChatAction.Load("a", "dm:bot-unread-visible", null, "QA-Bot-R4"))
        advanceUntilIdle()
        assertTrue("genuine unread visible message must preserve unread state before Shown", history.marked.isEmpty())
        vm.onAction(ChatAction.Shown("m3"))
        advanceUntilIdle()
        assertEquals(listOf("m3"), history.marked)
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("m3", "bot", own = false, deleted = false, text = "Read head", createdAt = 150L),
                        MessageSummary("m4", "bot", own = false, deleted = false, text = "Unread tail", createdAt = 151L)
                    ),
                    older = null,
                    trailingPeerReadId = "task-row-8",
                    allVisibleIncomingRead = false
                )
            )
        }
        vm.onAction(ChatAction.Refresh)
        advanceUntilIdle()
        assertEquals("live refresh while scrolled above unread m4 must not mark m4 or task-row-8", listOf("m3"), history.marked)

        // Positive control on reopen: reopening an Agent DM whose visible incoming messages were ALREADY read in a prior session
        // (`allVisibleIncomingRead == true`) with 3 trailing hidden `TaskUpdate`/`surface` rows clears trailing unread immediately!
        history.marked.clear()
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("m-base", "bot", own = false, deleted = false, text = "OK-BASE", createdAt = 160L),
                        MessageSummary("u-own-1", "me", own = true, deleted = false, text = "Prompt 1", createdAt = 165L),
                        MessageSummary("u-own-2", "me", own = true, deleted = false, text = "Prompt 2", createdAt = 166L)
                    ),
                    older = null,
                    trailingPeerReadId = "task-row-12",
                    allVisibleIncomingRead = true
                )
            )
        }
        vm.onAction(ChatAction.Load("a", "dm:bot-reopened-trailing", null, "QA-Bot-R4"))
        advanceUntilIdle()
        assertEquals(listOf("task-row-12"), history.marked)

        // Case 2: DM with ONLY own prompt "u1" and trailing peer surface/task row "surface-row-9" (zero visible peer messages).
        history.marked.clear()
        history.paging = {
            ClientResult.Ready(
                TimelinePage(
                    rows = listOf(
                        MessageSummary("u1", "me", own = true, deleted = false, text = "Run status", createdAt = 200L)
                    ),
                    older = null,
                    trailingPeerReadId = "surface-row-9"
                )
            )
        }
        vm.onAction(ChatAction.Load("a", "dm:bot-surface-only", null, "QA-Bot-R4"))
        advanceUntilIdle()
        assertEquals(listOf("surface-row-9"), history.marked)
    }

    @Test
    fun taskChangedRefreshesGrantListSoLivePrxApprovalSucceedsImmediately() = runTest(timeout = 5.seconds) {
        val updateFeed = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 8)
        var grantListCalls = 0
        val permissions = mutableListOf<TaskPermission>()
        val taskRecords = mutableListOf(
            TaskRecord(
                id = "prx-task-1",
                conversation = "dm:bot",
                version = 1uL,
                title = "Execute workspace check",
                state = "running",
                requester = "human-1",
                assignee = "agent-1",
                steps = listOf(TaskStep("s1", "shell", "running", null)),
                result = null,
                pendingResolution = false,
                stalled = false
            )
        )
        val decidedRefs = mutableListOf<Pair<String, Boolean>>()
        val taskRepo = object : TaskDirectoryRepository {
            override suspend fun contextPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskContext>> =
                ClientResult.Ready(WindowedPage(emptyList(), null, null))

            override suspend fun taskPage(account: String, conversation: String, cursor: String?): ClientResult<WindowedPage<TaskRecord>> =
                ClientResult.Ready(WindowedPage(taskRecords.toList(), null, null))

            override suspend fun detail(account: String, conversation: String, task: String): ClientResult<TaskRecord> =
                ClientResult.Ready(taskRecords.first { it.id == task })

            override suspend fun permissionPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskPermission>> {
                grantListCalls++
                return ClientResult.Ready(WindowedPage(permissions.toList(), null, null))
            }

            override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String): ClientResult<TaskPermission> =
                ClientResult.Ready(permissions.first { it.reference == reference })

            override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> {
                decidedRefs += expected.reference to approve
                val idx = permissions.indexOfFirst { it.reference == expected.reference }
                if (idx >= 0) permissions[idx] = permissions[idx].copy(status = if (approve) "approved" else "denied")
                return ClientResult.Ready(Unit)
            }

            override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> =
                ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))

            override fun pending(account: String): TaskAttempt? = null
            override suspend fun contextualAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override fun updates(account: String, topics: Set<TaskTopic>): Flow<ClientResult<Unit>> = updateFeed
        }

        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("QA-Bot", peer = "root-bot", ai = true))
        }
        val session = FakeChatSession().apply {
            status.value = status.value.copy(appLock = AppLockPhase.OPEN)
        }
        val vm = ChatViewModel(
            history = history,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            tasks = taskRepo
        )
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:bot", null, "QA-Bot"))
        advanceUntilIdle()
        val initialGrantCalls = grantListCalls
        assertTrue(initialGrantCalls >= 1)
        assertEquals(0, vm.state.value.rows.filterIsInstance<TaskItem>().single().approvals.size)

        // Task transitions to needs_me and Core adds task_approval_1 to grant.list, emitting ONLY "task.changed"!
        taskRecords[0] = taskRecords[0].copy(
            state = "needs_me",
            version = 2uL,
            steps = listOf(TaskStep("s1", "shell", "needs_me", "approval_required"))
        )
        permissions += TaskPermission(
            id = "perm-1",
            reference = "task_approval_1",
            kind = TaskPermissionKind.APPROVAL,
            server = null,
            tool = "shell",
            status = "pending",
            expires = 1_900_000_000L,
            scope = null,
            revoked = null,
            fullDelegation = null,
            capabilities = listOf("external_tool_invoke"),
            registryHash = null,
            manifestHash = null,
            argumentsHash = "h1",
            decision = null,
            grant = null,
            conversation = "dm:bot",
            task = "prx-task-1",
            step = "s1",
            openingRevision = 1uL,
            requester = "human-1",
            assignee = "agent-1",
            executor = null,
            delivery = null,
            reason = null,
            confirmation = "attended_local"
        )
        updateFeed.tryEmit(ClientResult.Ready(Unit))
        advanceUntilIdle()

        assertTrue("task.changed must re-fetch grant.list", grantListCalls > initialGrantCalls)
        val taskRow = vm.state.value.rows.filterIsInstance<TaskItem>().single()
        assertEquals(1, taskRow.approvals.size)
        assertEquals("shell", taskRow.approvals.single().tool)

        // Inline Approve succeeds cleanly!
        vm.onAction(ChatAction.TaskRequestApprovalDecision("prx-task-1", "task_approval_1", approve = true))
        vm.onAction(ChatAction.TaskConfirmAction)
        advanceUntilIdle()
        assertEquals(listOf("task_approval_1" to true), decidedRefs)
    }

    @Test
    fun mlsChatViewModelEditedIndicatorExpectedRevisionAndMlsPrefixMediaSend() = runTest(timeout = 5.seconds) {
        val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)
        val editedCalls = mutableListOf<Triple<String, String, Long>>()
        val preparedGroups = mutableListOf<String>()
        val fakeRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override fun events(account: String): Flow<MlsGroupSignal> = events

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA-Group-R4",
                    members = 2L,
                    agents = 1L,
                    approval = false,
                    myRole = MlsGroupRole.OWNER,
                    hostNode = "node-vd2",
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
                    lastActivityAt = 1_000L,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 1L,
                    lastPost = null,
                    warnings = emptyList()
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
                            logSeq = 1L,
                            postId = "mls-post-1",
                            author = MlsGroupAuthor("anc-me", "Me", aiFlag = false, isMe = true),
                            appendedAt = 1_000_000L,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Original MLS text",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(1L),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null,
                            revision = 1L,
                            editedAt = null
                        )
                    ),
                    floorLogSeq = 1L,
                    lastLogSeq = 1L,
                    more = false
                )
            )

            override suspend fun members(account: String, groupId: String, cursor: String?): ClientResult<MlsGroupPage<MlsGroupMember>> =
                ClientResult.Ready(MlsGroupPage(emptyList(), null))

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)

            override suspend fun markRead(account: String, groupId: String, logSeq: Long) =
                ClientResult.Ready(org.ramflux.data.MlsGroupRead(logSeq, 0L, 0L))

            override suspend fun editPost(
                account: String,
                groupId: String,
                postId: String,
                text: String,
                expectedRevision: Long
            ): ClientResult<MlsGroupEdit> {
                editedCalls += Triple(groupId, postId, expectedRevision)
                return ClientResult.Ready(MlsGroupEdit(postId, revision = 2L, editedAt = 2_000_000L, logSeq = 2L))
            }

            override suspend fun prepareGroupFile(
                account: String,
                groupId: String,
                fileName: String,
                mime: String,
                bytes: ByteArray,
                width: Int?,
                height: Int?,
                animated: Boolean?,
                thumbnail: MediaThumbnail?
            ): ClientResult<String> {
                preparedGroups += groupId
                return ClientResult.Ready("prep-1")
            }

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> = ClientResult.Ready(MlsGroupSend("mls-att-2", MlsGroupPostState.Sent(3L)))
        }

        val sessionScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val mlsSession = MlsGroupSession(fakeRepo, sessionScope, clock = { 2_000_000L })
            val vm = MlsGroupChatViewModel(mlsSession, InMemoryMlsGroupNotices())
            observeMls(vm)

            // Load with "mls:grp-r4" conversationId and groupId = null.
            vm.onAction(ChatAction.Load(accountId = "acct-1", conversationId = "mls:grp-r4", groupId = null, title = "QA-Group-R4"))
            advanceUntilIdle()

            // 1. Unedited MLS post (revision == 1L && editedAt == null) MUST NOT show Edited!
            val initialMsg = vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }.single()
            assertEquals(1L, initialMsg.revision)
            assertFalse("unedited MLS post at revision=1 must NOT show Edited", initialMsg.edited)

            // 2. Editing sends expectedRevision = 1L (NOT 0L!) and immediately updates text + Edited indicator!
            vm.onAction(ChatAction.Select(initialMsg.id))
            vm.onAction(ChatAction.Edit)
            vm.onAction(ChatAction.Draft("Edited MLS text"))
            vm.onAction(ChatAction.Send)
            advanceUntilIdle()

            assertEquals(listOf(Triple("grp-r4", "mls-post-1", 1L)), editedCalls)
            val afterEditMsg = vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }.single()
            assertEquals(2L, afterEditMsg.revision)
            assertTrue("edited MLS post at revision=2 must show Edited", afterEditMsg.edited)

            // 3. Picked media attachment send succeeds cleanly against normalized "grp-r4"!
            vm.sendPickedAttachment("sample-test.png", "image/png", byteArrayOf(1, 2, 3, 4))
            advanceUntilIdle()
            assertEquals(listOf("grp-r4"), preparedGroups)
            assertEquals(null, vm.state.value.problem)
        } finally {
            sessionScope.cancel()
        }
    }

    @Test
    fun extendedAsyncStatusPollCatchesDelayedMultiDeviceBurstFailureAndDmReactionTogglesOptimistically() = runTest(timeout = 10.seconds) {
        // 1) Delayed multi-device send failure arriving after 10s (past the old 1.72s poll window):
        //    verify poll at 12s transitions the tail send to FAILED deterministically!
        var statusPolls = 0
        val reactCalls = mutableListOf<Triple<String, String, Boolean>>()
        val baseRow = MessageSummary(
            id = "wire-msg-rx-1",
            sender = "peer-dev",
            own = false,
            deleted = false,
            text = "React to this message",
            createdAt = 1_710_000_000L,
            reactions = listOf(org.ramflux.data.MessageReaction("❤️", 1, mine = false))
        )
        var currentRows = listOf(baseRow)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("Peer", peer = "root-peer"))
            reading = { ClientResult.Ready(currentRows) }
            paging = { ClientResult.Ready(TimelinePage(rows = currentRows, older = null)) }
            sendStatusFor = {
                statusPolls += 1
                // First 6 polls (0ms, 120ms, 400ms, 1.2s, 3s, 7s) stay "pending"; 7th poll (12s) reports "failed"!
                if (statusPolls < 7) {
                    ClientResult.Ready(
                        SendStatusSummary(
                            phase = "pending",
                            delivered = false,
                            effects = null,
                            cancelled = false,
                            messageId = null
                        )
                    )
                } else {
                    ClientResult.Ready(
                        SendStatusSummary(
                            phase = "failed",
                            delivered = false,
                            effects = null,
                            cancelled = false,
                            messageId = null,
                            errorCode = "ContactRequestPending"
                        )
                    )
                }
            }
        }
        val wrappedHistory = object : org.ramflux.data.MessageHistoryRepository by history {
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> =
                ClientResult.Ready(
                    SendReceipt(
                        messageId = null,
                        pending = true,
                        clientMessageId = "cmi-$operationId"
                    )
                )

            override suspend fun react(
                account: String,
                conversation: String,
                message: String,
                token: String,
                remove: Boolean,
                operationId: String
            ): ClientResult<Unit> {
                reactCalls += Triple(message, token, remove)
                return ClientResult.Ready(Unit)
            }
        }
        val session = FakeChatSession().apply {
            status.value = status.value.copy(appLock = AppLockPhase.OPEN)
        }
        val vm = ChatViewModel(
            history = wrappedHistory,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            network = NetworkConnectivity { true }
        ).apply {
            clockMs = { testScheduler.currentTime + 1_710_000_000_000L }
        }
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:peer", null, "Peer"))
        advanceUntilIdle()

        // Positive + Negative control on DM reactions:
        // Peer-only reaction `❤️` starts with `mine = false`.
        val initialItem = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "wire-msg-rx-1" }
        assertEquals(listOf(ReactionCount("❤️", 1, mine = false)), initialItem.reactions)

        // First tap on `👍` sends `remove = false` and holds `ReactionCount("👍", 1, mine = true)` even while
        // `currentRows` still returns stale pre-commit reactions without `👍`!
        vm.onAction(ChatAction.Select("wire-msg-rx-1"))
        vm.onAction(ChatAction.React("👍"))
        advanceUntilIdle()
        assertEquals(listOf(Triple("wire-msg-rx-1", "👍", false)), reactCalls)
        val afterAdd = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "wire-msg-rx-1" }
        assertTrue(afterAdd.reactions.contains(ReactionCount("👍", 1, mine = true)))
        assertTrue(afterAdd.reactions.contains(ReactionCount("❤️", 1, mine = false)))

        // Second tap on `👍` (where `mine == true`) sends `remove = true` and drops `👍` even if
        // `currentRows` transiently still returns `👍` with `mine = true`!
        currentRows = listOf(
            baseRow.copy(
                reactions = listOf(
                    org.ramflux.data.MessageReaction("❤️", 1, mine = false),
                    org.ramflux.data.MessageReaction("👍", 1, mine = true)
                )
            )
        )
        vm.onAction(ChatAction.Select("wire-msg-rx-1"))
        vm.onAction(ChatAction.React("👍"))
        advanceUntilIdle()
        assertEquals(
            listOf(
                Triple("wire-msg-rx-1", "👍", false),
                Triple("wire-msg-rx-1", "👍", true)
            ),
            reactCalls
        )
        val afterRemove = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == "wire-msg-rx-1" }
        assertFalse(afterRemove.reactions.any { it.token == "👍" })

        // Now send an async message whose failure only surfaces on the 12s poll (>= 7th poll):
        // at t < 7s it is still SENDING (negative control), and after advancing through 12s it transitions to FAILED!
        vm.onAction(ChatAction.Draft("Delayed burst tail"))
        vm.onAction(ChatAction.Send)
        testScheduler.advanceTimeBy(4_500L)
        testScheduler.runCurrent()
        val midFlight = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id != "wire-msg-rx-1" }
        assertEquals(LocalDelivery.SENDING, midFlight.delivery)

        advanceUntilIdle()
        val settledTail = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id != "wire-msg-rx-1" }
        assertEquals(LocalDelivery.FAILED, settledTail.delivery)
        assertTrue("extended status poll schedule must reach >= 7th poll (12s)", statusPolls >= 7)
    }

    @Test
    fun dmTextSendRetriesOnAccountCommandBackpressureWithSameOperationIdAndFailsClosedWhenExhausted() = runTest(timeout = 15.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val persistedRows = mutableListOf<MessageSummary>()
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("QA-Bot-R4", peer = "root-bot"))
            reading = { ClientResult.Ready(persistedRows.toList()) }
            paging = { ClientResult.Ready(TimelinePage(rows = persistedRows.toList(), older = null)) }
        }
        val seenOperations = mutableListOf<String>()
        var alwaysBackpressure = false
        val backpressureProblem = ClientProblem(
            ClientFailureKind.FAILED,
            15,
            ClientOutcome.NONE,
            statusName = "RateLimited",
            check = "account_command_backpressure"
        )
        val sendingHistory = object : MessageHistoryRepository by history {
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                seenOperations += operationId
                return if (alwaysBackpressure || seenOperations.size < 3) {
                    ClientResult.Failed(backpressureProblem)
                } else {
                    persistedRows += MessageSummary(
                        "wire-bp-ok",
                        "me",
                        own = true,
                        deleted = false,
                        text = text,
                        createdAt = 500L,
                        receipts = listOf(org.ramflux.data.MessageReceipt("bot-dev", "sent"))
                    )
                    ClientResult.Ready(SendReceipt(messageId = "wire-bp-ok", pending = false, clientMessageId = "cmi-bp-ok"))
                }
            }
        }
        val session = FakeChatSession().apply {
            status.value = status.value.copy(appLock = AppLockPhase.OPEN)
        }
        val vm = ChatViewModel(
            history = sendingHistory,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            network = NetworkConnectivity { true }
        )
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:bot", null, "QA-Bot-R4"))
        advanceUntilIdle()

        // Positive control 1 (ClientOutcome.NONE pre-admission backpressure): keeps bubble QUEUED across bounded
        // online retries and delivers cleanly as a single bubble with zero duplicates.
        vm.onAction(ChatAction.Draft("Hello under backpressure"))
        vm.onAction(ChatAction.Send)
        testScheduler.runCurrent()
        assertEquals(1, seenOperations.size)
        val queuedBubble = vm.state.value.rows.filterIsInstance<MessageItem>().single()
        assertEquals(LocalDelivery.QUEUED, queuedBubble.delivery)

        advanceUntilIdle()
        assertEquals(3, seenOperations.size)
        val deliveredBubble = vm.state.value.rows.filterIsInstance<MessageItem>().single()
        assertNull(deliveredBubble.delivery)

        // Positive control 2 (ClientOutcome.UNKNOWN backpressure): preserves identical operationId for SDK idempotency.
        seenOperations.clear()
        val unknownBackpressure = backpressureProblem.copy(outcome = ClientOutcome.UNKNOWN)
        val unknownOps = mutableListOf<String>()
        val unknownVm = ChatViewModel(
            history = object : MessageHistoryRepository by history {
                override suspend fun send(
                    account: String,
                    conversation: String,
                    text: String,
                    operationId: String
                ): ClientResult<SendReceipt> {
                    unknownOps += operationId
                    return if (unknownOps.size < 3) {
                        ClientResult.Failed(unknownBackpressure)
                    } else {
                        persistedRows += MessageSummary(
                            "wire-bp-unk",
                            "me",
                            own = true,
                            deleted = false,
                            text = text,
                            createdAt = 501L,
                            receipts = listOf(org.ramflux.data.MessageReceipt("bot-dev", "sent"))
                        )
                        ClientResult.Ready(SendReceipt(messageId = "wire-bp-unk", pending = false, clientMessageId = "cmi-bp-unk"))
                    }
                }
            },
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            network = NetworkConnectivity { true }
        )
        observe(unknownVm)
        unknownVm.onAction(ChatAction.Load("a", "dm:bot", null, "QA-Bot-R4"))
        advanceUntilIdle()
        unknownVm.onAction(ChatAction.Draft("Hello unknown outcome"))
        unknownVm.onAction(ChatAction.Send)
        advanceUntilIdle()
        assertEquals(3, unknownOps.size)
        assertEquals("indeterminate-outcome retries must reuse identical operationId", 1, unknownOps.toSet().size)

        // Negative control: persistent account_command_backpressure across all bounded retries settles deterministically to FAILED.
        seenOperations.clear()
        alwaysBackpressure = true
        vm.onAction(ChatAction.Draft("Persistent backpressure"))
        vm.onAction(ChatAction.Send)
        advanceUntilIdle()
        assertEquals("must attempt initial send + 3 bounded online retries (4 total) and stop", 4, seenOperations.size)
        assertEquals(4, seenOperations.toSet().size)
        val failedBubble = vm.state.value.rows.filterIsInstance<MessageItem>().last()
        assertEquals(LocalDelivery.FAILED, failedBubble.delivery)
    }

    @Test
    fun round15EightAttachmentBurstSerializesInOrderAndCachedMlsReentryRefreshesInPlaceReactions() = runTest(timeout = 10.seconds) {
        // 1. Eight concurrent attachment sends serialize strictly 1-by-1 without overlapping prepares.
        val nowMs = 1_798_200_000_000L
        var activePrepares = 0
        var maxConcurrentPrepares = 0
        val callSequence = mutableListOf<String>()
        var postReactions = emptyList<MlsGroupReaction>()
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA-Group-R4",
                    members = 4L,
                    agents = 1L,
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
                    lastLogSeq = 10L,
                    lastActivityAt = nowMs,
                    unread = 0L,
                    unreadMentions = 0L,
                    readLogSeq = 10L,
                    lastPost = null
                )
            )

            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> {
                val posts = if (afterLogSeq != null) {
                    emptyList()
                } else {
                    listOf(
                        MlsGroupPost(
                            logSeq = 10L,
                            postId = "post-10",
                            author = MlsGroupAuthor("a-peer", "Peer", aiFlag = false, isMe = false),
                            appendedAt = nowMs,
                            kind = MlsGroupPostKind.TEXT,
                            text = "Caption target",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(10L),
                            reactions = postReactions,
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                    )
                }
                return ClientResult.Ready(MlsGroupHistory(posts = posts, floorLogSeq = 1L, lastLogSeq = 10L, more = false))
            }

            override suspend fun prepareGroupFile(
                account: String,
                groupId: String,
                fileName: String,
                mime: String,
                bytes: ByteArray,
                width: Int?,
                height: Int?,
                animated: Boolean?,
                thumbnail: MediaThumbnail?
            ): ClientResult<String> {
                activePrepares += 1
                maxConcurrentPrepares = maxOf(maxConcurrentPrepares, activePrepares)
                callSequence += "prep:$fileName"
                kotlinx.coroutines.delay(5L)
                activePrepares -= 1
                return ClientResult.Ready("id-$fileName")
            }

            override suspend fun sendWithPrepares(
                account: String,
                groupId: String,
                prepareIds: List<String>,
                text: String?,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> {
                callSequence += "send:${prepareIds.single()}"
                return ClientResult.Ready(MlsGroupSend("post-${prepareIds.single()}", MlsGroupPostState.Sent(11L)))
            }

            override suspend fun reactPost(
                account: String,
                groupId: String,
                postId: String,
                token: String,
                remove: Boolean
            ): ClientResult<MlsGroupReact> = ClientResult.Failed(
                ClientProblem(
                    ClientFailureKind.FAILED,
                    15,
                    ClientOutcome.NONE,
                    statusName = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE,
                    check = ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE,
                    retryable = true
                )
            )

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)
        }

        val session = MlsGroupSession(repo, backgroundScope, clock = { nowMs })
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { nowMs })
        observeMls(vm)
        vm.onAction(ChatAction.Load("acct-1", "g-1", "g-1", "QA-Group-R4"))
        advanceUntilIdle()
        assertEquals(
            emptyList<ReactionCount>(),
            vm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l10" }.reactions
        )

        // Fire 8 PDF attachments via sendPickedAttachment (even if fired concurrently, attachmentSendMutex serializes them).
        for (i in 1..8) {
            vm.sendPickedAttachment("doc$i.pdf", "application/pdf", byteArrayOf(0x25, 0x50, 0x44, 0x46, i.toByte()))
        }
        advanceUntilIdle()
        assertEquals("prepares must never overlap concurrently", 1, maxConcurrentPrepares)
        val expectedOrder = (1..8).flatMap { i -> listOf("prep:doc$i.pdf", "send:id-doc$i.pdf") }
        assertEquals(expectedOrder, callSequence)

        // 2. Cached re-entry refreshes newest loaded page so offline reaction mutations on existing posts appear immediately.
        postReactions = listOf(MlsGroupReaction(token = "👍", count = 1, mine = false, by = listOf("a-peer")))
        session.openGroup("acct-1", "g-1")
        advanceUntilIdle()
        val refreshedPost = vm.state.value.rows.filterIsInstance<MessageItem>().first { it.id == "l10" }
        assertEquals(1, refreshedPost.reactions.size)
        assertEquals("👍", refreshedPost.reactions.single().token)

        // 3. Transient MLS mutationNotice auto-clears after 5s TTL instead of remaining sticky forever.
        vm.onAction(ChatAction.Select("l10"))
        vm.onAction(ChatAction.React("🔥"))
        testScheduler.runCurrent()
        assertEquals(GroupReason.SYNC_BUSY, vm.state.value.mls?.notice?.reason)
        advanceUntilIdle()
        assertNull("transient mutationNotice must auto-dismiss after TTL", vm.state.value.mls?.notice)
    }
}
