// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.ramflux.data.ChatOutboxCoordinator
import org.ramflux.data.ChatSignal
import org.ramflux.data.ClientFailureKind
import org.ramflux.data.ClientOutcome
import org.ramflux.data.ClientProblem
import org.ramflux.data.ClientResult
import org.ramflux.data.ConversationHeader
import org.ramflux.data.HistoryEraseState
import org.ramflux.data.HistoryEraseStep
import org.ramflux.data.MediaAttachment
import org.ramflux.data.MediaKind
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.MediaTransfers
import org.ramflux.data.MessageDeleteScope
import org.ramflux.data.MessageHistoryRepository
import org.ramflux.data.MessageReceipt
import org.ramflux.data.MessageSummary
import org.ramflux.data.NetworkConnectivity
import org.ramflux.data.SendChangedSignal
import org.ramflux.data.SendDeliveryState
import org.ramflux.data.SendReceipt
import org.ramflux.data.SendRefusals
import org.ramflux.data.StageResult
import org.ramflux.data.StagedMedia
import org.ramflux.data.TimelinePage
import org.ramflux.data.TimelineSummary
import org.ramflux.data.TransferState
import org.ramflux.data.cards.UnavailableCardSessionRepository
import org.ramflux.designsystem.UiText

@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialDmAndMediaMatrixTest {

    @get:Rule
    val main = object : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(UnconfinedTestDispatcher())
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.newVm(
        history: MessageHistoryRepository,
        media: FakeChatMedia = FakeChatMedia(),
        stager: FakeChatStager = FakeChatStager(),
        outbox: FakeChatOutbox = FakeChatOutbox(),
        session: FakeChatSession = FakeChatSession(),
        online: Boolean = true
    ): ChatViewModel {
        val networkFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val connectivity = object : NetworkConnectivity {
            override val networkChanges = networkFlow
            override fun isOnline(): Boolean = online
        }
        val coordinator = ChatOutboxCoordinator(outbox, backgroundScope)
        val transfers = MediaTransfers(media, session, backgroundScope)
        val vm = ChatViewModel(
            history = history,
            accounts = FakeChatAccounts(),
            session = session,
            drafts = FakeChatDrafts(),
            media = media,
            stager = stager,
            queue = transfers,
            cards = UnavailableCardSessionRepository(),
            store = coordinator,
            network = connectivity
        )
        vm.clockMs = { 1_766_000_000_000L }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
        return vm
    }

    private fun bubbleTexts(vm: ChatViewModel): List<String> =
        vm.state.value.rows.filterIsInstance<MessageItem>().filter { !it.service }.mapNotNull { (it.content as? UiText.Data)?.value }

    @Test
    fun matrix1FiveMessageBurstOutOfOrderSealingInterleavedReadsAndZeroFlicker() = runTest(timeout = 10.seconds) {
        val serverRows = mutableListOf<TimelineSummary>()
        var staleReadGate: CompletableDeferred<Unit>? = null
        var sendCounter = 0
        val base = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("Peer"))
            paging = {
                val snapshot = serverRows.toList()
                staleReadGate?.let { gate ->
                    staleReadGate = null
                    gate.await()
                }
                ClientResult.Ready(TimelinePage(snapshot, null))
            }
        }
        val history = object : MessageHistoryRepository by base {
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                base.sends++
                base.sentOperations += operationId
                val idx = ++sendCounter
                return ClientResult.Ready(
                    SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-$idx", reason = "submitting")
                )
            }
        }

        val vm = newVm(history)
        vm.onAction(ChatAction.Load("a", "dm:burst"))
        runCurrent()
        assertTrue(vm.state.value.loaded)

        val payloads = listOf(
            "Plain message 1",
            "## Markdown Title\n- item a\n- `code`",
            "你好 🚀 ？？？",
            "Burst message #4",
            "Burst message #5"
        )
        payloads.forEachIndexed { idx, body ->
            vm.clockMs = { 1_766_000_000_000L + idx * 100L }
            vm.onAction(ChatAction.Draft(body))
            vm.onAction(ChatAction.Send)
            runCurrent()
        }

        assertEquals(5, base.sentOperations.size)
        assertEquals(payloads, bubbleTexts(vm))
        assertTrue(vm.state.value.rows.filterIsInstance<MessageItem>().all { it.delivery == LocalDelivery.SENDING && it.receipt == null })

        val ops = base.sentOperations.toList()

        // Case A: message.read lands wire-2 BEFORE conversation.send.changed for #2.
        serverRows += MessageSummary(
            id = "wire-2",
            sender = "me",
            own = true,
            deleted = false,
            text = payloads[1],
            createdAt = 1_766_000_000L,
            receipts = listOf(MessageReceipt("peer-dev", "sent")),
            hlcMs = 1_766_000_000_100L
        )
        base.signal(ChatSignal(refresh = true, conversationId = "dm:burst"))
        runCurrent()
        assertEquals(5, vm.state.value.rows.filterIsInstance<MessageItem>().size)
        assertEquals(payloads, bubbleTexts(vm))

        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:burst",
                sendChanged = SendChangedSignal(ops[1], "cmi-2", "dm:burst", SendDeliveryState.SUBMITTED, "wire-2")
            )
        )
        runCurrent()
        assertEquals(5, vm.state.value.rows.filterIsInstance<MessageItem>().size)

        // Case B: Start an in-flight stale read (snapshot WITHOUT wire-1), then deliver send.changed(wire-1) while stale read is active.
        val holdStaleRead = CompletableDeferred<Unit>()
        staleReadGate = holdStaleRead
        base.signal(ChatSignal(refresh = true, conversationId = "dm:burst"))
        runCurrent()

        serverRows.add(
            0,
            MessageSummary(
                id = "wire-1",
                sender = "me",
                own = true,
                deleted = false,
                text = payloads[0],
                createdAt = 1_766_000_000L,
                receipts = listOf(MessageReceipt("peer-dev", "delivered")),
                hlcMs = 1_766_000_000_000L
            )
        )
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:burst",
                sendChanged = SendChangedSignal(ops[0], "cmi-1", "dm:burst", SendDeliveryState.SUBMITTED, "wire-1")
            )
        )
        runCurrent()
        assertEquals(5, vm.state.value.rows.filterIsInstance<MessageItem>().size)
        assertEquals(payloads, bubbleTexts(vm))

        holdStaleRead.complete(Unit)
        runCurrent()
        assertEquals(5, vm.state.value.rows.filterIsInstance<MessageItem>().size)
        assertEquals(payloads, bubbleTexts(vm))

        for (idx in listOf(4, 2, 3)) {
            val wireId = "wire-${idx + 1}"
            val insertPos = serverRows.count { row ->
                val num = row.id.removePrefix("wire-").toInt()
                num < idx + 1
            }
            serverRows.add(
                insertPos,
                MessageSummary(
                    id = wireId,
                    sender = "me",
                    own = true,
                    deleted = false,
                    text = payloads[idx],
                    createdAt = 1_766_000_000L,
                    receipts = listOf(MessageReceipt("peer-dev", "delivered")),
                    hlcMs = 1_766_000_000_000L + idx * 100L
                )
            )
            base.signal(
                ChatSignal(
                    refresh = false,
                    conversationId = "dm:burst",
                    sendChanged = SendChangedSignal(ops[idx], "cmi-${idx + 1}", "dm:burst", SendDeliveryState.SUBMITTED, wireId)
                )
            )
            runCurrent()
            assertEquals(5, vm.state.value.rows.filterIsInstance<MessageItem>().size)
            assertEquals(payloads, bubbleTexts(vm))
        }

        val finalMessages = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(listOf("wire-1", "wire-2", "wire-3", "wire-4", "wire-5"), finalMessages.map { it.id })
        assertEquals(
            listOf(Receipt.DELIVERED, Receipt.SENT, Receipt.DELIVERED, Receipt.DELIVERED, Receipt.DELIVERED),
            finalMessages.map { it.receipt }
        )
        assertTrue(finalMessages.all { it.delivery == null })
    }

    @Test
    fun matrix1DuplicateTextBurstFailureNegativeControlAndNetworkingPendingManualRetryInPlace() = runTest(timeout = 10.seconds) {
        val serverRows = mutableListOf<TimelineSummary>()
        var sendCount = 0
        val base = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader(null))
            paging = { ClientResult.Ready(TimelinePage(serverRows.toList(), null)) }
        }
        val history = object : MessageHistoryRepository by base {
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                base.sends++
                base.sentOperations += operationId
                val idx = ++sendCount
                return ClientResult.Ready(
                    SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-$idx", reason = "submitting")
                )
            }
        }
        val outbox = FakeChatOutbox()
        val vm = newVm(history, outbox = outbox)
        vm.onAction(ChatAction.Load("a", "dm:new-conv"))
        runCurrent()

        repeat(2) { idx ->
            vm.clockMs = { 1_766_000_010_000L + idx * 50L }
            vm.onAction(ChatAction.Draft("ok"))
            vm.onAction(ChatAction.Send)
            runCurrent()
        }
        val op1 = base.sentOperations[0]
        val op2 = base.sentOperations[1]

        base.heading = ClientResult.Ready(ConversationHeader("Bob", peer = "bob-root"))
        serverRows += MessageSummary(
            id = "wire-ok-1",
            sender = "me",
            own = true,
            deleted = false,
            text = "ok",
            createdAt = 1_766_000_010L,
            receipts = listOf(MessageReceipt("bob-dev", "sent")),
            hlcMs = 1_766_000_010_000L
        )
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:new-conv",
                sendChanged = SendChangedSignal(op1, "cmi-1", "dm:new-conv", SendDeliveryState.SUBMITTED, "wire-ok-1")
            )
        )
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:new-conv",
                sendChanged = SendChangedSignal(
                    operationId = op2,
                    clientMessageId = "cmi-2",
                    conversationId = "dm:new-conv",
                    deliveryState = SendDeliveryState.FAILED,
                    messageId = null,
                    errorCode = SendRefusals.NETWORKING_PENDING
                )
            )
        )
        runCurrent()

        base.signal(ChatSignal(refresh = true, conversationId = "dm:new-conv"))
        runCurrent()

        assertEquals("Bob", (vm.state.value.title as? UiText.Data)?.value)
        val rowsAfterFail = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(2, rowsAfterFail.size)
        assertEquals("wire-ok-1", rowsAfterFail[0].id)
        assertEquals(Receipt.SENT, rowsAfterFail[0].receipt)
        val failedBubble = rowsAfterFail[1]
        assertEquals(LocalDelivery.FAILED, failedBubble.delivery)
        assertNull("failed async send must NEVER show fake ✓ or ✓✓ receipt", failedBubble.receipt)

        vm.onAction(ChatAction.Retry(failedBubble.id))
        runCurrent()
        assertEquals(3, base.sentOperations.size)
        val op2Retry = base.sentOperations[2]
        assertEquals("NetworkingPending manual retry must reuse same operation_id", op2, op2Retry)
        assertEquals("retry must replace in-place with zero duplicate bubble", 2, vm.state.value.rows.filterIsInstance<MessageItem>().size)

        // If that retry subsequently fails definitively (e.g. expired), the next manual retry mints a fresh operation_id in-place.
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:new-conv",
                sendChanged = SendChangedSignal(
                    operationId = op2Retry,
                    clientMessageId = "cmi-3",
                    conversationId = "dm:new-conv",
                    deliveryState = SendDeliveryState.FAILED,
                    messageId = null,
                    errorCode = "expired"
                )
            )
        )
        runCurrent()
        assertEquals(LocalDelivery.FAILED, vm.state.value.rows.filterIsInstance<MessageItem>()[1].delivery)
        vm.onAction(ChatAction.Retry(failedBubble.id))
        runCurrent()
        assertEquals(4, base.sentOperations.size)
        val op2FreshRetry = base.sentOperations[3]
        assertNotEquals("non-NetworkingPending async failure retry must mint a fresh operation_id", op2Retry, op2FreshRetry)
        assertEquals("retry must replace in-place with zero duplicate bubble", 2, vm.state.value.rows.filterIsInstance<MessageItem>().size)

        serverRows += MessageSummary(
            id = "wire-ok-2",
            sender = "me",
            own = true,
            deleted = false,
            text = "ok",
            createdAt = 1_766_000_011L,
            receipts = listOf(MessageReceipt("bob-dev", "delivered")),
            hlcMs = 1_766_000_011_000L
        )
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:new-conv",
                sendChanged = SendChangedSignal(op2FreshRetry, "cmi-4", "dm:new-conv", SendDeliveryState.SUBMITTED, "wire-ok-2")
            )
        )
        runCurrent()
        val converged = vm.state.value.rows.filterIsInstance<MessageItem>()
        assertEquals(listOf("wire-ok-1", "wire-ok-2"), converged.map { it.id })
        assertEquals(listOf(Receipt.SENT, Receipt.DELIVERED), converged.map { it.receipt })
    }

    @Test
    fun matrix1ActionsGatedOnUnsealedPendingRowsAndSucceedDuringSealingWindowAndPrxErase() = runTest(timeout = 10.seconds) {
        val serverRows = mutableListOf<TimelineSummary>()
        val repliedTo = mutableListOf<Pair<String, String>>()
        val editedIds = mutableListOf<Pair<String, String>>()
        val reactedIds = mutableListOf<Pair<String, String>>()
        var holdReadAfterSeal: CompletableDeferred<Unit>? = null

        val base = FakeChatHistory().apply {
            capability = ClientResult.Ready(Unit)
            heading = ClientResult.Ready(ConversationHeader("Agent Peer", peer = "agent-1", ai = true))
            sendResult = ClientResult.Ready(SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-unsealed"))
            paging = {
                holdReadAfterSeal?.let { gate ->
                    holdReadAfterSeal = null
                    gate.await()
                }
                ClientResult.Ready(TimelinePage(serverRows.toList(), null))
            }
        }
        val history = object : MessageHistoryRepository by base {
            override suspend fun reply(
                account: String,
                conversation: String,
                message: String,
                text: String,
                operationId: String
            ): ClientResult<Unit> {
                repliedTo += message to text
                return ClientResult.Ready(Unit)
            }

            override suspend fun edit(
                account: String,
                conversation: String,
                message: String,
                text: String,
                expectedRevision: Long,
                operationId: String
            ): ClientResult<Unit> {
                editedIds += message to text
                return ClientResult.Ready(Unit)
            }

            override suspend fun react(
                account: String,
                conversation: String,
                message: String,
                token: String,
                remove: Boolean,
                operationId: String
            ): ClientResult<Unit> {
                reactedIds += message to token
                return ClientResult.Ready(Unit)
            }
        }

        val vm = newVm(history)
        vm.onAction(ChatAction.Load("a", "dm:actions"))
        runCurrent()

        vm.onAction(ChatAction.Draft("pending bubble"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        val unsealed = vm.state.value.rows.filterIsInstance<MessageItem>().single()
        assertTrue(unsealed.id.startsWith("local:"))
        assertEquals(LocalDelivery.SENDING, unsealed.delivery)

        vm.onAction(ChatAction.Select(unsealed.id))
        vm.onAction(ChatAction.Reply)
        assertEquals(ComposerMode.SEND, vm.state.value.composer)
        assertNull(vm.state.value.actionTarget)

        vm.onAction(ChatAction.Select(unsealed.id))
        vm.onAction(ChatAction.Edit)
        assertEquals(ComposerMode.SEND, vm.state.value.composer)

        vm.onAction(ChatAction.Select(unsealed.id))
        vm.onAction(ChatAction.React("👍"))
        runCurrent()
        assertTrue(reactedIds.isEmpty())

        vm.onAction(ChatAction.Select(unsealed.id))
        vm.onAction(ChatAction.DeleteForEveryone)
        assertNull(vm.state.value.confirmDelete)

        vm.onAction(ChatAction.Select(unsealed.id))
        val sealReadGate = CompletableDeferred<Unit>()
        holdReadAfterSeal = sealReadGate
        serverRows += MessageSummary(
            id = "wire-sealed-1",
            sender = "me",
            own = true,
            deleted = false,
            text = "pending bubble",
            createdAt = 1_766_000_000L,
            revision = 0L
        )
        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:actions",
                sendChanged = SendChangedSignal(
                    base.sentOperations.single(),
                    "cmi-unsealed",
                    "dm:actions",
                    SendDeliveryState.SUBMITTED,
                    "wire-sealed-1"
                )
            )
        )
        runCurrent()

        assertEquals("wire-sealed-1", vm.state.value.selectedId)
        assertEquals("wire-sealed-1", vm.state.value.rows.filterIsInstance<MessageItem>().single().id)

        vm.onAction(ChatAction.React("👍"))
        sealReadGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("wire-sealed-1" to "👍"), reactedIds)

        vm.onAction(ChatAction.Select("wire-sealed-1"))
        vm.onAction(ChatAction.Reply)
        vm.onAction(ChatAction.Draft("reply body"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(listOf("wire-sealed-1" to "reply body"), repliedTo)

        vm.onAction(ChatAction.Select("wire-sealed-1"))
        vm.onAction(ChatAction.Edit)
        vm.onAction(ChatAction.Draft("edited body"))
        vm.onAction(ChatAction.Send)
        runCurrent()
        assertEquals(listOf("wire-sealed-1" to "edited body"), editedIds)

        vm.onAction(ChatAction.Select("wire-sealed-1"))
        vm.onAction(ChatAction.DeleteForEveryone)
        assertNotNull(vm.state.value.confirmDelete)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertEquals(listOf("wire-sealed-1" to MessageDeleteScope.EVERYONE), base.deleted)

        base.signal(
            ChatSignal(
                refresh = false,
                conversationId = "dm:actions",
                erase = HistoryEraseStep("dm:actions", "agent-1", 1, HistoryEraseState.FAILED_FINAL)
            )
        )
        runCurrent()
        assertTrue(vm.state.value.erase?.failed == true)
        assertTrue(vm.state.value.erase?.retry == true)
        vm.onAction(ChatAction.RetryErase)
        runCurrent()
        assertEquals(2, base.deleted.count { it == ("wire-sealed-1" to MessageDeleteScope.EVERYONE) })

        serverRows += MessageSummary(
            "wire-peer-1",
            "agent-1",
            own = false,
            deleted = false,
            text = "Peer hello",
            createdAt = 1_766_000_005L
        )
        base.signal(ChatSignal(refresh = true, conversationId = "dm:actions"))
        runCurrent()
        vm.onAction(ChatAction.Select("wire-peer-1"))
        vm.onAction(ChatAction.DeleteForMe)
        vm.onAction(ChatAction.ConfirmDelete)
        runCurrent()
        assertTrue(base.deleted.contains("wire-peer-1" to MessageDeleteScope.LOCAL))
    }

    @Test
    fun matrix2AttachmentsPngMp4StreamingPdfHandoverCaptionCancelRetryTabSwitchAndPersistentCache() {
        runTest(timeout = 10.seconds) {
            val tempDir = Files.createTempDirectory("rf-adv-media").toFile()
            try {
                val pngFile = File(tempDir, "diagram.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                val mp4File = File(tempDir, "clip.mp4").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
                val pdfFile = File(tempDir, "spec.pdf").apply { writeBytes(byteArrayOf(9, 10, 11)) }

                val serverRows = mutableListOf<TimelineSummary>()
                val history = FakeChatHistory().apply {
                    capability = ClientResult.Ready(Unit)
                    heading = ClientResult.Ready(ConversationHeader("Media Peer"))
                    paging = { ClientResult.Ready(TimelinePage(serverRows.toList(), null)) }
                }

                val media = FakeChatMedia()
                val stager = FakeChatStager().apply {
                    visualResult = { uri ->
                        if (uri.endsWith(".mp4")) {
                            StageResult.Staged(
                                StagedMedia(
                                    mp4File,
                                    "clip.mp4",
                                    "video/mp4",
                                    width = 1280,
                                    height = 720,
                                    durationMs = 4_000L,
                                    thumbnail = MediaThumbnail("image/jpeg", 32, 18, byteArrayOf(1, 2))
                                )
                            )
                        } else {
                            StageResult.Staged(StagedMedia(pngFile, "diagram.png", "image/png", width = 800, height = 600))
                        }
                    }
                    fileResult = { StagedMedia(pdfFile, "spec.pdf", "application/pdf") }
                }
                val outbox = FakeChatOutbox()
                val vm = newVm(history, media = media, stager = stager, outbox = outbox)
                val emittedEvents = mutableListOf<ChatEvent>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.events.collect { emittedEvents += it } }

                vm.onAction(ChatAction.Load("a", "dm:media"))
                runCurrent()

                // 1. Mid-upload cancel before commit + Send again (zero duplicate bubble).
                val prepareHold = CompletableDeferred<Unit>()
                media.prepareGate = prepareHold
                vm.onAction(ChatAction.Picked(listOf("content://test/diagram.png"), PickSource.PHOTO))
                runCurrent()
                vm.onAction(ChatAction.PreviewCaption("Architecture PNG"))
                vm.onAction(ChatAction.PreviewSend)
                runCurrent()
                val uploadingRow = vm.state.value.rows.filterIsInstance<MessageItem>().single()
                assertEquals(1, uploadingRow.attachments.size)
                assertEquals("Architecture PNG", (uploadingRow.content as? UiText.Data)?.value)

                vm.onAction(ChatAction.CancelTransfer("${uploadingRow.id}/0"))
                runCurrent()
                val cancelledRow = vm.state.value.rows.filterIsInstance<MessageItem>().single()
                assertEquals(LocalRow.CANCELLED, cancelledRow.local)
                assertEquals(AttachmentStatus.CANCELLED, cancelledRow.attachments.single().status)

                media.prepareGate = null
                media.sendResult = ClientResult.Ready(SendReceipt(messageId = null, pending = true, clientMessageId = "cmi-png"))
                if (!pngFile.exists()) pngFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                vm.onAction(ChatAction.Retry(cancelledRow.id))
                runCurrent()
                assertEquals(2, media.operations.size)
                assertNotEquals(media.operations[0], media.operations[1])
                assertEquals(1, vm.state.value.rows.filterIsInstance<MessageItem>().size)

                // Early message.read arrives with attachment + caption BEFORE send.changed -> zero duplicate bubble.
                serverRows += MessageSummary(
                    id = "wire-png-1",
                    sender = "me",
                    own = true,
                    deleted = false,
                    text = "Architecture PNG",
                    createdAt = 1_766_000_000L,
                    attachments = listOf(
                        MediaAttachment("wire-png-1", 0, MediaKind.IMAGE, "image/png", "diagram.png", 4L, null, null, "dm:media", 800, 600)
                    )
                )
                media.held["wire-png-1/0"] = pngFile
                history.signal(ChatSignal(refresh = true, conversationId = "dm:media"))
                runCurrent()
                assertEquals(listOf("wire-png-1"), vm.state.value.rows.filterIsInstance<MessageItem>().map { it.id })

                // 2. Failed upload retry (definite refusal -> retry in-place -> zero duplicate/orphan row).
                val pdfSendCopy = File(tempDir, "spec-send.pdf").apply { writeBytes(byteArrayOf(9, 10, 11)) }
                stager.fileResult = { StagedMedia(pdfSendCopy, "spec.pdf", "application/pdf") }
                media.sendResult = ClientResult.Failed(
                    ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = "rate_limited")
                )
                vm.onAction(ChatAction.Picked(listOf("content://test/spec.pdf"), PickSource.FILE))
                runCurrent()
                vm.onAction(ChatAction.PreviewSend)
                runCurrent()
                val failedMediaRow = vm.state.value.rows.filterIsInstance<MessageItem>().last()
                assertEquals(LocalDelivery.FAILED, failedMediaRow.delivery)
                assertEquals(2, vm.state.value.rows.filterIsInstance<MessageItem>().size)

                media.sendResult = ClientResult.Ready(SendReceipt("wire-pdf-1", pending = false))
                serverRows += MessageSummary(
                    id = "wire-pdf-1",
                    sender = "me",
                    own = true,
                    deleted = false,
                    text = "",
                    createdAt = 1_766_000_005L,
                    attachments = listOf(
                        MediaAttachment("wire-pdf-1", 0, MediaKind.FILE, "application/pdf", "spec.pdf", 3L, null, null, "dm:media")
                    )
                )
                media.held["wire-pdf-1/0"] = pdfFile
                vm.onAction(ChatAction.Retry(failedMediaRow.id))
                runCurrent()
                assertEquals(listOf("wire-png-1", "wire-pdf-1"), vm.state.value.rows.filterIsInstance<MessageItem>().map { it.id })

                vm.onAction(ChatAction.OpenAttachment("wire-pdf-1/0"))
                runCurrent()
                assertNull(vm.state.value.viewer)
                val fileEvent = emittedEvents.filterIsInstance<ChatEvent.File>().single()
                assertEquals("application/pdf", fileEvent.mime)
                assertEquals(FileUse.OPEN, fileEvent.use)

                // 3. MP4 video with inline thumbnail: streaming playback during download, tab switch, and cache on restart.
                val thumb = MediaThumbnail("image/jpeg", 32, 18, byteArrayOf(7, 8, 9))
                serverRows += MessageSummary(
                    id = "wire-mp4-1",
                    sender = "peer",
                    own = false,
                    deleted = false,
                    text = "Demo clip",
                    createdAt = 1_766_000_010L,
                    attachments = listOf(
                        MediaAttachment(
                            "wire-mp4-1",
                            0,
                            MediaKind.VIDEO,
                            "video/mp4",
                            "clip.mp4",
                            4L,
                            thumb,
                            null,
                            "dm:media",
                            1280,
                            720,
                            durationMs = 4_000L
                        )
                    )
                )
                val mp4Downloaded = CompletableDeferred<Unit>()
                val mp4DownloadHold = CompletableDeferred<Unit>()
                media.downloadGate = mp4DownloadHold
                media.downloadProgress = TransferState.Playable(0.45f)
                media.downloadResult = {
                    media.held["wire-mp4-1/0"] = mp4File
                    mp4Downloaded.complete(Unit)
                    TransferState.Ready(mp4File)
                }
                history.signal(ChatSignal(refresh = true, conversationId = "dm:media"))
                runCurrent()

                vm.onAction(ChatAction.OpenAttachment("wire-mp4-1/0"))
                runCurrent()
                vm.onAction(ChatAction.OpenAttachment("wire-mp4-1/0"))
                runCurrent()
                assertEquals("wire-mp4-1/0", vm.state.value.viewer?.key)
                assertNotNull(vm.state.value.viewerStream)

                vm.onAction(ChatAction.Load("a", "dm:other"))
                runCurrent()
                mp4DownloadHold.complete(Unit)
                mp4Downloaded.await()
                advanceUntilIdle()

                // Simulate fresh ViewModel restart: persistent media cache marks PNG, PDF, and MP4 READY without re-downloading.
                val downloadsBeforeRestart = media.downloads.size
                val restartedMedia = FakeChatMedia().apply { held.putAll(media.held) }
                val restartedVm = newVm(history, media = restartedMedia, stager = stager, outbox = outbox)
                runCurrent()
                restartedVm.onAction(ChatAction.Load("a", "dm:media"))
                runCurrent()
                assertEquals(0, restartedMedia.downloads.size)
                assertEquals(downloadsBeforeRestart, media.downloads.size)
                val restartedAttachments = restartedVm.state.value.rows
                    .filterIsInstance<MessageItem>()
                    .flatMap { it.attachments }
                assertEquals(3, restartedAttachments.size)
                assertTrue(restartedAttachments.all { it.status == AttachmentStatus.READY && it.localPath != null })
                assertNotNull(restartedAttachments.last().thumbnail)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}
