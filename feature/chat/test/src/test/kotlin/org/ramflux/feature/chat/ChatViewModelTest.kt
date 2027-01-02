// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat
import java.io.File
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
    private val coordinators = java.util.IdentityHashMap<ChatOutboxRepository, ChatOutboxCoordinator>()

    /** One coordinator per store, as in the application: view models over one store share it. */
    private fun TestScope.coordinator(store: ChatOutboxRepository): ChatOutboxCoordinator =
        coordinators.getOrPut(store) { ChatOutboxCoordinator(store, backgroundScope) }

    private val queues = java.util.IdentityHashMap<FakeChatMedia, MediaTransfers>()

    /** One media queue per media repository, as in the application (one per process): view models over one media share it. */
    private fun TestScope.queue(media: FakeChatMedia, session: FakeChatSession): MediaTransfers =
        queues.getOrPut(media) { MediaTransfers(media, session, backgroundScope) }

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
                MediaTransfers(media, session, backgroundScope), FakeChatCards(), coordinator(outbox)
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

    @Test fun aSendBlockedByAnIdentityChangeIsPersistedBlockedAndNeverResentByItself() = runTest(timeout = 5.seconds) {
        // The refusal is classified offline as well; the identity block still wins and the send is not queued.
        val blocked = ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            sendResult = ClientResult.Failed(blocked)
        }
        val outbox = FakeChatOutbox()
        fun model(): ChatViewModel {
            val media = FakeChatMedia()
            val session = FakeChatSession()
            return ChatViewModel(
                history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
                MediaTransfers(
                    media,
                    session,
                    backgroundScope
                ),
                FakeChatCards(), coordinator(outbox), ScriptedIdentity(IdentityState.VERIFIED)
            )
        }
        val first = model()
        observe(first)
        runCurrent()
        load(first)
        first.onAction(ChatAction.Draft("held back"))
        first.onAction(ChatAction.Send)
        runCurrent()
        assertFalse("a blocked send is not queued", first.state.value.queued)
        assertEquals(LocalDelivery.FAILED, (first.state.value.rows.single() as MessageItem).delivery)
        val stored = outbox.stored["a/c"].orEmpty().single()
        assertTrue("the block is persisted", stored.blocked)
        // Reopen, unlock or relaunch: it comes back as a failed bubble and nothing is sent.
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        val second = model()
        observe(second)
        runCurrent()
        load(second)
        runCurrent()
        assertEquals(1, history.sends)
        assertFalse(second.state.value.queued)
        assertEquals(LocalDelivery.FAILED, (second.state.value.rows.single() as MessageItem).delivery)
        assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
        // Only the person's explicit resend sends it, and it leaves the outbox when admitted.
        second.onAction(ChatAction.Retry(stored.id))
        runCurrent()
        assertEquals(2, history.sends)
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
    }

    /** An identity repository whose status answers come from [states] in order, the last one repeating. */
    private class ScriptedIdentity(vararg states: IdentityState) : ContactIdentityRepository {
        private val script = states.toList()
        var reads = 0
        val change = IdentityChange("peer", null, "old", "a1", null, 0L)
        override suspend fun identity(account: String, contact: String): ClientResult<Pair<IdentityState, IdentityChange?>> {
            val state = script[minOf(reads++, script.lastIndex)]
            return ClientResult.Ready(state to change.takeIf { state == IdentityState.CHANGED })
        }
        override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
            ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
        override suspend fun accept(account: String, contact: String, newAnchor: String): AcceptOutcome = AcceptOutcome.Accepted
        override fun changes(account: String): Flow<IdentitySignal> = emptyFlow()
    }

    private fun TestScope.identityModel(
        history: FakeChatHistory,
        media: FakeChatMedia,
        stager: FakeChatStager,
        outbox: FakeChatOutbox,
        identity: ContactIdentityRepository
    ): ChatViewModel {
        val session = FakeChatSession()
        return ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, stager,
            queue(media, session), FakeChatCards(), coordinator(outbox), identity
        )
    }

    private fun mediaRefusedByAnIdentityChange(kind: ClientFailureKind) = runTest(timeout = 5.seconds) {
        val dir = java.nio.file.Files.createTempDirectory("outbox-media").toFile()
        try {
            val blocked = ClientProblem(kind, 4, ClientOutcome.NONE, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            }
            val media = FakeChatMedia().apply { sendResult = ClientResult.Failed(blocked) }
            val stager = FakeChatStager().apply { directory = dir }
            val outbox = FakeChatOutbox()
            val first = identityModel(history, media, stager, outbox, ScriptedIdentity(IdentityState.CHANGED))
            observe(first)
            runCurrent()
            load(first)
            first.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            first.onAction(ChatAction.PreviewSend)
            runCurrent()
            assertEquals(1, media.sent.size)
            assertFalse("a blocked media send is not queued", first.state.value.queued)
            assertEquals(LocalDelivery.FAILED, (first.state.value.rows.single() as MessageItem).delivery)
            assertTrue("the block is persisted for media too", outbox.stored["a/c"].orEmpty().single().blocked)
            // The change is accepted elsewhere; then a reopen or relaunch must not send it by itself.
            media.sendResult = ClientResult.Ready(SendReceipt("media"))
            val second = identityModel(history, media, stager, outbox, ScriptedIdentity(IdentityState.VERIFIED))
            observe(second)
            runCurrent()
            load(second)
            runCurrent()
            assertEquals("nothing is sent again by itself", 1, media.sent.size)
            val row = second.state.value.rows.single() as MessageItem
            assertEquals(LocalDelivery.FAILED, row.delivery)
            assertFalse(second.state.value.queued)
            // Only the explicit Retry sends it, under a new key from the new-key procedure: its prepares are cancelled
            // first, and a `fenced` one allows the new key.
            media.retire = NewKey.ALLOWED
            second.onAction(ChatAction.Retry(row.id))
            runCurrent()
            assertEquals(listOf(listOf("p-" + media.sentOperations[0])), media.retired)
            assertEquals(2, media.sent.size)
            assertNotEquals(media.sentOperations[0], media.sentOperations[1])
            assertTrue(outbox.stored["a/c"].isNullOrEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aMediaSendRefusedByAnIdentityChangeAndClassifiedUnavailableIsBlockedNotResent() =
        mediaRefusedByAnIdentityChange(ClientFailureKind.UNAVAILABLE)

    @Test fun aMediaSendRefusedByAnIdentityChangeAndClassifiedFailedIsBlockedNotResent() =
        mediaRefusedByAnIdentityChange(ClientFailureKind.FAILED)

    @Test fun retryWhileTheIdentityIsChangedSendsNothing() = runTest(timeout = 5.seconds) {
        val blocked = ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            sendResult = ClientResult.Failed(blocked)
        }
        val media = FakeChatMedia()
        val outbox = FakeChatOutbox()
        val identity = ScriptedIdentity(IdentityState.CHANGED)
        val first = identityModel(history, media, FakeChatStager(), outbox, identity)
        observe(first)
        runCurrent()
        load(first)
        first.onAction(ChatAction.Draft("held"))
        first.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(1, history.sends)
        val id = (first.state.value.rows.single() as MessageItem).id
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        first.onAction(ChatAction.Retry(id))
        runCurrent()
        assertEquals("a retry while changed sends nothing", 1, history.sends)
        assertTrue(first.state.value.sendBlocked)
        assertEquals(LocalDelivery.FAILED, (first.state.value.rows.single() as MessageItem).delivery)
        // After a relaunch the state is unknown until read; the tap reads first, finds it changed and still sends nothing.
        val later = identityModel(history, media, FakeChatStager(), outbox, ScriptedIdentity(IdentityState.UNKNOWN, IdentityState.CHANGED))
        observe(later)
        runCurrent()
        load(later)
        runCurrent()
        assertEquals(IdentityState.UNKNOWN, later.state.value.identityState)
        later.onAction(ChatAction.Retry((later.state.value.rows.single() as MessageItem).id))
        runCurrent()
        assertEquals("no send while the identity is unknown or changed", 1, history.sends)
        assertEquals(IdentityState.CHANGED, later.state.value.identityState)
        assertTrue(later.state.value.sendBlocked)
    }

    @Test fun aRefusalArrivingAfterTheChatClosedStillBlocksThePersistedSend() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendGate = CompletableDeferred()
            sendResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.UNAVAILABLE, 4, ClientOutcome.NONE, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
            )
        }
        val outbox = FakeChatOutbox()
        val vm = identityModel(history, FakeChatMedia(), FakeChatStager(), outbox, UnavailableContactIdentity)
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("in flight"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertFalse("persisted while in flight, not yet blocked", outbox.stored["a/c"].orEmpty().single().blocked)
        // The person leaves the chat; then the refusal arrives.
        vm.onAction(ChatAction.Load("a", "other"))
        runCurrent()
        history.sendGate?.complete(Unit)
        runCurrent()
        assertTrue("the persisted row carries the block", outbox.stored["a/c"].orEmpty().single().blocked)
        assertEquals(1, history.sends)
    }

    private fun refusal() = ClientResult.Failed(
        ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
    )

    private fun TestScope.chatModel(
        history: FakeChatHistory,
        media: FakeChatMedia,
        session: FakeChatSession,
        stager: FakeChatStager,
        coordinator: ChatOutboxCoordinator,
        identity: ContactIdentityRepository = UnavailableContactIdentity
    ) = ChatViewModel(
        history, FakeChatAccounts(), session, FakeChatDrafts(), media, stager,
        queue(media, session), FakeChatCards(), coordinator, identity
    )

    @Test fun aRefusalDuringLockIsPersistedBlockedAndNotResentAfterUnlock() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendGate = CompletableDeferred()
            sendResult = refusal()
        }
        val outbox = FakeChatOutbox()
        val session = FakeChatSession()
        val vm = chatModel(history, FakeChatMedia(), session, FakeChatStager(), coordinator(outbox))
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("in flight"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 1)
        runCurrent()
        history.sendGate?.complete(Unit)
        runCurrent()
        assertEquals(listOf(true), outbox.stored["a/c"].orEmpty().map { it.blocked })
        // The change is accepted elsewhere and the account unlocks: nothing is sent by itself.
        history.sendGate = null
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 2, appLock = AppLockPhase.OPEN, shownAccount = "a")
        runCurrent()
        assertEquals(1, history.sends)
        assertEquals(LocalDelivery.FAILED, (vm.state.value.rows.single() as MessageItem).delivery)
        assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
    }

    @Test fun aRefusalAfterCloseRacingAReopenIsNotResent() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendGate = CompletableDeferred()
            sendResult = refusal()
        }
        val outbox = FakeChatOutbox()
        val vm = chatModel(history, FakeChatMedia(), FakeChatSession(), FakeChatStager(), coordinator(outbox))
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("in flight"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "other"))
        runCurrent()
        outbox.gate = CompletableDeferred()
        history.sendGate?.complete(Unit)
        runCurrent()
        history.sendGate = null
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        vm.onAction(ChatAction.Load("a", "c"))
        runCurrent()
        outbox.gate?.complete(Unit)
        runCurrent()
        assertEquals(1, history.sends)
        assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
        assertEquals(LocalDelivery.FAILED, (vm.state.value.rows.single() as MessageItem).delivery)
    }

    @Test fun backDuringAMediaUploadThenRefusalBlocksTheReopenedSend() = runTest(timeout = 5.seconds) {
        val dir = java.nio.file.Files.createTempDirectory("outbox-media").toFile()
        try {
            val history = FakeChatHistory().apply {
                capability = ClientResult.Ready(Unit)
                heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            }
            val media = FakeChatMedia().apply {
                sendGate = CompletableDeferred()
                sendResult = refusal()
            }
            val stager = FakeChatStager().apply { directory = dir }
            val outbox = FakeChatOutbox()
            val coordinator = coordinator(outbox)
            val session = FakeChatSession()
            val owner = androidx.lifecycle.ViewModelStore()
            val first = androidx.lifecycle.ViewModelProvider(
                owner,
                object : androidx.lifecycle.ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                        chatModel(history, media, session, stager, coordinator, ScriptedIdentity(IdentityState.VERIFIED)) as T
                }
            )[ChatViewModel::class.java]
            observe(first)
            runCurrent()
            load(first)
            first.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            first.onAction(ChatAction.PreviewSend)
            runCurrent()
            assertEquals(1, media.sent.size)
            // Back: the screen's scope is cancelled while the upload runs.
            owner.clear()
            runCurrent()
            media.sendGate?.complete(Unit)
            runCurrent()
            media.sendGate = null
            media.sendResult = ClientResult.Ready(SendReceipt("media"))
            val second = chatModel(history, media, session, stager, coordinator, ScriptedIdentity(IdentityState.VERIFIED))
            observe(second)
            runCurrent()
            load(second)
            runCurrent()
            assertEquals("nothing is sent again by itself", 1, media.sent.size)
            val row = second.state.value.rows.single() as MessageItem
            assertEquals(LocalDelivery.FAILED, row.delivery)
            assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
            // The new-key procedure finds a `fenced` prepare, so the new key may go.
            media.retire = NewKey.ALLOWED
            second.onAction(ChatAction.Retry(row.id))
            runCurrent()
            assertEquals(2, media.sent.size)
            assertNotEquals("a resend after a refusal uses a new operation", media.sentOperations[0], media.sentOperations[1])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun reopenBeforeTheRefusalJoinsTheInFlightUpload() = runTest(timeout = 5.seconds) {
        val dir = java.nio.file.Files.createTempDirectory("outbox-media").toFile()
        try {
            val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
            val media = FakeChatMedia().apply {
                sendGate = CompletableDeferred()
                sendResult = refusal()
            }
            val stager = FakeChatStager().apply { directory = dir }
            val outbox = FakeChatOutbox()
            val coordinator = coordinator(outbox)
            val session = FakeChatSession()
            val first = chatModel(history, media, session, stager, coordinator)
            observe(first)
            runCurrent()
            load(first)
            first.onAction(ChatAction.Picked(listOf("content://photo"), PickSource.CAMERA))
            runCurrent()
            first.onAction(ChatAction.PreviewSend)
            runCurrent()
            assertEquals(1, media.sent.size)
            val second = chatModel(history, media, session, stager, coordinator)
            observe(second)
            runCurrent()
            load(second)
            runCurrent()
            assertEquals("the reopened copy joins the running upload", 1, media.sent.size)
            media.sendGate?.complete(Unit)
            runCurrent()
            assertEquals(1, media.sent.size)
            assertEquals(LocalDelivery.FAILED, (second.state.value.rows.single() as MessageItem).delivery)
            assertTrue(outbox.stored["a/c"].orEmpty().single().blocked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aBlockedRowAfterProcessDeathIsNotResent() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            sendResult = refusal()
        }
        val outbox = FakeChatOutbox()
        val first =
            chatModel(
                history,
                FakeChatMedia(),
                FakeChatSession(),
                FakeChatStager(),
                coordinator(outbox),
                ScriptedIdentity(IdentityState.VERIFIED)
            )
        observe(first)
        runCurrent()
        load(first)
        first.onAction(ChatAction.Draft("held"))
        first.onAction(ChatAction.Send)
        runCurrent()
        val stored = outbox.stored["a/c"].orEmpty().single()
        assertTrue(stored.blocked)
        // A new process: a new coordinator over the same sealed store.
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        val later = chatModel(
            history,
            FakeChatMedia(),
            FakeChatSession(),
            FakeChatStager(),
            ChatOutboxCoordinator(outbox, backgroundScope),
            ScriptedIdentity(IdentityState.VERIFIED)
        )
        observe(later)
        runCurrent()
        load(later)
        runCurrent()
        assertEquals(1, history.sends)
        assertEquals(LocalDelivery.FAILED, (later.state.value.rows.single() as MessageItem).delivery)
        later.onAction(ChatAction.Retry(stored.id))
        runCurrent()
        assertEquals(2, history.sends)
        assertNotEquals(stored.operation, history.sentOperations.last())
    }

    @Test fun retryInADirectChatWaitsForTheHeader() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
            sendResult = refusal()
        }
        val outbox = FakeChatOutbox()
        val first =
            chatModel(
                history,
                FakeChatMedia(),
                FakeChatSession(),
                FakeChatStager(),
                coordinator(outbox),
                ScriptedIdentity(IdentityState.VERIFIED)
            )
        observe(first)
        runCurrent()
        load(first)
        first.onAction(ChatAction.Draft("held"))
        first.onAction(ChatAction.Send)
        runCurrent()
        val id = outbox.stored["a/c"].orEmpty().single().id
        history.sendResult = ClientResult.Ready(SendReceipt("sent"))
        // The header cannot be read: the tap sends nothing.
        history.heading = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE))
        val later = chatModel(
            history,
            FakeChatMedia(),
            FakeChatSession(),
            FakeChatStager(),
            ChatOutboxCoordinator(outbox, backgroundScope),
            ScriptedIdentity(IdentityState.UNKNOWN)
        )
        observe(later)
        runCurrent()
        load(later)
        runCurrent()
        later.onAction(ChatAction.Retry(id))
        runCurrent()
        assertEquals("a failed header read sends nothing", 1, history.sends)
        assertEquals(LocalDelivery.FAILED, (later.state.value.rows.single() as MessageItem).delivery)
        // The header now names the peer and the status is unknown: the tap sends once.
        history.heading = ClientResult.Ready(ConversationHeader(null, peer = "peer"))
        later.onAction(ChatAction.Retry(id))
        runCurrent()
        assertEquals(2, history.sends)
    }

    @Test fun anAlreadyHandledAcceptNeverClearsANewerPendingChange() = runTest(timeout = 5.seconds) {
        class Identity : ContactIdentityRepository {
            val signals = MutableSharedFlow<IdentitySignal>(extraBufferCapacity = 4)
            val outcome = CompletableDeferred<AcceptOutcome>()
            var pending = IdentityChange("peer", null, "old", "a1", false, 0L)
            override suspend fun identity(account: String, contact: String) = ClientResult.Ready(IdentityState.CHANGED to pending)
            override suspend fun security(account: String, conversation: String): ClientResult<ConversationSecurity> =
                ClientResult.Unavailable(ClientFeature.CONTACTS, UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun accept(account: String, contact: String, newAnchor: String) = outcome.await()
            override fun changes(account: String): Flow<IdentitySignal> = signals
        }
        val identity = Identity()
        val history = FakeChatHistory().apply { heading = ClientResult.Ready(ConversationHeader(null, peer = "peer")) }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            MediaTransfers(media, session, backgroundScope), FakeChatCards(), coordinator(FakeChatOutbox()), identity
        )
        observe(vm)
        runCurrent()
        load(vm)
        runCurrent()
        assertEquals(IdentityState.CHANGED, vm.state.value.identityState)
        vm.onAction(ChatAction.ReviewIdentity)
        runCurrent()
        vm.onAction(ChatAction.AcceptIdentity)
        runCurrent()
        // A newer change arrives while the accept runs; the core then answers that the first was handled already.
        identity.pending = IdentityChange("peer", null, "a1", "a2", false, 0L)
        identity.signals.emit(IdentitySignal.Changed(identity.pending))
        runCurrent()
        identity.outcome.complete(AcceptOutcome.AlreadyHandled)
        runCurrent()
        assertEquals("the newer change still blocks", IdentityState.CHANGED, vm.state.value.identityState)
        val sheet = vm.state.value.review!!
        assertEquals(IdentityReviewError.CHANGED_AGAIN, sheet.error)
        assertEquals("a2", sheet.newAnchor)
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

    @Test fun shownIncomingCallSummaryMarksReadWhileOutgoingCallSummaryDoesNot() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            heading = ClientResult.Ready(ConversationHeader("Peer", unread = 1))
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("m1", "peer", false, false, "hi", 10),
                        CallSummary("call-in", 11, own = false),
                        CallSummary("call-out", 12, own = true)
                    )
                )
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertEquals("call-in", vm.state.value.firstUnreadId)
        vm.onAction(ChatAction.Shown("call-out"))
        runCurrent()
        assertEquals(listOf("call-in"), history.marked)
        vm.onAction(ChatAction.Shown("call-in"))
        runCurrent()
        assertEquals(listOf("call-in"), history.marked)
    }

    @Test fun refusedCallSummaryReadFallsBackToEarliestSubsequentOwnNonDeletedMessage() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            reading = {
                ClientResult.Ready(
                    listOf(
                        CallSummary("c1", 10, own = false),
                        CallSummary("c2", 11, own = false),
                        MessageSummary("own-del", "me", true, true, null, 12),
                        MessageSummary("own-1", "me", true, false, "calling back", 13),
                        MessageSummary("own-2", "me", true, false, "second", 14)
                    )
                )
            }
            marking = { id ->
                if (id == "c2") {
                    ClientResult.Failed(
                        ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.UNKNOWN, check = "authorization_rejected")
                    )
                } else {
                    ClientResult.Ready(Unit)
                }
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Shown("own-2"))
        runCurrent()
        assertEquals(listOf("c2", "own-1"), history.marked)
        // Already advanced past c2 via own-1: showing own-2 again does not repeat markRead.
        vm.onAction(ChatAction.Shown("own-2"))
        runCurrent()
        assertEquals(listOf("c2", "own-1"), history.marked)
    }

    @Test fun refusedCallSummaryFallbackDoesNotCrossUnseenIncomingMessage() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            reading = {
                ClientResult.Ready(
                    listOf(
                        CallSummary("c1", 10, own = false),
                        MessageSummary("peer-unseen", "peer", false, false, "later", 11),
                        MessageSummary("own-1", "me", true, false, "reply", 12)
                    )
                )
            }
            marking = { id ->
                if (id == "c1") {
                    ClientResult.Failed(ClientProblem(ClientFailureKind.AUTHORIZATION, 12, ClientOutcome.REFUSED))
                } else {
                    ClientResult.Ready(Unit)
                }
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Shown("c1"))
        runCurrent()
        assertEquals(listOf("c1"), history.marked)
        vm.onAction(ChatAction.Shown("peer-unseen"))
        runCurrent()
        assertEquals(listOf("c1", "peer-unseen"), history.marked)
    }

    @Test fun failedMarkReadResetsLastMarkedSoSubsequentShownRetries() = runTest(timeout = 5.seconds) {
        var attempts = 0
        val history = FakeChatHistory().apply {
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("m1", "peer", false, false, "one", 10),
                        CallSummary("c2", 11, own = false)
                    )
                )
            }
            marking = { id ->
                if (id == "c2" && attempts++ == 0) {
                    ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
                } else {
                    ClientResult.Ready(Unit)
                }
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Shown("m1"))
        runCurrent()
        assertEquals(listOf("m1"), history.marked)
        vm.onAction(ChatAction.Shown("c2"))
        runCurrent()
        assertEquals(listOf("m1", "c2"), history.marked)
        // First c2 attempt failed, so lastMarked rolled back to m1 and a retry fires cleanly.
        vm.onAction(ChatAction.Shown("c2"))
        runCurrent()
        assertEquals(listOf("m1", "c2", "c2"), history.marked)
        // Once confirmed, another Shown("c2") is a no-op.
        vm.onAction(ChatAction.Shown("c2"))
        runCurrent()
        assertEquals(listOf("m1", "c2", "c2"), history.marked)
    }

    @Test fun shownWhileSuspendedDefersMarkReadAndResumeRetriesWhenLive() = runTest(timeout = 5.seconds) {
        val session = FakeChatSession()
        val history = FakeChatHistory().apply {
            reading = {
                ClientResult.Ready(listOf(MessageSummary("m1", "peer", false, false, "hello", 10)))
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), session)
        observe(vm)
        runCurrent()
        load(vm)
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = true)
        runCurrent()

        // Negative control: Shown while suspended must not call markRead against a suspended native client.
        vm.onAction(ChatAction.Shown("m1"))
        runCurrent()
        assertTrue(history.marked.isEmpty())

        // Positive control: returning live automatically retries markRead for the last shown row.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, generation = 1, suspended = false)
        runCurrent()
        assertEquals(listOf("m1"), history.marked)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
            vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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
        vm.onAction(ChatAction.PreviewSend)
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

    @Test fun supportedTypingThrottlesRefreshesAndStopsCleanly() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            typingResult = ClientResult.Ready(Unit)
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("h"))
        runCurrent()
        vm.onAction(ChatAction.Draft("he"))
        runCurrent()
        assertEquals(listOf(true), history.typingEvents)
        advanceTimeBy(4_000)
        runCurrent()
        vm.onAction(ChatAction.Draft("hello"))
        runCurrent()
        assertEquals(listOf(true, true), history.typingEvents)
        vm.onAction(ChatAction.Draft(""))
        runCurrent()
        assertEquals(listOf(true, true, false), history.typingEvents)
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertNull(vm.state.value.deliveryNotice)
    }

    @Test fun transientTypingFailureStaysSilentDoesNotBlockSendingAndRecoversAfterCooldown() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            typingResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "ephemeral_unavailable")
            )
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("h"))
        runCurrent()
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertNull(vm.state.value.deliveryNotice)
        assertEquals(listOf(true), history.typingEvents)
        // Further keystrokes inside the cooldown window stay silent and do not spam the SDK.
        vm.onAction(ChatAction.Draft("hello"))
        runCurrent()
        assertEquals(listOf(true), history.typingEvents)
        // Sending works normally and does not emit a spurious typing stop after a failed start.
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(1, history.sends)
        assertEquals(listOf(true), history.typingEvents)
        assertNull(vm.state.value.problem)
        // Once the peer/ephemeral host is ready again, typing automatically resumes.
        history.typingResult = ClientResult.Ready(Unit)
        vm.onAction(ChatAction.Draft("next"))
        runCurrent()
        assertEquals(listOf(true, true), history.typingEvents)
        vm.onAction(ChatAction.Draft(""))
        runCurrent()
        assertEquals(listOf(true, true, false), history.typingEvents)
    }

    @Test fun authorizationDoesNotHideTypingOrStopTheNextAttemptAfterCooldown() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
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
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertEquals(1, history.typingCalls)
        advanceTimeBy(4_000)
        runCurrent()
        vm.onAction(ChatAction.Draft("hello again"))
        runCurrent()
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertEquals(2, history.typingCalls)
    }

    @Test fun unavailableOrGroupRefusedTypingStaysSilentAndDoesNotRepeat() = runTest(timeout = 5.seconds) {
        val unavailableHistory = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
        }
        val vm = ChatViewModel(unavailableHistory, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("hello"))
        runCurrent()
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertNull(vm.state.value.deliveryNotice)
        assertEquals(1, unavailableHistory.typingCalls)
        advanceTimeBy(10_000)
        runCurrent()
        vm.onAction(ChatAction.Draft("hello again"))
        runCurrent()
        assertEquals(1, unavailableHistory.typingCalls)
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(1, unavailableHistory.sends)

        val groupRefusedHistory = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            typingResult = ClientResult.Failed(
                ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, check = "unsupported_for_group")
            )
        }
        val groupVm = ChatViewModel(groupRefusedHistory, FakeChatAccounts(), FakeChatSession())
        observe(groupVm)
        runCurrent()
        load(groupVm)
        groupVm.onAction(ChatAction.Draft("hi"))
        runCurrent()
        assertNull(groupVm.state.value.problem)
        assertNull(groupVm.state.value.unavailable)
        assertEquals(1, groupRefusedHistory.typingCalls)
        advanceTimeBy(10_000)
        runCurrent()
        groupVm.onAction(ChatAction.Draft("hi again"))
        runCurrent()
        assertEquals(1, groupRefusedHistory.typingCalls)
    }

    @Test fun mlsGroupChatNeverCallsTypingAndShowsNoTypingError() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            groupHeading = ClientResult.Ready(ConversationHeader("Group", "g"))
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        vm.onAction(ChatAction.Load("a", "g", "g"))
        runCurrent()
        vm.onAction(ChatAction.Draft("hello team"))
        runCurrent()
        assertEquals(0, history.typingCalls)
        assertNull(vm.state.value.problem)
        assertNull(vm.state.value.unavailable)
        assertNull(vm.state.value.deliveryNotice)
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

    // ---- the MLS group chat and the lock -----------------------------------------------------------------

    private fun <T> TestScope.mlsTaking(flow: Flow<T>): MutableList<T> {
        val got = mutableListOf<T>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect { got += it } }
        return got
    }

    @Test fun anMlsGroupChatDropsItsDraftOnLockAndCloses() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(UnavailableMlsGroups, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        val events = mlsTaking(vm.events)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        vm.onAction(ChatAction.Draft("not sent yet"))
        runCurrent()
        assertEquals("not sent yet", vm.state.value.draft)
        session.appLocked("a")
        runCurrent()
        assertEquals("", vm.state.value.draft)
        assertEquals(listOf<ChatEvent>(ChatEvent.Back), events)
    }

    @Test fun anMlsGroupChatNotShownAtTheLockKeepsNoBackForItsNextOpen() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(UnavailableMlsGroups, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        vm.onAction(ChatAction.Draft("not sent yet"))
        runCurrent()
        session.appLocked("a")
        session.appUnlocked()
        runCurrent()
        val events = mlsTaking(vm.events)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        runCurrent()
        assertEquals(emptyList<ChatEvent>(), events)
        assertEquals("", vm.state.value.draft)
    }

    // ---- the MLS group chat after this account's own exit -------------------------------------------------------

    /** A group whose history holds [rows] (or refuses as a non-member), with events through [bus]. */
    private class ExitRepo(val rows: List<MlsGroupPost>, val notMember: Boolean = false) : MlsGroupRepository by UnavailableMlsGroups {
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)

        private fun refusal() =
            ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "not_member"))

        override fun events(account: String): Flow<MlsGroupSignal> = bus

        override suspend fun history(
            account: String,
            groupId: String,
            afterLogSeq: Long?,
            beforeLogSeq: Long?,
            limit: Int
        ): ClientResult<MlsGroupHistory> {
            if (notMember) return refusal()
            return ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) rows else emptyList(), 1, rows.size.toLong(), false))
        }

        override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> =
            if (notMember) refusal() else ClientResult.Unavailable(ClientFeature.GROUPS)
    }

    private fun textPost(seq: Long) = MlsGroupPost(
        seq, "p$seq", MlsGroupAuthor("a-ana", "Ana", false, false), 100L + seq, MlsGroupPostKind.TEXT, "t$seq", null, emptyList(),
        MlsGroupPostState.Sent(seq), emptyList(), null, null, null
    )

    private fun ownRemoval(seq: Long) = MlsGroupSignal.Service(
        "g",
        MlsGroupPost(
            seq, "p$seq", null, 1L, MlsGroupPostKind.MEMBERSHIP, null, null, emptyList(), MlsGroupPostState.Sent(seq),
            listOf(MlsGroupChange(MlsGroupChangeKind.REMOVED, "a-me", null, false, null, true)), null, null, null
        )
    )

    @Test fun aGroupLeftWithNoRowsInMemoryShowsWhyTheBodyIsEmpty() = runTest(timeout = 5.seconds) {
        // The removal arrives while the chat is not open; the chat opens afterwards and may not read the history.
        val repo = ExitRepo(listOf(textPost(1), textPost(2)))
        val session = MlsGroupSession(repo, backgroundScope)
        session.watch("a")
        runCurrent()
        repo.bus.emit(ownRemoval(3))
        runCurrent()
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        runCurrent()
        val state = vm.state.value
        assertTrue(state.rows.isEmpty())
        assertEquals(GroupReadOnly.REMOVED, state.mls?.readOnly)
        assertEquals(UiText.Resource(R.string.group_chat_history_unavailable), state.mls?.historyUnavailable)
    }

    @Test fun aNonMemberWithNoRowsInMemoryShowsTheNotMemberLine() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(ExitRepo(emptyList(), notMember = true), backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        runCurrent()
        val state = vm.state.value
        assertTrue(state.rows.isEmpty())
        assertEquals(GroupReadOnly.NOT_MEMBER, state.mls?.readOnly)
        assertEquals(UiText.Resource(R.string.group_chat_history_unavailable_not_member), state.mls?.historyUnavailable)
    }

    @Test fun rowsInMemoryStayVisibleAfterTheRemovalWithoutTheLine() = runTest(timeout = 5.seconds) {
        val repo = ExitRepo(listOf(textPost(1), textPost(2)))
        val session = MlsGroupSession(repo, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", null))
        runCurrent()
        assertTrue(vm.state.value.rows.isNotEmpty())
        repo.bus.emit(ownRemoval(3))
        runCurrent()
        val state = vm.state.value
        assertEquals(GroupReadOnly.REMOVED, state.mls?.readOnly)
        assertTrue("the rows in memory stay on screen", state.rows.any { it.id == "l1" } && state.rows.any { it.id == "l2" })
        assertNull(state.mls?.historyUnavailable)
    }

    @Test fun onlineTransientSendFailureRetriesWithBoundedBackoffWithoutOfflineBanner() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.UNKNOWN, statusName = "busy"))
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history,
            FakeChatAccounts(),
            session,
            FakeChatDrafts(),
            media,
            FakeChatStager(),
            queue(media, session),
            FakeChatCards(),
            coordinator(FakeChatOutbox()),
            UnavailableContactIdentity,
            NoOpAvatarRepository,
            UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("retry me"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(1, history.sends)
        assertFalse("online transient retry must not show offline banner", vm.state.value.queued)
        assertEquals(LocalDelivery.QUEUED, (vm.state.value.rows.single() as MessageItem).delivery)
        history.sendResult = ClientResult.Ready(SendReceipt("m1"))
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(2, history.sends)
        assertFalse(vm.state.value.queued)
        assertTrue(vm.state.value.rows.none { (it as MessageItem).delivery != null })
    }

    @Test fun reconcilesFailedLocalSendWhenServerHistoryContainsOwnMessage() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "refused"))
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        vm.onAction(ChatAction.Draft("hello peer"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(LocalDelivery.FAILED, (vm.state.value.rows.single() as MessageItem).delivery)
        // Server history arrives with the same own message; local failed copy is pruned instead of duplicating.
        history.reading = {
            ClientResult.Ready(listOf(MessageSummary("srv-1", "me", true, false, "hello peer", now)))
        }
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        val items = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(1, items.size)
        assertEquals("srv-1", items.single().id)
        assertNull(items.single().delivery)
        assertNull(vm.state.value.deliveryNotice)
    }

    @Test fun asyncPendingTextSendStaysSendingAcrossParkedEventAndSettlesOnSubmittedWithoutRetryLoop() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Ready(
                SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting")
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val outbox = FakeChatOutbox()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        val events = mutableListOf<ChatEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { events.add(it) } }

        vm.onAction(ChatAction.Draft("hello async"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        val opId = requireNotNull(history.sentOperation)
        assertEquals(1, history.sends)
        assertEquals(LocalDelivery.SENDING, (vm.state.value.rows.single() as MessageItem).delivery)
        assertFalse(vm.state.value.queued)
        assertTrue(events.none { it is ChatEvent.Sent })

        // Intermediate parked state: stays cleanly SENDING, never retry-loops even while online.
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = opId,
                    clientMessageId = "VT3bvEhz",
                    conversationId = "c",
                    deliveryState = SendDeliveryState.PENDING,
                    messageId = null,
                    reason = "awaiting_device_add"
                )
            )
        )
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("pending send must not trigger online retry loop", 1, history.sends)
        assertEquals(LocalDelivery.SENDING, (vm.state.value.rows.single() as MessageItem).delivery)

        // Terminal submitted event arrives: prunes outbox, emits Sent, refreshes server row without duplicates.
        history.reading = {
            ClientResult.Ready(listOf(MessageSummary("n7TX9YtG", "me", true, false, "hello async", now)))
        }
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = opId,
                    clientMessageId = "VT3bvEhz",
                    conversationId = "c",
                    deliveryState = SendDeliveryState.SUBMITTED,
                    messageId = "n7TX9YtG"
                )
            )
        )
        runCurrent()

        assertEquals(1, history.sends)
        assertTrue(events.any { it is ChatEvent.Sent })
        assertTrue(outbox.stored["a/c"].isNullOrEmpty())
        val items = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(1, items.size)
        assertEquals("n7TX9YtG", items.single().id)
        assertNull(items.single().delivery)
    }

    @Test fun sendChangedArrivingBeforePendingResponseIsHonoredForBothSubmittedAndFailed() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendGate = CompletableDeferred()
            sendResult = ClientResult.Ready(
                SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting")
            )
        }
        val outbox = FakeChatOutbox()
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        // Case 1: submitted event arrives BEFORE conversation.send response returns pending.
        vm.onAction(ChatAction.Draft("race win"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val firstOp = requireNotNull(history.sentOperation)
        history.reading = {
            ClientResult.Ready(listOf(MessageSummary("n7TX9YtG", "me", true, false, "race win", now)))
        }
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = firstOp,
                    clientMessageId = "VT3bvEhz",
                    conversationId = "c",
                    deliveryState = SendDeliveryState.SUBMITTED,
                    messageId = "n7TX9YtG"
                )
            )
        )
        runCurrent()
        history.sendGate?.complete(Unit)
        runCurrent()

        val afterFirst = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(1, afterFirst.size)
        assertEquals("n7TX9YtG", afterFirst.single().id)
        assertNull(afterFirst.single().delivery)

        // Case 2: failed event arrives BEFORE conversation.send response returns pending.
        history.sendGate = CompletableDeferred()
        vm.onAction(ChatAction.Draft("race fail"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val secondOp = requireNotNull(history.sentOperation)
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = secondOp,
                    clientMessageId = "VT3bvEhz",
                    conversationId = "c",
                    deliveryState = SendDeliveryState.FAILED,
                    errorCode = "expired"
                )
            )
        )
        runCurrent()
        history.sendGate?.complete(Unit)
        advanceTimeBy(30_000)
        runCurrent()

        val failedRow = vm.state.value.rows.filterIsInstance<MessageItem>().last()
        assertEquals("pending response arriving late must not revert FAILED to SENDING", LocalDelivery.FAILED, failedRow.delivery)
        assertEquals("async failed must not retry-loop", 2, history.sends)
    }

    @Test fun asyncFailedTextWithExpiredAndNetworkingPendingDoNotRetryLoopAndRespectKeyReuseOnTap() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Ready(
                SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting")
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(FakeChatOutbox()),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        // NetworkingPending -> FAILED without retry loop; manual tap-to-retry reuses the SAME operation_id.
        vm.onAction(ChatAction.Draft("net pending"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val netOp = requireNotNull(history.sentOperation)
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = netOp,
                    conversationId = "c",
                    deliveryState = SendDeliveryState.FAILED,
                    errorCode = SendRefusals.NETWORKING_PENDING
                )
            )
        )
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, history.sends)
        val netRow = vm.state.value.rows.single() as MessageItem
        assertEquals(LocalDelivery.FAILED, netRow.delivery)

        history.sendResult = ClientResult.Ready(SendReceipt("m-net"))
        vm.onAction(ChatAction.Retry(netRow.id))
        runCurrent()
        assertEquals(2, history.sends)
        assertEquals("NetworkingPending retry must reuse same operation_id", netOp, history.sentOperations[1])

        // expired -> FAILED without retry loop; manual tap-to-retry mints a fresh operation_id.
        history.sendResult = ClientResult.Ready(
            SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting")
        )
        vm.onAction(ChatAction.Draft("expired msg"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val expOp = requireNotNull(history.sentOperation)
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = expOp,
                    conversationId = "c",
                    deliveryState = SendDeliveryState.FAILED,
                    errorCode = "expired"
                )
            )
        )
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, history.sends)
        val expRow = vm.state.value.rows.filterIsInstance<MessageItem>().single { it.delivery == LocalDelivery.FAILED }
        history.sendResult = ClientResult.Ready(SendReceipt("m-exp"))
        vm.onAction(ChatAction.Retry(expRow.id))
        runCurrent()
        assertEquals(4, history.sends)
        assertNotEquals("expired text retry mints a fresh operation_id", expOp, history.sentOperations[3])
    }

    @Test fun asyncPendingMediaSendStaysSendingAndSettlesOnSubmittedOrFailed() = runTest(timeout = 5.seconds) {
        val dir = java.nio.file.Files.createTempDirectory("async-media").toFile()
        try {
            val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
            val media = FakeChatMedia().apply {
                sendResult = ClientResult.Ready(
                    SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting")
                )
            }
            val stager = FakeChatStager().apply { directory = dir }
            val outbox = FakeChatOutbox()
            val session = FakeChatSession()
            val vm = ChatViewModel(
                history, FakeChatAccounts(), session, FakeChatDrafts(), media, stager,
                queue(media, session), FakeChatCards(), coordinator(outbox),
                UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
                NetworkConnectivity { true }
            )
            observe(vm)
            runCurrent()
            load(vm)

            // Media send returns pending: must stay SENDING (not flip to FAILED) and keep staged file.
            vm.onAction(ChatAction.Picked(listOf("content://photo-1"), PickSource.CAMERA))
            runCurrent()
            vm.onAction(ChatAction.PreviewSend)
            runCurrent()
            val op1 = media.sentOperations.single()
            val stagedFile1 = media.sent.single().single().file
            assertEquals(LocalDelivery.SENDING, (vm.state.value.rows.single() as MessageItem).delivery)
            assertTrue(stagedFile1.exists())

            // Async failed (NetworkingPending): transitions cleanly to FAILED, tap-to-retry reuses op1.
            history.signal(
                ChatSignal(
                    refresh = false,
                    sendChanged = SendChangedSignal(
                        operationId = op1,
                        conversationId = "c",
                        deliveryState = SendDeliveryState.FAILED,
                        errorCode = SendRefusals.NETWORKING_PENDING
                    )
                )
            )
            runCurrent()
            val failedRow = vm.state.value.rows.single() as MessageItem
            assertEquals(LocalDelivery.FAILED, failedRow.delivery)
            assertTrue(stagedFile1.exists())

            vm.onAction(ChatAction.Retry(failedRow.id))
            runCurrent()
            assertEquals(2, media.sentOperations.size)
            assertEquals(op1, media.sentOperations[1])
            assertEquals(LocalDelivery.SENDING, (vm.state.value.rows.single() as MessageItem).delivery)

            // Async submitted: prunes outbox cleanly.
            history.signal(
                ChatSignal(
                    refresh = false,
                    sendChanged = SendChangedSignal(
                        operationId = op1,
                        conversationId = "c",
                        deliveryState = SendDeliveryState.SUBMITTED,
                        messageId = "n7TX9YtG"
                    )
                )
            )
            runCurrent()
            assertTrue(outbox.stored["a/c"].isNullOrEmpty())
            assertTrue(vm.state.value.rows.none { (it as? MessageItem)?.delivery != null })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun restoreOutboxReconcilesFailedAndCompletedSendStatusCleanly() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            pendingSendsResult = ClientResult.Ready(PendingSendPage(emptyList(), null))
            sendStatusFor = { op ->
                when (op) {
                    "op-done" -> ClientResult.Ready(SendStatusSummary("completed", true, "submitted", false, "n7TX9YtG"))
                    "op-failed" -> ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null))
                    else -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_found"))
                }
            }
        }
        val outbox = FakeChatOutbox().apply {
            stored["a/c"] = listOf(
                QueuedSend("local:op-done", "op-done", "done", 1L),
                QueuedSend("local:op-failed", "op-failed", "failed", 2L)
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        // Completed row pruned; failed row restored cleanly as FAILED without automatic resend.
        assertEquals(0, history.sends)
        val rows = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(1, rows.size)
        assertEquals("local:op-failed", rows.single().id)
        assertEquals(LocalDelivery.FAILED, rows.single().delivery)
    }

    @Test fun deliveredSendKeepsRowVisibleUntilMergeSoEmptyChatNeverFlashesLoading() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000
        val refreshGate = CompletableDeferred<Unit>()
        var blockRefresh = false
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Ready(SendReceipt(messageId = "srv-first", pending = false))
            reading = {
                if (blockRefresh) {
                    refreshGate.await()
                    ClientResult.Ready(listOf(MessageSummary("srv-first", "me", true, false, "first hello", now)))
                } else {
                    ClientResult.Ready(emptyList())
                }
            }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)
        assertTrue(vm.state.value.rows.isEmpty())

        blockRefresh = true
        vm.onAction(ChatAction.Draft("first hello"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        // While post-send read() is in flight, the delivered outbox row remains visible so the empty loading placeholder never flashes.
        assertTrue(vm.state.value.loading)
        assertEquals(1, vm.state.value.rows.size)
        assertEquals(Receipt.SENT, (vm.state.value.rows.single() as MessageItem).receipt)

        // Once merge() ingests the server row, the local placeholder is pruned cleanly with no duplicate.
        refreshGate.complete(Unit)
        runCurrent()
        assertFalse(vm.state.value.loading)
        val rows = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(1, rows.size)
        assertEquals("srv-first", rows.single().id)
    }

    @Test fun reconcilesAsyncSendingOutboxWithoutMessageIdByPostSendBaseline() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000
        val serverRows = mutableListOf(MessageSummary("srv-old", "me", true, false, "ping", now - 5))
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            sendResult = ClientResult.Ready(SendReceipt(messageId = null, pending = true, clientMessageId = "cli-2"))
            reading = { ClientResult.Ready(serverRows.toList()) }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)

        vm.onAction(ChatAction.Draft("ping"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(2, vm.state.value.rows.size)

        // Refresh with only the pre-send baseline row keeps the new SENDING bubble intact.
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(2, vm.state.value.rows.size)

        // Once a new post-send own row lands on refresh, the SENDING outbox entry reconciles cleanly even with messageId == null.
        serverRows += MessageSummary("srv-new", "me", true, false, "ping", now)
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        val rows = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(2, rows.size)
        assertEquals(listOf("srv-old", "srv-new"), rows.map { it.id })
        assertTrue(rows.all { it.delivery == null })
    }

    @Test fun cameraAndFilePicksOpenSendPreviewSheetBeforeSending() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply { capability = ClientResult.Ready(Unit) }
        val media = FakeChatMedia()
        val stager = FakeChatStager().apply {
            fileResult = { uri -> StagedMedia(java.io.File("/tmp/doc-" + uri.hashCode()), uri.substringAfterLast('/'), "application/pdf") }
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession(), FakeChatDrafts(), media, stager)
        observe(vm)
        runCurrent()
        load(vm)

        vm.onAction(ChatAction.Picked(listOf("content://doc-1", "content://doc-2"), PickSource.FILE))
        runCurrent()
        assertEquals(0, media.sent.size)
        assertEquals(2, vm.state.value.preview?.items?.size)

        vm.onAction(ChatAction.PreviewCaption("docs"))
        vm.onAction(ChatAction.PreviewSend)
        runCurrent()
        assertNull(vm.state.value.preview)
        assertEquals(1, media.sent.size)
        assertEquals(2, media.sent.single().size)

        vm.onAction(ChatAction.Picked(listOf("content://cam-1"), PickSource.CAMERA))
        runCurrent()
        assertEquals(1, media.sent.size)
        assertEquals(1, vm.state.value.preview?.items?.size)
        vm.onAction(ChatAction.PreviewSend)
        runCurrent()
        assertEquals(2, media.sent.size)
    }

    @Test fun mlsGroupChatKeepsReplyDraftOnCancelAndRestoresDraftOnAttachmentFailure() = runTest(timeout = 5.seconds) {
        val session = MlsGroupSession(UnavailableMlsGroups, backgroundScope)
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", "Team"))
        runCurrent()

        vm.onAction(ChatAction.Draft("keep me"))
        vm.onAction(ChatAction.Reply)
        runCurrent()
        assertEquals(ComposerMode.REPLY, vm.state.value.composer)
        vm.onAction(ChatAction.CancelComposer)
        runCurrent()
        assertEquals(ComposerMode.SEND, vm.state.value.composer)
        assertEquals("keep me", vm.state.value.draft)

        vm.sendPickedAttachment("note.txt", "text/plain", byteArrayOf(1, 2, 3))
        runCurrent()
        assertEquals("keep me", vm.state.value.draft)
        assertNotNull(vm.state.value.problem)
    }

    @Test fun olderOutboxMessagesStayBeforeNewerConfirmedWhilePreservingServerOrder() = runTest(timeout = 5.seconds) {
        val serverRows = mutableListOf(
            MessageSummary("m1", "peer", false, false, "first", 100L, hlcMs = 100_000L),
            MessageSummary("m2", "me", true, false, "second confirmed", 120L, hlcMs = 120_000L),
            // Intentional slightly earlier timestamp after m2 to verify confirmed rows never reorder out of Core seq order.
            MessageSummary("m3", "peer", false, false, "third confirmed", 119L, hlcMs = 119_000L),
            MessageSummary("m4", "me", true, false, "fourth confirmed", 130L, hlcMs = 130_000L)
        )
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(serverRows.toList()) }
            pendingSendsResult = ClientResult.Ready(
                PendingSendPage(
                    listOf(
                        PendingSendSummary("op-sending", "cli-sending", "delivering", false, true, 9_999_999L, "c", emptyList())
                    ),
                    null
                )
            )
            sendStatusFor = { op ->
                when (op) {
                    "op-failed" -> ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null))
                    else -> ClientResult.Failed(
                        ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_found")
                    )
                }
            }
        }
        val outbox = FakeChatOutbox().apply {
            stored["a/c"] = listOf(
                QueuedSend("local:op-failed", "op-failed", "old failed", 105L, sentAtMs = 105_000L),
                QueuedSend("local:op-sending", "op-sending", "old sending", 110L, sentAtMs = 110_000L)
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        assertEquals(
            listOf("m1", "local:op-failed", "local:op-sending", "m2", "m3", "m4"),
            vm.state.value.rows.map { it.id }
        )

        // Once op-sending settles and Core returns m5, local:op-sending reconciles cleanly while local:op-failed stays in place.
        serverRows += MessageSummary("m5", "me", true, false, "old sending", 135L, hlcMs = 135_000L)
        history.signal(
            ChatSignal(
                refresh = false,
                sendChanged = SendChangedSignal(
                    operationId = "op-sending",
                    clientMessageId = "cli-sending",
                    conversationId = "c",
                    deliveryState = SendDeliveryState.SUBMITTED,
                    messageId = "m5"
                )
            )
        )
        runCurrent()

        assertEquals(
            listOf("m1", "local:op-failed", "m2", "m3", "m4", "m5"),
            vm.state.value.rows.map { it.id }
        )
    }

    @Test fun subSecondOutboxAndConfirmedMessagesOrderChronologicallyByMillis() = runTest(timeout = 5.seconds) {
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("srv-newer", "me", true, false, "newer same second", 1_000L, hlcMs = 1_000_600L)
                    )
                )
            }
            pendingSendsResult = ClientResult.Ready(PendingSendPage(emptyList(), null))
            sendStatusFor = { ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null)) }
        }
        val outbox = FakeChatOutbox().apply {
            stored["a/c"] = listOf(
                QueuedSend("local:op-earlier", "op-earlier", "earlier same second", 1_000L, sentAtMs = 1_000_100L)
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        assertEquals(listOf("local:op-earlier", "srv-newer"), vm.state.value.rows.map { it.id })
    }

    @Test fun newlySentLocalMessageAnchorsAfterAlreadyLoadedPeerClockSkewMessage() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000L
        val serverRows = mutableListOf(
            MessageSummary("srv-skew", "peer", false, false, "peer clock ahead", now + 10L, hlcMs = (now + 10L) * 1000L)
        )
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(serverRows.toList()) }
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "refused"))
        }
        val vm = ChatViewModel(history, FakeChatAccounts(), FakeChatSession())
        observe(vm)
        runCurrent()
        load(vm)

        vm.onAction(ChatAction.Draft("my reply"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val localId = vm.state.value.rows.last().id
        assertEquals(listOf("srv-skew", localId), vm.state.value.rows.map { it.id })

        // A later confirmed message still appears after the failed reply, never leaving the reply stuck at the bottom.
        serverRows += MessageSummary("srv-after", "me", true, false, "later confirmed", now + 20L, hlcMs = (now + 20L) * 1000L)
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        assertEquals(listOf("srv-skew", localId, "srv-after"), vm.state.value.rows.map { it.id })
    }

    @Test fun restoreOutboxReconcilesAlreadyLoadedServerRowAndAvoidsFalseDuplicateMatch() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis() / 1000L
        val serverRows = mutableListOf(
            MessageSummary("srv-1", "me", true, false, "ok", now - 5L),
            MessageSummary("srv-2", "peer", false, false, "newer", now)
        )
        val history = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            reading = { ClientResult.Ready(serverRows.toList()) }
            sendResult = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "refused"))
            pendingSendsResult = ClientResult.Ready(PendingSendPage(emptyList(), null))
            sendStatusFor = { op ->
                when (op) {
                    "op-old-fail" -> ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null))
                    else -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_found"))
                }
            }
        }
        val outbox = FakeChatOutbox().apply {
            stored["a/c"] = listOf(
                QueuedSend("local:op-dup", "op-dup", "ok", now - 5L),
                QueuedSend("local:op-old-fail", "op-old-fail", "failed older", now - 3L)
            )
        }
        val media = FakeChatMedia()
        val session = FakeChatSession()
        val vm = ChatViewModel(
            history, FakeChatAccounts(), session, FakeChatDrafts(), media, FakeChatStager(),
            queue(media, session), FakeChatCards(), coordinator(outbox),
            UnavailableContactIdentity, NoOpAvatarRepository, UnavailableAgentDirectory,
            NetworkConnectivity { true }
        )
        observe(vm)
        runCurrent()
        load(vm)

        // local:op-dup was already confirmed as srv-1 and pruned on restore; local:op-old-fail sits chronologically before srv-2.
        assertEquals(listOf("srv-1", "local:op-old-fail", "srv-2"), vm.state.value.rows.map { it.id })

        // Sending another "ok" that fails must NOT be falsely pruned by pre-existing baseline row srv-1.
        vm.onAction(ChatAction.Draft("ok"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        vm.onAction(ChatAction.Refresh)
        runCurrent()
        val failedOks = vm.state.value.rows.filterIsInstance<MessageItem>()
            .filter { it.delivery == LocalDelivery.FAILED && (it.content as? UiText.Data)?.value == "ok" }
        assertEquals(1, failedOks.size)
    }

    @Test fun mlsGroupOlderPendingAndFailedPostsStayBeforeNewerConfirmedPosts() = runTest(timeout = 5.seconds) {
        var clockMs = 10_000L
        val bus = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)
        val sendQueue = ArrayDeque<ClientResult<MlsGroupSend>>()
        val repo = object : MlsGroupRepository by UnavailableMlsGroups {
            override fun events(account: String): Flow<MlsGroupSignal> = bus
            override suspend fun history(
                account: String,
                groupId: String,
                afterLogSeq: Long?,
                beforeLogSeq: Long?,
                limit: Int
            ): ClientResult<MlsGroupHistory> {
                val rows = if (afterLogSeq == null) {
                    listOf(
                        MlsGroupPost(
                            1L, "p1", MlsGroupAuthor("a-ana", "Ana", false, false), 10_000L, MlsGroupPostKind.TEXT,
                            "first", null, emptyList(), MlsGroupPostState.Sent(1L), emptyList(), null, null, null
                        )
                    )
                } else {
                    emptyList()
                }
                return ClientResult.Ready(MlsGroupHistory(rows, 1L, 1L, false))
            }

            override suspend fun send(
                account: String,
                groupId: String,
                text: String,
                replyTo: String?,
                mentions: List<String>
            ): ClientResult<MlsGroupSend> = sendQueue.removeFirst()
        }
        var nextLocalId = 1
        val session = MlsGroupSession(repo, backgroundScope, clock = { clockMs }, newId = { "loc-${nextLocalId++}" })
        val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices(), clock = { clockMs })
        mlsTaking(vm.state)
        vm.onAction(ChatAction.Load("a", "g", "g", "Team"))
        runCurrent()

        // t=15s: failed post
        clockMs = 15_000L
        sendQueue += ClientResult.Ready(MlsGroupSend("p-fail", MlsGroupPostState.Failed("host_unreachable")))
        vm.onAction(ChatAction.Draft("failed post"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        // t=16s: queued post
        clockMs = 16_000L
        sendQueue += ClientResult.Ready(MlsGroupSend("p-queued", MlsGroupPostState.Queued(MlsGroupQueuedReason.HOST_UNREACHABLE)))
        vm.onAction(ChatAction.Draft("queued post"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        // t=17s: delayed post
        clockMs = 17_000L
        sendQueue += ClientResult.Ready(MlsGroupSend("p-delayed", MlsGroupPostState.Delayed(45_000L)))
        vm.onAction(ChatAction.Draft("delayed post"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        // t=20s: newer own post succeeds at logSeq=2, followed by peer post at logSeq=3 (t=25s)
        clockMs = 20_000L
        sendQueue += ClientResult.Ready(MlsGroupSend("p2", MlsGroupPostState.Sent(2L)))
        vm.onAction(ChatAction.Draft("succeeded post"))
        vm.onAction(ChatAction.Send)
        runCurrent()

        bus.emit(
            MlsGroupSignal.Post(
                "g",
                MlsGroupPost(
                    3L, "p3", MlsGroupAuthor("a-ana", "Ana", false, false), 25_000L, MlsGroupPostKind.TEXT,
                    "peer newer", null, emptyList(), MlsGroupPostState.Sent(3L), emptyList(), null, null, null
                )
            )
        )
        runCurrent()

        // Floor stays at index 0; older failed/queued/delayed posts sit chronologically before newer confirmed l2 & l3.
        assertEquals(
            listOf("floor", "l1", "uloc-1", "uloc-2", "uloc-3", "l2", "l3"),
            vm.state.value.rows.map { it.id }
        )

        // When the queued post finally confirms at logSeq=4, it reconciles cleanly into l4 with no duplicate.
        clockMs = 30_000L
        bus.emit(MlsGroupSignal.PostState("g", "p-queued", MlsGroupPostState.Sent(4L), 4L))
        runCurrent()

        assertEquals(
            listOf("floor", "l1", "uloc-1", "uloc-3", "l2", "l3", "l4"),
            vm.state.value.rows.map { it.id }
        )
    }

    @Test fun mlsGroupAttachmentDownloadsToDiskThenOpensImageInViewerAndFileExternally() = runTest(timeout = 5.seconds) {
        val tempDir = java.nio.file.Files.createTempDirectory("mls-vm-attach").toFile()
        try {
            val realImage = File(tempDir, "photo.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
            val realPdf = File(tempDir, "report.pdf").apply { writeBytes("%PDF-1.7\n".toByteArray()) }
            val calls = mutableListOf<Triple<String, String?, String?>>()
            val posts = listOf(
                MlsGroupPost(
                    1L,
                    "p-img",
                    MlsGroupAuthor("a-ana", "Ana", false, false),
                    10_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(1L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-img", "photo.png", "image/png", realImage.length(), false, width = 400, height = 300)
                    )
                ),
                MlsGroupPost(
                    2L,
                    "p-pdf",
                    MlsGroupAuthor("a-ana", "Ana", false, false),
                    11_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(2L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-pdf", "report.pdf", "application/pdf", realPdf.length(), false)
                    )
                ),
                MlsGroupPost(
                    3L,
                    "p-bad",
                    MlsGroupAuthor("a-ana", "Ana", false, false),
                    12_000L,
                    MlsGroupPostKind.ATTACHMENT,
                    null,
                    null,
                    emptyList(),
                    MlsGroupPostState.Sent(3L),
                    emptyList(),
                    null,
                    null,
                    null,
                    attachments = listOf(
                        MlsGroupAttachment("att-bad", "ghost.png", "image/png", 128L, false)
                    )
                )
            )
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override suspend fun history(
                    account: String,
                    groupId: String,
                    afterLogSeq: Long?,
                    beforeLogSeq: Long?,
                    limit: Int
                ): ClientResult<MlsGroupHistory> =
                    ClientResult.Ready(MlsGroupHistory(if (afterLogSeq == null) posts else emptyList(), 1L, 3L, false))

                override suspend fun importGroupAttachment(
                    account: String,
                    groupId: String,
                    postId: String,
                    index: Int,
                    fileName: String?,
                    mime: String?,
                    expectedSize: Long?
                ): ClientResult<String> {
                    calls += Triple(postId, fileName, mime)
                    return when (postId) {
                        "p-img" -> ClientResult.Ready(realImage.absolutePath)
                        "p-pdf" -> ClientResult.Ready(realPdf.absolutePath)
                        else -> ClientResult.Ready("opaque-import-id-not-a-file")
                    }
                }
            }
            val session = MlsGroupSession(repo, backgroundScope)
            val vm = MlsGroupChatViewModel(session, InMemoryMlsGroupNotices())
            mlsTaking(vm.state)
            val events = mlsTaking(vm.events)
            vm.onAction(ChatAction.Load("a", "g", "g", "Team"))
            runCurrent()

            fun attachment(rowId: String): AttachmentItem =
                vm.state.value.rows.filterIsInstance<MessageItem>().single { it.id == rowId }.attachments.single()

            suspend fun waitUntil(predicate: () -> Boolean) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!predicate() && System.nanoTime() < deadline) {
                    runCurrent()
                    withContext(Dispatchers.Default) { delay(5) }
                }
                runCurrent()
            }

            // 1. First tap on AVAILABLE image downloads it, transitions to READY, and auto-opens the in-app full-screen Viewer.
            assertEquals(AttachmentStatus.AVAILABLE, attachment("l1").status)
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { attachment("l1").status == AttachmentStatus.READY && vm.state.value.viewer != null }
            assertEquals(AttachmentStatus.READY, attachment("l1").status)
            assertEquals(realImage.absolutePath, attachment("l1").localPath)
            assertEquals("l1/0", vm.state.value.viewer?.key)
            assertEquals(realImage.absolutePath, vm.state.value.viewer?.localPath)
            assertTrue("downloading an image must not emit external File open", events.none { it is ChatEvent.File })
            vm.onAction(ChatAction.CloseViewer)
            runCurrent()
            assertNull(vm.state.value.viewer)

            // 2. Tapping the already-downloaded image re-opens the in-app full-screen Viewer; CloseViewer closes it.
            vm.onAction(ChatAction.OpenAttachment("l1/0"))
            waitUntil { vm.state.value.viewer != null }
            assertEquals("l1/0", vm.state.value.viewer?.key)
            assertEquals(realImage.absolutePath, vm.state.value.viewer?.localPath)
            vm.onAction(ChatAction.CloseViewer)
            runCurrent()
            assertNull(vm.state.value.viewer)

            // 3. First tap on AVAILABLE PDF downloads it to disk; second tap emits ChatEvent.File(..., FileUse.OPEN).
            vm.onAction(ChatAction.OpenAttachment("l2/0"))
            waitUntil { attachment("l2").status == AttachmentStatus.READY }
            assertEquals(AttachmentStatus.READY, attachment("l2").status)
            assertTrue(events.none { it is ChatEvent.File })
            vm.onAction(ChatAction.OpenAttachment("l2/0"))
            waitUntil { events.any { it is ChatEvent.File } }
            val openEvent = events.filterIsInstance<ChatEvent.File>().single()
            assertEquals(realPdf.absolutePath, openEvent.path)
            assertEquals("application/pdf", openEvent.mime)
            assertEquals("report.pdf", openEvent.name)
            assertEquals(FileUse.OPEN, openEvent.use)

            // 4. Negative control: an opaque non-existent path MUST NOT be marked READY and must surface an error.
            vm.onAction(ChatAction.OpenAttachment("l3/0"))
            waitUntil { vm.state.value.problem != null }
            assertNotNull(vm.state.value.problem)
            assertEquals(AttachmentStatus.AVAILABLE, attachment("l3").status)
            assertNull(attachment("l3").localPath)

            assertEquals(
                listOf(
                    Triple("p-img", "photo.png", "image/png"),
                    Triple("p-pdf", "report.pdf", "application/pdf"),
                    Triple("p-bad", "ghost.png", "image/png")
                ),
                calls
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun directChatDisplaysMessagesImmediatelyBeforeSlowContactEnrichmentSettles() = runTest(timeout = 5.seconds) {
        val contactsGate = CompletableDeferred<Unit>()
        val history = FakeChatHistory().apply {
            reading = {
                ClientResult.Ready(
                    listOf(
                        MessageSummary("m1", "peer-bot", own = false, deleted = false, text = "Hello from bot", createdAt = 1_700_000_000L)
                    )
                )
            }
            heading = ClientResult.Ready(ConversationHeader("QA-Bot-R4", peer = "root-bot", ai = true))
            capability = ClientResult.Ready(Unit)
        }
        val slowContacts = object : ContactDirectoryRepository by UnavailableContactDirectory {
            override suspend fun contacts(account: String): ClientResult<List<ContactSummary>> {
                contactsGate.await()
                return ClientResult.Ready(listOf(ContactSummary("c1", "principal-bot", "QA-Bot-R4", false, "root-bot", ai = true)))
            }
        }
        val vm = ChatViewModel(
            history = history,
            accounts = FakeChatAccounts(),
            session = FakeChatSession(),
            drafts = FakeChatDrafts(),
            media = UnavailableMediaRepository(),
            stager = NoMediaStager,
            queue = MediaTransfers(UnavailableMediaRepository(), FakeChatSession(), backgroundScope),
            cards = org.ramflux.data.cards.UnavailableCardSessionRepository(),
            store = FakeChatOutbox(),
            contacts = slowContacts
        )
        observe(vm)
        vm.onAction(ChatAction.Load("a", "dm:bot", null, "QA-Bot-R4"))
        runCurrent()

        // Messages MUST already be rendered even while slow contacts/agent enrichment is still blocked!
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.loading)
        assertEquals(1, vm.state.value.rows.size)
        assertTrue(vm.state.value.titleAi)

        contactsGate.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.reactorDirectory.containsKey("root-bot"))
    }
}
