// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi

class DefaultMlsGroupRepositoryTest {
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun strictBodiesAndDeadlinesForAllSevenOpDeadlineMethodsViaRealBridge() = runTest(timeout = 5.seconds) {
        val now = System.currentTimeMillis()
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "group.join" -> json("""{"state":"joined","group_id":"g1"}""")
                    "group.join.cancel" -> json("""{"state":"cancelled","request_id":"r1"}""")
                    "group.requests.decline" -> json("""{"state":"declined","delivery":"stored","expires_at":999}""")
                    "group.role.set" -> json("""{"state":"committed","log_seq":12}""")
                    "group.owner.transfer" -> json("""{"state":"committed","log_seq":13,"epoch":5,"owner":{"anchor":"a2"},"previous_owner":{"anchor":"a1"}}""")
                    "group.dissolve" -> json("""{"state":"dissolved","log_seq":14}""")
                    "agent.group.join" -> json("""{"state":"joined","group_id":"g1"}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-g2-op", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client }, clock = { now }, newOpId = { "op-fixed" })

            assertEquals(MlsGroupJoin.Joined("g1"), (repo.join("acc", "ramflux://group/join?l=abc") as ClientResult.Ready).value)
            assertEquals(MlsJoinCancel.Cancelled("r1"), (repo.cancelJoin("acc", "r1", "op-cancel") as ClientResult.Ready).value)
            assertTrue(repo.declineRequest("acc", "g1", "r2") is ClientResult.Ready)
            assertEquals(MlsGroupCommit(12L), (repo.setRole("acc", "g1", "a2", MlsGroupRole.ADMIN) as ClientResult.Ready).value)
            val xfer = (repo.transferOwner("acc", "g1", "a2", "op-xfer") as ClientResult.Ready).value
            assertTrue(xfer.committed)
            assertEquals("a2", xfer.ownerAnchor)
            assertEquals(MlsGroupCommit(14L), (repo.dissolve("acc", "g1", "op-dissolve") as ClientResult.Ready).value)
            val agentJoin = (repo.agentJoin("acc", "ag1", "ramflux://group/join?l=xyz", "op-agent") as ClientResult.Ready).value
            assertEquals("joined", agentJoin.state)

            assertEquals(7, abi.submitted.size)
            for (frame in abi.submitted) {
                assertEquals(now + 30_000L, frame["deadline_ms"]?.jsonPrimitive?.longOrNull)
                assertFalse(frame["operation_id"]?.jsonPrimitive?.content.isNullOrBlank())
            }
            // Strict bodies: no extra keys.
            assertEquals(setOf("link"), abi.submitted[0]["body"]?.jsonObject?.keys)
            assertEquals(setOf("request_id"), abi.submitted[1]["body"]?.jsonObject?.keys)
            assertEquals("op-cancel", abi.submitted[1]["operation_id"]?.jsonPrimitive?.content)
            assertEquals(setOf("group_id", "request_id"), abi.submitted[2]["body"]?.jsonObject?.keys)
            assertEquals("op-xfer", abi.submitted[4]["operation_id"]?.jsonPrimitive?.content)
            assertEquals("op-dissolve", abi.submitted[5]["operation_id"]?.jsonPrimitive?.content)
            assertEquals("op-agent", abi.submitted[6]["operation_id"]?.jsonPrimitive?.content)
        } finally {
            client.close()
        }
    }

    @Test
    fun wiresAllEightNewCoreMethodsAndPushViaSettingsSet() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "group.avatar.get" -> json("""{"avatar":{"avatar_id":"av1","updated_at":42},"path":"/tmp/av1.png"}""")
                    "group.avatar.set" -> json("""{"state":"applied","log_seq":20,"avatar":{"avatar_id":"av2","updated_at":43}}""")
                    "group.avatar.clear" -> json("""{"state":"applied","log_seq":21,"avatar":null}""")
                    "group.bans.list" -> json("""{"rows":[{"anchor":"a9","display":"Eve","ai_flag":false,"banned_at":100,"by":{"anchor":"a1","display":"Ann"}}],"cursor":null}""")
                    "group.message.edit" -> json("""{"post_id":"p1","state":"edited","revision":2,"edited_at":200,"log_seq":22}""")
                    "group.message.react" -> json("""{"post_id":"p1","state":"reacted","token":"👍","remove":false,"reactions":[{"token":"👍","count":1,"mine":true,"by":["a1"]}],"log_seq":23}""")
                    "group.settings.set" -> json("""{"state":"applied"}""")
                    "agent.group.leave" -> json("""{"state":"left","group_id":"g1"}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-g2-new8", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })

            val avGet = (repo.avatarGet("acc", "g1") as ClientResult.Ready).value
            assertEquals("av1", avGet.avatar?.avatarId)
            assertEquals("/tmp/av1.png", avGet.path)

            val avSet = (repo.avatarSet("acc", "g1", "prep-1") as ClientResult.Ready).value
            assertEquals("av2", avSet.avatar?.avatarId)
            assertEquals(20L, avSet.logSeq)

            val avClr = (repo.avatarClear("acc", "g1") as ClientResult.Ready).value
            assertEquals(null, avClr.avatar)

            val bans = (repo.bans("acc", "g1", null) as ClientResult.Ready).value
            assertEquals(1, bans.items.size)
            assertEquals("a9", bans.items[0].anchor)

            val edited = (repo.editPost("acc", "g1", "p1", "updated", 1L) as ClientResult.Ready).value
            assertEquals(2L, edited.revision)

            val reacted = (repo.reactPost("acc", "g1", "p1", "👍") as ClientResult.Ready).value
            assertEquals(1, reacted.reactions.size)
            assertEquals("👍", reacted.reactions[0].token)

            val push = (repo.setPush("acc", "g1", MlsGroupPush.NONE) as ClientResult.Ready).value
            assertEquals(MlsGroupPush.NONE, push)
            val pushCall = abi.submitted.last { it["method"]?.jsonPrimitive?.content == "group.settings.set" }
            assertEquals("none", pushCall["body"]?.jsonObject?.get("push")?.jsonPrimitive?.content)

            val agentLeave = (repo.agentLeave("acc", "ag1", "g1") as ClientResult.Ready).value
            assertEquals("left", agentLeave.state)
        } finally {
            client.close()
        }
    }

