// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.chat
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.*
import org.ramflux.designsystem.UiText
import org.ramflux.designsystem.uiText
import org.ramflux.feature.chat.impl.R
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @get:Rule val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(StandardTestDispatcher())
        }
        // No resetMain here: a view model's IO work (staged file deletes) resumes on Dispatchers.Main after its test
        // returns, and a reset in between made that resume reach the real Android Main, whose Looper is a stub, so the
        // failure surfaced in whichever test ran next. The next test's setMain replaces this one; the class resets once.
    }
    companion object {
        @JvmStatic
        @AfterClass
        fun resetMainAfterClass() = Dispatchers.resetMain()
    }
    private fun TestScope.observe(vm: ChatViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
    }
    private fun TestScope.load(vm: ChatViewModel) {
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
    }

    @Test fun unverifiedGroupContextCannotReadHistoryOrEnableGroupPresentation() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "canonical", "unverified-group"))
        runCurrent()
        assertEquals(0, history.reads)
        assertFalse(vm.state.value.loaded)
        assertNull(vm.state.value.groupId)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun anMlsGroupChatSendsTextButSaysOtherMessageActionsAreNotInThisBuild() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            groupHeading = ClientResult.Ready(ConversationHeader("Group", "g"))
            reading = { ClientResult.Ready(listOf(MessageSummary("p1", "peer", false, false, "hi", 10))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "g", "g"))
        runCurrent()
        assertEquals("g", vm.state.value.groupId)
        assertTrue(vm.state.value.canSend)
        vm.onAction(ChatAction.Select("p1"))
        for (action in listOf(
            ChatAction.Reply,
            ChatAction.Edit,
            ChatAction.React("+1"),
            ChatAction.DeleteForEveryone,
            ChatAction.Forward()
        )) {
            vm.onAction(action)
            runCurrent()
            assertEquals(uiText(R.string.chat_group_not_in_build), vm.state.value.problem)
        }
        assertTrue(history.deleted.isEmpty())
        vm.onAction(ChatAction.Draft("hello"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(1, history.sends)
    }

    @Test fun theRouteTitleShowsUntilTheHeaderNamesTheConversation() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "c", title = "Row title"))
        runCurrent()
        assertEquals(UiText.Data("Row title"), vm.state.value.title)
        history.heading = ClientResult.Ready(ConversationHeader("Actual title"))
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(UiText.Data("Actual title"), vm.state.value.title)
    }

    @Test fun mixedRowsKeepAdjacentMessagesAndActualTitleTimeInState() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            heading = ClientResult.Ready(ConversationHeader("Actual title"))
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("one", "peer", false, false, "approved", 10),
                        CallSummary("call", 11),
                        MessageSummary("deleted", "must-hide", true, true, "must-hide", 12)
                    )
                )
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertTrue(vm.state.value.loaded)
        assertEquals(listOf("one", "call", "deleted"), vm.state.value.rows.map { it.id })
        assertTrue(vm.state.value.rows[1] is CallItem)
        assertEquals(org.ramflux.designsystem.UiText.Data("Actual title"), vm.state.value.title)
        assertEquals(12L, vm.state.value.rows.last().sentAt)
        assertEquals(uiText(R.string.ui_message_deleted_own), (vm.state.value.rows.last() as MessageItem).content)
        assertEquals(1, history.reads)
    }

    @Test fun titleFailureDoesNotDiscardAvailableMessages() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            heading = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
            reading = { ClientResult.Ready(listOf(MessageSummary("one", "peer", false, false, "approved"))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertTrue(vm.state.value.loaded)
        assertEquals(1, vm.state.value.rows.size)
        assertNull(vm.state.value.title)
        assertNotNull(vm.state.value.headerProblem)
    }

    @Test fun failedReadIsNotAnEmptyConversationAndRefreshCanRecover() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            reading = { ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE)) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertFalse(vm.state.value.loaded)
        assertNotNull(vm.state.value.problem)
        history.reading = { ClientResult.Ready(emptyList()) }
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertTrue(vm.state.value.rows.isEmpty())
        assertNull(vm.state.value.problem)
    }

    @Test fun deletedRowsRedactEvenAnOverdisclosingRepositoryAndDoNotLeakThroughToString() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            reading = { ClientResult.Ready(listOf(MessageSummary("m", "must-hide", false, true, "must-hide"))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals("", (vm.state.value.rows.single() as MessageItem).sender)
        assertEquals(uiText(R.string.ui_message_deleted), (vm.state.value.rows.single() as MessageItem).content)
        assertFalse(vm.state.value.toString().contains("must-hide"))
    }

    @Test fun missingApprovedContentNeverBecomesCiphertextOrInventedMessageText() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            reading = { ClientResult.Ready(listOf(MessageSummary("m", "sender", false, false, null))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(uiText(R.string.ui_message_content_is_unavailable), (vm.state.value.rows.single() as MessageItem).content)
    }

    @Test fun blockedSendKeepsDraftAndDoesNotEmitSuccessOrCreateMessageRow() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ChatAction.Draft("Private draft"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals("Private draft", vm.state.value.draft)
        assertFalse(vm.state.value.canSend)
        assertNotNull(vm.state.value.unavailable)
        assertTrue(events.isEmpty())
        assertTrue(vm.state.value.rows.isEmpty())
        assertFalse(vm.state.value.toString().contains("Private draft"))
    }

    @Test fun accountChangeDuringReadDiscardsRowsAndDraft() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val accounts = FakeChatAccounts()
        val history = FakeChatHistory().apply {
            reading = {
                barrier.await()
                ClientResult.Ready(listOf(MessageSummary("m", "sender", false, false, "Private")))
            }
        }
        val vm = ChatViewModel(history, accounts, FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
        vm.onAction(ChatAction.Draft("Draft"))
        accounts.active = "b"
        barrier.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals("", vm.state.value.draft)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun aResumeKeepsTheNamedTitleUntilTheReadNamesTheConversationAgain() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { heading = ClientResult.Ready(ConversationHeader("Actual title")) }
        val session = FakeChatSession()
        val vm = ChatViewModel(history, FakeChatAccounts(), session)
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(UiText.Data("Actual title"), vm.state.value.title)
        session.background()
        runCurrent()
        history.heading = ClientResult.Ready(ConversationHeader(null))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 2)
        runCurrent()
        assertEquals(UiText.Data("Actual title"), vm.state.value.title)
    }

    @Test fun newerConversationAndSessionCloseFenceLateRows() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val session = FakeChatSession()
        val history = FakeChatHistory().apply {
            reading = { conversation ->
                if (conversation == "old") withContext(NonCancellable) { barrier.await() }
                ClientResult.Ready(listOf(MessageSummary(conversation, "sender", false, false, conversation)))
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), session)
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "old"))
        runCurrent()
        vm.onAction(ChatAction.Load("a", "new"))
        runCurrent()
        barrier.complete(Unit)
        runCurrent()
        assertEquals(listOf("new"), vm.state.value.rows.map { it.id })
        vm.onAction(ChatAction.Draft("Draft"))
        session.background()
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals("", vm.state.value.draft)
    }

    @Test fun duplicateRefreshAndBackHaveOwnedWorkAndOneShotNavigation() = runTest(timeout = 5.seconds) {
        val barrier = CompletableDeferred<Unit>()
        val history = FakeChatHistory().apply {
            reading = {
                barrier.await()
                ClientResult.Ready(emptyList())
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(1, history.reads)
        val events = mutableListOf<ChatEvent>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ChatAction.Back)
        runCurrent()
        barrier.complete(Unit)
        runCurrent()
        assertEquals(listOf(ChatEvent.Back), events)
        assertTrue(vm.state.value.rows.isEmpty())
        collection.cancel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        runCurrent()
        assertEquals(1, events.size)
    }

    @Test fun unavailableAccountAndFailedSendCapabilityStayVisibleWithoutFabricatedSuccess() = runTest(timeout = 5.seconds) {
        val accounts = FakeChatAccounts().apply {
            failure = ClientResult.Unavailable(ClientFeature.ONBOARDING, UnavailableReason.CUSTODY_PROVIDER_REQUIRED)
        }
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, accounts, FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertNotNull(vm.state.value.unavailable)
        assertFalse(vm.state.value.loaded)
        assertEquals(0, history.reads)
        accounts.failure = null
        history.capability = ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.canSend)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun submittedSendClearsDraftAndDoesNotLeakIt() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ChatAction.Draft("Private draft"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals("", vm.state.value.draft)
        assertEquals(listOf(ChatEvent.Sent), events)
        assertEquals(1, history.sends)
        assertFalse(history.sentOperation.isNullOrEmpty())
        assertFalse(vm.state.value.toString().contains("Private draft"))
    }

    @Test fun failedSendBecomesAFailedBubbleThatCanBeRetriedOrDiscarded() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.NONE))
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("Private draft"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val failed = vm.state.value.rows.single() as MessageItem
        assertEquals(LocalDelivery.FAILED, failed.delivery)
        assertEquals("", vm.state.value.draft)
        assertNotNull(vm.state.value.problem)
        assertEquals(1, history.sends)
        // A definite failure is retried as a new operation.
        vm.onAction(ChatAction.Retry(failed.id))
        runCurrent()
        assertEquals(2, history.sends)
        assertNotEquals(history.sentOperations[0], history.sentOperations[1])
        vm.onAction(ChatAction.Discard(failed.id))
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertFalse(vm.state.value.toString().contains("Private draft"))
    }

    @Test fun offlineSendsWaitInTheQueueAndGoOutAfterTheNextRead() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE))
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("later"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertTrue(vm.state.value.queued)
        assertEquals(LocalDelivery.QUEUED, (vm.state.value.rows.single() as MessageItem).delivery)
        assertNull(vm.state.value.problem)
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(2, history.sends)
        assertFalse(vm.state.value.queued)
        assertTrue(vm.state.value.rows.none { (it as MessageItem).delivery != null })
    }

    @Test fun queuedSendsAreSealedAndResumedUnderTheirOperationIdAfterTheViewModelIsGone() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE))
        }
        val outbox = FakeChatOutbox()
        fun model(): ChatViewModel {
            val media = FakeChatMedia()
            val session = FakeChatSession()
            return ChatViewModel(
                history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
                MediaTransfers(media, session, backgroundScope), FakeChatCards(), outbox
            )
        }
        val first = model()
        observe(first)
        runCurrent()
        load(first)
        first.onAction(ChatAction.Draft("survives"))
        first.onAction(ChatAction.Send)
        runCurrent()
        assertTrue(first.state.value.queued)
        val stored = outbox.stored["a/c"].orEmpty().single()
        assertEquals(history.sentOperations.single(), stored.operation)
        assertFalse(stored.toString().contains("survives"))
        // A new view model over the same store (process death or a lock) resumes the send once sending is available.
        // The offline refusal was definite, so the retry is a new operation, as in one session.
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        val second = model()
        observe(second)
        runCurrent()
        load(second)
        runCurrent()
        assertEquals(2, history.sends)
        assertFalse(second.state.value.queued)
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    @Test fun unknownSendRetriesTheSameOperationAndALaterEqualTextIsNew() = runTest(timeout = 5.seconds) {
        val unknown = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN))
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = unknown
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("same"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val first = history.sentOperations.single()
        val local = vm.state.value.rows.single().id
        vm.onAction(ChatAction.Retry(local))
        runCurrent()
        assertEquals(listOf(first, first), history.sentOperations)
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        vm.onAction(ChatAction.Retry(local))
        runCurrent()
        assertEquals(listOf(first, first, first), history.sentOperations)
        assertTrue(vm.state.value.rows.isEmpty())
        vm.onAction(ChatAction.Draft("same"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(4, history.sentOperations.size)
        assertNotEquals(first, history.sentOperations.last())
    }

    @Test fun olderPagesPrependWithoutDuplicatesAndTheWindowStaysBounded() = runTest(timeout = 20.seconds) {
        val total = 50_000
        val history = FakeChatHistory().apply { paging = syntheticPages(total) }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(100, vm.state.value.rows.size)
        assertEquals("m${total - 1}", vm.state.value.rows.last().id)
        assertTrue(vm.state.value.hasOlder)
        val started = System.nanoTime()
        repeat(30) {
            vm.onAction(ChatAction.LoadOlder)
            runCurrent()
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val ids = vm.state.value.rows.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue("window ${ids.size}", ids.size <= 1_000)
        assertTrue(vm.state.value.hasOlder)
        // Thirty pages over a 50,000-row source stay well inside the test budget on the JVM.
        assertTrue("paging took $elapsedMs ms", elapsedMs < 10_000)
        println("CHAT_SCALE: 30 older pages over $total rows in $elapsedMs ms, window ${ids.size}")
    }

    @Test fun shownIncomingMessagesAreMarkedReadOnceAndTheDividerFollowsTheUnreadCount() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            heading = ClientResult.Ready(ConversationHeader("Peer", unread = 2))
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("a", "peer", false, false, "one", 10),
                        MessageSummary("b", "peer", false, false, "two", 11),
                        MessageSummary("c", "me", true, false, "mine", 12),
                        MessageSummary("d", "peer", false, false, "three", 13)
                    )
                )
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals("b", vm.state.value.firstUnreadId)
        vm.onAction(ChatAction.Shown("c"))
        runCurrent()
        assertEquals(listOf("b"), history.marked)
        vm.onAction(ChatAction.Shown("b"))
        runCurrent()
        assertEquals(listOf("b"), history.marked)
        vm.onAction(ChatAction.Shown("d"))
        runCurrent()
        assertEquals(listOf("b", "d"), history.marked)
    }

    @Test fun draftsAreSealedOnPauseRestoredOnLoadAndErasedOnSend() = runTest(timeout = 5.seconds) {
        val drafts = FakeChatDrafts()
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), drafts)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("half written"))
        vm.onAction(ChatAction.Pause)
        runCurrent()
        assertEquals("half written", drafts.stored["a/c"])
        val restored = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), drafts)
        observe(restored)
        runCurrent()
        load(restored)
        assertEquals("half written", restored.state.value.draft)
        restored.onAction(ChatAction.Send)
        runCurrent()
        assertNull(drafts.stored["a/c"])
    }

    private fun TestScope.deleteVm(history: FakeChatHistory): ChatViewModel {
        history.capability = ClientResult.Ready(Unit)
        history.reading = { ClientResult.Ready(listOf(MessageSummary("m", "me", true, false, "hi", 10))) }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        return vm
    }

    @Test fun deleteForEveryoneAsksFirstAndDeletesOnlyAfterConfirmation() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = deleteVm(history)
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.DeleteForEveryone)
        runCurrent()
        assertEquals(DeleteConfirm("m", MessageDeleteScope.EVERYONE), vm.state.value.confirmDelete)
        assertNull(vm.state.value.selectedId)
        assertTrue(history.deleted.isEmpty())
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("m" to MessageDeleteScope.EVERYONE), history.deleted)
        assertNull(vm.state.value.confirmDelete)
    }

    @Test fun prxHistoryEraseShowsProgressThenFailureWithRetryThenErasedOnce() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = deleteVm(history)
        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.DeleteForEveryone)
        runCurrent()
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        fun step(state: HistoryEraseState, conversation: String = "c") =
            history.signal(ChatSignal(refresh = false, erase = HistoryEraseStep(conversation, "agent", 1, state)))
        step(HistoryEraseState.IN_PROGRESS, "other")
        runCurrent()
        assertNull(vm.state.value.erase)
        step(HistoryEraseState.IN_PROGRESS)
        runCurrent()
        assertEquals(EraseNotice(uiText(R.string.chat_erase_progress)), vm.state.value.erase)
        step(HistoryEraseState.FAILED_FINAL)
        runCurrent()
        assertEquals(EraseNotice(uiText(R.string.chat_erase_failed), failed = true, retry = true), vm.state.value.erase)
        vm.onAction(ChatAction.RetryErase)
        runCurrent()
        assertEquals(listOf("m" to MessageDeleteScope.EVERYONE, "m" to MessageDeleteScope.EVERYONE), history.deleted)
        assertEquals(EraseNotice(uiText(R.string.chat_erase_progress)), vm.state.value.erase)
        step(HistoryEraseState.COMPLETED)
        runCurrent()
        step(HistoryEraseState.COMPLETED)
        runCurrent()
        assertEquals(EraseNotice(uiText(R.string.chat_erase_done)), vm.state.value.erase)
        assertEquals(listOf(ChatEvent.HistoryErased), events.filterIsInstance<ChatEvent.HistoryErased>())
    }

    @Test fun deleteForMeAsksFirstAndDeletesOnlyAfterConfirmation() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = deleteVm(history)
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.DeleteForMe)
        runCurrent()
        assertEquals(DeleteConfirm("m", MessageDeleteScope.LOCAL), vm.state.value.confirmDelete)
        assertTrue(history.deleted.isEmpty())
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("m" to MessageDeleteScope.LOCAL), history.deleted)
    }

    @Test fun decliningADeleteConfirmationDeletesNothing() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = deleteVm(history)
        for (action in listOf(ChatAction.DeleteForMe, ChatAction.DeleteForEveryone)) {
            vm.onAction(ChatAction.Select("m"))
            vm.onAction(action)
            vm.onAction(ChatAction.DismissDelete)
            runCurrent()
            assertNull(vm.state.value.confirmDelete)
            // A stray confirmation after the dismissal runs nothing.
            vm.onAction(ChatAction.ConfirmDelete)
            runCurrent()
        }
        assertTrue(history.deleted.isEmpty())
    }

    @Test fun reactionsSendTheChosenGraphemeAndRefuseOthers() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("m", "peer", false, false, "hi", 10))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.React("ab"))
        runCurrent()
        assertTrue(history.reactions.isEmpty())
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.React("\u2764\uFE0F"))
        runCurrent()
        assertEquals(listOf("\u2764\uFE0F"), history.reactions)
    }

    @Test fun attachmentsDownloadOnTapOpenTheViewerAndErasureRevokesAndPurges() = runTest(timeout = 5.seconds) {
        val image = MediaAttachment("p", 0, MediaKind.IMAGE, "image/jpeg", "photo.jpg", 2048)
        val file = MediaAttachment("p", 1, MediaKind.FILE, "application/pdf", "report.pdf", 10)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("p", "me", true, false, "", 10, attachments = listOf(image, file)))) }
        }
        val media = FakeChatMedia()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, FakeChatStager())
        observe(vm)
        runCurrent()
        load(vm)
        val items = (vm.state.value.rows.single() as MessageItem).attachments
        assertEquals(listOf(AttachmentStatus.AVAILABLE, AttachmentStatus.AVAILABLE), items.map { it.status })
        assertTrue(media.downloads.isEmpty())
        vm.onAction(ChatAction.OpenAttachment("p/0"))
        runCurrent()
        assertEquals(listOf("p"), media.downloads)
        assertEquals(AttachmentStatus.READY, (vm.state.value.rows.single() as MessageItem).attachments[0].status)
        vm.onAction(ChatAction.OpenAttachment("p/0"))
        runCurrent()
        assertEquals("p/0", vm.state.value.viewer?.key)
        vm.onAction(ChatAction.CloseViewer)
        media.downloadResult = { TransferState.Expired }
        vm.onAction(ChatAction.OpenAttachment("p/1"))
        runCurrent()
        assertEquals(AttachmentStatus.EXPIRED, (vm.state.value.rows.single() as MessageItem).attachments[1].status)
        vm.onAction(ChatAction.Select("p"))
        vm.onAction(ChatAction.DeleteForEveryone)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("p"), media.revoked)
        assertTrue(media.purged.contains("p"))
    }

    @Test fun pickedImagesAreStagedAndSentThroughTheMediaRepository() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "recipient_limit")
            )
        }
        val stager = FakeChatStager()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, stager)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(1, media.sent.size)
        assertEquals(listOf("content://picked"), stager.captures)
        val row = vm.state.value.rows.single() as MessageItem
        assertEquals(LocalDelivery.FAILED, row.delivery)
        assertEquals(AttachmentStatus.UNSENT, row.attachments.single().status)
        media.sendResult = ClientResult.Ready(SendReceipt("media"))
        vm.onAction(ChatAction.Retry(row.id))
        runCurrent()
        assertEquals(2, media.sent.size)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun anUploadShowsItsPercentPausesResumesAndCancelsAsADeleteForEveryone() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia().apply { sendGate = kotlinx.coroutines.CompletableDeferred() }
        val session = FakeChatSession()
        val outbox = FakeChatOutbox()
        val vm = mediaChat(media, session, outbox, history)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        fun item() = (vm.state.value.rows.single() as MessageItem).attachments.single()
        assertEquals(AttachmentStatus.SENDING, item().status)
        assertEquals(.6f, item().progress)
        val stored = outbox.stored["a/c"].orEmpty().single()
        val operation = stored.operation
        // The prepares and the exact request are sealed before the send's request goes.
        assertEquals(listOf("p-$operation"), stored.prepares)
        assertEquals(media.bodyOf(operation), stored.body)
        vm.onAction(ChatAction.PauseTransfer(item().key))
        runCurrent()
        assertEquals(AttachmentStatus.PAUSED, item().status)
        assertEquals(.6f, item().progress)
        // The pause survives a restart: it is kept, sealed, with the queued send and its percent.
        assertTrue(outbox.stored["a/c"].orEmpty().single().paused)
        assertEquals(.6f, outbox.stored["a/c"].orEmpty().single().fraction)
        vm.onAction(ChatAction.ResumeTransfer(item().key))
        runCurrent()
        assertEquals(AttachmentStatus.SENDING, item().status)
        assertEquals(listOf(operation to true, operation to false), media.pauses)
        // Cancel once its request may have left is a delete for everyone, after the person confirms it.
        vm.onAction(ChatAction.CancelTransfer(item().key))
        runCurrent()
        val local = vm.state.value.cancelSend
        assertEquals((vm.state.value.rows.single() as MessageItem).id, local)
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertNull(vm.state.value.cancelSend)
        // The procedure runs on the recorded request; the send's own call is neither stopped nor used as proof.
        val job = media.ran.single()
        assertEquals(operation, job.operation)
        assertEquals(listOf("p-$operation"), job.prepares)
        assertEquals(media.bodyOf(operation), job.body)
        assertTrue(media.cancels.isEmpty())
        assertTrue(history.deleted.isEmpty())
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
        assertTrue(outbox.deletes["a"].isNullOrEmpty())
    }

    private fun TestScope.mediaChat(
        media: FakeChatMedia,
        session: FakeChatSession = FakeChatSession(),
        outbox: FakeChatOutbox = FakeChatOutbox(),
        history: FakeChatHistory = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) },
        stager: FakeChatStager = FakeChatStager()
    ) = ChatViewModel(
        history, FakeChatAccounts(), session, FakeChatDrafts(), media, stager,
        MediaTransfers(media, session, backgroundScope, outbox), FakeChatCards(), outbox
    )

    /** A stager whose picks are real files in a temporary folder, so a restore finds them. */
    private fun realFiles() = FakeChatStager().apply {
        imageFile = {
            java.io.File.createTempFile("staged", ".jpg").apply {
                writeBytes(ByteArray(8))
                deleteOnExit()
            }
        }
    }

    /**
     * A picked photo cancelled while it prepares (its request never issued), with real staged files. Returns the view
     * model, the media fake, the outbox and the operation the send had.
     */
    private fun TestScope.cancelledWhilePreparing(
        outbox: FakeChatOutbox = FakeChatOutbox(),
        session: FakeChatSession = FakeChatSession()
    ): Pair<ChatViewModel, FakeChatMedia> {
        val media = FakeChatMedia().apply { prepareGate = CompletableDeferred() }
        val vm = mediaChat(media, session = session, outbox = outbox, stager = realFiles())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(AttachmentStatus.PREPARING, vm.only().status)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        return vm to media
    }

    /** A new view model and queue over the same stores, as after process death; it opens the chat. */
    private fun TestScope.relaunched(
        outbox: FakeChatOutbox,
        session: FakeChatSession = FakeChatSession()
    ): Pair<ChatViewModel, FakeChatMedia> {
        val media = FakeChatMedia()
        val vm = mediaChat(media, session = session, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        runCurrent()
        return vm to media
    }

    @Test fun cancelledIsStoredBeforeTheRowSaysSo() = runTest(timeout = 5.seconds) {
        // On the row: the tap, then the stored mark, then "Cancelled"; nothing is sent and the prepare is cancelled.
        val outbox = FakeChatOutbox()
        val hold = CompletableDeferred<Unit>()
        // Edit 1 stores the entry before its upload; edit 2 is the cancel's mark.
        outbox.beforeEdit = { n -> if (n == 2) hold.await() }
        val (vm, media) = cancelledWhilePreparing(outbox)
        assertEquals(AttachmentStatus.PREPARING, vm.only().status)
        assertFalse(outbox.stored["a/c"].orEmpty().single().cancelled)
        hold.complete(Unit)
        runCurrent()
        assertEquals(AttachmentStatus.CANCELLED, vm.only().status)
        assertEquals(LocalRow.CANCELLED, vm.row().local)
        assertTrue(outbox.stored["a/c"].orEmpty().single().cancelled)
        assertTrue(media.requests.isEmpty())
        assertEquals(media.operations, media.cancels)
    }

    @Test fun cancelledRowSurvivesProcessDeath() = runTest(timeout = 5.seconds) {
        // A new view model and queue over the same store, the account opened again.
        val outbox = FakeChatOutbox()
        cancelledWhilePreparing(outbox)
        val (vm, media) = relaunched(outbox)
        assertEquals(LocalRow.CANCELLED, vm.row().local)
        assertEquals(AttachmentStatus.CANCELLED, vm.only().status)
        assertTrue(media.operations.isEmpty())
        assertTrue(media.requests.isEmpty())
    }

    @Test fun cancelledRowIsNotResentOnReopenOrUnlock() {
        // Leave and reopen the chat; the app lock and unlock (a new session generation); a chat reset.
        for (step in listOf("reopen", "unlock", "reset")) runTest(timeout = 5.seconds) {
            val session = FakeChatSession()
            val (vm, media) = cancelledWhilePreparing(session = session)
            val open = session.status.value
            when (step) {
                "reopen" -> {
                    vm.onAction(ChatAction.Back)
                    runCurrent()
                    load(vm)
                }
                "unlock" -> {
                    session.status.value = open.copy(appLock = AppLockPhase.LOCKED, appLockAccount = "a")
                    runCurrent()
                    session.status.value = open.copy(generation = open.generation + 1)
                }
                "reset" -> session.status.value = open.copy(generation = open.generation + 1)
            }
            runCurrent()
            vm.onAction(ChatAction.Refresh)
            runCurrent()
            assertEquals(step, 1, media.operations.size)
            assertTrue(step, media.requests.isEmpty())
            assertEquals(step, LocalRow.CANCELLED, vm.row().local)
        }
    }

    @Test fun cancelledIsShownOnlyAfterTheMarkIsStored() = runTest(timeout = 5.seconds) {
        // The store refuses the mark. No "Send again", the staged files go, nothing is sent here, and after a restart
        // the inert entry is dropped with no SDK call.
        val outbox = FakeChatOutbox().apply { refuseWhen = { list -> list.any { it.cancelled } } }
        val (vm, media) = cancelledWhilePreparing(outbox)
        val row = vm.row()
        assertEquals(LocalRow.CANCELLED, row.local)
        assertFalse(row.canRetry)
        val file = java.io.File(row.attachments.single().localPath!!)
        repeat(200) {
            if (file.exists()) {
                Thread.sleep(5)
                runCurrent()
            }
        }
        assertFalse(file.exists())
        assertTrue(media.requests.isEmpty())
        vm.onAction(ChatAction.Retry(row.id))
        runCurrent()
        assertEquals(1, media.operations.size)
        val (after, fresh) = relaunched(outbox)
        assertTrue(after.state.value.rows.isEmpty())
        assertTrue(fresh.operations.isEmpty())
    }

    @Test fun sendAgainOnAPendingCancelledRowMintsANewKey() = runTest(timeout = 5.seconds) {
        // One store write gives the entry a new key and clears "cancelled"; it is delivered once under the new key.
        val outbox = FakeChatOutbox()
        val (vm, media) = cancelledWhilePreparing(outbox)
        val old = media.operations.single()
        media.prepareGate = null
        vm.onAction(ChatAction.Retry(vm.row().id))
        runCurrent()
        assertEquals(2, media.operations.size)
        val fresh = media.operations[1]
        assertTrue(fresh != old)
        assertEquals(listOf(fresh), media.requests)
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    @Test fun cancelRacingTheCommitPointBecomesDelete() = runTest(timeout = 5.seconds) {
        // The commit's store write is held (it holds the send's lock); Cancel waits, reads the row issued and offers
        // the delete for everyone. No "cancelled" mark is stored.
        val outbox = FakeChatOutbox()
        val hold = CompletableDeferred<Unit>()
        outbox.beforeEdit = { n -> if (n == 2) hold.await() }
        val media = FakeChatMedia()
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        val id = vm.row().id
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        assertNull(vm.state.value.cancelSend)
        hold.complete(Unit)
        runCurrent()
        assertEquals(id, vm.state.value.cancelSend)
        assertTrue(outbox.stored["a/c"].orEmpty().none { it.cancelled })
        assertTrue(media.cancels.isEmpty())
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals(1, media.ran.size)
    }

    @Test fun failingCommitWriteSendsNothing() {
        // The store refuses the commit's write; on screen, with the chat closed, and before the restore finished.
        for (variant in listOf("screen", "closed", "restoring")) runTest(timeout = 5.seconds) {
            val outbox = FakeChatOutbox().apply { refuseWhen = { list -> list.any { it.issued } } }
            val restoring = CompletableDeferred<Unit>()
            if (variant == "restoring") outbox.beforeLoad = { n -> if (n == 1) restoring.await() }
            val media = FakeChatMedia().apply { if (variant == "closed") prepareGate = CompletableDeferred() }
            val vm = mediaChat(media, outbox = outbox)
            observe(vm)
            runCurrent()
            load(vm)
            vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
            runCurrent()
            if (variant == "closed") {
                vm.onAction(ChatAction.Back)
                runCurrent()
                media.prepareGate!!.complete(Unit)
                runCurrent()
            }
            assertTrue(variant, media.requests.isEmpty())
            assertTrue(variant, media.cancels.isEmpty())
            assertTrue(variant, outbox.stored["a/c"].orEmpty().none { it.issued })
            if (variant == "screen") {
                val row = vm.row()
                assertEquals(AttachmentStatus.UNSENT, row.attachments.single().status)
                assertEquals(LocalRow.LOCAL, row.local)
                // A same-key retry once the store works again delivers once.
                outbox.refuseWhen = { false }
                vm.onAction(ChatAction.Retry(row.id))
                runCurrent()
                assertEquals(1, media.operations.toSet().size)
                assertEquals(1, media.requests.size)
            }
            restoring.complete(Unit)
        }
    }

    @Test fun commitToAMissingEntryFails() = runTest(timeout = 5.seconds) {
        // The entry left the store (a cancel or a delete) before the commit wrote.
        val outbox = FakeChatOutbox()
        outbox.beforeEdit = { n -> if (n == 2) outbox.stored.remove("a/c") }
        val media = FakeChatMedia()
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertTrue(media.requests.isEmpty())
        assertTrue(outbox.stored["a/c"].orEmpty().none { it.issued })
    }

    @Test fun aRestoredEntryWhoseDeleteIsInTheJournalIsNeverSent() = runTest(timeout = 5.seconds) {
        // A process death between the journal write and the outbox removal; the queue owns the delete.
        val media = FakeChatMedia().apply { deleteEnd = { DeleteEnd.UNDECIDED } }
        val outbox = FakeChatOutbox().apply {
            stored["a/c"] = listOf(restored(paused = false))
            deletes["a"] = listOf(DeleteJob("a", "local:op-r", "op-r", "c", null, "caption", 10, listOf("p1", "p2")))
        }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        runCurrent()
        assertTrue(media.sent.isEmpty())
        assertEquals(1, media.ran.size)
        assertEquals(LocalRow.UNDECIDED, vm.row().local)
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    @Test fun aDeliveredSendLeavesTheStoreAlsoWhenItsChatClosed() = runTest(timeout = 5.seconds) {
        // The answer arrives after the person left the chat; the stored entry goes all the same.
        val outbox = FakeChatOutbox()
        val media = FakeChatMedia().apply { sendGate = CompletableDeferred() }
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val vm = mediaChat(media, outbox = outbox, history = history)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        vm.onAction(ChatAction.Back)
        runCurrent()
        media.sendGate!!.complete(Unit)
        runCurrent()
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
        // An issued media send whose files are gone is restored for its delete, and never sent as text.
        val missing = QueuedMedia("/missing/file", "IMG_1.jpg", "image/jpeg")
        outbox.stored["a/c"] = listOf(restored(paused = false).copy(media = listOf(missing)))
        load(vm)
        runCurrent()
        vm.onAction(ChatAction.Retry(vm.row().id))
        runCurrent()
        assertEquals(0, history.sends)
        assertEquals(1, media.operations.size)
        assertEquals(LocalRow.SENT_MAYBE, vm.row().local)
    }

    private fun ChatViewModel.only() = (state.value.rows.single() as MessageItem).attachments.single()

    private fun ChatViewModel.row() = state.value.rows.single() as MessageItem

    @Test fun aSendThatCoreReplaysPausedAfterALockIsResumedByTheSdkCall() = runTest(timeout = 5.seconds) {
        // A lock drain pauses the upload in core; the replay after unlock starts paused although the person never paused it.
        val media = FakeChatMedia().apply {
            sendGate = CompletableDeferred()
            sendProgress = TransferState.Paused(.3f)
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(AttachmentStatus.PAUSED, vm.only().status)
        vm.onAction(ChatAction.ResumeTransfer(vm.only().key))
        runCurrent()
        assertTrue("resume must reach the SDK, got ${media.pauses}", media.pauses.any { !it.second })
    }

    @Test fun ownCallSuccessAfterTheTapDeletesById() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            sendGate = CompletableDeferred()
            sendResult = ClientResult.Ready(SendReceipt("delivered"))
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        // The send's own answer arrives while the dialog is open: it names the message.
        media.sendGate!!.complete(Unit)
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals("delivered", media.ran.single().messageId)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    private fun restored(paused: Boolean, deleting: Boolean = false, prepares: List<String> = listOf("p1", "p2")): QueuedSend {
        val staged = java.io.File.createTempFile("staged", ".jpg").apply { deleteOnExit() }
        return QueuedSend(
            "local:op-r", "op-r", "caption", 10, media = listOf(QueuedMedia(staged.path, "IMG_1.jpg", "image/jpeg")),
            paused = paused, fraction = .4f, prepares = prepares, deleting = deleting,
            body = """{"conversation_id":"c","text":"caption","prepares":[{"prepare_id":"p1"},{"prepare_id":"p2"}]}"""
        )
    }

    @Test fun aPausedSendAfterARestartIsDeletedFromItsRecordedRequest() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply { deleteEnd = { DeleteEnd.DELETED } }
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(AttachmentStatus.PAUSED, vm.only().status)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        assertEquals("local:op-r", vm.state.value.cancelSend)
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        val job = media.ran.single()
        assertEquals(listOf("p1", "p2"), job.prepares)
        assertEquals(restored(true).body, job.body)
        assertTrue(media.sent.isEmpty())
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    @Test fun aDeleteRecordedInTheChatOutboxIsHandedToTheQueue() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia()
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = false, deleting = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        runCurrent()
        // Never sent again: the queue finishes the delete instead.
        assertTrue(media.sent.isEmpty())
        assertEquals(listOf("p1", "p2"), media.ran.single().prepares)
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    @Test fun theDecodedOutboxLeavesMemoryWhileLockedAndComesBackAtUnlock() = runTest(timeout = 5.seconds) {
        // At the app lock the decoded outbox (captions, file names, requests) leaves memory; a confirm still open then
        // finds nothing to act on. At the unlock it is read back from the sealed store and the delete can be confirmed.
        val session = FakeChatSession()
        val media = FakeChatMedia()
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = true)) }
        val vm = mediaChat(media, session = session, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        val open = session.status.value
        session.status.value = open.copy(appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertNull(vm.state.value.cancelSend)
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertTrue(media.ran.isEmpty())
        assertTrue(outbox.deletes["a"].isNullOrEmpty())
        session.status.value = open
        runCurrent()
        assertEquals(AttachmentStatus.PAUSED, vm.only().status)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals(1, media.ran.size)
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun aDeleteThatCannotBeDecidedShowsNotDeletedWithRetryAndRemove() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply { deleteEnd = { DeleteEnd.UNDECIDED } }
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        val row = vm.row()
        assertEquals(AttachmentStatus.DELETE_FAILED, row.attachments.single().status)
        assertEquals(LocalDelivery.FAILED, row.delivery)
        assertEquals(uiText(R.string.chat_delete_everyone_failed), row.failure)
        assertEquals(uiText(R.string.chat_delete_everyone_maybe_reached), row.failureDetail)
        assertEquals(LocalRow.UNDECIDED, row.local)
        // Retry runs the delete again, never the send.
        media.deleteEnd = { DeleteEnd.DELETED }
        vm.onAction(ChatAction.Retry(row.id))
        runCurrent()
        assertEquals(2, media.ran.size)
        assertTrue(media.sent.isEmpty())
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test fun removeFromThisPhoneAsksFirstAndCallsNothing() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply { deleteEnd = { DeleteEnd.UNDECIDED } }
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        val id = vm.row().id
        vm.onAction(ChatAction.RemoveFromPhone(id))
        runCurrent()
        assertEquals(id, vm.state.value.removeSend)
        vm.onAction(ChatAction.ConfirmRemove)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertEquals(1, media.ran.size)
        assertTrue(media.hidden.isEmpty())
        assertTrue(outbox.deletes["a"].isNullOrEmpty())
    }

    @Test fun notSentAfterUnknownAttemptIsNotDiscardedLocally() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "recipient_limit"))
        }
        val outbox = FakeChatOutbox()
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        val row = vm.row()
        assertEquals(AttachmentStatus.UNSENT, row.attachments.single().status)
        assertEquals(LocalRow.SENT_MAYBE, row.local)
        // Its request left: no local discard; only a delete for everyone removes it.
        vm.onAction(ChatAction.Discard(row.id))
        runCurrent()
        assertEquals(1, vm.state.value.rows.size)
        vm.onAction(ChatAction.DeleteSend(row.id))
        runCurrent()
        assertEquals(row.id, vm.state.value.cancelSend)
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals(1, media.ran.size)
    }

    @Test fun aSendCancelledBeforeItsRequestLeftIsNeutralWithSendAgainAndDelete() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply { prepareGate = CompletableDeferred() }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(AttachmentStatus.PREPARING, vm.only().status)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        val row = vm.row()
        assertEquals(AttachmentStatus.CANCELLED, row.attachments.single().status)
        assertEquals(LocalRow.CANCELLED, row.local)
        assertNull(vm.state.value.cancelSend)
        // Nothing left the device: "Delete" drops it here.
        vm.onAction(ChatAction.Discard(row.id))
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(media.ran.isEmpty())
    }

    @Test fun aSuspendedOrBusySendWaitsUnderItsKey() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 30, ClientOutcome.UNKNOWN, statusName = "Suspended"))
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        // Suspended in the background: still running in the SDK, so waiting, never "Not sent".
        assertEquals(LocalDelivery.QUEUED, vm.row().delivery)
        // Another run of the key is still admitted: it waits and asks again under the same key.
        val busy = ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, check = "OperationReconciliationRequired")
        media.sendResult = ClientResult.Failed(busy)
        vm.onAction(ChatAction.Retry(vm.row().id))
        runCurrent()
        assertEquals(LocalDelivery.QUEUED, vm.row().delivery)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(3, media.operations.size)
        assertEquals(1, media.operations.toSet().size)
    }

    private val expired = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "expired"))

    /** A media send refused `expired` after its request may have left, with the new-key decision [decision]. */
    private fun TestScope.expiredSend(decision: NewKey): Pair<ChatViewModel, FakeChatMedia> {
        val media = FakeChatMedia().apply {
            retire = decision
            sendResult = expired
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        return vm to media
    }

    @Test fun expiredOnAGrantedRowDoesNotReprepare() = runTest(timeout = 5.seconds) {
        val (vm, media) = expiredSend(NewKey.STAY)
        // The cancel-then-read found no fenced prepare: the old key stays, no second send.
        assertEquals(1, media.retired.size)
        assertEquals(1, media.operations.size)
        assertEquals(LocalRow.STOPPED, vm.row().local)
    }

    @Test fun sendAgainWithAFencedProofMintsANewKey() = runTest(timeout = 5.seconds) {
        val (_, media) = expiredSend(NewKey.ALLOWED)
        assertEquals(2, media.operations.size)
        assertTrue(media.operations[0] != media.operations[1])
    }

    /**
     * K0-3 (audit R4-1): the new-key decision holds the send's lock while Delete for everyone is confirmed, and the
     * delete's journal write is held until the decision landed. Answers the view model, the media fake, the outbox, the
     * key stored while the journal write was held, and the row shown then.
     */
    private fun TestScope.newKeyRacingADelete(decision: NewKey): NewKeyRace {
        val retireGate = CompletableDeferred<Unit>()
        val media = FakeChatMedia().apply {
            retire = decision
            sendResult = expired
            this.retireGate = retireGate
        }
        val outbox = FakeChatOutbox()
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(1, media.retired.size)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        val journal = CompletableDeferred<Unit>()
        outbox.beforeSaveDeletes = { journal.await() }
        retireGate.complete(Unit)
        runCurrent()
        val stored = outbox.stored["a/c"]?.single()?.operation
        val shown = vm.row().local
        journal.complete(Unit)
        runCurrent()
        return NewKeyRace(vm, media, outbox, stored, shown)
    }

    private data class NewKeyRace(
        val vm: ChatViewModel,
        val media: FakeChatMedia,
        val outbox: FakeChatOutbox,
        val stored: String?,
        val shown: LocalRow?
    )

    @Test fun aKeyMintedWhileADeleteWaitsIsNeverSentAndIsTheKeyDeleted() = runTest(timeout = 5.seconds) {
        val race = newKeyRacingADelete(NewKey.ALLOWED)
        val first = race.media.operations.first()
        // The decision minted a new key, but nothing was uploaded or sent under any key after the confirm.
        assertTrue(race.stored != null && race.stored != first)
        assertEquals(listOf(first), race.media.operations)
        assertEquals(listOf(first), race.media.requests)
        // The delete re-read the entry holding the lock and ran on the minted key; it ended by the table.
        assertEquals(listOf(race.stored), race.media.ran.map { it.operation })
        assertTrue(race.vm.state.value.rows.isEmpty())
        assertTrue(race.outbox.stored.isEmpty())
        assertTrue(race.outbox.deletes.isEmpty())
    }

    @Test fun aStayDecisionWhileADeleteWaitsNeverShowsSendingStopped() = runTest(timeout = 5.seconds) {
        val race = newKeyRacingADelete(NewKey.STAY)
        val first = race.media.operations.first()
        assertEquals(first, race.stored)
        // The delete owns the row: it is not turned into "Sending stopped." meanwhile.
        assertTrue(race.shown != LocalRow.STOPPED)
        assertEquals(listOf(first), race.media.operations)
        assertEquals(listOf(first), race.media.requests)
        assertEquals(listOf(first), race.media.ran.map { it.operation })
        assertTrue(race.vm.state.value.rows.isEmpty())
        assertTrue(race.outbox.deletes.isEmpty())
    }

    @Test fun unknownCancelResultNeverMintsAKey() = runTest(timeout = 5.seconds) {
        val (vm, media) = expiredSend(NewKey.UNKNOWN)
        assertEquals(1, media.operations.size)
        // No change of key or row: still waiting, under the old key.
        assertEquals(LocalDelivery.QUEUED, vm.row().delivery)
        assertEquals(LocalRow.SENT_MAYBE, vm.row().local)
    }

    @Test fun stoppedRowOffersDeleteAndRemoveButNoRetry() = runTest(timeout = 5.seconds) {
        val (vm, media) = expiredSend(NewKey.STAY)
        val row = vm.row()
        assertEquals(uiText(R.string.chat_media_send_stopped), row.failure)
        assertEquals(uiText(R.string.chat_delete_everyone_maybe_reached), row.failureDetail)
        vm.onAction(ChatAction.Retry(row.id))
        runCurrent()
        assertEquals(1, media.operations.size)
        vm.onAction(ChatAction.DeleteSend(row.id))
        runCurrent()
        assertEquals(row.id, vm.state.value.cancelSend)
        vm.onAction(ChatAction.DismissCancelSend)
        vm.onAction(ChatAction.RemoveFromPhone(row.id))
        runCurrent()
        assertEquals(row.id, vm.state.value.removeSend)
        vm.onAction(ChatAction.ConfirmRemove)
        runCurrent()
        assertTrue(vm.state.value.rows.isEmpty())
        assertTrue(media.ran.isEmpty())
    }

    @Test fun stoppedVersusUndecidedRow() = runTest(timeout = 5.seconds) {
        // Stopped by the phone, the person never chose Delete: "Sending stopped."
        val (stopped, _) = expiredSend(NewKey.STAY)
        assertEquals(uiText(R.string.chat_media_send_stopped), stopped.row().failure)
        // The person confirmed Delete for everyone and it ended undecided: "Not deleted for everyone."
        val media = FakeChatMedia().apply { deleteEnd = { DeleteEnd.UNDECIDED } }
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals(uiText(R.string.chat_delete_everyone_failed), vm.row().failure)
        assertEquals(LocalRow.UNDECIDED, vm.row().local)
    }

    @Test fun cancelOfASealedQueuedEntryRunsTheFullProcedure() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 30, ClientOutcome.UNKNOWN, statusName = "Suspended"))
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        assertEquals(LocalDelivery.QUEUED, vm.row().delivery)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        // Cancel on it is the delete for everyone, after the confirmation; never a local "Cancelled".
        assertEquals(vm.row().id, vm.state.value.cancelSend)
        assertEquals(LocalRow.SENT_MAYBE, vm.row().local)
        assertTrue(media.cancels.isEmpty())
        vm.onAction(ChatAction.ConfirmCancelSend)
        runCurrent()
        assertEquals(1, media.ran.size)
    }

    @Test fun replayPreparingOffersOnlyDeleteForEveryone() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "recipient_limit"))
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        // The replay of the same key is in "Preparing" again.
        media.prepareGate = CompletableDeferred()
        vm.onAction(ChatAction.Retry(vm.row().id))
        runCurrent()
        assertEquals(AttachmentStatus.PREPARING, vm.only().status)
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        assertEquals(vm.row().id, vm.state.value.cancelSend)
        assertTrue(media.cancels.isEmpty())
        assertTrue(vm.row().local != LocalRow.CANCELLED)
    }

    @Test fun cancelWhilePreparingIsLocalWithoutAFencedProof() = runTest(timeout = 5.seconds) {
        // A send that was never issued cannot go after its cancel is stored (the commit point refuses it), so the cancel is
        // local whether or not the stop proved every prepare `fenced`.
        val media = FakeChatMedia().apply {
            prepareGate = CompletableDeferred()
            stopProof = false
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        vm.onAction(ChatAction.CancelTransfer(vm.only().key))
        runCurrent()
        assertNull(vm.state.value.cancelSend)
        assertEquals(LocalRow.CANCELLED, vm.row().local)
        assertTrue(media.requests.isEmpty())
    }

    @Test fun sendAgainAfterAPossiblyIssuedAttemptKeepsTheOldKey() = runTest(timeout = 5.seconds) {
        // A row from an earlier try whose request may have left (its prepares are stored): Retry keeps its key.
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "recipient_limit"))
        }
        val outbox = FakeChatOutbox().apply { stored["a/c"] = listOf(restored(paused = false).copy(definite = true)) }
        val vm = mediaChat(media, outbox = outbox)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Retry(vm.row().id))
        runCurrent()
        assertTrue(media.operations.isNotEmpty())
        assertEquals(setOf("op-r"), media.operations.toSet())
    }

    @Test fun authorityUnavailableWaitsAndShowsTheCardHintOnlyAfterASecondRefusal() = runTest(timeout = 5.seconds) {
        val media = FakeChatMedia().apply {
            val refusal = ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "authority_unavailable")
            sendResult = ClientResult.Failed(refusal)
        }
        val vm = mediaChat(media)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://picked"), PickSource.CAMERA))
        runCurrent()
        // The common case is a connection lost in the background: it waits and goes again by itself.
        assertEquals(LocalDelivery.QUEUED, (vm.state.value.rows.single() as MessageItem).delivery)
        assertNull(vm.state.value.problem)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, media.sent.size)
        val row = vm.state.value.rows.single() as MessageItem
        assertEquals(LocalDelivery.FAILED, row.delivery)
        assertEquals(uiText(R.string.chat_send_needs_card), vm.state.value.problem)
        assertEquals(media.operations[0], media.operations[1])
    }

    @Test fun aDownloadShowsItsPercentPausesResumesCancelsAndAVideoPlaysWhileItDownloads() = runTest(timeout = 5.seconds) {
        val video = MediaAttachment("v", 0, MediaKind.VIDEO, "video/mp4", "clip.mp4", 2048, width = 1280, height = 720, durationMs = 30_000)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("v", "peer", false, false, "", 10, attachments = listOf(video)))) }
        }
        val media = FakeChatMedia().apply { downloadGate = kotlinx.coroutines.CompletableDeferred() }
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            MediaTransfers(media, session, backgroundScope), FakeChatCards(), FakeChatOutbox()
        )
        observe(vm)
        runCurrent()
        load(vm)
        fun item() = (vm.state.value.rows.single() as MessageItem).attachments.single()
        // The box and the duration chip come from the declared metadata before anything is downloaded.
        assertEquals(16f / 9f, item().aspect, .001f)
        assertEquals(30_000L, item().durationMs)
        vm.onAction(ChatAction.OpenAttachment("v/0"))
        runCurrent()
        assertEquals(AttachmentStatus.LOADING, item().status)
        assertEquals(.4f, item().progress)
        assertTrue(item().playable)
        // Play during the download opens the viewer over the live import.
        vm.onAction(ChatAction.OpenAttachment("v/0"))
        runCurrent()
        assertEquals("v/0", vm.state.value.viewer?.key)
        assertSame(media.stream, vm.state.value.viewerStream)
        vm.onAction(ChatAction.CloseViewer)
        runCurrent()
        assertNull(vm.state.value.viewerStream)
        vm.onAction(ChatAction.PauseTransfer("v/0"))
        runCurrent()
        assertEquals(AttachmentStatus.PAUSED, item().status)
        assertEquals(.4f, item().progress)
        vm.onAction(ChatAction.ResumeTransfer("v/0"))
        runCurrent()
        assertEquals(AttachmentStatus.LOADING, item().status)
        assertEquals(listOf("v" to true, "v" to false), media.pauses)
        vm.onAction(ChatAction.CancelTransfer("v/0"))
        runCurrent()
        assertEquals(AttachmentStatus.AVAILABLE, item().status)
        assertEquals(listOf("v"), media.cancels)
    }

    @Test fun cameraCapturesGoThroughTheCameraStagingPath() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia()
        val stager = FakeChatStager()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, stager)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://capture"), PickSource.CAMERA))
        runCurrent()
        assertEquals(listOf("content://capture"), stager.captures)
        assertEquals(1, media.sent.size)
    }

    @Test fun forwardingReEncryptsEveryItemForTheChosenConversation() = runTest(timeout = 5.seconds) {
        val image = MediaAttachment("p", 0, MediaKind.IMAGE, "image/jpeg", "photo.jpg", 2048)
        val file = MediaAttachment("p", 1, MediaKind.FILE, "application/pdf", "report.pdf", 10)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = {
                ClientResult.Ready(listOf(MessageSummary("p", "peer", false, false, "caption", 10, attachments = listOf(image, file))))
            }
            targets = { cursor ->
                if (cursor == null) {
                    ClientResult.Ready(ForwardTargetPage(listOf(ForwardTarget("c", "Self"), ForwardTarget("d1", "Dana")), "next"))
                } else {
                    ClientResult.Ready(ForwardTargetPage(listOf(ForwardTarget("d2", "Eve")), null))
                }
            }
        }
        val media = FakeChatMedia().apply { held["p/0"] = java.io.File("/tmp/held-image") }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, FakeChatStager())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Select("p"))
        vm.onAction(ChatAction.Forward())
        runCurrent()
        val sheet = vm.state.value.forward!!
        assertNull(vm.state.value.selectedId)
        // The open conversation is never offered; the next directory page follows the cursor.
        assertEquals(listOf("d1"), sheet.rows.map { it.conversation })
        assertTrue(sheet.hasMore)
        vm.onAction(ChatAction.ForwardMore)
        runCurrent()
        assertEquals(listOf(null, "next"), history.targetCursors)
        assertEquals(listOf("d1", "d2"), vm.state.value.forward!!.rows.map { it.conversation })
        vm.onAction(ChatAction.ForwardTo("d2"))
        runCurrent()
        // The held item is copied, the missing one is imported first; both go out under a new operation.
        assertEquals(listOf("p"), media.downloads)
        assertEquals(listOf("/tmp/held-image", "/tmp/p"), media.copied)
        assertEquals("d2", media.destinations.single().conversation)
        assertEquals("caption", media.captions.single())
        assertEquals(2, media.sent.single().size)
        assertNull(vm.state.value.forward)
        assertEquals(uiText(R.string.chat_forward_sent), vm.state.value.deliveryNotice)
    }

    @Test fun aFailedForwardKeepsTheChooserOpenWithTheReason() = runTest(timeout = 5.seconds) {
        val image = MediaAttachment("p", 0, MediaKind.IMAGE, "image/jpeg", "photo.jpg", 2048)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("p", "peer", false, false, "", 10, attachments = listOf(image)))) }
            targets = { ClientResult.Ready(ForwardTargetPage(listOf(ForwardTarget("d1", "Dana")), null)) }
        }
        val media = FakeChatMedia().apply { downloadResult = { TransferState.Expired } }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, FakeChatStager())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Forward("p", 0))
        runCurrent()
        vm.onAction(ChatAction.ForwardTo("d1"))
        runCurrent()
        assertTrue(media.sent.isEmpty())
        assertNotNull(vm.state.value.forward?.problem)
        assertFalse(vm.state.value.forward!!.sending)
        vm.onAction(ChatAction.CloseForward)
        runCurrent()
        assertNull(vm.state.value.forward)
    }

    @Test fun pickedPhotosAndVideosOpenAPreviewThatReordersRemovesAndSendsOneAlbum() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia()
        val stager = FakeChatStager()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, stager)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://a", "content://video-b", "content://c"), PickSource.PHOTO))
        runCurrent()
        val preview = vm.state.value.preview!!
        assertFalse(preview.preparing)
        assertEquals(listOf(AttachmentKind.IMAGE, AttachmentKind.VIDEO, AttachmentKind.IMAGE), preview.items.map { it.kind })
        assertTrue(media.sent.isEmpty())
        vm.onAction(ChatAction.PreviewMove(2))
        vm.onAction(ChatAction.PreviewRemove(0))
        vm.onAction(ChatAction.PreviewCaption("trip"))
        runCurrent()
        assertEquals(listOf(AttachmentKind.IMAGE, AttachmentKind.VIDEO), vm.state.value.preview!!.items.map { it.kind })
        vm.onAction(ChatAction.PreviewSend)
        runCurrent()
        assertNull(vm.state.value.preview)
        assertEquals(listOf("c", "video-b"), media.sent.single().map { it.fileName })
        assertEquals("trip", media.captions.single())
    }

    @Test fun refusedVideosExplainTheCapAndGroupLimitsHaveTheirOwnWords() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia().apply {
            sendResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "recipient_limit")
            )
        }
        val stager = FakeChatStager().apply { visualResult = { StageResult.Refused(StageRefusal.VIDEO_TOO_LONG) } }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, stager)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Picked(listOf("content://video-long"), PickSource.PHOTO))
        runCurrent()
        assertNull(vm.state.value.preview)
        assertEquals(uiText(R.string.chat_media_video_too_long), vm.state.value.problem)
        vm.onAction(ChatAction.Picked(listOf("content://capture"), PickSource.CAMERA))
        runCurrent()
        assertEquals(uiText(R.string.chat_media_recipient_limit_count, UiText.Number(64)), vm.state.value.problem)
    }

    @Test fun theViewerStepsThroughTheReadyItemsOfAnAlbum() = runTest(timeout = 5.seconds) {
        val items = (0 until 3).map { MediaAttachment("p", it, MediaKind.IMAGE, "image/jpeg", "p$it.jpg", 10) }
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("p", "peer", false, false, "", 10, attachments = items))) }
        }
        val media = FakeChatMedia().apply { items.forEach { held["p/" + it.index] = java.io.File("/tmp/p" + it.index) } }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, FakeChatStager())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.OpenAttachment("p/1"))
        runCurrent()
        assertEquals(ViewerPosition(2, 3), vm.state.value.viewerPosition)
        vm.onAction(ChatAction.ViewerStep(1))
        runCurrent()
        assertEquals("p/2", vm.state.value.viewer?.key)
        vm.onAction(ChatAction.ViewerStep(1))
        runCurrent()
        assertEquals("p/2", vm.state.value.viewer?.key)
        vm.onAction(ChatAction.CloseViewer)
        runCurrent()
        assertNull(vm.state.value.viewerPosition)
    }

    @Test fun mediaTimeUsesWesternDigitsLeftToRight() {
        assertEquals("0:07", mediaClock(7_400))
        assertEquals("10:00", mediaClock(600_000))
        assertEquals("1:02:03", mediaClock(3_723_000))
    }

    @Test fun theGalleryFiltersPagesClientSideFollowsTheCursorAndStaysBounded() = runTest(timeout = 60.seconds) {
        // 50,000 synthetic rows, every third with an image and every seventh with a file.
        val total = 50_000
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            paging = { before ->
                val end = before?.toInt() ?: total
                val start = (end - 100).coerceAtLeast(0)
                val rows = (start until end).map { index ->
                    val media = buildList {
                        if (index % 3 == 0) add(MediaAttachment("m$index", 0, MediaKind.IMAGE, "image/jpeg", "i.jpg", 10))
                        if (index % 7 == 0) add(MediaAttachment("m$index", size, MediaKind.FILE, "application/pdf", "f.pdf", 10))
                    }
                    MessageSummary("m$index", "peer", false, false, "row $index", index.toLong(), attachments = media)
                }
                ClientResult.Ready(TimelinePage(rows, if (start > 0) start.toString() else null))
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), FakeChatMedia(), FakeChatStager())
        observe(vm)
        runCurrent()
        load(vm)
        val reads = history.reads
        vm.onAction(ChatAction.OpenGallery)
        runCurrent()
        val first = vm.state.value.gallery!!
        assertFalse(first.loading)
        assertTrue(first.hasMore)
        assertEquals("m49998/0", first.items.first().key)
        assertTrue(first.items.all { it.kind == AttachmentKind.IMAGE })
        vm.onAction(ChatAction.GalleryTab(GalleryTab.FILES))
        runCurrent()
        assertTrue(vm.state.value.gallery!!.items.all { it.kind == AttachmentKind.FILE })
        val started = System.nanoTime()
        repeat(200) {
            vm.onAction(ChatAction.GalleryMore)
            runCurrent()
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val gallery = vm.state.value.gallery!!
        val shown = gallery.items.size
        vm.onAction(ChatAction.GalleryTab(GalleryTab.MEDIA))
        runCurrent()
        // The window stops at 2,000 attachments; nothing beyond it is held in memory.
        assertEquals(2_000, shown + vm.state.value.gallery!!.items.size)
        assertFalse(vm.state.value.gallery!!.hasMore)
        assertTrue(history.reads - reads < 100)
        println("gallery over 50,000 rows: 2,000-item window filled in ${elapsedMs}ms, ${history.reads - reads} page reads")
        vm.onAction(ChatAction.CloseGallery)
        runCurrent()
        assertNull(vm.state.value.gallery)
    }

    private fun syntheticPages(total: Int): suspend (String?) -> ClientResult<TimelinePage> = { before ->
        val end = before?.toInt() ?: total
        val start = (end - 100).coerceAtLeast(0)
        val rows = (start until end).map { MessageSummary("m$it", "peer", it % 3 == 0, false, "row $it", it.toLong()) }
        ClientResult.Ready(TimelinePage(rows, if (start > 0) start.toString() else null))
    }

    @Test fun editPassesTheObservedRevision() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(listOf(MessageSummary("m", "me", true, false, "approved", 10, 4))) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Select("m"))
        vm.onAction(ChatAction.Edit)
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(4L, history.editedRevision)
        assertEquals("", vm.state.value.draft)
    }

    @Test fun incomingRefreshDoesNotRequireTypingAndOtherConversationsStayQuiet() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(1, history.reads)
        assertFalse(vm.state.value.peerTyping)
        history.signal(ChatSignal(refresh = true))
        runCurrent()
        assertEquals(2, history.reads)
        assertFalse(vm.state.value.peerTyping)
        val until = System.currentTimeMillis() + 60_000
        history.signal(ChatSignal(refresh = false, peerTyping = history.peer("other", true, until)))
        runCurrent()
        assertFalse(vm.state.value.peerTyping)
        history.signal(ChatSignal(refresh = false, peerTyping = history.peer("c", true, until)))
        runCurrent()
        assertTrue(vm.state.value.peerTyping)
        history.signal(ChatSignal(refresh = false, peerTyping = history.peer("c", false, until)))
        runCurrent()
        assertFalse(vm.state.value.peerTyping)
    }

    @Test fun lostTypingStopClearsWhenTheIndicatorDeadlinePasses() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        val until = System.currentTimeMillis() + 60_000
        history.signal(ChatSignal(refresh = false, peerTyping = history.peer("c", true, until)))
        runCurrent()
        assertTrue(vm.state.value.peerTyping)
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(vm.state.value.peerTyping)
    }

    @Test fun authorizationDoesNotHideTypingOrStopTheNextAttempt() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            typingResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED)
            )
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("hello"))
        runCurrent()
        assertNull(vm.state.value.typingProblem)
        assertEquals(1, history.typingCalls)
        vm.onAction(ChatAction.Draft("hello again"))
        runCurrent()
        assertNull(vm.state.value.typingProblem)
        assertEquals(2, history.typingCalls)
    }

    @Test fun unavailableTypingUsesCatalogCopyAndDoesNotRepeat() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("hello"))
        runCurrent()
        assertEquals(uiText(R.string.ui_typing_unavailable), vm.state.value.typingProblem)
        assertEquals(1, history.typingCalls)
        vm.onAction(ChatAction.Draft("hello again"))
        runCurrent()
        assertEquals(1, history.typingCalls)
    }

    @Test fun oneLockedAccountClosesPrivateDataInsteadOfSayingTheAccountChanged() = runTest(timeout = 5.seconds) {
        val accounts = FakeChatAccounts().apply {
            unlocked = false
            followActive = false
        }
        val history = FakeChatHistory()
        val vm = ChatViewModel(history, accounts, FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(uiText(R.string.ui_private_data_is_closed), vm.state.value.problem)
        assertNotEquals(
            uiText(R.string.ui_the_active_account_changed_return_to_conversations),
            vm.state.value.problem
        )
        assertEquals(0, history.reads)
    }

    @Test fun aDifferentUnlockedAccountStillSaysTheAccountChanged() = runTest(timeout = 5.seconds) {
        val accounts = FakeChatAccounts().apply { active = "other" }
        val vm = ChatViewModel(FakeChatHistory(), accounts, FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(
            uiText(R.string.ui_the_active_account_changed_return_to_conversations),
            vm.state.value.problem
        )
    }

    @Test fun actionsCloseTheSelectionAndReceiptsAreTyped() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("m", "peer", false, false, "hi", 10),
                        MessageSummary("o", "me", true, false, "mine", 11, receipts = listOf(MessageReceipt("peer", "delivered")))
                    )
                )
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals(Receipt.DELIVERED, (vm.state.value.rows.last() as MessageItem).receipt)
        assertEquals(11L, vm.state.value.rows.last().sentAt)
        vm.onAction(ChatAction.Select("m"))
        runCurrent()
        assertEquals("m", vm.state.value.selectedId)
        vm.onAction(ChatAction.Dismiss)
        runCurrent()
        assertNull(vm.state.value.selectedId)
        vm.onAction(ChatAction.Select("m"))
        runCurrent()
        vm.onAction(ChatAction.Reply)
        runCurrent()
        assertNull(vm.state.value.selectedId)
        assertEquals(ComposerMode.REPLY, vm.state.value.composer)
        assertEquals("m", vm.state.value.actionTarget)
    }
}
