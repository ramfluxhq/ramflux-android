// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.bouncycastle.crypto.digests.Blake3Digest
import org.junit.Assert.assertArrayEquals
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

    @Test
    fun prepareGroupFileEnablesAttachmentsStreamsBase64UrlChunksAndFinishesWithBlake3Digest() = runTest(timeout = 5.seconds) {
        // Includes 0xFB/0xFF/0xFE/0x3F bytes so standard Base64 would contain `+`, `/`, and `=` whereas unpadded Base64URL uses `-`/`_`.
        val payload = ByteArray(140_005) { i ->
            when (i % 5) {
                0 -> 0xFB.toByte()
                1 -> 0xFF.toByte()
                2 -> 0xFE.toByte()
                3 -> 0x3F.toByte()
                else -> (i and 0xFF).toByte()
            }
        }
        val expectedDigest = Blake3Digest().let { digest ->
            digest.update(payload, 0, payload.size)
            ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }.joinToString("") { "%02x".format(it) }
        }
        var beginCount = 0
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.prepare.begin" -> {
                        beginCount += 1
                        when (beginCount) {
                            1 -> json("""{"prepare_id":"prep-1","generation":3,"state":"accepting","max_chunk":524288}""")
                            2 -> json("""{"prepare_id":"prep-abc","generation":2,"state":"accepting","max_chunk":524288}""")
                            3 -> json("""{"prepare_id":"prep-reused","generation":4,"state":"accepted","max_chunk":524288}""")
                            else -> json("""{"prepare_id":"prep-fenced","generation":5,"state":"fenced","max_chunk":524288}""")
                        }
                    }
                    "attachment.prepare.chunk" -> json("""{"prepare_id":"prep-1","generation":3,"state":"accepting","accepted_through":65536}""")
                    "attachment.prepare.finish" -> json("""{"prepare_id":"prep-1","generation":3,"state":"accepted"}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-prepare", "a".repeat(64)) as CoreResult.Success).value
        try {
            var opCounter = 0
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client }, newOpId = { "op-${++opCounter}" })

            val prepared = (repo.prepareGroupFile("acc-1", "g1", "photo.bin", "application/octet-stream", payload) as ClientResult.Ready).value
            assertEquals("prep-1", prepared)

            val methods = abi.submitted.map { it["method"]?.jsonPrimitive?.content }
            assertEquals(
                listOf(
                    "attachment.enable",
                    "attachment.prepare.begin",
                    "attachment.prepare.chunk",
                    "attachment.prepare.chunk",
                    "attachment.prepare.chunk",
                    "attachment.prepare.finish",
                ),
                methods,
            )
            assertEquals(true, abi.submitted[0]["body"]?.jsonObject?.get("from_node")?.jsonPrimitive?.booleanOrNull)

            val beginBody = abi.submitted[1]["body"]!!.jsonObject
            assertEquals("op-1", beginBody["operation_id"]?.jsonPrimitive?.content)
            assertEquals("group", beginBody["kind"]?.jsonPrimitive?.content)
            assertEquals("g1", beginBody["group_id"]?.jsonPrimitive?.content)
            assertEquals("photo.bin", beginBody["file_name"]?.jsonPrimitive?.content)
            assertEquals("application/octet-stream", beginBody["mime"]?.jsonPrimitive?.content)

            val chunkFrames = abi.submitted.subList(2, 5)
            val expectedOffsets = listOf(0L, 65_536L, 131_072L)
            val reassembled = ByteArrayOutputStream()
            chunkFrames.forEachIndexed { idx, frame ->
                val body = frame["body"]!!.jsonObject
                assertEquals(setOf("prepare_id", "generation", "offset", "data_base64"), body.keys)
                assertEquals("prep-1", body["prepare_id"]?.jsonPrimitive?.content)
                assertEquals(3L, body["generation"]?.jsonPrimitive?.longOrNull)
                assertEquals(expectedOffsets[idx], body["offset"]?.jsonPrimitive?.longOrNull)
                val encoded = body["data_base64"]!!.jsonPrimitive.content
                assertFalse("chunk must use base64url without '+'", '+' in encoded)
                assertFalse("chunk must use base64url without '/'", '/' in encoded)
                assertFalse("chunk must omit '=' padding", '=' in encoded)
                assertTrue("chunk should contain url-safe '-' or '_'", '-' in encoded || '_' in encoded)
                reassembled.write(Base64.getUrlDecoder().decode(encoded))
            }
            assertArrayEquals(payload, reassembled.toByteArray())

            val finishBody = abi.submitted[5]["body"]!!.jsonObject
            assertEquals("prep-1", finishBody["prepare_id"]?.jsonPrimitive?.content)
            assertEquals(3L, finishBody["generation"]?.jsonPrimitive?.longOrNull)
            assertEquals(payload.size.toLong(), finishBody["plaintext_length"]?.jsonPrimitive?.longOrNull)
            assertEquals(expectedDigest, finishBody["plaintext_digest"]?.jsonPrimitive?.content)

            // Second call for the same account reuses cached enablement and matches the official BLAKE3("abc") vector.
            val abcBytes = "abc".toByteArray(Charsets.UTF_8)
            val second = (repo.prepareGroupFile("acc-1", "g1", "abc.txt", "text/plain", abcBytes) as ClientResult.Ready).value
            assertEquals("prep-abc", second)
            assertEquals(1, abi.submitted.count { it["method"]?.jsonPrimitive?.content == "attachment.enable" })
            val abcFinish = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(2L, abcFinish["generation"]?.jsonPrimitive?.longOrNull)
            assertEquals(3L, abcFinish["plaintext_length"]?.jsonPrimitive?.longOrNull)
            assertEquals(
                "6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85",
                abcFinish["plaintext_digest"]?.jsonPrimitive?.content,
            )

            // Non-accepting replay (`state == "accepted"`) skips chunks and finish and returns prepare_id directly.
            val beforeReplay = abi.submitted.size
            val reused = (repo.prepareGroupFile("acc-1", "g1", "abc.txt", "text/plain", abcBytes) as ClientResult.Ready).value
            assertEquals("prep-reused", reused)
            assertEquals(
                listOf("attachment.prepare.begin"),
                abi.submitted.subList(beforeReplay, abi.submitted.size).map { it["method"]?.jsonPrimitive?.content },
            )

            // Fenced prepare fails closed instead of returning a dead prepare_id.
            val fenced = repo.prepareGroupFile("acc-1", "g1", "abc.txt", "text/plain", abcBytes)
            assertTrue(fenced is ClientResult.Failed)
            assertEquals("cancelled", (fenced as ClientResult.Failed).problem.statusName)
        } finally {
            client.close()
        }
    }

    @Test
    fun prepareGroupFileTreatsDuplicateOperationEnableAsEnabledAndCachesPerAccount() = runTest(timeout = 5.seconds) {
        val tempRoot = Files.createTempDirectory("mls-attach-dup").toFile()
        val payload = byteArrayOf(1, 2, 3, 4)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]!!.jsonPrimitive.content
                when (method) {
                    "attachment.enable" -> CoreMock.refused(method, "duplicate_operation")
                    "attachment.prepare.begin" -> CoreMock.ok(
                        method,
                        json("""{"prepare_id":"prep-dup","generation":1,"state":"accepting","max_chunk":524288}"""),
                    )
                    "attachment.prepare.chunk" -> CoreMock.ok(method, json("""{"accepted_through":4}"""))
                    "attachment.prepare.finish" -> CoreMock.ok(method, json("""{"prepare_id":"prep-dup","state":"accepted"}"""))
                    "attachment.import.begin" -> CoreMock.ok(
                        method,
                        json("""{"import_id":"imp-dup","generation":1,"state":"ready","plaintext_length":4}"""),
                    )
                    "attachment.import.read" -> CoreMock.ok(
                        method,
                        json("""{"offset":0,"bytes":"$encoded","eof":true}"""),
                    )
                    "attachment.import.finish" -> CoreMock.ok(method, json("""{"import_id":"imp-dup","state":"finished"}"""))
                    else -> CoreMock.ok(method, json("""{}"""))
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-dup", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { client },
                newOpId = { "op-dup" },
                downloadRoot = tempRoot,
                pause = {},
            )

            val prepared = (repo.prepareGroupFile("acc-dup", "g1", "a.bin", "application/octet-stream", payload) as ClientResult.Ready).value
            assertEquals("prep-dup", prepared)
            val importedPath = (repo.importGroupAttachment("acc-dup", "g1", "p1", 0, fileName = "a.bin") as ClientResult.Ready).value
            val importedFile = File(importedPath)
            assertTrue("imported path must be a real file on disk", importedFile.isFile)
            assertArrayEquals(payload, importedFile.readBytes())

            // Enabled once for acc-dup despite duplicate_operation; cached on subsequent import.
            assertEquals(1, abi.submitted.count { it["method"]?.jsonPrimitive?.content == "attachment.enable" })
        } finally {
            client.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun importGroupAttachmentPollsStreamsMultiChunkBase64UrlWritesAtomicFileCachesAndFinishes() = runTest(timeout = 5.seconds) {
        val tempRoot = Files.createTempDirectory("mls-attach-import").toFile()
        // Includes 0xFB/0xFF/0xFE/0x3F bytes so unpadded Base64URL uses `-`/`_` across 3 chunks (> 128 KiB).
        val pngPayload = ByteArray(140_005) { i ->
            when (i % 5) {
                0 -> 0xFB.toByte()
                1 -> 0xFF.toByte()
                2 -> 0xFE.toByte()
                3 -> 0x3F.toByte()
                else -> (i and 0xFF).toByte()
            }
        }
        val pdfPayload = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF\n".toByteArray(Charsets.UTF_8)
        var statusPollCount = 0
        var activePayload = pngPayload
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]!!.jsonPrimitive.content
                val body = frame["body"]!!.jsonObject
                when (method) {
                    "attachment.enable" -> CoreMock.ok(method, json("""{"enabled":true,"source":"node","authority_generation":1}"""))
                    "attachment.import.begin" -> {
                        val idx = body["index"]!!.jsonPrimitive.longOrNull
                        activePayload = if (idx == 2L) pngPayload else pdfPayload
                        statusPollCount = 0
                        CoreMock.ok(
                            method,
                            json(
                                """{"import_id":"imp-$idx","generation":3,"state":"pending","plaintext_length":${activePayload.size}}""",
                            ),
                        )
                    }
                    "attachment.import.status" -> {
                        statusPollCount += 1
                        val nextState = if (statusPollCount == 1) "downloading" else "ready"
                        CoreMock.ok(
                            method,
                            json(
                                """{"import_id":"${body["import_id"]!!.jsonPrimitive.content}","generation":3,"state":"$nextState","plaintext_length":${activePayload.size}}""",
                            ),
                        )
                    }
                    "attachment.import.read" -> {
                        val offset = body["offset"]!!.jsonPrimitive.longOrNull!!.toInt()
                        val maxBytes = body["max_bytes"]!!.jsonPrimitive.longOrNull!!.toInt()
                        val end = minOf(offset + maxBytes, activePayload.size)
                        val slice = activePayload.copyOfRange(offset, end)
                        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(slice)
                        val eof = end >= activePayload.size
                        CoreMock.ok(method, json("""{"offset":$offset,"bytes":"$encoded","eof":$eof}"""))
                    }
                    "attachment.import.finish" -> CoreMock.ok(
                        method,
                        json("""{"import_id":"${body["import_id"]!!.jsonPrimitive.content}","state":"finished"}"""),
                    )
                    else -> CoreMock.ok(method, json("""{}"""))
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-import", "a".repeat(64)) as CoreResult.Success).value
        try {
            var opCounter = 0
            val pauses = mutableListOf<Long>()
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { client },
                newOpId = { "op-imp-${++opCounter}" },
                downloadRoot = tempRoot,
                pause = { pauses += it },
            )

            // 1. Multi-chunk PNG download: enable -> begin -> status(downloading -> ready) -> 3x read -> finish.
            val pngPath = (
                repo.importGroupAttachment(
                    account = "acc-imp",
                    groupId = "g1",
                    postId = "post-9",
                    index = 2,
                    fileName = "photo.png",
                    mime = "image/png",
                    expectedSize = pngPayload.size.toLong(),
                ) as ClientResult.Ready
            ).value
            val pngFile = File(pngPath)
            assertTrue("returned path must be a real file on disk, not an import id", pngFile.isFile)
            assertTrue("file must stay strictly under downloadRoot", pngFile.canonicalPath.startsWith(tempRoot.canonicalPath))
            assertTrue("PNG file must carry .png extension: $pngPath", pngPath.endsWith(".png"))
            assertFalse("must never return opaque import_id", pngPath == "imp-2")
            assertEquals(sha256(pngPayload), sha256(pngFile.readBytes()))
            assertEquals(listOf(250L, 250L), pauses)
            assertTrue("no .part staging files left behind", tempRoot.walkTopDown().none { it.name.endsWith(".part") })

            assertEquals(
                listOf(
                    "attachment.enable",
                    "attachment.import.begin",
                    "attachment.import.status",
                    "attachment.import.status",
                    "attachment.import.read",
                    "attachment.import.read",
                    "attachment.import.read",
                    "attachment.import.finish",
                ),
                abi.submitted.map { it["method"]?.jsonPrimitive?.content },
            )
            assertEquals(true, abi.submitted[0]["body"]?.jsonObject?.get("from_node")?.jsonPrimitive?.booleanOrNull)
            val importBody = abi.submitted[1]["body"]!!.jsonObject
            assertEquals("op-imp-1", importBody["operation_id"]?.jsonPrimitive?.content)
            assertEquals("g1", importBody["group_id"]?.jsonPrimitive?.content)
            assertEquals("post-9", importBody["post_id"]?.jsonPrimitive?.content)
            assertEquals(2L, importBody["index"]?.jsonPrimitive?.longOrNull)
            val readFrames = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "attachment.import.read" }
            assertEquals(listOf(0L, 65_536L, 131_072L), readFrames.map { it["body"]!!.jsonObject["offset"]!!.jsonPrimitive.longOrNull })
            readFrames.forEach { frame ->
                val b = frame["body"]!!.jsonObject
                assertEquals("imp-2", b["import_id"]?.jsonPrimitive?.content)
                assertEquals(3L, b["generation"]?.jsonPrimitive?.longOrNull)
                assertEquals(65_536L, b["max_bytes"]?.jsonPrimitive?.longOrNull)
            }
            val finishBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals("imp-2", finishBody["import_id"]?.jsonPrimitive?.content)

            // 2. Second call for the same attachment hits local disk cache with zero additional SDK calls.
            val beforeCacheHit = abi.submitted.size
            val cachedPath = (
                repo.importGroupAttachment(
                    account = "acc-imp",
                    groupId = "g1",
                    postId = "post-9",
                    index = 2,
                    fileName = "photo.png",
                    mime = "image/png",
                    expectedSize = pngPayload.size.toLong(),
                ) as ClientResult.Ready
            ).value
            assertEquals(pngPath, cachedPath)
            assertEquals(beforeCacheHit, abi.submitted.size)
            assertEquals(pngPath, repo.cachedGroupAttachment("acc-imp", "g1", "post-9", 2, "photo.png", "image/png", pngPayload.size.toLong()))

            // 3. PDF download with traversal filename still writes safely under downloadRoot with .pdf extension.
            val pdfPath = (
                repo.importGroupAttachment(
                    account = "acc-imp",
                    groupId = "g1",
                    postId = "post-9",
                    index = 3,
                    fileName = "../../etc/report.pdf",
                    mime = "application/pdf",
                    expectedSize = pdfPayload.size.toLong(),
                ) as ClientResult.Ready
            ).value
            val pdfFile = File(pdfPath)
            assertTrue(pdfFile.isFile)
            assertTrue(pdfFile.canonicalPath.startsWith(tempRoot.canonicalPath))
            assertTrue("PDF file must carry .pdf extension: $pdfPath", pdfPath.endsWith(".pdf"))
            assertEquals(sha256(pdfPayload), sha256(pdfFile.readBytes()))

            // 4. purgeAccount removes cached files for that account and clears attachment enablement.
            repo.purgeAccount("acc-imp")
            assertFalse(pngFile.exists())
            assertFalse(pdfFile.exists())
        } finally {
            client.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun importGroupAttachmentFailsClosedOnTerminalStatusAndMalformedReadChunkWithoutLeavingPartOrCorruptTarget() = runTest(timeout = 5.seconds) {
        val tempRoot = Files.createTempDirectory("mls-attach-import-neg").toFile()
        val firstChunk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(65_536) { 0x42 })
        var mode = "failed"
        var readCall = 0
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]!!.jsonPrimitive.content
                when (method) {
                    "attachment.enable" -> CoreMock.ok(method, json("""{"enabled":true,"source":"node","authority_generation":1}"""))
                    "attachment.import.begin" -> {
                        readCall = 0
                        val state = if (mode == "malformed_read") "ready" else "pending"
                        CoreMock.ok(method, json("""{"import_id":"imp-$mode","generation":1,"state":"$state","plaintext_length":100000}"""))
                    }
                    "attachment.import.status" -> CoreMock.ok(
                        method,
                        json("""{"import_id":"imp-$mode","generation":1,"state":"$mode"}"""),
                    )
                    "attachment.import.read" -> {
                        readCall += 1
                        if (readCall == 1) {
                            CoreMock.ok(method, json("""{"offset":0,"bytes":"$firstChunk","eof":false}"""))
                        } else {
                            CoreMock.ok(method, json("""{"offset":65536,"bytes":"not!valid+base64/==","eof":true}"""))
                        }
                    }
                    else -> CoreMock.ok(method, json("""{}"""))
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-import-neg", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { client },
                newOpId = { "op-$mode" },
                downloadRoot = tempRoot,
                pause = {},
            )

            for ((idx, terminal) in listOf("failed", "expired", "revoked", "cancelled").withIndex()) {
                mode = terminal
                val before = abi.submitted.size
                val res = repo.importGroupAttachment("acc-neg", "g1", "post-term", idx, fileName = "x.png", mime = "image/png")
                assertTrue("terminal status $terminal must fail closed", res is ClientResult.Failed)
                assertEquals(terminal, (res as ClientResult.Failed).problem.statusName)
                val statusCalls = abi.submitted.subList(before, abi.submitted.size)
                    .count { it["method"]?.jsonPrimitive?.content == "attachment.import.status" }
                assertEquals("terminal status $terminal must stop after single poll, never spin", 1, statusCalls)
                assertTrue("no .part or target files for $terminal", tempRoot.walkTopDown().none { it.isFile })
            }

            // Negative control: malformed Base64 on chunk 2 fails closed, cleans up .part, and leaves NO target file on disk.
            mode = "malformed_read"
            val bad = repo.importGroupAttachment("acc-neg", "g1", "post-bad", 0, fileName = "corrupt.png", mime = "image/png")
            assertTrue("malformed base64 chunk must fail closed", bad is ClientResult.Failed)
            assertTrue("must clean up .part and leave zero files on disk", tempRoot.walkTopDown().none { it.isFile })
        } finally {
            client.close()
            tempRoot.deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun attachmentEnableAuthorityUnavailableAbortsPrepareFallsThroughImportAndDoesNotCacheEnabled() = runTest(timeout = 5.seconds) {
        val tempRoot = Files.createTempDirectory("mls-attach-unavail").toFile()
        var allowEnable = false
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]!!.jsonPrimitive.content
                when (method) {
                    "attachment.enable" ->
                        if (allowEnable) CoreMock.ok(method, json("""{"enabled":true,"source":"node","authority_generation":1}"""))
                        else CoreMock.refused(method, "authority_unavailable")
                    "attachment.prepare.begin" -> CoreMock.ok(
                        method,
                        json("""{"prepare_id":"prep-ok","generation":1,"state":"accepting","max_chunk":524288}"""),
                    )
                    "attachment.prepare.chunk" -> CoreMock.ok(method, json("""{"accepted_through":3}"""))
                    "attachment.prepare.finish" -> CoreMock.ok(method, json("""{"prepare_id":"prep-ok","state":"accepted"}"""))
                    "attachment.import.begin" ->
                        if (allowEnable) CoreMock.ok(method, json("""{"import_id":"imp-ok","generation":1,"state":"pending"}"""))
                        else CoreMock.refused(method, "authority_unavailable")
                    else -> CoreMock.ok(method, json("""{}"""))
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-neg", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { client },
                newOpId = { "op-neg" },
                downloadRoot = tempRoot,
                pause = {},
            )

            val failPrepare = repo.prepareGroupFile("acc-fail", "g1", "a.txt", "text/plain", "abc".toByteArray())
            assertTrue(failPrepare is ClientResult.Failed)
            assertEquals("authority_unavailable", (failPrepare as ClientResult.Failed).problem.statusName)
            assertEquals(listOf("attachment.enable"), abi.submitted.map { it["method"]?.jsonPrimitive?.content })

            // Negative + R3 fall-through control: failure must NOT cache acc-fail as enabled; import retries attachment.enable,
            // falls through offline/authority_unavailable enable to attachment.import.begin, and surfaces importBegin refusal.
            val failImport = repo.importGroupAttachment("acc-fail", "g1", "p1", 0)
            assertTrue(failImport is ClientResult.Failed)
            assertEquals("authority_unavailable", (failImport as ClientResult.Failed).problem.statusName)
            assertEquals(
                listOf("attachment.enable", "attachment.enable", "attachment.import.begin"),
                abi.submitted.map { it["method"]?.jsonPrimitive?.content },
            )

            // Once relay authority becomes available, retry still calls attachment.enable (3rd time) and succeeds cleanly.
            allowEnable = true
            val okPrepare = (repo.prepareGroupFile("acc-fail", "g1", "a.txt", "text/plain", "abc".toByteArray()) as ClientResult.Ready).value
            assertEquals("prep-ok", okPrepare)
            assertEquals(3, abi.submitted.count { it["method"]?.jsonPrimitive?.content == "attachment.enable" })
        } finally {
            client.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun mlsGroupCardSurfaceMetadataPropagatesAndClearsOnTombstone() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                if (method == "group.history") {
                    json(
                        """{"posts":[
                            {"log_seq":10,"post_id":"p-card","author":{"anchor":"ag1","display":"OpsBot","ai_flag":true,"is_me":false},
                             "appended_at":1735000000000,"kind":"card","body":"{\"surfaceId\":\"qa_form_10\"}",
                             "surface_ref":"ref-card-10","surface_id":"qa_form_10","state":"sent"},
                            {"log_seq":11,"post_id":"p-broken","author":{"anchor":"ag1","display":"OpsBot","ai_flag":true,"is_me":false},
                             "appended_at":1735000001000,"kind":"card","body":"{bad","surface_ref":null,"surface_id":null,"state":"sent"}
                        ],"floor_log_seq":1,"last_log_seq":11,"more":false}""",
                    )
                } else {
                    null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-card-surface", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })
            val history = (repo.history("acc", "g1", null, null, 50) as ClientResult.Ready).value
            assertEquals(2, history.posts.size)
            assertEquals("ref-card-10", history.posts[0].surfaceRef)
            assertEquals("qa_form_10", history.posts[0].surfaceId)
            assertEquals(null, history.posts[0].text)
            assertEquals(null, history.posts[1].surfaceRef)
            assertEquals(null, history.posts[1].surfaceId)

            val window = MlsTimelineWindow().page(history, older = false, newestPage = true)
            val tombstoned = window.tombstone("p-card", 10L)
            val deleted = tombstoned.posts.first { it.postId == "p-card" }
            assertEquals(MlsGroupPostState.Deleted, deleted.state)
            assertEquals(null, deleted.surfaceRef)
            assertEquals(null, deleted.surfaceId)
        } finally {
            client.close()
        }
    }

    @Test
    fun importGroupAttachmentSurvivesSlowWanDownloadPastTenSecondsAndTimesOutAtThirtySeconds() = runTest(timeout = 5.seconds) {
        val tempRoot = Files.createTempDirectory("mls-attach-timeout").toFile()
        val payload = ByteArray(1024) { (it * 31 and 0xFF).toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        var pollsBeforeReady = 60
        var pollCount = 0
        val abi = FakeAbi().apply {
            frameFor = { frame ->
                val method = frame["method"]!!.jsonPrimitive.content
                val body = frame["body"]!!.jsonObject
                when (method) {
                    "attachment.enable" -> CoreMock.ok(method, json("""{"enabled":true,"source":"node","authority_generation":1}"""))
                    "attachment.import.begin" -> {
                        pollCount = 0
                        CoreMock.ok(
                            method,
                            json("""{"import_id":"imp-wan","generation":1,"state":"downloading","plaintext_length":${payload.size}}"""),
                        )
                    }
                    "attachment.import.status" -> {
                        pollCount += 1
                        val nextState = if (pollCount >= pollsBeforeReady) "ready" else "downloading"
                        CoreMock.ok(
                            method,
                            json(
                                """{"import_id":"${body["import_id"]!!.jsonPrimitive.content}","generation":1,"state":"$nextState","plaintext_length":${payload.size}}""",
                            ),
                        )
                    }
                    "attachment.import.read" -> CoreMock.ok(
                        method,
                        json("""{"offset":0,"bytes":"$encoded","eof":true}"""),
                    )
                    "attachment.import.finish" -> CoreMock.ok(
                        method,
                        json("""{"import_id":"${body["import_id"]!!.jsonPrimitive.content}","state":"finished"}"""),
                    )
                    else -> CoreMock.ok(method, json("""{}"""))
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-attach-wan", "a".repeat(64)) as CoreResult.Success).value
        try {
            val pauses = mutableListOf<Long>()
            val repo = DefaultMlsGroupRepository(
                SdkRepositoryTransport { client },
                newOpId = { "op-wan" },
                downloadRoot = tempRoot,
                pause = { pauses += it },
            )

            // Positive control: a 15-second WAN download (60 polls * 250ms, exceeding old 40-poll / 10s limit) succeeds.
            pollsBeforeReady = 60
            val ready = repo.importGroupAttachment(
                account = "acc-wan",
                groupId = "g1",
                postId = "post-slow-mp4",
                index = 0,
                fileName = "clip.mp4",
                mime = "video/mp4",
                expectedSize = payload.size.toLong(),
            )
            assertTrue("60-poll WAN download must succeed instead of failing at 10s: $ready", ready is ClientResult.Ready)
            val file = File((ready as ClientResult.Ready).value)
            assertTrue(file.isFile)
            assertEquals(sha256(payload), sha256(file.readBytes()))
            assertEquals(60, pauses.size)
            assertTrue(pauses.all { it == 250L })

            // Negative control: an import stuck in downloading forever still fails closed at 120 polls (30s).
            pauses.clear()
            pollsBeforeReady = Int.MAX_VALUE
            val timedOut = repo.importGroupAttachment(
                account = "acc-wan",
                groupId = "g1",
                postId = "post-stalled-mp4",
                index = 0,
                fileName = "stalled.mp4",
                mime = "video/mp4",
                expectedSize = payload.size.toLong(),
            )
            assertTrue("stalled download must fail closed with import_timeout", timedOut is ClientResult.Failed)
            assertEquals("import_timeout", (timedOut as ClientResult.Failed).problem.statusName)
            assertEquals(120, pauses.size)
            assertTrue("no .part files left after timeout", tempRoot.walkTopDown().none { it.name.endsWith(".part") })
        } finally {
            client.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun createAndSetDescriptionEnforceOneFieldPerCallMultilineUnicodeAndRejectControlOrOversizedInputs() = runTest(timeout = 5.seconds) {
        val abi = FakeAbi().apply {
            bodyFor = { method ->
                when (method) {
                    "group.create" -> json(
                        """{"group_id":"g-desc","invite":{"invite_id":"inv-1","link":"ramflux://group/join?l=abc","max_uses":100,"uses_left":100,"expires_at":999,"revoked":false}}""",
                    )
                    "group.settings.set" -> json("""{"state":"applied","log_seq":44}""")
                    else -> null
                }
            }
        }
        val client = (CoreClient.open(abi, "/test/mls-description-repo", "a".repeat(64)) as CoreResult.Success).value
        try {
            val repo = DefaultMlsGroupRepository(SdkRepositoryTransport { client })

            // 1. group.create with empty/whitespace description omits `"description"` key.
            assertTrue(repo.create("acc", "No Desc", true, "   \n  ") is ClientResult.Ready)
            val emptyCreateBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(setOf("name", "tier", "approval"), emptyCreateBody.keys)

            // 2. group.create with multiline description trims outer whitespace and preserves internal `\n`.
            assertTrue(repo.create("acc", "With Desc", true, "  Welcome!\nLine 2 • 群组  \n") is ClientResult.Ready)
            val descCreateBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(setOf("name", "tier", "approval", "description"), descCreateBody.keys)
            assertEquals("Welcome!\nLine 2 • 群组", descCreateBody["description"]?.jsonPrimitive?.content)

            // 3. Exact 512 Unicode scalar values (using 2-char UTF-16 emoji surrogate pairs -> 1024 UTF-16 chars, 512 code points!) succeeds.
            val emoji512 = "\uD83D\uDE80".repeat(512)
            assertEquals(1024, emoji512.length)
            assertEquals(512, MlsGroupDescription.codePoints(emoji512))
            val ok512 = repo.setDescription("acc", "g-desc", emoji512)
            assertTrue("512 Unicode scalar values must succeed: $ok512", ok512 is ClientResult.Ready)
            val set512Body = abi.submitted.last()["body"]!!.jsonObject
            // One-field-per-call rule: ONLY `group_id` and `description` (never `name`, `approval`, or `push`).
            assertEquals(setOf("group_id", "description"), set512Body.keys)
            assertEquals(emoji512, set512Body["description"]?.jsonPrimitive?.content)

            // 4. Clearing description to `""` sends `{"group_id": "g-desc", "description": ""}`.
            assertTrue(repo.setDescription("acc", "g-desc", "   ") is ClientResult.Ready)
            val clearBody = abi.submitted.last()["body"]!!.jsonObject
            assertEquals(setOf("group_id", "description"), clearBody.keys)
            assertEquals("", clearBody["description"]?.jsonPrimitive?.content)

            // 5. Negative controls: > 512 scalar values and NUL/control bytes fail closed with `bad_request` and zero frames sent.
            val submittedBeforeBad = abi.submitted.size
            val badInputs = listOf(
                "x".repeat(513),
                "\uD83D\uDE80".repeat(513),
                "hello\u0000world",
                "\u0000",
                "bell\u0007here",
                "esc\u001b[31m",
                "raw\rcr",
            )
            for (bad in badInputs) {
                val badCreate = repo.create("acc", "Bad", true, bad)
                assertTrue("create must fail closed for bad input", badCreate is ClientResult.Failed)
                assertEquals("bad_request", (badCreate as ClientResult.Failed).problem.statusName)

                val badSet = repo.setDescription("acc", "g-desc", bad)
                assertTrue("setDescription must fail closed for bad input", badSet is ClientResult.Failed)
                assertEquals("bad_request", (badSet as ClientResult.Failed).problem.statusName)
            }
            assertEquals("invalid descriptions must submit zero wire frames", submittedBeforeBad, abi.submitted.size)
        } finally {
            client.close()
        }
    }
}