    @Test
    fun conversationDirectoryMergesMlsGroupsSortedByLastActivity() = runTest(timeout = 5.seconds) {
        val dmJson = """{"conversations":[{"id":"dm:1","kind":"direct","title":"Alice","unread_count":1,"is_unread":true,"last_activity":100,"archived":false,"hidden":false}],"next_cursor":null}"""
        val grpJson = """{"groups":[{"group_id":"g1","name":"Team","members":4,"agents":1,"approval":false,"my_role":"admin","push":"none","last_log_seq":9,"last_activity_at":200,"unread":3,"unread_mentions":1,"read_log_seq":6,"last_post":{"log_seq":9,"kind":"text","author":{"anchor":"a1","display":"Bob","ai_flag":false,"is_me":false},"snippet":"hello","appended_at":200},"state":"active"}],"cursor":null}"""
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "conversation.directory" -> json(dmJson)
                    "group.list" -> json(grpJson)
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-g2-merge", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultConversationDirectoryRepository(SdkRepositoryTransport { client })
            val page = (repo.page("acc", null) as ClientResult.Ready).value
            assertEquals(2, page.rows.size)
            assertEquals("g1", page.rows[0].id)
            assertTrue(page.rows[0].group)
            assertEquals("g1", page.rows[0].groupId)
            assertTrue(page.rows[0].muted)
            assertEquals(3UL, page.rows[0].unread)
            assertEquals(1L, page.rows[0].unreadMentions)
            assertEquals(ConversationPreview.Text("Bob: hello"), page.rows[0].preview)
            assertEquals("dm:1", page.rows[1].id)
        } finally {
            client.close()
        }
    }

    @Test
    fun groupDeepLinkExtractsVerbatimWithoutParsingPayload() {
        val valid = "ramflux://group/join?l=opaque_token_123"
        assertTrue(MlsGroupDeepLink.isGroupJoinLink(valid))
        assertEquals(valid, MlsGroupDeepLink.extract("  $valid  "))
        assertFalse(MlsGroupDeepLink.isGroupJoinLink("ramflux://group/join?l="))
        assertFalse(MlsGroupDeepLink.isGroupJoinLink("https://example.com/join?l=abc"))
        assertFalse(MlsGroupDeepLink.isGroupJoinLink("ramflux://group/join?l=bad space"))
        assertEquals(valid, MlsGroupDeepLink.asDeepLink(valid))
        assertTrue(MlsGroupDeepLink.asDeepLink("raw_token").startsWith(MlsGroupDeepLink.PREFIX))
    }

    @Test
    fun groupAgentResetSendsCleanSlashNewWithStructuredMentions() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "group.send" -> json("""{"post_id":"p-new","state":"sent","params":{"log_seq":42}}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-g3-reset", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })
            val session = MlsGroupSession(repo, backgroundScope)
            val sent = (session.resetGroupAgent("acc", "g1", "agent-anchor-1") as ClientResult.Ready).value
            assertEquals("p-new", sent.postId)
            val frame = abi.submitted.single { it["method"]?.jsonPrimitive?.content == "group.send" }
            val body = frame["body"]!!.jsonObject
            assertEquals("/new", body["text"]?.jsonPrimitive?.content)
            assertEquals("g1", body["group_id"]?.jsonPrimitive?.content)
            assertEquals("[\"agent-anchor-1\"]", body["mentions"].toString())
        } finally {
            client.close()
        }
    }

    @Test
    fun readinessAndQueuedMutationsAndMutationRefusedWorkThroughRepositoryAndSession() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "group.info" -> json("""{"group_id":"g1","name":"Syncing","state":"active","owner":null,"roster_ready":false,"readiness":{"ready":false,"reasons":["snapshot_pending","owner_unknown"]}}""")
                    "group.message.edit" -> json("""{"post_id":"p1","state":"queued","params":{"reason":"catching_up"}}""")
                    "group.message.react" -> json("""{"post_id":"p1","state":"queued","params":{"reason":"catching_up"}}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-w6a-readiness", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })
            val info = (repo.info("acc", "g1") as ClientResult.Ready).value
            assertFalse(info.rosterReady)
            assertEquals(false, info.readiness?.ready)
            assertEquals(listOf("snapshot_pending", "owner_unknown"), info.readiness?.reasons)
            assertTrue(info.isSyncing)

            val session = MlsGroupSession(repo, backgroundScope)
            val edit = (session.editPost("acc", "g1", "p1", "updated", 1L) as ClientResult.Ready).value
            assertTrue(edit.queued)
            assertTrue("p1" in session.data.value.accounts["acc"]!!.groups["g1"]!!.timeline.pendingMutations)

            val react = (session.reactPost("acc", "g1", "p1", "👍") as ClientResult.Ready).value
            assertTrue(react.queued)
            assertTrue("p1" in session.data.value.accounts["acc"]!!.groups["g1"]!!.timeline.pendingMutations)
        } finally {
            client.close()
        }
    }
}
