// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.MlsGroupMetadataReader

@OptIn(ExperimentalCoroutinesApi::class)
class ContactOutboxPresenceDataTest {

    private fun okFrame(method: String, body: JsonObject): JsonObject = buildJsonObject {
        put("code", 0)
        put(
            "response",
            buildJsonObject {
                put("ok", true)
                put("method", method)
                put("body", body)
            }
        )
    }

    private fun refusedFrame(
        method: String,
        reasonCode: String,
        status: Int = 1,
        details: JsonObject? = null
    ): JsonObject = buildJsonObject {
        put("code", status)
        put("reason_code", reasonCode)
        put(
            "response",
            buildJsonObject {
                put("ok", false)
                put("method", method)
                put(
                    "error",
                    buildJsonObject {
                        put("code", reasonCode)
                        put("name", reasonCode)
                        put("reason_code", reasonCode)
                        details?.let { put("details", it) }
                    }
                )
            }
        )
    }

    @Test
    fun contactListParsesPendingRequestStateVsAcceptedAndNull() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                when (method) {
                    "contact.list" -> okFrame(
                        method,
                        buildJsonObject {
                            put(
                                "contacts",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("link_id", "link-pending")
                                            put("principal_id", "rfp1pending")
                                            put("display_name", "Pending Peer")
                                            put("state", "accepted")
                                            put("blocked", false)
                                            put("verified", false)
                                            put("root_commitment", "root-pending")
                                            put("request_state", "pending")
                                            put("request_id", "req-1")
                                        }
                                    )
                                    add(
                                        buildJsonObject {
                                            put("link_id", "link-accepted")
                                            put("principal_id", "rfp1accepted")
                                            put("display_name", "Accepted Peer")
                                            put("state", "accepted")
                                            put("blocked", false)
                                            put("verified", true)
                                            put("root_commitment", "root-accepted")
                                            put("request_state", "accepted")
                                        }
                                    )
                                    add(
                                        buildJsonObject {
                                            put("link_id", "link-legacy")
                                            put("principal_id", "rfp1legacy")
                                            put("display_name", "Legacy Peer")
                                            put("state", "accepted")
                                            put("blocked", false)
                                            put("verified", false)
                                            put("root_commitment", "root-legacy")
                                        }
                                    )
                                }
                            )
                        }
                    )
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/case-05", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultContactDirectoryRepository(SdkRepositoryTransport { client })
            val rows = (repo.contacts("acct-1") as ClientResult.Ready).value
            assertEquals(3, rows.size)

            val pending = rows.single { it.id == "link-pending" }
            assertEquals(ContactRequestStatus.PENDING, pending.requestState)
            assertEquals("req-1", pending.requestId)
            assertTrue(pending.requestPending)

            // Negative controls: accepted and null request_state must NOT be flagged requestPending.
            val accepted = rows.single { it.id == "link-accepted" }
            assertEquals(ContactRequestStatus.ACCEPTED, accepted.requestState)
            assertFalse(accepted.requestPending)

            val legacy = rows.single { it.id == "link-legacy" }
            assertNull(legacy.requestState)
            assertFalse(legacy.requestPending)
        } finally {
            client.close()
        }
    }

    @Test
    fun homeProfileStaleAutoProbesHomeNodeOnceAndRetriesCardAndContactAdd() = runTest(timeout = 5.seconds) {
        val methods = mutableListOf<String>()
        var nodeFresh = false
        var forcePersistentStale = false
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                methods += method
                when (method) {
                    "account.status" -> okFrame(
                        method,
                        buildJsonObject {
                            put("local_account_id", "acct-1")
                            put("node_id", "node-vd2")
                            put("networking", "live")
                        }
                    )
                    "node.probe" -> {
                        val probedId = frame.getValue("body").jsonObject["node_id"]?.jsonPrimitive?.content
                        assertEquals("node-vd2", probedId)
                        if (!forcePersistentStale) nodeFresh = true
                        okFrame(method, buildJsonObject { put("ok", true) })
                    }
                    "contact.card.export" -> if (!nodeFresh) {
                        refusedFrame(method, "home_profile_stale")
                    } else {
                        okFrame(
                            method,
                            buildJsonObject {
                                put("card", "ramflux-card:v3:fresh")
                                put("link", "ramflux://contact/v3/fresh")
                            }
                        )
                    }
                    "username.contact.add" -> if (!nodeFresh) {
                        refusedFrame(method, "home_profile_stale")
                    } else {
                        okFrame(method, buildJsonObject { put("request_state", "pending") })
                    }
                    "contact.add" -> if (!nodeFresh) {
                        refusedFrame(method, "home_profile_stale")
                    } else {
                        okFrame(
                            method,
                            buildJsonObject {
                                put(
                                    "contact",
                                    buildJsonObject {
                                        put("principal_id", "rfp1bob")
                                        put("request_state", "pending")
                                    }
                                )
                            }
                        )
                    }
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/case-02", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultContactDirectoryRepository(SdkRepositoryTransport { client })

            // Positive 1: ownCard auto-probes node-vd2 and succeeds transparently.
            val card = repo.ownCard("acct-1")
            assertTrue("expected Ready after auto-probe retry, got $card", card is ClientResult.Ready)
            assertEquals("ramflux-card:v3:fresh", (card as ClientResult.Ready).value.text)
            assertEquals(
                listOf("contact.card.export", "account.status", "node.probe", "contact.card.export"),
                methods.toList()
            )

            // Positive 2: @username add auto-probes when stale again.
            methods.clear()
            nodeFresh = false
            val addUser = repo.submit(
                ContactCommand("acct-1", "op-add-user-1", ContactOperation.ADD, "@bob", "@bob"),
                confirmed = true
            )
            assertTrue("expected @username add Ready after auto-probe, got $addUser", addUser is ClientResult.Ready)
            assertEquals(
                listOf("username.contact.add", "account.status", "node.probe", "username.contact.add"),
                methods.toList()
            )

            // Positive 3: card add auto-probes when stale again.
            methods.clear()
            nodeFresh = false
            val addCard = repo.submit(
                ContactCommand(
                    "acct-1",
                    "op-add-card-1",
                    ContactOperation.ADD,
                    "ramflux-card:v3:bobcard",
                    "ramflux-card:v3:bobcard"
                ),
                confirmed = true
            )
            assertTrue("expected card add Ready after auto-probe, got $addCard", addCard is ClientResult.Ready)
            assertEquals(
                listOf("contact.add", "account.status", "node.probe", "contact.add"),
                methods.toList()
            )

            // Negative control: persistent home_profile_stale probes at most once and surfaces home_profile_stale.
            methods.clear()
            nodeFresh = false
            forcePersistentStale = true
            val stillStale = repo.ownCard("acct-1")
            assertTrue(stillStale is ClientResult.Failed)
            val problem = (stillStale as ClientResult.Failed).problem
            assertEquals("home_profile_stale", problem.check ?: problem.statusName)
            assertEquals(1, methods.count { it == "node.probe" })
            assertEquals(2, methods.count { it == "contact.card.export" })
        } finally {
            client.close()
        }
    }

    @Test
    fun mlsPostsInitializeAtRevisionOneVsDmZeroAndReconcileEditConflict() = runTest(timeout = 5.seconds) {
        // 1. Live MLS `group.event` / `group.post.appended` with omitted revision AND explicit revision = 0 must both clamp to 1L,
        // while 1:1 / Agent DM unedited message keeps revision = 0L (edited = false) and revision = 1L sets edited = true.
        val subscribed = CompletableDeferred<Long>()
        val abi = FakeAbi().apply {
            onSubscription = { core, _ -> subscribed.complete(core) }
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                when (method) {
                    "bus.subscribe", "subscription.open" -> null
                    "message.read" -> okFrame(
                        method,
                        Json.parseToJsonElement(
                            """{"schema":"ramflux.message.read_model.v1","conversation_id":"dm:peer","messages":[""" +
                                """{"id":"m-edited","conversation_id":"dm:peer","kind":"message","is_own":true,"text":"v2","revision":1,"hlc_ms":2000},""" +
                                """{"id":"m-initial","conversation_id":"dm:peer","kind":"message","is_own":true,"text":"v1","revision":0,"hlc_ms":1000}""" +
                                """]}"""
                        ).jsonObject
                    )
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val client = (
            CoreClient.open(abi, "/test/mls-rev-1", "a".repeat(64), StandardTestDispatcher(testScheduler))
                as CoreResult.Success
            ).value
        try {
            val transport = SdkRepositoryTransport { client }
            val mlsRepo = DefaultMlsGroupRepository(transport)
            val msgRepo = DefaultMessageHistoryRepository(transport)

            val receivedSignals = kotlinx.coroutines.channels.Channel<MlsGroupSignal>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                mlsRepo.events("acct-1").collect { receivedSignals.trySend(it) }
            }
            val subCore = subscribed.await()
            val gen = client.subscriptionGeneration.value.toString()
            fun pushEvent(seq: Int, method: String, bodyJson: String) {
                val raw = (
                    """{"bus_protocol":"ramflux.local_bus.v1","frame_id":"f-$seq","kind":"event","request_id":"",""" +
                        """"account_id":"acct-1","method":"$method","sdk_api":"stream","seq":$seq,"at":1796825096,""" +
                        """"subscription_generation":"$gen","body":$bodyJson}"""
                    ).toByteArray()
                abi.enqueue(subCore, raw)
            }
            pushEvent(
                1,
                "group.event",
                """{"group_id":"grp-1","kind":"post","at":1798000003000,"post":{"post_id":"p-omit","kind":"text","body":"hello","log_seq":7,"appended_at":1798000003000,"author":{"anchor":"anc-me","display":"Me","ai_flag":false,"is_me":true}}}"""
            )
            pushEvent(
                2,
                "group.event",
                """{"group_id":"grp-1","kind":"post","at":1798000004000,"post":{"post_id":"p-zero","kind":"text","body":"world","log_seq":8,"appended_at":1798000004000,"revision":0,"author":{"anchor":"anc-me","display":"Me","ai_flag":false,"is_me":true}}}"""
            )
            runCurrent()
            val firstPost = (receivedSignals.receive() as MlsGroupSignal.Post).post
            val secondPost = (receivedSignals.receive() as MlsGroupSignal.Post).post
            collector.cancel()

            assertEquals(1L, firstPost.revision)
            assertNull(firstPost.editedAt)
            assertEquals(1L, secondPost.revision)

            val dmRows = (msgRepo.read("acct-1", "dm:peer") as ClientResult.Ready).value.filterIsInstance<MessageSummary>()
            val dmEdited = dmRows.first { it.id == "m-edited" }
            val dmInitial = dmRows.first { it.id == "m-initial" }
            assertEquals(0L, dmInitial.revision)
            assertFalse(dmInitial.edited)
            assertEquals(1L, dmEdited.revision)
            assertTrue(dmEdited.edited)
        } finally {
            client.close()
        }

        // 2. MlsGroupMetadataReader.refusal parses Core's edit_conflict `expected` (row.revision + 1) -> current_revision = expected - 1.
        val conflictParsed = MlsGroupMetadataReader.refusal(
            "edit_conflict",
            Json.parseToJsonElement("""{"reason_code":"edit_conflict","details":{"target":"p-1","expected":4,"received":2}}""").jsonObject
        )
        assertEquals("edit_conflict", conflictParsed.code)
        assertEquals(3L, conflictParsed.detail)

        // 3. MlsGroupSession.editPost sends expected_revision = 1 for freshly sent MLS post, updates text + revision = 2 immediately,
        // and reconciles local revision + history on edit_conflict.
        val events = MutableSharedFlow<MlsGroupSignal>(extraBufferCapacity = 8)
        val editExpectations = mutableListOf<Long>()
        var historyReads = 0
        var failWithConflict = false
        val fakeRepo = object : MlsGroupRepository by UnavailableMlsGroups {
            override fun events(account: String): Flow<MlsGroupSignal> = events

            override suspend fun info(account: String, groupId: String): ClientResult<MlsGroup> = ClientResult.Ready(
                MlsGroup(
                    groupId = groupId,
                    name = "QA Group",
                    members = 2L,
                    agents = 0L,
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
                    lastActivityAt = 1000L,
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
            ): ClientResult<MlsGroupHistory> {
                historyReads++
                return ClientResult.Ready(
                    MlsGroupHistory(
                        posts = listOf(
                            MlsGroupPost(
                                logSeq = 1L,
                                postId = "post-1",
                                author = MlsGroupAuthor("anc-me", "Me", aiFlag = false, isMe = true),
                                appendedAt = 1_000L,
                                kind = MlsGroupPostKind.TEXT,
                                text = if (failWithConflict) "peer-concurrent-edit" else "initial",
                                replyTo = null,
                                mentions = emptyList(),
                                state = MlsGroupPostState.Sent(1L),
                                changes = emptyList(),
                                settingsName = null,
                                settingsApproval = null,
                                by = null,
                                revision = if (failWithConflict) 3L else 1L,
                                editedAt = if (failWithConflict) 3_000L else null
                            )
                        ),
                        floorLogSeq = 1L,
                        lastLogSeq = 1L,
                        more = false
                    )
                )
            }

            override suspend fun refresh(account: String, groupId: String): ClientResult<Unit> = ClientResult.Ready(Unit)

            override suspend fun editPost(
                account: String,
                groupId: String,
                postId: String,
                text: String,
                expectedRevision: Long
            ): ClientResult<MlsGroupEdit> {
                editExpectations += expectedRevision
                if (failWithConflict) {
                    return ClientResult.Failed(
                        ClientProblem(
                            kind = ClientFailureKind.FAILED,
                            code = 1,
                            outcome = ClientOutcome.REFUSED,
                            statusName = "edit_conflict",
                            check = "edit_conflict",
                            detail = 3L
                        )
                    )
                }
                return ClientResult.Ready(
                    MlsGroupEdit(
                        postId = postId,
                        revision = null,
                        editedAt = null,
                        logSeq = 2L,
                        queued = false
                    )
                )
            }
        }
        val sessionScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val session = MlsGroupSession(fakeRepo, sessionScope, clock = { 2_000L })
            session.openGroup("acct-1", "grp-1")
            advanceUntilIdle()

            val initialPost = session.timeline("acct-1", "grp-1").first().window.posts.single()
            assertEquals(1L, initialPost.revision)
            assertNull(initialPost.editedAt)

            // Edit freshly loaded MLS post -> sends expected_revision = 1 and immediately updates text + revision = 2L!
            val editOk = session.editPost("acct-1", "grp-1", "post-1", "updated-once", initialPost.revision)
            assertTrue(editOk is ClientResult.Ready)
            assertEquals(listOf(1L), editExpectations)
            val updatedPost = session.timeline("acct-1", "grp-1").first().window.posts.single()
            assertEquals("updated-once", updatedPost.text)
            assertEquals(2L, updatedPost.revision)
            assertEquals(2_000L, updatedPost.editedAt)

            // Negative control: edit_conflict bumps local revision to 3L and triggers history reconciliation!
            val readsBeforeConflict = historyReads
            failWithConflict = true
            val conflictRes = session.editPost("acct-1", "grp-1", "post-1", "stale-attempt", updatedPost.revision)
            advanceUntilIdle()
            assertTrue(conflictRes is ClientResult.Failed)
            assertEquals(listOf(1L, 2L), editExpectations)
            assertTrue("expected history reconciliation read after edit_conflict", historyReads > readsBeforeConflict)
            val reconciledPost = session.timeline("acct-1", "grp-1").first().window.posts.single()
            assertEquals(3L, reconciledPost.revision)
            assertEquals("peer-concurrent-edit", reconciledPost.text)
        } finally {
            sessionScope.cancel()
        }
    }

    @Test
    fun authorityPresenceProofMintedAndVerifiedAcrossGrantTaskAndAgentApprovals() = runTest(timeout = 5.seconds) {
        val validProof = "ab".repeat(32)
        var mintMalformedProof = false
        val submittedFrames = mutableListOf<JsonObject>()
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                submittedFrames += frame
                val method = frame.getValue("method").jsonPrimitive.content
                val body = frame["body"]?.jsonObject ?: buildJsonObject {}
                when (method) {
                    "account.presence.note" -> okFrame(
                        method,
                        buildJsonObject {
                            put("presence_proof", if (mintMalformedProof) "not-64-hex!" else validProof)
                            put("reference", body["reference"]?.jsonPrimitive?.content.orEmpty())
                            put("decision", "approved")
                        }
                    )
                    "grant.list" -> okFrame(
                        method,
                        Json.parseToJsonElement(
                            """{"grants":[],"approvals":[{"approval_id":"appr-shell-1","server_id":"ramflux-prx-bridge",""" +
                                """"tool_name":"prx_pending_approval","tool_scope":"prx_pending_approval",""" +
                                """"capability":"external_tool_invoke","risk_level":"high","confirmation_mode":"attended_local",""" +
                                """"expires_at":1900000000,"status":"pending",""" +
                                """"details":{"arguments_hash":"h1","arguments":{"pending_tool":"shell"}}}]}"""
                        ).jsonObject
                    )
                    "grant.approve" -> {
                        val proof = body["presence_proof"]?.jsonPrimitive?.content
                        if (proof != validProof) {
                            refusedFrame(method, "presence_required")
                        } else {
                            okFrame(method, buildJsonObject { put("status", "approved") })
                        }
                    }
                    "task.get" -> okFrame(
                        method,
                        Json.parseToJsonElement(
                            """{"task_id":"task-auth-1","conversation_id":"dm:agent","version":1,"title":"Run shell",""" +
                                """"state":"proposed","assignee":"agent-1","steps":[]}"""
                        ).jsonObject
                    )
                    "task.accept" -> {
                        val proof = body["presence_proof"]?.jsonPrimitive?.content
                        if (proof != validProof) {
                            refusedFrame(method, "presence_required")
                        } else {
                            okFrame(
                                method,
                                buildJsonObject {
                                    put("task_id", "task-auth-1")
                                    put("accepted", true)
                                    put("pending", false)
                                }
                            )
                        }
                    }
                    "agent.approval.list" -> okFrame(
                        method,
                        Json.parseToJsonElement(
                            """{"approvals":[{"approval_id":"run-appr-1","conversation_id":"dm:agent","agent":"QA-Bot",""" +
                                """"status":"pending","tool":"shell","preview":"shell: ls","expires_at":"2030-01-01T00:00:00Z"}]}"""
                        ).jsonObject
                    )
                    "agent.approval.decide" -> {
                        val decision = body["decision"]?.jsonPrimitive?.content
                        val proof = body["presence_proof"]?.jsonPrimitive?.content
                        if (decision == "approved" && proof != validProof) {
                            refusedFrame(method, "presence_required")
                        } else {
                            okFrame(
                                method,
                                Json.parseToJsonElement(
                                    """{"approval_id":"run-appr-1","conversation_id":"dm:agent","agent":"QA-Bot",""" +
                                        """"status":"decided","decision":"$decision","tool":"shell","preview":"shell: ls",""" +
                                        """"expires_at":"2030-01-01T00:00:00Z"}"""
                                ).jsonObject
                            )
                        }
                    }
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val client = (
            CoreClient.open(abi, "/test/case-09b", "a".repeat(64), StandardTestDispatcher(testScheduler))
                as CoreResult.Success
            ).value
        try {
            val transport = SdkRepositoryTransport { client }
            val taskRepo = DefaultTaskDirectoryRepository(transport)
            val agentRepo = DefaultAgentDirectoryRepository(transport)

            // 1. Positive: grant.approve on authority PRX shell approval mints presence_proof and succeeds.
            val perm = (taskRepo.permissionPage("acct-1", null) as ClientResult.Ready).value.rows.single()
            assertEquals("shell", perm.tool)
            assertTrue(taskRepo.decideApproval("acct-1", perm, approve = true) is ClientResult.Ready)
            val grantApproveCalls = submittedFrames.filter { it["method"]?.jsonPrimitive?.content == "grant.approve" }
            assertEquals(2, grantApproveCalls.size)
            assertEquals(validProof, grantApproveCalls.last().getValue("body").jsonObject["presence_proof"]?.jsonPrimitive?.content)

            // 2. Negative control: malformed presence_proof from account.presence.note fails closed without second grant.approve!
            submittedFrames.clear()
            mintMalformedProof = true
            val malformedRes = taskRepo.decideApproval("acct-1", perm, approve = true)
            assertTrue(malformedRes is ClientResult.Failed)
            assertEquals(1, submittedFrames.count { it["method"]?.jsonPrimitive?.content == "grant.approve" })
            assertEquals(1, submittedFrames.count { it["method"]?.jsonPrimitive?.content == "account.presence.note" })

            // 3. Positive: task.accept on authority task mints presence_proof and succeeds.
            submittedFrames.clear()
            mintMalformedProof = false
            val record = (taskRepo.detail("acct-1", "dm:agent", "task-auth-1") as ClientResult.Ready).value
            val taskRes = taskRepo.mutate("acct-1", TaskAttempt("op-accept-1", record, TaskDecision.ACCEPT))
            assertTrue("expected task.accept Ready with presence_proof, got $taskRes", taskRes is ClientResult.Ready)
            val taskAcceptCalls = submittedFrames.filter { it["method"]?.jsonPrimitive?.content == "task.accept" }
            assertEquals(2, taskAcceptCalls.size)
            assertEquals(validProof, taskAcceptCalls.last().getValue("body").jsonObject["presence_proof"]?.jsonPrimitive?.content)

            // 4. Positive: agent.approval.list + agent.approval.decide(approved = true) mints presence_proof and succeeds.
            val listedApprovals = (agentRepo.listApprovals("acct-1") as ClientResult.Ready).value
            assertEquals(1, listedApprovals.size)
            assertEquals("run-appr-1", listedApprovals.single().approvalId)
            val decided = agentRepo.decideApproval("acct-1", "run-appr-1", approved = true)
            assertTrue("expected agent.approval.decide Ready, got $decided", decided is ClientResult.Ready)
            assertEquals("approved", (decided as ClientResult.Ready).value.decision)
        } finally {
            client.close()
        }
    }

    @Test
    fun canonicalDirectConversationIdAndMlsPrefixAttachmentNormalization() = runTest(timeout = 5.seconds) {
        // DirectConversationId derives deterministic canonical "dm:<base64url(blake3)>" symmetrically, never UUID v4.
        val uuidV4Regex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
        val rootAlice = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 0x11 })
        val rootBob = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 0x22 })
        val rootBobMutated = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 0x23 })
        val idAb = requireNotNull(DirectConversationId.derive(rootAlice, rootBob))
        val idBa = requireNotNull(DirectConversationId.derive(rootBob, rootAlice))
        val idMutated = requireNotNull(DirectConversationId.derive(rootAlice, rootBobMutated))
        assertTrue(idAb.startsWith("dm:"))
        assertEquals("canonical DM ID must be symmetric across peer ordering", idAb, idBa)
        assertFalse("must never invent a random UUID v4", uuidV4Regex.matches(idAb.removePrefix("dm:")))
        // Negative control: mutating 1 byte in peer root MUST produce a distinct canonical DM ID, and non-canonical roots fail closed (null).
        assertNotEquals(idAb, idMutated)
        assertNull(DirectConversationId.derive("not-an-anchor", rootBob))
        assertNull(DirectConversationId.derive(rootAlice, rootAlice))

        // DefaultMlsGroupRepository normalizes "mls:<group_id>" for group media/file prepare + send.
        val capturedPrepareGroupIds = mutableListOf<String>()
        val capturedSendGroupIds = mutableListOf<String>()
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                val body = frame["body"]?.jsonObject ?: buildJsonObject {}
                when (method) {
                    "attachment.enable" -> okFrame(method, buildJsonObject { put("enabled", true) })
                    "attachment.prepare.begin" -> {
                        assertEquals("group", body["kind"]?.jsonPrimitive?.content)
                        capturedPrepareGroupIds += body.getValue("group_id").jsonPrimitive.content
                        okFrame(
                            method,
                            buildJsonObject {
                                put("prepare_id", "prep-mls-1")
                                put("state", "accepting")
                                put("generation", 1L)
                                put("max_chunk", 65_536L)
                            }
                        )
                    }
                    "attachment.prepare.chunk" -> okFrame(method, buildJsonObject { put("offset", 4L) })
                    "attachment.prepare.finish" -> okFrame(method, buildJsonObject { put("state", "committed") })
                    "group.send" -> {
                        capturedSendGroupIds += body.getValue("group_id").jsonPrimitive.content
                        okFrame(
                            method,
                            buildJsonObject {
                                put("post_id", "post-att-1")
                                put("state", "sent")
                                put("log_seq", 9L)
                            }
                        )
                    }
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val tempDir: File = Files.createTempDirectory("mls-att").toFile()
        val client = (CoreClient.open(abi, "/test/case-17", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client }, downloadRoot = tempDir)
            val prep = repo.prepareGroupFile(
                account = "acct-1",
                groupId = "mls:grp-alpha-9",
                fileName = "photo.png",
                mime = "image/png",
                bytes = byteArrayOf(1, 2, 3, 4),
                width = 64,
                height = 64,
                animated = false,
                thumbnail = null
            )
            assertTrue("expected prepareGroupFile Ready for mls:<group_id>, got $prep", prep is ClientResult.Ready)
            val sendRes = repo.sendWithPrepares(
                account = "acct-1",
                groupId = "mls:grp-alpha-9",
                prepareIds = listOf((prep as ClientResult.Ready).value),
                text = "caption",
                replyTo = null,
                mentions = emptyList()
            )
            assertTrue("expected sendWithPrepares Ready for mls:<group_id>, got $sendRes", sendRes is ClientResult.Ready)
            assertEquals(listOf("grp-alpha-9"), capturedPrepareGroupIds)
            assertEquals(listOf("grp-alpha-9"), capturedSendGroupIds)
        } finally {
            client.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun round15SecondaryDeviceAgentUnionAndMlsBackpressureRetryPreserveIdempotencyAndFailClosed() = runTest(timeout = 10.seconds) {
        // 1. When secondary device `contact.list` omits `ai_flag` on a hosted agent row,
        // `agent.list` union promotes `ai = true` across both ContactDirectoryRepository and PeerDirectory,
        // while keeping normal human contacts `ai = false` (negative control).
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                when (method) {
                    "contact.list" -> okFrame(
                        method,
                        buildJsonObject {
                            put(
                                "contacts",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("link_id", "link-bot")
                                            put("principal_id", "rfp1bot")
                                            put("display_name", "QA-Bot-R4")
                                            put("state", "accepted")
                                            put("blocked", false)
                                            put("verified", true)
                                            put("root_commitment", "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY")
                                        }
                                    )
                                    add(
                                        buildJsonObject {
                                            put("link_id", "link-human")
                                            put("principal_id", "rfp1human")
                                            put("display_name", "Alice Human")
                                            put("state", "accepted")
                                            put("blocked", false)
                                            put("verified", true)
                                            put("root_commitment", "dZJZneH8KvI1gUEhTdk_GFxprXrAMZGXppGU8nEXBI4")
                                        }
                                    )
                                }
                            )
                        }
                    )
                    "agent.list" -> okFrame(
                        method,
                        buildJsonObject {
                            put(
                                "page",
                                buildJsonObject {
                                    put(
                                        "records",
                                        buildJsonArray {
                                            add(
                                                buildJsonObject {
                                                    put("agent_anchor", "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY")
                                                    put("lifecycle", "U")
                                                    put("role", "assistant")
                                                    put(
                                                        "persona",
                                                        buildJsonObject {
                                                            put("name", "QA-Bot-R4")
                                                            put("avatar", "")
                                                            put("responsibility", "QA automation")
                                                        }
                                                    )
                                                    put(
                                                        "access",
                                                        buildJsonObject {
                                                            put("dm", "owner")
                                                            put("group_inviters", "owner")
                                                            put("allowed_humans", buildJsonArray {})
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    )
                                    put("journal_cursor", "j-1")
                                }
                            )
                        }
                    )
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/r15-agent-union", "a".repeat(64)) as CoreResult.Success).value
        try {
            val transport = SdkRepositoryTransport { client }
            val agents = DefaultAgentDirectoryRepository(transport)
            val contacts = DefaultContactDirectoryRepository(transport, agents = agents)
            val peers = PeerDirectory(contacts, agents = agents)
            val page = (contacts.contactPage("acct-1", ContactListScope.ACCEPTED) as ClientResult.Ready).value
            assertTrue(page.rows.first { it.principal == "rfp1bot" }.ai)
            assertFalse(page.rows.first { it.principal == "rfp1human" }.ai)
            val peerMap = peers.peers(
                "acct-1",
                setOf(
                    "8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY",
                    "dZJZneH8KvI1gUEhTdk_GFxprXrAMZGXppGU8nEXBI4"
                )
            )
            assertEquals(true, peerMap["8RhfVrE9rW-zBDb9h6619zbtl9N0CGQNLY32D-Ay1vY"]?.ai)
            assertEquals(false, peerMap["dZJZneH8KvI1gUEhTdk_GFxprXrAMZGXppGU8nEXBI4"]?.ai)
        } finally {
            client.close()
        }

        // 2. DefaultMlsGroupRepository retries `account_command_backpressure` across
        // SecretBody RPCs (`prepareBegin`, `prepareChunk`, `prepareFinish`, `sendWithPrepares`, `reactPost`)
        // while preserving identical `operation_id` and failing closed when backpressure persists past budget.
        var beginCalls = 0
        var chunkCalls = 0
        var finishCalls = 0
        var sendCalls = 0
        var reactCalls = 0
        var alwaysFailReact = false
        val sendOpIds = mutableListOf<String>()
        val reactOpIds = mutableListOf<String>()
        val mlsAbi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame.getValue("method").jsonPrimitive.content
                val opId = frame["operation_id"]?.jsonPrimitive?.content.orEmpty()
                when (method) {
                    "attachment.enable" -> okFrame(method, buildJsonObject { put("enabled", true) })
                    "attachment.prepare.begin" -> {
                        beginCalls += 1
                        if (beginCalls == 1) {
                            refusedFrame(method, "account_command_backpressure", status = 14)
                        } else {
                            okFrame(
                                method,
                                buildJsonObject {
                                    put("prepare_id", "prep-bp-1")
                                    put("state", "accepting")
                                    put("generation", 1L)
                                    put("max_chunk", 65_536L)
                                }
                            )
                        }
                    }
                    "attachment.prepare.chunk" -> {
                        chunkCalls += 1
                        if (chunkCalls == 1) {
                            refusedFrame(method, "account_command_backpressure", status = 14)
                        } else {
                            val dataB64 = frame["body"]?.jsonObject?.get("data_base64")?.jsonPrimitive?.content.orEmpty()
                            assertTrue("retried SecretBody chunk must still carry non-empty base64 data", dataB64.isNotEmpty())
                            okFrame(method, buildJsonObject { put("offset", 4L) })
                        }
                    }
                    "attachment.prepare.finish" -> {
                        finishCalls += 1
                        if (finishCalls == 1) {
                            refusedFrame(method, "account_command_backpressure", status = 14)
                        } else {
                            okFrame(method, buildJsonObject { put("state", "committed") })
                        }
                    }
                    "group.send" -> {
                        sendCalls += 1
                        sendOpIds += opId
                        if (sendCalls < 3) {
                            refusedFrame(method, "account_command_backpressure", status = 14)
                        } else {
                            okFrame(
                                method,
                                buildJsonObject {
                                    put("post_id", "post-bp-1")
                                    put("state", "sent")
                                    put("log_seq", 42L)
                                }
                            )
                        }
                    }
                    "group.message.react" -> {
                        reactCalls += 1
                        reactOpIds += opId
                        if (alwaysFailReact || reactCalls < 3) {
                            refusedFrame(method, "account_command_backpressure", status = 14)
                        } else {
                            okFrame(
                                method,
                                buildJsonObject {
                                    put("post_id", "post-bp-1")
                                    put("log_seq", 43L)
                                    put("reactions", buildJsonArray {})
                                }
                            )
                        }
                    }
                    else -> okFrame(method, buildJsonObject {})
                }
            }
        }
        val tempDir: File = Files.createTempDirectory("mls-bp").toFile()
        val mlsClient = (CoreClient.open(mlsAbi, "/test/r15-mls-bp", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { mlsClient },
                downloadRoot = tempDir,
                pause = {}
            )
            val prepRes = repo.prepareGroupFile(
                account = "acct-1",
                groupId = "grp-bp",
                fileName = "doc1.pdf",
                mime = "application/pdf",
                bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46),
                width = null,
                height = null,
                animated = null,
                thumbnail = null
            )
            assertEquals(ClientResult.Ready("prep-bp-1"), prepRes)
            assertEquals(2, beginCalls)
            assertEquals(2, chunkCalls)
            assertEquals(2, finishCalls)

            val sendRes = repo.sendWithPrepares("acct-1", "grp-bp", listOf("prep-bp-1"), "PDF 1", null, emptyList())
            assertTrue("expected sendWithPrepares Ready after transient backpressure, got $sendRes", sendRes is ClientResult.Ready)
            assertEquals(3, sendCalls)
            assertEquals("retried group.send must reuse identical operation_id", 1, sendOpIds.toSet().size)

            val reactRes = repo.reactPost("acct-1", "grp-bp", "post-bp-1", "👍", remove = false)
            assertTrue("expected reactPost Ready after transient backpressure, got $reactRes", reactRes is ClientResult.Ready)
            assertEquals(3, reactCalls)
            assertEquals("retried group.message.react must reuse identical operation_id", 1, reactOpIds.toSet().size)

            // Negative control: persistent backpressure past retry budget fails closed as ClientResult.Failed(account_command_backpressure).
            reactCalls = 0
            reactOpIds.clear()
            alwaysFailReact = true
            val failedReact = repo.reactPost("acct-1", "grp-bp", "post-bp-1", "🔥", remove = false)
            assertTrue(failedReact is ClientResult.Failed)
            assertEquals(5, reactCalls)
            assertEquals(ClientProblem.ACCOUNT_COMMAND_BACKPRESSURE, (failedReact as ClientResult.Failed).problem.statusName)
        } finally {
            mlsClient.close()
            tempDir.deleteRecursively()
        }
    }
}
