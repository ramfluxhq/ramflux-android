// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class MessageHistoryDataTest {
    @Test fun mixedNativeReplyReversesNewestFirstAndReadsTheGenerationOneModel() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply { completionBody = page(tombstone(12_000), call(11_000), message("one", 10_000, """"text":"approved"""")) }
        val client = open(abi, "/test/mixed")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            val rows = (repo.read("a", "c") as ClientResult.Ready).value
            assertEquals(listOf("one", "call", "deleted"), rows.map { it.id })
            assertTrue(rows[1] is CallSummary)
            assertEquals(12L, rows[2].createdAt)
            assertNull((rows[2] as MessageSummary).text)
            val request = abi.submitted.single()
            assertEquals("message.read", request["method"]?.jsonPrimitive?.content)
            assertEquals("a", request["account_id"]?.jsonPrimitive?.content)
            val body = request["body"]?.jsonObject
            assertEquals("c", body?.get("conversation_id")?.jsonPrimitive?.content)
            assertEquals(true, body?.get("read_model")?.jsonPrimitive?.boolean)
            assertEquals(100, body?.get("limit")?.jsonPrimitive?.int)
            abi.completionBody = Json.parseToJsonElement(
                """{"conversations":[{"id":"c","title":"Actual title","unread_count":0,""" +
                    """"is_unread":false,"archived":false,"hidden":false}],"next_cursor":null}""",
            ).jsonObject
            assertEquals("Actual title", (repo.header("a", "c") as ClientResult.Ready).value.title)
            assertTrue(repo.read("a", "other") is ClientResult.Failed)
        } finally { client.close() }
    }

    @Test fun sendEditReactAndDeleteUseConversationMethodsAndRetainUncertainSends() = runTest(timeout = 5.seconds) {
        var partial = false
        val abi = FakeAbi().apply {
            completionBody = page(message("m", 10, """"text":"approved","is_own":true,"revision":4"""))
            onSubmitted = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content
                val operation = frame["operation_id"]?.jsonPrimitive?.content
                completionBody = when {
                    method == "conversation.delete" -> delivery("local")
                    method == "conversation.send" && operation == "op-fail" -> delivery("failed")
                    method == "conversation.send" && partial -> partialDelivery()
                    else -> delivery("submitted")
                }
            }
        }
        val client = open(abi, "/test/send")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            assertTrue(repo.sendAvailability() is ClientResult.Ready)
            val sent = repo.send("a", "c", "hello", "op-1") as ClientResult.Ready
            assertEquals("m", sent.value.messageId)
            val send = abi.submitted.last()
            assertEquals("conversation.send", send["method"]?.jsonPrimitive?.content)
            assertEquals("op-1", send["operation_id"]?.jsonPrimitive?.content)
            assertEquals("hello", send["body"]?.jsonObject?.get("text")?.jsonPrimitive?.content)
            val before = sends(abi)
            val again = repo.send("a", "c", "hello", "op-2") as ClientResult.Ready
            assertEquals(before + 1, sends(abi))
            assertEquals("op-2", abi.submitted.last()["operation_id"]?.jsonPrimitive?.content)
            assertEquals("m", again.value.messageId)
            val cached = repo.send("a", "c", "hello", "op-1") as ClientResult.Ready
            assertEquals(before + 1, sends(abi))
            assertEquals(sent.value.messageId, cached.value.messageId)
            val mismatched = repo.send("a", "c", "other", "op-1") as ClientResult.Failed
            assertEquals(1, mismatched.problem.code)
            assertEquals(before + 1, sends(abi))
            assertTrue(repo.send("a", "c", "next", "op-3") is ClientResult.Ready)
            assertEquals(before + 2, sends(abi))
            val edited = repo.edit("a", "c", "m", "next-text", 4, "edit-1")
            assertTrue(edited is ClientResult.Ready)
            val edit = abi.submitted.last()
            assertEquals("conversation.edit", edit["method"]?.jsonPrimitive?.content)
            assertEquals(4, edit["body"]?.jsonObject?.get("expected_revision")?.jsonPrimitive?.int)
            assertTrue(repo.react("a", "c", "m", ChatReaction.ACK, false, "react-1") is ClientResult.Ready)
            val react = abi.submitted.last()["body"]?.jsonObject
            assertEquals(ChatReaction.ACK, react?.get("token")?.jsonPrimitive?.content)
            assertNull(react?.get("remove"))
            assertTrue(repo.delete("a", "c", "m", MessageDeleteScope.EVERYONE, "delete-1") is ClientResult.Ready)
            assertEquals("everyone", abi.submitted.last()["body"]?.jsonObject?.get("scope")?.jsonPrimitive?.content)
            val repliesBefore = replies(abi)
            assertTrue(repo.reply("a", "c", "m", "same", "reply-1") is ClientResult.Ready)
            assertTrue(repo.reply("a", "c", "m", "same", "reply-2") is ClientResult.Ready)
            assertEquals(repliesBefore + 2, replies(abi))
            assertTrue(repo.reply("a", "c", "m", "same", "reply-1") is ClientResult.Ready)
            assertEquals(repliesBefore + 2, replies(abi))
            assertEquals("reply-2", abi.submitted.last {
                it["method"]?.jsonPrimitive?.content == "conversation.reply"
            }["operation_id"]?.jsonPrimitive?.content)
            val failed = repo.send("a", "c", "nope", "op-fail") as ClientResult.Failed
            assertEquals(ClientOutcome.NONE, failed.problem.outcome)
            val failedSends = sends(abi)
            assertTrue(repo.send("a", "c", "nope", "op-fail") is ClientResult.Failed)
            assertEquals(failedSends, sends(abi))
            partial = true
            val unknown = repo.send("a", "c", "split", "op-4") as ClientResult.Failed
            assertEquals(ClientOutcome.UNKNOWN, unknown.problem.outcome)
            val retried = sends(abi)
            val retry = repo.send("a", "c", "split", "op-4") as ClientResult.Failed
            assertEquals(ClientOutcome.UNKNOWN, retry.problem.outcome)
            assertEquals(retried + 1, sends(abi))
            assertEquals("op-4", abi.submitted.last()["operation_id"]?.jsonPrimitive?.content)
            assertTrue(repo.send("a", "c", "split", "op-5") is ClientResult.Failed)
            assertEquals(retried + 2, sends(abi))
            assertEquals("op-5", abi.submitted.last()["operation_id"]?.jsonPrimitive?.content)
        } finally { client.close() }
    }

    @Test fun unknownKindDoesNotFailTheThreadAndTypingReachesFocusAndSubmit() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            completionBody = page(
                """{"id":"future","conversation_id":"c","kind":"future-kind","hlc_ms":11,"text":"hidden-kind"}""",
                message("one", 10, """"text":"approved""""),
            )
            onSubmitted = { frame ->
                if (frame["method"]?.jsonPrimitive?.content != "message.read") completionBody = buildJsonObject { }
            }
        }
        val client = open(abi, "/test/typing")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            val rows = (repo.read("a", "c") as ClientResult.Ready).value
            assertEquals("approved", (rows[0] as MessageSummary).text)
            assertTrue((rows[1] as MessageSummary).placeholder)
            assertNull((rows[1] as MessageSummary).text)
            assertTrue(repo.setTyping("a", "c", true) is ClientResult.Ready)
            val methods = abi.submitted.map { it["method"]?.jsonPrimitive?.content }
            assertEquals(listOf("message.read", "message.focus", "message.submit"), methods)
            val submit = abi.submitted.last()["body"]?.jsonObject
            val typing = submit?.get("send")?.jsonObject?.get("content")?.jsonObject?.get("typing")?.jsonObject
            assertEquals(true, typing?.get("active")?.jsonPrimitive?.boolean)
            assertTrue(repo.setTyping("a", "c", false) is ClientResult.Ready)
            assertEquals("message.submit", abi.submitted[abi.submitted.lastIndex - 1]["method"]?.jsonPrimitive?.content)
            assertEquals(JsonNull, abi.submitted.last()["body"]?.jsonObject?.get("conversation_id"))
        } finally { client.close() }
    }

    @Test fun typingStopStillBlursFocusWhenSubmitFails() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content
                completionCode = if (method == "message.submit") 16 else 0
                completionBody = buildJsonObject { }
            }
        }
        val client = open(abi, "/test/typing-blur")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            assertTrue(repo.setTyping("a", "c", false) is ClientResult.Failed)
            assertEquals(listOf("message.submit", "message.focus"), abi.submitted.map { it["method"]?.jsonPrimitive?.content })
            assertEquals(JsonNull, abi.submitted.last()["body"]?.jsonObject?.get("conversation_id"))
        } finally { client.close() }
    }

    @Test fun malformedReadDoesNotReturnInventedEmptyHistory() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi()
        val client = open(abi, "/test/history-invalid")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            assertTrue(repo.read("a", "c") is ClientResult.Failed)
            val count = abi.submitted.size
            assertTrue(repo.send("", "c", "hello", "op") is ClientResult.Failed)
            assertEquals(count, abi.submitted.size)
        } finally { client.close() }
    }

    @Test fun asyncPendingSendAndStatusAreDualCompatibleAndSubscribed() = runTest(timeout = 5.seconds) {
        assertTrue(DefaultMessageHistoryRepository.subscriptionTopics().contains(SendChanged.TOPIC))
        var sendAttempts = 0
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "conversation.send" -> {
                        sendAttempts++
                        if (sendAttempts == 1) {
                            Json.parseToJsonElement(
                                """{"client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a","deliveries":[],""" +
                                    """"delivery_state":"pending","message_id":null,"reason":"submitting"}""",
                            ).jsonObject
                        } else {
                            Json.parseToJsonElement(
                                """{"client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a","deliveries":[],""" +
                                    """"delivery_state":"submitted","message_id":"n7TX9YtG"}""",
                            ).jsonObject
                        }
                    }
                    "conversation.send.status" -> {
                        val op = frame["body"]?.jsonObject?.get("operation_id")?.jsonPrimitive?.content
                        if (op == "op-failed") {
                            Json.parseToJsonElement(
                                """{"phase":"failed","delivered":false,"effects":"none","message_id":null,"cancelled":false,"attachments":[]}""",
                            ).jsonObject
                        } else {
                            Json.parseToJsonElement(
                                """{"phase":"completed","delivered":true,"effects":"submitted","message_id":"n7TX9YtG","cancelled":false,"attachments":[]}""",
                            ).jsonObject
                        }
                    }
                    else -> buildJsonObject {}
                }
            }
        }
        val client = open(abi, "/test/async-send")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            val pending = repo.send("a", "dm:OXhDd7a", "hello", "lat-a48e") as ClientResult.Ready
            assertTrue(pending.value.pending)
            assertNull(pending.value.messageId)
            assertEquals("VT3bvEhz", pending.value.clientMessageId)
            assertEquals("submitting", pending.value.reason)

            // Retrying the same operation_id after a pending receipt is allowed (not stuck on stale pending cache).
            val settled = repo.send("a", "dm:OXhDd7a", "hello", "lat-a48e") as ClientResult.Ready
            assertFalse(settled.value.pending)
            assertEquals("n7TX9YtG", settled.value.messageId)
            assertEquals(2, sendAttempts)

            val done = (repo.sendStatus("a", "lat-a48e") as ClientResult.Ready).value
            assertEquals("completed", done.phase)
            assertEquals(true, done.delivered)
            assertEquals("n7TX9YtG", done.messageId)

            val failed = (repo.sendStatus("a", "op-failed") as ClientResult.Ready).value
            assertEquals("failed", failed.phase)
            assertEquals(false, failed.delivered)
            assertNull(failed.messageId)
        } finally { client.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repositoryUpdatesEmitsSendChangedAndResolvesEventBeforePendingReply() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                if (frame["method"]?.jsonPrimitive?.content == "conversation.send") {
                    completionBody = Json.parseToJsonElement(
                        """{"client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a","deliveries":[],""" +
                            """"delivery_state":"pending","message_id":null,"reason":"submitting"}""",
                    ).jsonObject
                }
            }
        }
        val subscribed = CompletableDeferred<Long>()
        abi.onSubscription = { core, _ -> subscribed.complete(core) }
        val client = open(abi, "/test/async-event-race")
        val sendEntered = CompletableDeferred<Unit>()
        val sendRelease = CompletableDeferred<Unit>()
        val inner = SdkRepositoryTransport { client }
        val transport = object : RepositoryTransport by inner {
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                val res = inner.executeSecret(request)
                if (request.method == "conversation.send") {
                    sendEntered.complete(Unit)
                    sendRelease.await()
                }
                return res
            }
        }
        try {
            val repo = DefaultMessageHistoryRepository(transport)
            val received = mutableListOf<ChatSignal>()
            val eventObserved = CompletableDeferred<Unit>()
            val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
                repo.updates("a").collect {
                    if (it is ClientResult.Ready && it.value.sendChanged != null) {
                        received += it.value
                        eventObserved.complete(Unit)
                    }
                }
            }
            try {
                val core = subscribed.await()
                val sending = async(UnconfinedTestDispatcher(testScheduler)) {
                    repo.send("a", "dm:OXhDd7a", "hello", "lat-a48e")
                }
                sendEntered.await()
                val generation = client.subscriptionGeneration.value
                val eventRaw = (
                    """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f1","kind":"event","request_id":"",""" +
                        """"account_id":"a","method":"conversation.send.changed","sdk_api":"stream","seq":55,"at":1796825096,""" +
                        """"subscription_generation":"$generation",""" +
                        """"body":{"operation_id":"lat-a48e","client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a",""" +
                        """"delivery_state":"submitted","message_id":"n7TX9YtG",""" +
                        """"deliveries":[{"target":"device-_","state":"submitted","message_id":"n7TX9YtG"},""" +
                        """{"target":"tvNmi-8A","state":"submitted","message_id":"n7TX9YtG"}]}}"""
                    ).toByteArray()
                abi.enqueue(core, eventRaw)
                eventObserved.await()
                sendRelease.complete(Unit)
                val result = sending.await() as ClientResult.Ready
                assertFalse("event arriving before pending response resolves directly", result.value.pending)
                assertEquals("n7TX9YtG", result.value.messageId)
                val signal = received.single()
                assertFalse(signal.refresh)
                assertEquals(SendDeliveryState.SUBMITTED, signal.sendChanged?.deliveryState)
                assertEquals("lat-a48e", signal.sendChanged?.operationId)
                assertEquals("n7TX9YtG", signal.sendChanged?.messageId)
            } finally {
                collector.cancel()
            }
        } finally {
            client.close()
        }
    }

    @Test fun transientSuspendedOrTransportFailureDoesNotPoisonOperationRetry() = runTest(timeout = 5.seconds) {
        var attempts = 0
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                if (frame["method"]?.jsonPrimitive?.content == "conversation.send") {
                    completionBody = delivery("submitted")
                }
            }
        }
        val flaky = object : NativeCore by abi {
            override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                if (frame["method"]?.jsonPrimitive?.content == "conversation.send") {
                    attempts++
                    if (attempts == 1) return NativeReply(SdkStatus.SUSPENDED.code, byteArrayOf())
                    if (attempts == 2) return NativeReply(SdkStatus.TRANSPORT_UNAVAILABLE.code, byteArrayOf())
                }
                return abi.submit(core, request, ownership)
            }
        }
        val client = open(flaky, "/test/transient-retry")
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            val first = repo.send("a", "c", "hello", "op-wake") as ClientResult.Failed
            assertEquals(SdkStatus.SUSPENDED.code, first.problem.code)
            assertEquals(ClientOutcome.NONE, first.problem.outcome)

            val second = repo.send("a", "c", "hello", "op-wake") as ClientResult.Failed
            assertEquals(SdkStatus.TRANSPORT_UNAVAILABLE.code, second.problem.code)
            assertEquals(ClientOutcome.NONE, second.problem.outcome)

            // After reconnect, retrying the same operation_id must reach the SDK and deliver.
            val third = repo.send("a", "c", "hello", "op-wake") as ClientResult.Ready
            assertFalse(third.value.pending)
            assertEquals("m", third.value.messageId)
            assertEquals(3, attempts)
        } finally { client.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun markReadSchedulesBackgroundRetryAcrossTransientBackpressureWithoutRetryingRefusals() = runTest {
        val readIds = mutableListOf<String>()
        var failMode: String? = "account_command_backpressure"
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content
                completionBody = if (method == "device.list") {
                    Json.parseToJsonElement(
                        """{"devices":[{"device_id":"d1","is_local":true,"device_epoch":1}]}"""
                    ).jsonObject
                } else {
                    Json.parseToJsonElement("""{"scope":"local_projection"}""").jsonObject
                }
            }
        }
        val client = (
            CoreClient.open(abi, "/test/mark-read-bg-retry", "a".repeat(64), StandardTestDispatcher(testScheduler))
                as CoreResult.Success
            ).value
        val inner = SdkRepositoryTransport { client }
        val transport = object : RepositoryTransport by inner {
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                val res = inner.executeSecret(request)
                if (request.method == "message.receipt.read") {
                    val id = abi.submitted.last()["body"]?.jsonObject?.get("message_id")?.jsonPrimitive?.content.orEmpty()
                    readIds += id
                    when (failMode) {
                        "account_command_backpressure" -> {
                            (res as? CoreResult.Success)?.value?.close()
                            return CoreResult.Failure(
                                CoreError.Native(
                                    15,
                                    Effect.NONE,
                                    "account_command_backpressure",
                                    "account_command_backpressure"
                                )
                            )
                        }
                        "authorization_rejected" -> {
                            (res as? CoreResult.Success)?.value?.close()
                            return CoreResult.Failure(
                                CoreError.PermissionDenied(
                                    Effect.NONE,
                                    "authorization_rejected",
                                    "authorization_rejected"
                                )
                            )
                        }
                        null -> Unit
                    }
                }
                return res
            }
        }
        try {
            val repo = DefaultMessageHistoryRepository(transport, backgroundScope)

            // Positive control: transient backpressure coalesces newer target "task-row-3" and succeeds in background!
            assertTrue(repo.markRead("a", "dm:bot", "task-row-1") is ClientResult.Failed)
            assertTrue(repo.markRead("a", "dm:bot", "task-row-3") is ClientResult.Failed)
            assertEquals(listOf("task-row-1", "task-row-3"), readIds)
            failMode = null
            testScheduler.advanceTimeBy(1_000L)
            testScheduler.runCurrent()
            assertEquals(listOf("task-row-1", "task-row-3", "task-row-3"), readIds)

            // Negative control 1: deterministic `authorization_rejected` refusal MUST NOT schedule background retries!
            readIds.clear()
            failMode = "authorization_rejected"
            assertTrue(repo.markRead("a", "dm:bot", "stale-row") is ClientResult.Failed)
            failMode = null
            testScheduler.advanceTimeBy(5_000L)
            testScheduler.runCurrent()
            assertEquals(listOf("stale-row"), readIds)

            // Negative control 2: `clearPendingReads(account)` on lock/sign-out immediately cancels queued background retries!
            readIds.clear()
            failMode = "account_command_backpressure"
            assertTrue(repo.markRead("a", "dm:bot", "task-row-9") is ClientResult.Failed)
            repo.clearPendingReads("a")
            failMode = null
            testScheduler.advanceTimeBy(5_000L)
            testScheduler.runCurrent()
            assertEquals(listOf("task-row-9"), readIds)
        } finally {
            client.close()
        }
    }

    @Test fun markReadUpdatesCachedHeaderInPlaceAndDirectorySeedingAvoidsDirectoryRescans() = runTest(timeout = 5.seconds) {
        var directoryCalls = 0
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val method = frame["method"]?.jsonPrimitive?.content
                completionCode = 0
                completionBody = when (method) {
                    "conversation.directory" -> {
                        directoryCalls++
                        Json.parseToJsonElement(
                            """{"conversations":[{"id":"dm:bot","kind":"direct","title":"QA-Bot-R4","peer":"root-bot","unread_count":4,"is_unread":true,"archived":false,"hidden":false,"muted":false}],"next_cursor":null}"""
                        ).jsonObject
                    }
                    "device.list" -> Json.parseToJsonElement(
                        """{"devices":[{"device_id":"dev-local","is_local":true,"device_epoch":1}]}"""
                    ).jsonObject
                    "message.receipt.read" -> buildJsonObject {}
                    "contact.list" -> Json.parseToJsonElement("""{"contacts":[]}""").jsonObject
                    "group.list" -> Json.parseToJsonElement("""{"groups":[]}""").jsonObject
                    else -> buildJsonObject {}
                }
            }
        }
        val client = open(abi, "/test/header-cache-seed")
        try {
            val transport = SdkRepositoryTransport { client }
            val history = DefaultMessageHistoryRepository(transport)
            val directory = DefaultConversationDirectoryRepository(transport).also {
                it.onHeadersSeeded = history::seedHeaders
            }

            // 1. Conversation directory page seeds history's headerCache -> header() makes 0 extra directory calls!
            assertTrue(directory.page("a", null) is ClientResult.Ready)
            assertEquals(1, directoryCalls)
            val seeded = (history.header("a", "dm:bot") as ClientResult.Ready).value
            assertEquals("QA-Bot-R4", seeded.title)
            assertEquals(4L, seeded.unread)
            assertEquals(1, directoryCalls)

            // 2. markRead updates cached unread = 0L in place WITHOUT evicting headerCache or rescanning directory!
            assertTrue(history.markRead("a", "dm:bot", "msg-1") is ClientResult.Ready)
            val afterRead = (history.header("a", "dm:bot") as ClientResult.Ready).value
            assertEquals(0L, afterRead.unread)
            assertEquals("QA-Bot-R4", afterRead.title)
            assertEquals("markRead must not cause a fresh conversation.directory scan", 1, directoryCalls)

            // 3. Negative control 1: explicit refreshHeader() bypasses cache and DOES call conversation.directory.
            assertTrue(history.refreshHeader("a", "dm:bot") is ClientResult.Ready)
            assertEquals(2, directoryCalls)

            // 4. Negative control 2: appLocked clears cached headers so locked data never leaks.
            history.appLocked("a")
            assertNull(history.cachedHeader("a", "dm:bot"))
        } finally {
            client.close()
        }
    }

    private suspend fun open(abi: NativeCore, root: String) =
        (CoreClient.open(abi, root, "a".repeat(64)) as CoreResult.Success).value

    private fun sends(abi: FakeAbi) = abi.submitted.count { it["method"]?.jsonPrimitive?.content == "conversation.send" }

    private fun replies(abi: FakeAbi) = abi.submitted.count { it["method"]?.jsonPrimitive?.content == "conversation.reply" }

    private fun page(vararg rows: String) = Json.parseToJsonElement(
        """{"schema":"ramflux.message.read_model.v1","conversation_id":"c","messages":[${rows.joinToString(",")}]}""",
    ).jsonObject

    private fun message(id: String, hlc: Long, extra: String) =
        """{"id":"$id","conversation_id":"c","kind":"message","state":"content",""" +
            """"hlc_ms":$hlc,"device_sequence":"00000000000000000001",$extra}"""

    private fun call(hlc: Long) = """{"id":"call","conversation_id":"c","kind":"call","hlc_ms":$hlc}"""

    private fun tombstone(hlc: Long) =
        """{"id":"deleted","conversation_id":"c","kind":"message","state":"tombstone","is_own":true,"hlc_ms":$hlc,"text":"must-hide"}"""

    private fun delivery(state: String) = Json.parseToJsonElement(
        """{"message_id":"m","conversation_id":"c","target_message_id":"m","delivery_state":"$state"}""",
    ).jsonObject

    private fun partialDelivery() = Json.parseToJsonElement(
        """{"message_id":"m","conversation_id":"c","delivery_state":"submitted","deliveries":[{"state":"submitted"},{"state":"failed"}]}""",
    ).jsonObject
}
