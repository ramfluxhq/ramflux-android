// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

/** The group directory over the MLS group methods (`docs/mls_sdk_methods.md`), through the real bridge. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupDirectoryDataTest {
    private class Oracle {
        val abi = FakeAbi()
        var ownRole = "owner"
        var logSeq = "7"
        /** Generated peers besides the own row; `group.members` pages them 200 at a time. */
        var peers = 1
        /** Answers `group.leave` with this refusal reason instead of `{state: left}`. */
        var leaveRefusal: String? = null

        init {
            abi.frameFor = { frame -> answer(frame) }
        }

        fun methods() = abi.submitted.map { it["method"]?.jsonPrimitive?.content }

        private fun answer(frame: JsonObject): JsonObject? {
            val method = frame.getValue("method").jsonPrimitive.content
            val body = frame["body"]?.jsonObject ?: JsonObject(emptyMap())
            val group = body["group_id"]?.jsonPrimitive?.content ?: "g"
            leaveRefusal?.takeIf { method == "group.leave" }?.let { return CoreMock.refused(method, it) }
            val reply = when (method) {
                "account.status" -> buildJsonObject {
                    put("local_account_id", "account"); put("principal_id", "own"); put("principal_commitment", "own-root")
                    put("device_id", "own-device"); put("local_device_authorized", true); put("authority_blocked", false)
                }
                "group.list" -> buildJsonObject { put("groups", buildJsonArray { add(info("g")) }); put("cursor", JsonNull) }
                "group.info" -> if (group == "g") info(group) else return CoreMock.refused(method, "not_found")
                "group.members" -> members(body["cursor"]?.jsonPrimitive?.content?.toInt() ?: 0)
                "group.requests.list" -> Json.parseToJsonElement(
                    """{"requests":[{"request_id":"r","anchor":"joiner","display":null,"requested_at":1000,"expires_at":2000000000000}],"cursor":null}"""
                ).jsonObject
                "group.create" -> Json.parseToJsonElement("""{"group_id":"new-group","invite":{"invite_id":"i","link":"opaque"}}""").jsonObject
                "group.history" -> Json.parseToJsonElement(
                    """{"posts":[""" +
                        """{"log_seq":9,"appended_at":9000,"kind":"membership","changes":[{"change":"joined","anchor":"peer-2"}]},""" +
                        """{"log_seq":8,"appended_at":8000,"kind":"text","post_id":"p8","author":{"anchor":"peer-1","display":"Peer 1","ai_flag":true,"is_me":false},"body":"hello","mentions":[],"state":"visible"}""" +
                        """],"floor_log_seq":1,"last_log_seq":9,"more":true}"""
                ).jsonObject
                "group.mark_read" -> buildJsonObject { put("state", "applied") }
                "group.send" -> Json.parseToJsonElement(
                    if (body["text"]?.jsonPrimitive?.content == "slow") {
                        """{"post_id":"p11","state":"rate_limited","params":{"bucket":"post","limit":10,"remaining":0,"first_day":false}}"""
                    } else {
                        """{"post_id":"p10","state":"queued","params":{"reason":"catching_up"}}"""
                    }
                ).jsonObject
                "group.leave" -> buildJsonObject { put("state", "left") }
                "group.member.remove", "group.role.set" -> buildJsonObject { put("state", "committed") }
                else -> return null
            }
            return CoreMock.ok(method, reply)
        }

        private fun info(group: String) = Json.parseToJsonElement(
            """{"group_id":"$group","name":"Actual name","tier":1000,"members":${peers + 1},"last_log_seq":$logSeq,"my_role":"$ownRole"}"""
        ).jsonObject

        private fun members(start: Int): JsonObject {
            val total = peers + 1
            val end = minOf(total, start + 200)
            return buildJsonObject {
                put("rows", buildJsonArray {
                    for (index in start until end) add(buildJsonObject {
                        if (index == 0) {
                            put("anchor", "own-anchor"); put("display", "Me"); put("role", ownRole); put("is_me", true)
                            put("devices", buildJsonArray { add("own-device") })
                        } else {
                            put("anchor", "peer-$index"); put("display", "Peer $index"); put("role", "member"); put("is_me", false)
                            put("ai_flag", index == 1); put("devices", buildJsonArray { add("peer-device-$index") })
                        }
                    })
                })
                if (end < total) put("cursor", end.toString()) else put("cursor", JsonNull)
            }
        }
    }

    private suspend fun TestScope.repository(oracle: Oracle, root: String, use: suspend (DefaultGroupDirectoryRepository) -> Unit) {
        val client = (CoreClient.open(oracle.abi, root, "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try { use(DefaultGroupDirectoryRepository(SdkRepositoryTransport { client })) } finally { client.close() }
    }

    @Test fun listDetailAndConversationReadTheMlsGroup() = runTest(timeout = 5.seconds) {
        val oracle = Oracle().apply { logSeq = "18446744073709551615" }
        repository(oracle, "/test/group-read") { repo ->
            val row = (repo.list("account") as ClientResult.Ready).value.single()
            assertEquals(GroupSummary("g", "Actual name", ULong.MAX_VALUE, 2), row)
            val detail = (repo.detail("account", "g") as ClientResult.Ready).value
            assertTrue(detail.canManage)
            assertEquals("own-anchor", detail.own.principal)
            assertTrue(detail.roster.last().ai)
            // The chat of an MLS group is the group itself, once group.info confirms it.
            assertEquals("g", (repo.conversation("account", "g") as ClientResult.Ready).value)
            assertTrue(repo.conversation("account", "other") is ClientResult.Failed)
        }
    }

    @Test fun aGroupChatReadsGroupHistoryInLogOrderAndSendsTextOnly() = runTest(timeout = 5.seconds) {
        val oracle = Oracle()
        val client = (CoreClient.open(oracle.abi, "/test/group-chat", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultMessageHistoryRepository(SdkRepositoryTransport { client })
            assertTrue(repo.groupHeader("account", "g", "other") is ClientResult.Failed)
            assertEquals(ConversationHeader("Actual name", "g"), (repo.groupHeader("account", "g", "g") as ClientResult.Ready).value)
            val page = (repo.page("account", "g", null) as ClientResult.Ready).value
            assertEquals("8", page.older)
            val (post, service) = page.rows.map { it as MessageSummary }
            assertEquals("p8", post.id); assertEquals("hello", post.text); assertEquals("Peer 1", post.senderName); assertTrue(post.senderAi)
            assertTrue(service.service); assertEquals("member_added", service.serviceAction)
            repo.page("account", "g", "8")
            assertEquals(8, oracle.abi.submitted.last()["body"]?.jsonObject?.get("before_log_seq")?.jsonPrimitive?.int)
            assertTrue(repo.markRead("account", "g", "p8") is ClientResult.Ready)
            assertEquals(8, oracle.abi.submitted.last()["body"]?.jsonObject?.get("log_seq")?.jsonPrimitive?.int)
            assertEquals("p10", (repo.send("account", "g", "hi", "send-op") as ClientResult.Ready).value.messageId)
            val send = oracle.abi.submitted.last()
            assertEquals("group.send", send["method"]?.jsonPrimitive?.content)
            assertEquals("send-op", send["operation_id"]?.jsonPrimitive?.content)
            assertEquals("rate_limited", (repo.send("account", "g", "slow", "slow-op") as ClientResult.Failed).problem.check)
            // Changing group posts arrives with batch GROUP-MLS-UI.
            assertTrue(repo.delete("account", "g", "p8", MessageDeleteScope.EVERYONE, "delete-op") is ClientResult.Unavailable)
            assertFalse(oracle.methods().any { it == "conversation.send" || it == "group.message.delete" })
        } finally { client.close() }
    }

    @Test fun removedMethodsAreNotCalledAndTheirControlsAreUnavailable() = runTest(timeout = 5.seconds) {
        val oracle = Oracle()
        repository(oracle, "/test/group-removed") { repo ->
            for (operation in listOf(GroupOperation.RENAME, GroupOperation.ADD, GroupOperation.ACCEPT, GroupOperation.DECLINE)) {
                assertTrue(repo.mutate("account", GroupChange(operation, "g", 7u, name = "New"), "op-${operation.name.lowercase()}") is ClientResult.Unavailable)
            }
            assertTrue(repo.invitations("account") is ClientResult.Unavailable)
            assertTrue(repo.invitationPage("account") is ClientResult.Unavailable)
            assertTrue(oracle.methods().isEmpty())
        }
    }

    @Test fun createLeaveAndMemberChangesUseTheMlsBodies() = runTest(timeout = 5.seconds) {
        val oracle = Oracle()
        repository(oracle, "/test/group-mutations") { repo ->
            val created = (repo.mutate("account", GroupChange(GroupOperation.CREATE, "new-group", name = "New"), "create-op") as ClientResult.Ready).value
            assertEquals("new-group", created.conversation)
            val create = oracle.abi.submitted.last()
            assertEquals("create-op", create["operation_id"]?.jsonPrimitive?.content)
            assertEquals(1000, create["body"]?.jsonObject?.get("tier")?.jsonPrimitive?.int)
            val member = (repo.detail("account", "g") as ClientResult.Ready).value.roster.last()
            assertTrue(repo.mutate("account", GroupChange(GroupOperation.ROLE, "g", 7u, member = member, role = GroupRole.ADMIN), "role-op") is ClientResult.Ready)
            val role = oracle.abi.submitted.last()
            assertEquals("group.role.set", role["method"]?.jsonPrimitive?.content)
            assertEquals("peer-1", role["body"]?.jsonObject?.get("anchor")?.jsonPrimitive?.content)
            assertNotNull(role["deadline_ms"])
            assertTrue(repo.mutate("account", GroupChange(GroupOperation.REMOVE, "g", 7u, member = member), "remove-op") is ClientResult.Ready)
            assertEquals("group.member.remove", oracle.methods().last())
        }
    }

    @Test fun aRateLimitedLeaveKeepsItsReasonCode() = runTest(timeout = 5.seconds) {
        val oracle = Oracle().apply { ownRole = "member"; leaveRefusal = "rate_limited" }
        repository(oracle, "/test/group-leave") { repo ->
            val result = repo.mutate("account", GroupChange(GroupOperation.LEAVE, "g", 7u), "leave-op") as ClientResult.Failed
            assertEquals("rate_limited", result.problem.check)
            assertEquals(listOf("group_id"), oracle.abi.submitted.last()["body"]?.jsonObject?.keys?.toList())
        }
    }

    @Test fun groupUpdatesUseTheMlsEventTopic() {
        assertFalse("*" in GROUP_TOPICS)
        assertEquals(listOf("group.event", "conversation.changed"), GROUP_TOPICS)
    }

    @Test fun pagedSdkListsAreFollowedIntoOneSnapshotOfWindowPages() = runTest(timeout = 20.seconds) {
        val oracle = Oracle().apply { peers = 450 }
        repository(oracle, "/test/group-pages") { repo ->
            val first = (repo.memberPage("account", "g") as ClientResult.Ready).value
            assertEquals(100, first.rows.size)
            assertEquals(GroupRole.OWNER, first.rows.first().role)
            var cursor = first.next
            var seen = first.rows.size
            while (cursor != null) {
                val page = (repo.memberPage("account", "g", cursor = cursor) as ClientResult.Ready).value
                seen += page.rows.size
                cursor = page.next
            }
            assertEquals(451, seen)
            assertEquals(3, oracle.methods().count { it == "group.members" })
            assertTrue(repo.memberPage("account", "g", cursor = "nonsense") is ClientResult.Failed)
            assertEquals(listOf("g"), (repo.groupPage("account") as ClientResult.Ready).value.rows.map { it.id })
            assertEquals(listOf("r"), (repo.requestPage("account", "g") as ClientResult.Ready).value.rows.map { it.id })
            assertTrue(repo.groupPage("account", "x".repeat(257)) is ClientResult.Failed)
        }
    }
}
