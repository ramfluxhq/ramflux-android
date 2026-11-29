// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class MediaDataTest {
    private val digest = {
        object : PlaintextDigest {
            var total = 0
            override fun update(bytes: ByteArray, offset: Int, length: Int) {
                total += length
            }
            override fun hex() = "d".repeat(64)
        }
    }

    @Test fun sendEnablesPreparesChunksFinishesAndSendsThePrepares() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.limits" -> json("""{"max_devices":64,"encoded_ceiling":60000}""")
                    "attachment.prepare.begin" -> json(
                        """{"prepare_id":"p1","generation":1,"max_chunk":524288,"state":"accepting","accepted_through":0}""",
                    )
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> json("""{"prepare_id":"p1","state":"accepted"}""")
                    "conversation.send" -> json("""{"message_id":"m","conversation_id":"c","delivery_state":"submitted"}""")
                    else -> json("{}")
                }
            }
        }
        val client = open(abi, "/test/media-send")
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, pause = {})
            val staged = java.io.File(repo.outbox("a"), "IMG_1.jpg").apply { writeBytes(ByteArray(600_000) { 7 }) }
            val states = mutableListOf<TransferState>()
            val thumbnail = MediaThumbnail("image/jpeg", 320, 180, ByteArray(100) { (it % 7).toByte() })
            val item = StagedMedia(staged, "IMG_1.jpg", "image/jpeg", 1280, 720, animated = false, thumbnail = thumbnail)
            val sent = repo.send("a", MediaDestination("c", null), "look", listOf(item), "op") {
                states += it
            }
            assertEquals("m", (sent as ClientResult.Ready).value.messageId)
            // The transfer-event subscription opens beside the calls; only the attachment calls are ordered.
            val calls = abi.submitted.filter { it["method"]?.jsonPrimitive?.content?.startsWith("bus.") != true }
            val methods = calls.map { it["method"]?.jsonPrimitive?.content }
            assertEquals(
                listOf(
                    "attachment.enable", "attachment.limits", "attachment.prepare.begin", "attachment.prepare.chunk",
                    "attachment.prepare.chunk", "attachment.prepare.finish", "conversation.send",
                ),
                methods,
            )
            val begin = calls[2]["body"]!!.jsonObject
            assertEquals("dm", begin["kind"]?.jsonPrimitive?.content)
            assertEquals("c", begin["peer"]?.jsonPrimitive?.content)
            assertEquals("op:0", begin["operation_id"]?.jsonPrimitive?.content)
            val secondChunk = calls[4]["body"]!!.jsonObject
            assertEquals(524_288L, secondChunk["offset"]?.jsonPrimitive?.long)
            val data = secondChunk["data_base64"]!!.jsonPrimitive.content
            assertFalse(data.contains('=') || data.contains('+') || data.contains('/'))
            val finish = calls[5]["body"]!!.jsonObject
            assertEquals(600_000L, finish["plaintext_length"]?.jsonPrimitive?.long)
            assertEquals("d".repeat(64), finish["plaintext_digest"]?.jsonPrimitive?.content)
            // Common rule 4.4: the sent pixel size, the still flag and the thumbnail made on this device.
            assertEquals(1280, finish["width"]?.jsonPrimitive?.int)
            assertEquals(720, finish["height"]?.jsonPrimitive?.int)
            assertEquals(false, finish["animated"]?.jsonPrimitive?.boolean)
            assertNull(finish["duration_ms"])
            val thumb = finish["thumbnail"]!!.jsonObject
            assertEquals("image/jpeg", thumb["mime_type"]?.jsonPrimitive?.content)
            assertEquals(320, thumb["width"]?.jsonPrimitive?.int)
            val encoded = thumb["encoded_image_base64"]!!.jsonPrimitive.content
            assertFalse(encoded.contains('='))
            assertArrayEquals(thumbnail.bytes, Base64.getUrlDecoder().decode(encoded))
            val send = calls[6]
            assertEquals("op", send["operation_id"]?.jsonPrimitive?.content)
            assertEquals("p1", send["body"]!!.jsonObject["prepares"]!!.jsonArray[0].jsonObject["prepare_id"]?.jsonPrimitive?.content)
            assertNull(send["body"]!!.jsonObject["media"])
            assertFalse(staged.exists())
            assertTrue(states.first() is TransferState.Preparing)
            assertEquals(TransferState.Uploading(null), states.last())
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun groupMediaPreparesForTheGroupIdAndSendsToTheConversationId() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.prepare.begin" -> json("""{"prepare_id":"p1","generation":1,"state":"accepting"}""")
                    "conversation.send" -> json("""{"message_id":"m","conversation_id":"conv-x","delivery_state":"submitted"}""")
                    else -> json("""{"state":"accepted"}""")
                }
            }
        }
        val client = open(abi, "/test/media-group")
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, pause = {})
            val staged = java.io.File(repo.outbox("a"), "f").apply { writeBytes(ByteArray(10)) }
            // A group made on desktop or the CLI: the conversation id is not the group id.
            repo.send("a", MediaDestination("conv-x", "group-y"), "", listOf(StagedMedia(staged, "f.bin", "application/pdf")), "op")
            val begin = abi.submitted.first { it["method"]?.jsonPrimitive?.content == "attachment.prepare.begin" }["body"]!!.jsonObject
            assertEquals("group", begin["kind"]?.jsonPrimitive?.content)
            assertEquals("group-y", begin["group_id"]?.jsonPrimitive?.content)
            assertNull(begin["peer"])
            val send = abi.submitted.first { it["method"]?.jsonPrimitive?.content == "conversation.send" }["body"]!!.jsonObject
            assertEquals("conv-x", send["conversation_id"]?.jsonPrimitive?.content)
            assertEquals("group-y", send["group_id"]?.jsonPrimitive?.content)
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun downloadPollsReadsOutStoresAndFinishesThenPurges() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        var polls = 0
        val exported = mutableListOf<String>()
        val plain = ByteArray(700_000) { (it % 251).toByte() }
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val body = frame["body"]?.jsonObject
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true}""")
                    "attachment.import.begin" -> json("""{"import_id":"i1","generation":1,"state":"pending","plaintext_length":700000}""")
                    "attachment.import.status" -> json(if (++polls < 2) """{"state":"pending"}""" else """{"state":"ready"}""")
                    "attachment.import.export" -> {
                        // The SDK writes the verified plaintext to the absolute path it was given.
                        exported += body!!["path"]!!.jsonPrimitive.content
                        File(exported.last()).writeBytes(plain)
                        json("""{"import_id":"i1","generation":1,"plaintext_length":700000}""")
                    }
                    "attachment.import.read" -> {
                        val offset = body!!["offset"]!!.jsonPrimitive.long.toInt()
                        val end = (offset + 524_288).coerceAtMost(plain.size)
                        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(plain.copyOfRange(offset, end))
                        json("""{"offset":$offset,"bytes":"$encoded","eof":${end == plain.size}}""")
                    }
                    else -> json("""{"import_id":"i1","state":"finished"}""")
                }
            }
        }
        val client = open(abi, "/test/media-import")
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, pause = {})
            val attachment = MediaAttachment("m", 0, MediaKind.FILE, "application/pdf", "report.pdf", 700_000, conversation = "c")
            assertNull(repo.localFile("a", attachment))
            val state = repo.download("a", attachment)
            val file = (state as TransferState.Ready).file
            assertArrayEquals(plain, file.readBytes())
            assertFalse(file.name.contains("report"))
            assertEquals("attachment.import.finish", abi.submitted.last()["method"]?.jsonPrimitive?.content)
            // A ready import is exported straight into the store path; nothing is read out through the bridge.
            assertEquals(listOf(file.absolutePath), exported)
            assertTrue(File(exported.single()).isAbsolute)
            assertTrue(abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.read" })
            assertTrue(repo.pendingDownloads("a").isEmpty())
            assertEquals(file, repo.localFile("a", attachment))
            assertEquals(700_000L, repo.usage("a"))
            // Forwarding copies the original into the outbox; the stored file stays where it was.
            val copy = repo.copyToOutbox("a", file, "report.pdf", "application/pdf")!!
            assertArrayEquals(plain, copy.file.readBytes())
            assertEquals(repo.outbox("a"), copy.file.parentFile)
            assertNull(repo.copyToOutbox("a", File(root, "missing"), "x", "application/pdf"))
            copy.file.delete()
            val storage = repo.storage("a")
            assertEquals(listOf(ConversationUsage("c", 700_000)), storage.conversations)
            assertEquals(700_000L, storage.total)
            // A staged file older than the prepare hard deadline is evicted; a fresh one stays.
            val stale = File(repo.outbox("a"), "stale").apply { writeBytes(ByteArray(10)) }
            stale.setLastModified(System.currentTimeMillis() - MediaRetention.OUTBOX_MAX_AGE_MS - 1_000)
            val fresh = File(repo.outbox("a"), "fresh").apply { writeBytes(ByteArray(5)) }
            assertEquals(10L, repo.evict("a", System.currentTimeMillis()))
            assertFalse(stale.exists())
            assertTrue(fresh.delete())
            repo.purgeConversation("a", "c")
            assertNull(repo.localFile("a", attachment))
            assertTrue(repo.storage("a").conversations.isEmpty())
            repo.download("a", attachment)
            repo.purge("a", "m")
            assertNull(repo.localFile("a", attachment))
            repo.purgeAccount("a")
            assertEquals(0L, repo.usage("a"))
            // A pin without export reads the file out instead.
            val older = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, pause = {}, hasMethod = { false })
            polls = 0
            assertArrayEquals(plain, (older.download("a", attachment) as TransferState.Ready).file.readBytes())
            assertTrue(abi.submitted.any { it["method"]?.jsonPrimitive?.content == "attachment.import.read" })
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun anExpiredImportLeaseStartsOnceMoreAndAnExpiredAttachmentDoesNot() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val body = frame["body"]?.jsonObject
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.import.begin" -> json("""{"import_id":"i2","generation":1,"state":"ready","plaintext_length":3}""")
                    "attachment.import.export" -> json("{}").also { File(body!!["path"]!!.jsonPrimitive.content).writeBytes(byteArrayOf(1, 2, 3)) }
                    else -> json("""{"enabled":true}""")
                }
            }
        }
        val client = open(abi, "/test/media-lease")
        try {
            // The first begin answers `expired`: the one-hour handle lease, while the attachment itself is still valid.
            val transport = Refusing(SdkRepositoryTransport { client }) { method, count -> "expired".takeIf { method == "attachment.import.begin" && count == 1 } }
            val repo = DefaultMediaRepository(transport, root, digest, pause = {}, now = { 1_000L })
            val open = MediaAttachment("m", 2, MediaKind.FILE, "application/pdf", "", 3, availableUntil = 5_000L, conversation = "c")
            assertTrue(repo.download("a", open) is TransferState.Ready)
            val begins = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "attachment.import.begin" }
            assertEquals(1, begins.size)
            assertTrue(begins.single()["body"]!!.jsonObject["operation_id"]!!.jsonPrimitive.content.endsWith(":2:1"))
            // Past the attachment's own expiry the same refusal is final: "no longer available".
            val late = Refusing(SdkRepositoryTransport { client }) { method, _ -> "expired".takeIf { method == "attachment.import.begin" } }
            val gone = MediaAttachment("n", 0, MediaKind.FILE, "application/pdf", "", 3, availableUntil = 500L, conversation = "c")
            assertEquals(TransferState.Expired, DefaultMediaRepository(late, root, digest, pause = {}, now = { 1_000L }).download("a", gone))
            assertEquals(1, late.counts["attachment.import.begin"])
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun aStoppedDownloadKeepsItsRecordForResumeUntilThePersonCancels() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.import.begin" -> json("""{"import_id":"i3","generation":1,"state":"pending","plaintext_length":9}""")
                    "attachment.import.status" -> json("""{"state":"pending"}""")
                    "attachment.transfer.list" -> json(
                        """{"transfers":[{"direction":"download","import_id":"i3","total_bytes":200,"verified_bytes":50}],"next_cursor":null}""",
                    )
                    else -> json("""{"enabled":true}""")
                }
            }
        }
        val client = open(abi, "/test/media-resume")
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, pause = { gate.await() })
            val video = MediaAttachment("m", 0, MediaKind.VIDEO, "video/mp4", "", 9, conversation = "c", durationMs = 30_000)
            val states = mutableListOf<TransferState>()
            val job = backgroundScope.launch { repo.download("a", video) { states += it } }
            while (abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.status" } && states.isEmpty()) kotlinx.coroutines.yield()
            assertTrue(states.last() is TransferState.Playable)
            assertNotNull(repo.reader("a", video))
            // A lock stops the coroutine; the SDK record stays for the next start under the same operation.
            job.cancel()
            job.join()
            assertTrue(abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.cancel" })
            val pending = repo.pendingDownloads("a").single()
            assertEquals("m", pending.attachment.messageId)
            assertEquals(30_000L, pending.attachment.durationMs)
            assertEquals(.25f, pending.fraction)
            assertFalse(pending.paused)
            assertTrue(repo.storage("a").conversations.isEmpty())
            repo.pauseDownload("a", video, true)
            assertTrue(repo.pendingDownloads("a").single().paused)
            // The person's cancel ends the record and forgets it.
            repo.cancelDownload("a", video)
            assertEquals("attachment.import.cancel", abi.submitted.last()["method"]?.jsonPrimitive?.content)
            assertTrue(repo.pendingDownloads("a").isEmpty())
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun thumbnailBudgetMeterAndTransferEventsFollowTheCommonRules() {
        // Before attachment.limits the budget is fixed; afterwards it is the ceiling less the caption and 1 KiB per item.
        assertEquals(96L * 1024, ThumbnailBudget.of(MediaLimits.DEFAULT, "caption", 3))
        assertEquals(10_000L - 4 - 2 * 1_024, ThumbnailBudget.of(MediaLimits(64, 10_000), "four", 2))
        assertEquals(setOf(0, 2), ThumbnailBudget.keep(listOf(4_000, 9_000, 3_000, null), 8_000))
        assertEquals(setOf(0, 1), ThumbnailBudget.keep(listOf(10, 20), 30))
        val meter = TransferMeter()
        assertNull(meter.fraction)
        assertEquals(.33f, meter.update(1, 1, 3))
        assertEquals(.33f, meter.update(1, 0, 3))
        assertEquals(.1f, meter.update(2, 1, 10))
        val event = TransferEvent.parse(
            json(
                """{"method":"attachment.transfer.changed","body":{"transfer_id":"p","prepare_id":"p","message_id":"m","direction":"upload",""" +
                    """"phase":"paused","generation":2,"total_bytes":400,"uploaded_bytes":100,"verified_bytes":null,"reason_code":null,"retryable":true}}""",
            ),
        )!!
        assertTrue(event.upload)
        assertEquals(100L, event.done)
        assertEquals("paused", event.phase)
        assertEquals("TransferEvent(<redacted>)", event.toString())
        val download = TransferEvent.parse(
            json("""{"method":"attachment.transfer.changed","body":{"import_id":"i","direction":"download","phase":"pending","generation":1,"total_bytes":10,"verified_bytes":5}}"""),
        )!!
        assertEquals(5L, download.done)
        assertNull(TransferEvent.parse(json("""{"method":"message.received","body":{}}""")))
        assertNull(TransferEvent.parse(json("""{"method":"attachment.transfer.changed","body":{"direction":"sideways","phase":"x"}}""")))
        val sized = MediaAttachment("m", 0, MediaKind.VIDEO, "video/mp4", "", 1, width = 720, height = 1280)
        assertEquals(.5625f, sized.aspectRatio, .001f)
    }

    @Test fun refusalsMapToTypedStatesAndPolicyHidesStrangers() {
        fun problem(name: String) = ClientProblem(ClientFailureKind.FAILED, 16, ClientOutcome.REFUSED, statusName = name)
        assertEquals(TransferState.Expired, MediaRefusals.stateFor(problem("expired")))
        assertEquals(TransferState.Revoked, MediaRefusals.stateFor(problem("attachment_deleted")))
        assertEquals(TransferState.NotGrantee, MediaRefusals.stateFor(problem("not_grantee")))
        assertEquals(TransferState.Failed(16, retryable = false, reason = "recipient_limit"), MediaRefusals.stateFor(problem("recipient_limit")))
        assertEquals(TransferState.Revoked, MediaRefusals.stateFor(problem("retirement_pending")))
        assertEquals(TransferState.Cancelled, MediaRefusals.stateFor(problem("cancelled")))
        assertEquals(TransferState.Failed(16, retryable = true, reason = "integrity_failed"), MediaRefusals.stateFor(problem("integrity_failed")))
        assertEquals(TransferState.Failed(16, retryable = false, reason = "manifest_too_large"), MediaRefusals.stateFor(problem("manifest_too_large")))
        val image = MediaAttachment("m", 0, MediaKind.IMAGE, "image/jpeg", "", 1_000)
        val calm = MediaConditions(metered = false, constrained = false, roaming = false)
        assertFalse(MediaPolicy.autoDownload(image, MediaTrust.UNTRUSTED, calm))
        assertFalse(MediaPolicy.showThumbnail(MediaTrust.UNTRUSTED))
        assertTrue(MediaPolicy.autoDownload(image, MediaTrust.CONTACT, calm))
        assertFalse(MediaPolicy.autoDownload(image, MediaTrust.CONTACT, calm.copy(roaming = true)))
        assertEquals(MediaKind.ANIMATED, MediaAttachment.kindOf("image/gif"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("video/mp4"))
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    /** Answers chosen calls with a stable refusal code, as the SDK's error frame carries it; the rest go through. */
    private class Refusing(private val inner: RepositoryTransport, private val refuse: (String, Int) -> String?) : RepositoryTransport by inner {
        val counts = HashMap<String, Int>()
        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            val count = counts.merge(request.method, 1, Int::plus)!!
            refuse(request.method, count)?.let {
                request.body.close()
                return CoreResult.Failure(CoreError.InvalidArgument(Effect.NONE, it))
            }
            return inner.executeSecret(request)
        }
    }

    private suspend fun open(abi: FakeAbi, root: String) =
        (CoreClient.open(abi, root, "a".repeat(64)) as CoreResult.Success).value
}
