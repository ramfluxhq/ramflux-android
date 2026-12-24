// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.AgentProgress
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.SendChanged

@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialCoreDataMatrixTest {

    private suspend fun TestScope.openClient(abi: NativeCore, path: String): CoreClient =
        (CoreClient.open(abi, path, "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value

    private fun eventFrame(generation: String, seq: Int, method: String, bodyJson: String): ByteArray = (
        """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f-$seq","kind":"event","request_id":"",""" +
            """"account_id":"a","method":"$method","sdk_api":"stream","seq":$seq,"at":1796825096,""" +
            """"subscription_generation":"$generation","body":$bodyJson}"""
        ).toByteArray()

    @Test
    fun messageHistoryRepositoryHandlesAsyncPendingSendAgentProgressAndHeaderInvalidationOnStartConversation() {
        runTest(timeout = 5.seconds) {
            assertTrue(DefaultMessageHistoryRepository.subscriptionTopics().contains(AgentProgress.TOPIC))
            assertTrue(DefaultConversationDirectoryRepository.TOPICS.contains(SendChanged.TOPIC))

            var directoryTitle: String? = null
            var directoryCalls = 0
            val subscribed = CompletableDeferred<Long>()
            val abi = FakeAbi().apply {
                onSubscription = { core, _ -> subscribed.complete(core) }
                onSubmitted = { frame ->
                    val method = frame["method"]?.jsonPrimitive?.content
                    if (method != "bus.subscribe" && method != "subscription.open") {
                        completionBody = when (method) {
                            "conversation.directory" -> {
                                directoryCalls++
                                val titleJson = directoryTitle?.let { "\"$it\"" } ?: "null"
                                Json.parseToJsonElement(
                                    """{"conversations":[{"id":"dm:new","title":$titleJson,"kind":"direct",""" +
                                        """"unread_count":0,"is_unread":false,"archived":false,"hidden":false,"last_activity":0}],""" +
                                        """"next_cursor":null}"""
                                ).jsonObject
                            }
                            "conversation.send" -> Json.parseToJsonElement(
                                """{"client_message_id":"cmi-first","conversation_id":"dm:new","deliveries":[],""" +
                                    """"delivery_state":"pending","message_id":null,"reason":"submitting"}"""
                            ).jsonObject
                            else -> buildJsonObject {}
                        }
                    }
                }
            }
            val client = openClient(abi, "/test/adversarial-history")
            try {
                val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
                val firstHeader = (repo.header("a", "dm:new") as ClientResult.Ready).value
                assertNull(firstHeader.title)
                assertEquals(1, directoryCalls)
                repo.header("a", "dm:new")
                assertEquals(1, directoryCalls)

                val collected = Channel<ChatSignal>(Channel.UNLIMITED)
                val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    repo.updates("a").collect { res ->
                        if (res is ClientResult.Ready) collected.trySend(res.value)
                    }
                }
                val core = subscribed.await()
                val generation = client.subscriptionGeneration.value.toString()

                val pending = (repo.send("a", "dm:new", "你好 🚀 ？？？", "op-start") as ClientResult.Ready).value
                assertTrue(pending.pending)
                assertNull(pending.messageId)
                assertEquals("cmi-first", pending.clientMessageId)

                directoryTitle = "Alice"
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        1,
                        "conversation.send.changed",
                        """{"operation_id":"op-start","client_message_id":"cmi-first","conversation_id":"dm:new",""" +
                            """"delivery_state":"submitted","message_id":"wire-msg-1","deliveries":[]}"""
                    )
                )
                val sendSignal = collected.receive().sendChanged
                assertNotNull(sendSignal)
                assertEquals("wire-msg-1", sendSignal?.messageId)

                val refreshedHeader = (repo.header("a", "dm:new") as ClientResult.Ready).value
                assertEquals("Alice", refreshedHeader.title)
                assertEquals(2, directoryCalls)

                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        2,
                        "agent.progress",
                        """{"conversation_id":"dm:new","run_id":"run-1","idx":1,"kind":"tool","state":"thinking",""" +
                            """"tool":"rg","task_id":"turn-1.rg-0","turn_id":"turn-1"}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        3,
                        "agent.progress",
                        """{"conversation_id":"dm:new","run_id":"run-1","idx":2,"kind":"final","state":"done","turn_id":"turn-1"}"""
                    )
                )
                val firstProgress = collected.receive()
                val secondProgress = collected.receive()
                val toolProgress = firstProgress.agentProgress!!
                assertFalse(firstProgress.refresh)
                assertTrue(toolProgress.isActive)
                assertFalse(toolProgress.isTerminal)
                assertEquals("turn-1.rg-0", toolProgress.taskId)

                val finalProgress = secondProgress.agentProgress!!
                assertFalse(secondProgress.refresh)
                assertFalse(finalProgress.isActive)
                assertTrue(finalProgress.isTerminal)
                job.cancel()
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun taskDirectoryPreservesRemoteTaskBindingsThroughRealPermissionReaderAndRefusesMutatedApproval() {
        runTest(timeout = 5.seconds) {
            var currentTool = "shell.exec"
            val approvedIds = mutableListOf<String>()
            val abi = FakeAbi().apply {
                onSubmitted = { frame ->
                    val method = frame["method"]?.jsonPrimitive?.content
                    completionBody = when (method) {
                        "grant.list" -> Json.parseToJsonElement(
                            """{"grants":[],"approvals":[{"approval_id":"task_approval_99","server_id":"ramflux-prx-bridge",""" +
                                """"tool_name":"prx_pending_approval","capability":"external_tool_invoke",""" +
                                """"confirmation_mode":"task_requester","status":"pending","expires_at":1950000000,""" +
                                """"conversation_id":"dm:agent","decision_id":"raw-99","grant_id":"grant_99",""" +
                                """"task_binding":{"conversation_id":"dm:agent","task_id":"prx-99","step_id":"approval",""" +
                                """"opening_revision":4,"requester":"human","assignee":"prx-agent","executor_device_id":"desk"},""" +
                                """"details":{"arguments_hash":"h99","arguments":{"pending_tool":"$currentTool"}}}]}"""
                        ).jsonObject
                        "grant.approve" -> {
                            approvedIds += frame["body"]?.jsonObject?.get("approval_id")?.jsonPrimitive?.content.orEmpty()
                            buildJsonObject {}
                        }
                        else -> buildJsonObject {}
                    }
                }
            }
            val client = openClient(abi, "/test/adversarial-task-dir")
            try {
                val repo = DefaultTaskDirectoryRepository(SdkRepositoryTransport { client })
                val page = (repo.permissionPage("a", null) as ClientResult.Ready).value
                val perm = page.rows.single()
                assertEquals("task_approval_99", perm.reference)
                assertEquals("dm:agent", perm.conversation)
                assertEquals("prx-99", perm.task)
                assertEquals("approval", perm.step)
                assertEquals("raw-99", perm.decision)
                assertEquals("grant_99", perm.grant)
                assertEquals(4uL, perm.openingRevision)
                assertEquals("shell.exec", perm.tool)
                assertTrue(perm.decidable)
                assertTrue(perm.approvable)

                currentTool = "rm.rf"
                val tampered = repo.decideApproval("a", perm, approve = true)
                assertTrue(tampered is ClientResult.Failed)
                assertTrue(approvedIds.isEmpty())

                currentTool = "shell.exec"
                val ok = repo.decideApproval("a", perm, approve = true)
                assertTrue(ok is ClientResult.Ready)
                assertEquals(listOf("task_approval_99"), approvedIds)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun outboxCoordinatorReconcilesCompletedInFlightAndFailedOperationsWithoutDuplicateReplay() {
        runTest(timeout = 5.seconds) {
            val backing = object : ChatOutboxRepository {
                private val map = HashMap<String, List<QueuedSend>>()
                override suspend fun load(account: String, conversation: String): List<QueuedSend> =
                    map["$account/$conversation"].orEmpty()

                override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
                    if (sends.isEmpty()) map.remove("$account/$conversation") else map["$account/$conversation"] = sends
                    return ClientResult.Ready(Unit)
                }

                override suspend fun clearAccount(account: String) {
                    map.keys.removeAll { it.startsWith("$account/") }
                }
            }
            val coordinator = ChatOutboxCoordinator(backing, backgroundScope)
            val rows = listOf(
                QueuedSend("local:1", "op-completed", "done msg", 100L, false),
                QueuedSend("local:2", "op-inflight", "live msg", 101L, false),
                QueuedSend("local:3", "op-failed", "failed msg", 102L, false),
                QueuedSend("local:4", "op-queued", "queued msg", 103L, false)
            )
            coordinator.save("a", "c", rows)

            val replayedOps = mutableListOf<String>()
            val history = object : MessageHistoryRepository {
                override suspend fun read(account: String, conversation: String) = ClientResult.Ready(emptyList<TimelineSummary>())
                override suspend fun header(account: String, conversation: String) = ClientResult.Ready(ConversationHeader("Peer"))
                override suspend fun sendAvailability() = ClientResult.Ready(Unit)
                override suspend fun send(
                    account: String,
                    conversation: String,
                    text: String,
                    operationId: String
                ): ClientResult<SendReceipt> {
                    replayedOps += operationId
                    return ClientResult.Ready(SendReceipt("wire-$operationId"))
                }

                override suspend fun pendingSends(account: String, cursor: String?, limit: Int) = ClientResult.Ready(
                    PendingSendPage(
                        listOf(
                            PendingSendSummary(
                                "op-inflight",
                                "cmi-2",
                                "delivering",
                                drainPaused = false,
                                live = true,
                                200L,
                                "c",
                                emptyList()
                            )
                        ),
                        null
                    )
                )

                override suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> =
                    when (operationId) {
                        "op-completed" -> ClientResult.Ready(SendStatusSummary("completed", true, "submitted", false, "wire-1"))
                        "op-failed" -> ClientResult.Ready(
                            SendStatusSummary("failed", false, "none", false, null, "NetworkingPending")
                        )
                        else -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE))
                    }
            }

            val reconciled = coordinator.reconcileDetailed("a", "c", history)
            assertEquals(listOf("op-completed"), reconciled.pruned.map { it.operation })
            assertEquals(ReconciledSendState.IN_FLIGHT, reconciled.states["op-inflight"])
            assertEquals(ReconciledSendState.FAILED, reconciled.states["op-failed"])
            assertEquals(ReconciledSendState.QUEUED, reconciled.states["op-queued"])

            val flushed = coordinator.flushAllQueued("a", history)
            advanceUntilIdle()
            assertEquals(1, flushed)
            assertEquals(listOf("op-queued"), replayedOps)
        }
    }

    @Test
    fun mlsGroupSessionEnforcesStrictInFlightMarkReadMonotonicityAndBurstBaselineTracking() {
        runTest(timeout = 5.seconds) {
            val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 16)
            val markGate = CompletableDeferred<Unit>()
            val markCalls = mutableListOf<Long>()
            val sendGates = Array(5) { CompletableDeferred<Unit>() }
            var sendIdx = 0
            val repo = object : MlsGroupRepository by UnavailableMlsGroups {
                override fun events(account: String) = events
                override suspend fun info(account: String, groupId: String) = ClientResult.Ready(
                    MlsGroup(
                        groupId = groupId,
                        name = "Core QA",
                        members = 5L,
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
                        lastLogSeq = 20L,
                        lastActivityAt = 1_766_000_000_000L,
                        unread = 5L,
                        unreadMentions = 1L,
                        readLogSeq = 10L,
                        lastPost = null
                    )
                )

                override suspend fun history(account: String, groupId: String, afterLogSeq: Long?, beforeLogSeq: Long?, limit: Int) =
                    ClientResult.Ready(
                        MlsGroupHistory(
                            posts = listOf(
                                MlsGroupPost(
                                    logSeq = 10L,
                                    postId = "base-post",
                                    author = MlsGroupAuthor("me", "Me", aiFlag = false, isMe = true),
                                    appendedAt = 1_766_000_000_000L,
                                    kind = MlsGroupPostKind.TEXT,
                                    text = "msg-0",
                                    replyTo = null,
                                    mentions = emptyList(),
                                    state = MlsGroupPostState.Sent(10L),
                                    changes = emptyList(),
                                    settingsName = null,
                                    settingsApproval = null,
                                    by = null
                                )
                            ),
                            floorLogSeq = 1L,
                            lastLogSeq = 10L,
                            more = false
                        )
                    )

                override suspend fun markRead(account: String, groupId: String, logSeq: Long): ClientResult<MlsGroupRead> {
                    markCalls += logSeq
                    if (markCalls.size == 1) markGate.await()
                    return ClientResult.Ready(MlsGroupRead(readLogSeq = logSeq, unread = 0L, unreadMentions = 0L))
                }

                override suspend fun send(
                    account: String,
                    groupId: String,
                    text: String,
                    replyTo: String?,
                    mentions: List<String>
                ): ClientResult<MlsGroupSend> {
                    val myIdx = sendIdx++
                    sendGates[myIdx].await()
                    val seq = 11L + myIdx
                    return ClientResult.Ready(MlsGroupSend("post-${myIdx + 1}", MlsGroupPostState.Sent(seq)))
                }
            }

            val session = MlsGroupSession(repo, backgroundScope, clock = { 1_766_000_005_000L })
            session.watch("a")
            session.openGroup("a", "g1")
            runCurrent()

            session.markRead("a", "g1", 15L)
            runCurrent()
            session.markRead("a", "g1", 12L)
            session.markRead("a", "g1", 15L)
            session.markRead("a", "g1", 18L)
            runCurrent()
            assertEquals(listOf(15L), markCalls)

            markGate.complete(Unit)
            runCurrent()
            assertEquals(listOf(15L, 18L), markCalls)
            session.markRead("a", "g1", 14L)
            runCurrent()
            assertEquals(listOf(15L, 18L), markCalls)

            for (i in 1..5) {
                session.send("a", "g1", "burst-$i", null, emptyList())
            }
            runCurrent()
            val midTimeline = session.timeline("a", "g1").first()
            assertEquals(5, midTimeline.locals.size)
            assertTrue(midTimeline.locals.all { "base-post" in it.baselinePostIds })

            for (idx in listOf(2, 0)) {
                val seq = 11L + idx
                events.emit(
                    MlsGroupSignal.Post(
                        "g1",
                        MlsGroupPost(
                            logSeq = seq,
                            postId = "post-${idx + 1}",
                            author = MlsGroupAuthor("me", "Me", aiFlag = false, isMe = true),
                            appendedAt = 1_766_000_006_000L + idx,
                            kind = MlsGroupPostKind.TEXT,
                            text = "burst-${idx + 1}",
                            replyTo = null,
                            mentions = emptyList(),
                            state = MlsGroupPostState.Sent(seq),
                            changes = emptyList(),
                            settingsName = null,
                            settingsApproval = null,
                            by = null
                        )
                    )
                )
            }
            runCurrent()
            for (idx in listOf(3, 1, 4, 0, 2)) {
                sendGates[idx].complete(Unit)
                runCurrent()
            }
            val finalTimeline = session.timeline("a", "g1").first()
            assertTrue(finalTimeline.locals.isEmpty())
            assertEquals(
                listOf("msg-0", "burst-1", "burst-2", "burst-3", "burst-4", "burst-5"),
                finalTimeline.window.posts.map { it.text }
            )
        }
    }

    @Test
    fun bugR908LiveGroupEventStreamProjectsAllFiveCoreSchemasDedupsJournalSeqAndAvoidsFalseGapFill() {
        runTest(timeout = 5.seconds) {
            var historyGapCalls = 0
            val subscribed = CompletableDeferred<Long>()
            val abi = FakeAbi().apply {
                onSubscription = { core, _ -> subscribed.complete(core) }
                frameFor = { frame ->
                    val method = frame["method"]?.jsonPrimitive?.content.orEmpty()
                    val body = frame["body"]?.jsonObject
                    when (method) {
                        "bus.subscribe", "subscription.open" -> null
                        "group.info" -> CoreMock.ok(
                            method,
                            Json.parseToJsonElement(
                                """{"group_id":"g-r9","name":"Init","members":2,"leaves":2,"agents":0,"approval":false,""" +
                                    """"my_role":"admin","push":"all","last_log_seq":3,"read_log_seq":3,"unread":0,"unread_mentions":0}"""
                            ).jsonObject
                        )
                        "group.history" -> {
                            if (body?.get("after_log_seq") != null) historyGapCalls += 1
                            CoreMock.ok(
                                method,
                                Json.parseToJsonElement(
                                    """{"posts":[{"log_seq":3,"post_id":"p-target","kind":"text","body":"target post",""" +
                                        """"revision":0,"appended_at":1798000000000,"state":"visible",""" +
                                        """"author":{"anchor":"a-peer","display":"QA-B","ai_flag":false,"is_me":false}}],""" +
                                        """"floor_log_seq":1,"last_log_seq":3,"more":false}"""
                                ).jsonObject
                            )
                        }
                        "group.message.edit" -> CoreMock.ok(
                            method,
                            Json.parseToJsonElement(
                                """{"post_id":"p-target","state":"edited","revision":1,"edited_at":1798000000500,"log_seq":8}"""
                            ).jsonObject
                        )
                        else -> CoreMock.ok(method, buildJsonObject {})
                    }
                }
            }
            val client = openClient(abi, "/test/mls-reaction-stream")
            try {
                val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })

                // Positive vs negative control on editPost revision 0 -> 1 vs -1.
                assertTrue(repo.editPost("a", "g-r9", "p-target", "bad", -1L) is ClientResult.Failed)
                val zeroEdit = repo.editPost("a", "g-r9", "p-target", "rev1", 0L)
                assertTrue(zeroEdit is ClientResult.Ready)
                assertEquals(1L, (zeroEdit as ClientResult.Ready).value.revision)

                val signals = Channel<MlsGroupSignal>(Channel.UNLIMITED)
                val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    repo.events("a").collect { signals.trySend(it) }
                }
                val core = subscribed.await()
                val generation = client.subscriptionGeneration.value.toString()

                // Stream all 5 Core verbatim group.event shapes across contiguous group log_seq 4..9.
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        101,
                        "group.event",
                        """{"kind":"membership","group_id":"g-r9","log_seq":4,"at":1798000001000,"body":{"changes":[""" +
                            """{"change":"joined","anchor":"a-new","display":"Carol","ai_flag":false,"is_me":false}],""" +
                            """"by":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true}}}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        102,
                        "group.event",
                        """{"kind":"settings","group_id":"g-r9","log_seq":5,"at":1798000002000,"body":{"name":"Renamed R9",""" +
                            """"approval":true,"by":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true}}}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        103,
                        "group.event",
                        """{"kind":"post","group_id":"g-r9","at":1798000003000,"post":{"kind":"text","post_id":"p-reply",""" +
                            """"body":"replying now","reply_to":"p-target","log_seq":6,"appended_at":1798000003000,""" +
                            """"author":{"anchor":"a-me","display":"Me","ai_flag":false,"is_me":true}}}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        104,
                        "group.event",
                        """{"kind":"reaction","group_id":"g-r9","at":1798000004000,"body":{"post_id":"p-reply","token":"👍",""" +
                            """"remove":false,"actor":"a-me","log_seq":7,""" +
                            """"reactions":[{"token":"👍","count":1,"mine":true,"by":["a-me"]}]}}"""
                    )
                )
                // Negative control: replaying duplicate journal seq=104 must be dropped by DefaultMlsGroupRepository.events().
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        104,
                        "group.event",
                        """{"kind":"reaction","group_id":"g-r9","at":1798000004000,"body":{"post_id":"p-reply","token":"🔥",""" +
                            """"remove":false,"actor":"a-me","log_seq":99,""" +
                            """"reactions":[{"token":"🔥","count":9,"mine":true,"by":["a-me"]}]}}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        105,
                        "group.event",
                        """{"kind":"post_edited","group_id":"g-r9","at":1798000005000,"body":{"post_id":"p-reply",""" +
                            """"text":"reply edited","revision":1,"edited_at":1798000005000,"log_seq":8}}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        106,
                        "group.event",
                        """{"kind":"post_deleted","group_id":"g-r9","at":1798000006000,"post_id":"p-target",""" +
                            """"post_log_seq":3,"log_seq":9}"""
                    )
                )
                abi.enqueue(
                    core,
                    eventFrame(
                        generation,
                        107,
                        "group.event",
                        """{"kind":"post","group_id":"g-r9","at":1798000007000,"post":{"kind":"text","post_id":"p-after",""" +
                            """"body":"contiguous after mutations","log_seq":10,"appended_at":1798000007000,""" +
                            """"author":{"anchor":"a-peer","display":"QA-B","ai_flag":false,"is_me":false}}}"""
                    )
                )

                val received = List(7) { signals.receive() }
                collectJob.cancel()

                assertTrue(received[0] is MlsGroupSignal.Service)
                assertTrue(received[1] is MlsGroupSignal.Service)
                val postSig = received[2] as MlsGroupSignal.Post
                assertEquals("p-target", postSig.post.replyTo)
                val reactSig = received[3] as MlsGroupSignal.Reaction
                assertEquals("a-me", reactSig.actor)
                assertEquals(7L, reactSig.logSeq)
                assertTrue(reactSig.reactions.single().mine)
                val editSig = received[4] as MlsGroupSignal.PostEdited
                assertEquals(1L, editSig.revision)
                assertEquals(8L, editSig.logSeq)
                val delSig = received[5] as MlsGroupSignal.PostDeleted
                assertEquals(3L, delSig.postLogSeq)
                assertEquals(9L, delSig.logSeq)
                val afterSig = received[6] as MlsGroupSignal.Post
                assertEquals(10L, afterSig.post.logSeq)

                // Apply the exact sequence to MlsTimelineWindow: newest must advance 3->4->5->6->7->8->9->10 with ZERO gapAfter!
                var window = MlsTimelineWindow().page(
                    (repo.history("a", "g-r9", null, null, 50) as ClientResult.Ready).value,
                    older = false,
                    newestPage = true
                )
                assertEquals(3L, window.newest)
                window = window.event((received[0] as MlsGroupSignal.Service).post)
                window = window.event((received[1] as MlsGroupSignal.Service).post)
                window = window.event(postSig.post)
                window = window.applyReactions(reactSig.postId, reactSig.reactions, reactSig.logSeq)
                window = window.applyEdit(editSig.postId, editSig.text, editSig.revision, editSig.editedAt, editSig.logSeq)
                window = window.tombstone(delSig.postId, delSig.postLogSeq, delSig.logSeq)
                window = window.event(afterSig.post)

                assertEquals(10L, window.newest)
                assertNull("contiguous reaction/edit/delete log_seq must NEVER open a false gapAfter", window.gapAfter)
                assertEquals(0, historyGapCalls)
                val editedReply = window.posts.first { it.postId == "p-reply" }
                assertEquals("reply edited", editedReply.text)
                assertEquals(1L, editedReply.revision)
                assertEquals(listOf("👍"), editedReply.reactions.map { it.token })
                val deletedTarget = window.posts.first { it.postId == "p-target" }
                assertEquals(MlsGroupPostState.Deleted, deletedTarget.state)
            } finally {
                client.close()
            }
        }
    }
}
