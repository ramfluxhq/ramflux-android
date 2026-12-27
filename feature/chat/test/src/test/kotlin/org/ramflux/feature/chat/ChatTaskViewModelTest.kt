// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.AppLockPhase
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.MediaTransfers
import org.ramflux.data.NoMediaStager
import org.ramflux.data.TaskAttempt
import org.ramflux.data.TaskContext
import org.ramflux.data.TaskDecision
import org.ramflux.data.TaskDirectoryRepository
import org.ramflux.data.TaskOutcome
import org.ramflux.data.TaskPermission
import org.ramflux.data.TaskPermissionKind
import org.ramflux.data.TaskRecord
import org.ramflux.data.TaskStep
import org.ramflux.data.TaskTopic
import org.ramflux.data.UnavailableReason
import org.ramflux.data.WindowedPage
import org.ramflux.data.cards.CardLifecycle
import org.ramflux.data.cards.CardSessionRepository
import org.ramflux.data.cards.CardState
import org.ramflux.data.cards.CardSurfacePage
import org.ramflux.data.cards.CardSurfaceRef
import org.ramflux.data.cards.CardTree
import org.ramflux.data.cards.UnavailableCardSessionRepository
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R

@OptIn(ExperimentalCoroutinesApi::class)
class ChatTaskViewModelTest {

    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private class FakeTaskDirectory : TaskDirectoryRepository {
        val tasksByConversation = linkedMapOf<String, MutableList<TaskRecord>>()
        val permissions = mutableListOf<TaskPermission>()
        val mutations = mutableListOf<Pair<String, TaskAttempt>>()
        val approvalDecisions = mutableListOf<Triple<String, TaskPermission, Boolean>>()
        val subscribedTopics = mutableListOf<Set<TaskTopic>>()
        var activeUpdateCollectors = 0
        var taskReads = 0
        var mutateResult: ((TaskAttempt) -> ClientResult<TaskOutcome>)? = null
        var approvalResult: ((TaskPermission, Boolean) -> ClientResult<Unit>)? = null
        var pendingAttempt: TaskAttempt? = null
        private val updateFeed = MutableSharedFlow<ClientResult<Unit>>(extraBufferCapacity = 16)

        fun emitUpdate() {
            updateFeed.tryEmit(ClientResult.Ready(Unit))
        }

        override suspend fun contextPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskContext>> =
            ClientResult.Ready(WindowedPage(emptyList(), null, null))

        override suspend fun taskPage(account: String, conversation: String, cursor: String?): ClientResult<WindowedPage<TaskRecord>> {
            taskReads++
            val rows = tasksByConversation[conversation].orEmpty().toList()
            return ClientResult.Ready(WindowedPage(rows, null, null))
        }

        override suspend fun detail(account: String, conversation: String, task: String): ClientResult<TaskRecord> {
            val found = tasksByConversation[conversation].orEmpty().firstOrNull { it.id == task }
            return found?.let { ClientResult.Ready(it) }
                ?: ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
        }

        override suspend fun permissionPage(account: String, cursor: String?): ClientResult<WindowedPage<TaskPermission>> =
            ClientResult.Ready(WindowedPage(permissions.toList(), null, null))

        override suspend fun permission(account: String, kind: TaskPermissionKind, reference: String): ClientResult<TaskPermission> {
            val found = permissions.firstOrNull { it.kind == kind && it.reference == reference }
            return found?.let { ClientResult.Ready(it) }
                ?: ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
        }

        override suspend fun decideApproval(account: String, expected: TaskPermission, approve: Boolean): ClientResult<Unit> {
            approvalDecisions += Triple(account, expected, approve)
            approvalResult?.let { return it(expected, approve) }
            val nextStatus = if (approve) "approved" else "denied"
            val idx = permissions.indexOfFirst { it.reference == expected.reference }
            if (idx >= 0) permissions[idx] = permissions[idx].copy(status = nextStatus)
            return ClientResult.Ready(Unit)
        }

        override suspend fun mutate(account: String, attempt: TaskAttempt): ClientResult<TaskOutcome> {
            mutations += account to attempt
            mutateResult?.let { return it(attempt) }
            val list = tasksByConversation[attempt.expected.conversation]
            val idx = list?.indexOfFirst { it.id == attempt.expected.id } ?: -1
            if (idx >= 0 && list != null) {
                val nextState = when (attempt.decision) {
                    TaskDecision.ACCEPT -> "running"
                    TaskDecision.DECLINE -> "cancelled"
                    TaskDecision.CANCEL -> "cancelled"
                }
                list[idx] = list[idx].copy(state = nextState, version = list[idx].version + 1uL)
            }
            return ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))
        }

        override fun pending(account: String): TaskAttempt? = pendingAttempt

        override suspend fun contextualAvailability(): ClientResult<Unit> =
            ClientResult.Unavailable(ClientFeature.TASKS, UnavailableReason.FEATURE_NOT_INSTALLED)

        override fun updates(account: String, topics: Set<TaskTopic>): Flow<ClientResult<Unit>> {
            subscribedTopics += topics
            return updateFeed
                .onStart { activeUpdateCollectors++ }
                .onCompletion { activeUpdateCollectors-- }
        }
    }

    private fun proposedTask(id: String = "task-proposed", version: ULong = 7uL) = TaskRecord(
        id = id,
        conversation = "c",
        version = version,
        title = "Audit repository",
        state = "proposed",
        requester = "human",
        assignee = "agent-1",
        steps = listOf(TaskStep("s1", "Inspect diff", "pending", null)),
        result = null,
        pendingResolution = false,
        stalled = false
    )

    private fun needsMeTask(id: String = "task-needs-me", version: ULong = 3uL) = TaskRecord(
        id = id,
        conversation = "c",
        version = version,
        title = "Deploy preview build",
        state = "needs_me",
        requester = "human",
        assignee = "agent-1",
        steps = listOf(
            TaskStep("s1", "Compile release", "done", null),
            TaskStep("s2", "Approve tool execution", "needs_me", "Confirm file write")
        ),
        result = null,
        pendingResolution = false,
        stalled = false
    )

    private fun approvalPermission(
        reference: String = "appr-local-1",
        taskId: String? = "task-needs-me",
        confirmation: String = "attended_local",
        status: String = "pending"
    ) = TaskPermission(
        id = "perm-$reference",
        reference = reference,
        kind = TaskPermissionKind.APPROVAL,
        server = "workspace-mcp",
        tool = "fs.write",
        status = status,
        expires = 1_900_000_000L,
        scope = "write:/tmp/report.txt",
        revoked = false,
        fullDelegation = false,
        capabilities = listOf("fs.write"),
        registryHash = null,
        manifestHash = null,
        argumentsHash = "h1",
        decision = null,
        grant = null,
        conversation = "c",
        task = taskId,
        step = "s2",
        openingRevision = 3uL,
        requester = "human",
        assignee = "agent-1",
        executor = "agent-1",
        delivery = null,
        reason = "Save audit summary",
        confirmation = confirmation
    )

    private fun TestScope.openDm(
        tasks: FakeTaskDirectory,
        history: FakeChatHistory = FakeChatHistory(),
        accounts: FakeChatAccounts = FakeChatAccounts(),
        session: FakeChatSession = FakeChatSession()
    ): ChatViewModel {
        val media = FakeChatMedia()
        val vm = ChatViewModel(
            history = history,
            accounts = accounts,
            session = session,
            drafts = FakeChatDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            store = FakeChatOutbox(),
            tasks = tasks
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
        return vm
    }

    @Test fun dmWithZeroMessagesRendersTasksAndHandlesAcceptDeclineCancelApprovalAndUpdates() = runTest(timeout = 5.seconds) {
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(proposedTask(), needsMeTask())
            permissions += approvalPermission()
            permissions += approvalPermission(reference = "appr-conv-only", taskId = null)
        }
        val vm = openDm(tasks)

        // Zero plain messages, yet timeline is NOT empty: 2 tasks + 1 unmatched pending conversation approval.
        assertTrue(vm.state.value.loaded)
        val taskItems = vm.state.value.rows.filterIsInstance<TaskItem>()
        assertEquals(3, taskItems.size)
        assertEquals(listOf("task-proposed", "task-needs-me"), taskItems.filterNot { it.standaloneApproval }.map { it.task.id })
        assertEquals(listOf("appr-local-1"), taskItems.first { it.task.id == "task-needs-me" }.approvals.map { it.reference })
        assertTrue(taskItems.any { it.standaloneApproval && it.approvals.single().reference == "appr-conv-only" })

        // Subscription uses the exact task + approval topics.
        assertEquals(
            setOf(TaskTopic.TASKS, TaskTopic.APPROVAL_REQUESTED, TaskTopic.APPROVAL_GRANTED, TaskTopic.APPROVAL_DENIED),
            tasks.subscribedTopics.single()
        )

        // Toggle steps disclosure.
        vm.onAction(ChatAction.TaskToggleSteps("task-needs-me"))
        runCurrent()
        assertTrue(vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-needs-me" }.expanded)

        // Accept proposed task sends exact expected version (7uL) and reloads.
        vm.onAction(ChatAction.TaskAccept("task-proposed"))
        runCurrent()
        val acceptAttempt = tasks.mutations.single().second
        assertEquals(TaskDecision.ACCEPT, acceptAttempt.decision)
        assertEquals(7uL, acceptAttempt.expected.version)
        assertEquals("running", vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-proposed" }.task.state)

        // Decline another proposed task.
        tasks.tasksByConversation["c"]!!.add(proposedTask(id = "task-decline", version = 4uL))
        tasks.emitUpdate()
        runCurrent()
        vm.onAction(ChatAction.TaskDecline("task-decline"))
        runCurrent()
        val declineAttempt = tasks.mutations.last().second
        assertEquals(TaskDecision.DECLINE, declineAttempt.decision)
        assertEquals(4uL, declineAttempt.expected.version)
        assertEquals("cancelled", vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-decline" }.task.state)

        // Cancel requires explicit confirmation before mutating.
        val mutationsBeforeCancel = tasks.mutations.size
        vm.onAction(ChatAction.TaskRequestCancel("task-proposed"))
        runCurrent()
        assertTrue(vm.state.value.pendingTaskConfirm is TaskConfirm.CancelTask)
        assertEquals(mutationsBeforeCancel, tasks.mutations.size)
        vm.onAction(ChatAction.TaskDismissConfirm)
        runCurrent()
        assertNull(vm.state.value.pendingTaskConfirm)
        assertEquals(mutationsBeforeCancel, tasks.mutations.size)
        vm.onAction(ChatAction.TaskRequestCancel("task-proposed"))
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertEquals(TaskDecision.CANCEL, tasks.mutations.last().second.decision)
        assertEquals("cancelled", vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-proposed" }.task.state)

        // Approve requires explicit confirmation before calling grant.approve.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-local-1", approve = true))
        runCurrent()
        val approveConfirm = vm.state.value.pendingTaskConfirm as TaskConfirm.DecideApproval
        assertTrue(approveConfirm.approve)
        assertTrue(tasks.approvalDecisions.isEmpty())
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertEquals(1, tasks.approvalDecisions.size)
        assertEquals("appr-local-1", tasks.approvalDecisions.single().second.reference)
        assertTrue(tasks.approvalDecisions.single().third)
        assertEquals(
            "approved",
            vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-needs-me" }.approvals.single().status
        )

        // Deny standalone approval requires confirmation and calls grant.deny.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("approval:appr-conv-only", "appr-conv-only", approve = false))
        runCurrent()
        assertFalse((vm.state.value.pendingTaskConfirm as TaskConfirm.DecideApproval).approve)
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertEquals("appr-conv-only", tasks.approvalDecisions.last().second.reference)
        assertFalse(tasks.approvalDecisions.last().third)
    }

    @Test fun negativeControlRemoteAppApprovalRefusesApproveFailClosedAndAllowsOnlyDeny() = runTest(timeout = 5.seconds) {
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(needsMeTask())
            permissions += approvalPermission(reference = "appr-remote-1", confirmation = TaskPermission.REMOTE_APP)
        }
        val vm = openDm(tasks)

        // Direct approve dispatch MUST fail closed: no confirmation dialog, zero SDK calls, localized signing notice.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-remote-1", approve = true))
        runCurrent()
        assertNull(vm.state.value.pendingTaskConfirm)
        assertTrue(tasks.approvalDecisions.isEmpty())
        assertEquals(
            uiText(R.string.chat_task_approval_remote_app_only),
            vm.state.value.rows.filterIsInstance<TaskItem>().single().notice
        )
        // Confirming afterwards does nothing.
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertTrue(tasks.approvalDecisions.isEmpty())

        // Deny IS allowed for remote_app after confirmation.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-remote-1", approve = false))
        runCurrent()
        assertNotNull(vm.state.value.pendingTaskConfirm)
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertEquals(1, tasks.approvalDecisions.size)
        assertFalse(tasks.approvalDecisions.single().third)
    }

    @Test fun negativeControlLockAndAccountSwitchClearTasksConfirmationsAndStopUpdates() = runTest(timeout = 5.seconds) {
        val session = FakeChatSession()
        val accounts = FakeChatAccounts()
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(needsMeTask())
            permissions += approvalPermission()
        }
        val vm = openDm(tasks, accounts = accounts, session = session)
        vm.onAction(ChatAction.TaskRequestCancel("task-needs-me"))
        runCurrent()
        assertEquals(1, vm.state.value.rows.filterIsInstance<TaskItem>().size)
        assertNotNull(vm.state.value.pendingTaskConfirm)
        assertEquals(1, tasks.activeUpdateCollectors)

        // Engaging app lock immediately clears TaskItems, pending confirmations, and cancels task updates.
        val open = session.status.value
        session.status.value = open.copy(appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        runCurrent()
        assertTrue(vm.state.value.rows.filterIsInstance<TaskItem>().isEmpty())
        assertNull(vm.state.value.pendingTaskConfirm)
        assertEquals(0, tasks.activeUpdateCollectors)
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        assertTrue(tasks.mutations.isEmpty())

        // Unlocking reloads cleanly; switching to another conversation/account clears prior tasks immediately.
        session.status.value = open
        runCurrent()
        assertEquals(1, vm.state.value.rows.filterIsInstance<TaskItem>().size)
        assertEquals(1, tasks.activeUpdateCollectors)
        vm.onAction(ChatAction.TaskRequestCancel("task-needs-me"))
        runCurrent()
        accounts.active = "b"
        vm.onAction(ChatAction.Load("b", "c-other"))
        runCurrent()
        assertTrue(vm.state.value.rows.filterIsInstance<TaskItem>().isEmpty())
        assertNull(vm.state.value.pendingTaskConfirm)

        // Leaving via Back also stops task updates.
        vm.onAction(ChatAction.Back)
        runCurrent()
        assertEquals(0, tasks.activeUpdateCollectors)
    }

    @Test fun negativeControlFailedMutationsKeepOriginalTaskAndApprovalStateIntact() = runTest(timeout = 5.seconds) {
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(proposedTask(), needsMeTask())
            permissions += approvalPermission()
            mutateResult = {
                ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
            }
            approvalResult = { _, _ ->
                ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE))
            }
        }
        val vm = openDm(tasks)

        // Failed task.accept keeps state == "proposed" (no fake accepted state) and surfaces localized error notice.
        vm.onAction(ChatAction.TaskAccept("task-proposed"))
        runCurrent()
        val proposed = vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-proposed" }
        assertEquals("proposed", proposed.task.state)
        assertFalse(proposed.busy)
        assertNotNull(proposed.notice)

        // Failed grant.deny keeps approval status == "pending" (no fake denied state) and surfaces error notice.
        vm.onAction(ChatAction.TaskRequestApprovalDecision("task-needs-me", "appr-local-1", approve = false))
        vm.onAction(ChatAction.TaskConfirmAction)
        runCurrent()
        val needsMe = vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-needs-me" }
        assertEquals("pending", needsMe.approvals.single().status)
        assertFalse(needsMe.busy)
        assertNotNull(needsMe.notice)

        // Pending reconciliation: UNKNOWN outcome retains original operationId on retry.
        var firstOpId: String? = null
        tasks.mutateResult = { attempt ->
            firstOpId = attempt.operationId
            tasks.pendingAttempt = attempt
            ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        }
        vm.onAction(ChatAction.TaskAccept("task-proposed"))
        runCurrent()
        assertNotNull(firstOpId)
        assertEquals(
            uiText(R.string.chat_task_outcome_unknown),
            vm.state.value.rows.filterIsInstance<TaskItem>().first { it.task.id == "task-proposed" }.notice
        )

        var secondOpId: String? = null
        tasks.mutateResult = { attempt ->
            secondOpId = attempt.operationId
            tasks.pendingAttempt = null
            ClientResult.Ready(TaskOutcome(attempt.expected.id, pending = false, accepted = true))
        }
        vm.onAction(ChatAction.TaskAccept("task-proposed"))
        runCurrent()
        assertEquals("retry must reconcile using the retained pending operationId", firstOpId, secondOpId)
    }

    @Test
    fun round15TasksChronologicalOrderFilterStaleTerminalAndFallbackMarkRead() = runTest(timeout = 5.seconds) {
        val m1 = org.ramflux.data.MessageSummary(
            id = "msg-100",
            sender = "bot-dev",
            own = false,
            deleted = false,
            text = "First turn",
            createdAt = 1_798_198_700L
        )
        val m2 = org.ramflux.data.MessageSummary(
            id = "msg-200",
            sender = "bot-dev",
            own = false,
            deleted = false,
            text = "Latest turn",
            createdAt = 1_798_198_730L
        )
        val markedIds = mutableListOf<String>()
        val history = FakeChatHistory().apply {
            paging = {
                ClientResult.Ready(
                    org.ramflux.data.TimelinePage(
                        rows = listOf(m1, m2),
                        older = "cursor-older-page",
                        trailingPeerReadId = "hidden-unsupported-tail",
                        allVisibleIncomingRead = false
                    )
                )
            }
        }
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(
                // Stale terminal task older than loaded message window (`older != null`) -> omitted from recent view.
                proposedTask(id = "task-stale-done").copy(state = "done", createdAt = 1_798_198_600L),
                // Active non-terminal task older than loaded window -> MUST still render at top!
                needsMeTask(id = "task-active-old").copy(createdAt = 1_798_198_650L),
                // Mid-window terminal task -> interleaved chronologically between msg-100 and msg-200.
                proposedTask(id = "task-mid-done").copy(state = "done", createdAt = 1_798_198_710L)
            )
            permissions += approvalPermission(taskId = "task-active-old")
        }
        // Unix milliseconds! Must normalize to 1_798_198_720L seconds.
        val cardRef = CardSurfaceRef(
            ref = "surf-mid",
            version = 1L,
            hash = "h-mid",
            closed = false,
            outOfSync = false,
            createdAt = 1_798_198_720_000L
        )
        val cardsRepo = object : CardSessionRepository by UnavailableCardSessionRepository() {
            override suspend fun page(account: String, conversation: String, cursor: String?): ClientResult<CardSurfacePage> =
                ClientResult.Ready(CardSurfacePage(listOf(cardRef), null))

            override fun state(account: String, ref: String): CardState? = if (ref == "surf-mid") {
                CardState(
                    ref = ref,
                    lifecycle = CardLifecycle.READY,
                    fallback = "Status Card",
                    renderAllowed = true,
                    tree = CardTree.EMPTY,
                    resumed = true,
                    hostRequest = null,
                    awaitingDecision = false,
                    draftConflict = false
                )
            } else {
                null
            }
        }
        val wrappedHistory = object : org.ramflux.data.MessageHistoryRepository by history {
            override suspend fun markRead(account: String, conversation: String, messageId: String): ClientResult<Unit> {
                markedIds += messageId
                // Simulate non-transient refusal on hidden unsupported tail ID -> ChatViewModel falls back to msg-200!
                return if (messageId == "hidden-unsupported-tail") {
                    ClientResult.Failed(
                        ClientProblem(
                            ClientFailureKind.FAILED,
                            1,
                            ClientOutcome.REFUSED,
                            statusName = "message_not_found",
                            check = "message_not_found"
                        )
                    )
                } else {
                    ClientResult.Ready(Unit)
                }
            }
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history = wrappedHistory,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = cardsRepo,
            store = FakeChatOutbox(),
            tasks = tasks
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()

        val rowIds = vm.state.value.rows.map { it.id }
        assertEquals(
            listOf("task:task-active-old", "msg-100", "task:task-mid-done", "card:surf-mid", "msg-200"),
            rowIds
        )
        assertFalse("stale terminal task older than paginated window must not clutter bottom", "task:task-stale-done" in rowIds)

        // Viewing the newest row triggers trailing read mark and falls back cleanly to latest visible incoming msg-200 if refused.
        vm.onAction(ChatAction.Shown("msg-200"))
        runCurrent()
        assertEquals(listOf("hidden-unsupported-tail", "msg-200"), markedIds)
    }

    @Test
    fun liveTrailingTaskWatchUpdateRefreshesTrailingWatermarkAndPreservesUnseenNegativeControl() = runTest {
        val m1 = org.ramflux.data.MessageSummary(
            id = "msg-100",
            sender = "bot-dev",
            own = false,
            deleted = false,
            text = "First turn",
            createdAt = 1_798_198_700L
        )
        val m2 = org.ramflux.data.MessageSummary(
            id = "msg-200",
            sender = "bot-dev",
            own = false,
            deleted = false,
            text = "Second turn",
            createdAt = 1_798_198_710L
        )
        val m3 = org.ramflux.data.MessageSummary(
            id = "msg-300",
            sender = "bot-dev",
            own = false,
            deleted = false,
            text = "Unseen newer turn",
            createdAt = 1_798_198_730L
        )
        var currentPage = org.ramflux.data.TimelinePage(
            rows = listOf(m1, m2),
            older = null,
            trailingPeerReadId = null,
            allVisibleIncomingRead = false
        )
        val markedIds = mutableListOf<String>()
        val history = FakeChatHistory().apply {
            paging = { ClientResult.Ready(currentPage) }
        }
        val wrappedHistory = object : org.ramflux.data.MessageHistoryRepository by history {
            override suspend fun markRead(account: String, conversation: String, message: String): ClientResult<Unit> {
                markedIds += message
                return ClientResult.Ready(Unit)
            }
        }
        val tasks = FakeTaskDirectory().apply {
            tasksByConversation["c"] = mutableListOf(
                proposedTask(id = "task-live").copy(state = "running", createdAt = 1_798_198_715L)
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history = wrappedHistory,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = media,
            stager = NoMediaStager,
            queue = MediaTransfers(media, session, backgroundScope),
            cards = UnavailableCardSessionRepository(),
            store = FakeChatOutbox(),
            tasks = tasks
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()

        vm.onAction(ChatAction.Shown("msg-200"))
        runCurrent()
        assertEquals(listOf("msg-200"), markedIds)

        // Positive control: a live task.changed arrives without message.received, adding a trailing hidden task row.
        currentPage = org.ramflux.data.TimelinePage(
            rows = listOf(m1, m2),
            older = null,
            trailingPeerReadId = "hidden-live-task-tail-1",
            allVisibleIncomingRead = true
        )
        tasks.tasksByConversation["c"] = mutableListOf(
            proposedTask(id = "task-live").copy(state = "done", version = 2uL, createdAt = 1_798_198_715L)
        )
        tasks.emitUpdate()
        runCurrent()
        assertEquals(listOf("msg-200", "hidden-live-task-tail-1"), markedIds)

        // Negative control: when an unseen newer visible message (msg-300) also arrived and reader is still at msg-200,
        // task.changed must NOT mark msg-300 or a subsequent trailing hidden row prematurely.
        currentPage = org.ramflux.data.TimelinePage(
            rows = listOf(m1, m2, m3),
            older = null,
            trailingPeerReadId = "hidden-live-task-tail-2",
            allVisibleIncomingRead = false
        )
        tasks.emitUpdate()
        runCurrent()
        assertEquals(listOf("msg-200", "hidden-live-task-tail-1"), markedIds)
    }
}
