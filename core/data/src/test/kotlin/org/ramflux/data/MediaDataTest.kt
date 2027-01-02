// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*

class MediaDataTest {
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmDraftCipher { key }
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
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val staged = java.io.File(repo.outbox("a"), "IMG_1.jpg").apply { writeBytes(ByteArray(600_000) { 7 }) }
            val states = mutableListOf<TransferState>()
            val thumbnail = MediaThumbnail("image/jpeg", 320, 180, ByteArray(100) { (it % 7).toByte() })
            val item = StagedMedia(staged, "IMG_1.jpg", "image/jpeg", 1280, 720, animated = false, thumbnail = thumbnail)
            val sent = repo.send("a", MediaDestination("c", null), "look", listOf(item), "op") {
                states += it
            }
            assertEquals("m", (sent as ClientResult.Ready).value.messageId)
            // The transfer-event subscription and the checks for an upload the SDK started paused run beside the calls.
            val calls = abi.submitted.filter {
                val method = it["method"]?.jsonPrimitive?.content
                method?.startsWith("bus.") != true && method != "attachment.transfer.list"
            }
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
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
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
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val attachment = MediaAttachment("m", 0, MediaKind.FILE, "application/pdf", "report.pdf", 700_000, conversation = "c")
            assertNull(repo.localFile("a", attachment))
            val state = repo.download("a", attachment)
            val file = (state as TransferState.Ready).file
            assertArrayEquals(plain, file.readBytes())
            assertFalse(file.name.contains("report"))
            assertEquals("attachment.import.finish", abi.submitted.last()["method"]?.jsonPrimitive?.content)
            // A ready import is exported straight into the store path; nothing is read out through the bridge.
            assertEquals(listOf(file.canonicalPath), exported)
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
            val older = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {}, hasMethod = { false })
            older.gate.open("a")
            polls = 0
            assertArrayEquals(plain, (older.download("a", attachment) as TransferState.Ready).file.readBytes())
            assertTrue(abi.submitted.any { it["method"]?.jsonPrimitive?.content == "attachment.import.read" })
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun exportGetsAPathWithoutSymlinkedAncestorsUnderASymlinkedDataDirectory() = runTest(timeout = 5.seconds) {
        // Android's data directory is reached through a symlink (/data/user/0 -> /data/data), and the SDK refuses an
        // export destination with any symlinked ancestor (`path_refused`). The fake export applies that rule.
        val base = Files.createTempDirectory("media-link").toFile()
        val real = File(base, "data").apply { mkdirs() }
        val linked = File(base, "user0")
        Files.createSymbolicLink(linked.toPath(), real.toPath())
        val root = File(linked, "no_backup")
        val exported = mutableListOf<String>()
        fun symlinked(path: File): Boolean = generateSequence(path.parentFile) { it.parentFile }.any { Files.isSymbolicLink(it.toPath()) }
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val body = frame["body"]?.jsonObject
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.import.begin" -> json("""{"import_id":"i9","generation":1,"state":"ready","plaintext_length":3}""")
                    "attachment.import.export" -> {
                        val path = File(body!!["path"]!!.jsonPrimitive.content)
                        exported += path.path
                        if (!symlinked(path)) path.writeBytes(byteArrayOf(1, 2, 3))
                        json("{}")
                    }
                    else -> json("""{"enabled":true}""")
                }
            }
        }
        val client = open(abi, "/test/media-symlink")
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val attachment = MediaAttachment("m", 0, MediaKind.IMAGE, "image/png", "", 3, conversation = "c")
            val state = repo.download("a", attachment)
            assertTrue("download ended $state", state is TransferState.Ready)
            assertFalse(symlinked(File(exported.single())))
            assertArrayEquals(byteArrayOf(1, 2, 3), (state as TransferState.Ready).file.readBytes())
            assertNotNull(repo.localFile("a", attachment))
        } finally {
            client.close()
            base.deleteRecursively()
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
            val repo = DefaultMediaRepository(transport, root, digest, cipher, pause = {}, now = { 1_000L })
            repo.gate.open("a")
            val open = MediaAttachment("m", 2, MediaKind.FILE, "application/pdf", "", 3, availableUntil = 5_000L, conversation = "c")
            assertTrue(repo.download("a", open) is TransferState.Ready)
            val begins = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "attachment.import.begin" }
            assertEquals(1, begins.size)
            assertTrue(begins.single()["body"]!!.jsonObject["operation_id"]!!.jsonPrimitive.content.endsWith(":2:1"))
            // Past the attachment's own expiry the same refusal is final: "no longer available".
            val late = Refusing(SdkRepositoryTransport { client }) { method, _ -> "expired".takeIf { method == "attachment.import.begin" } }
            val gone = MediaAttachment("n", 0, MediaKind.FILE, "application/pdf", "", 3, availableUntil = 500L, conversation = "c")
            val lateRepo = DefaultMediaRepository(late, root, digest, cipher, pause = {}, now = { 1_000L }).also { it.gate.open("a") }
            assertEquals(TransferState.Expired, lateRepo.download("a", gone))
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
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = { gate.await() })
            repo.gate.open("a")
            val video = MediaAttachment("message-secret", 0, MediaKind.VIDEO, "video/mp4", "", 9, conversation = "conversation-secret", durationMs = 30_000)
            val states = mutableListOf<TransferState>()
            val job = backgroundScope.launch { repo.download("a", video) { states += it } }
            while (abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.status" } && states.isEmpty()) kotlinx.coroutines.yield()
            assertTrue(states.last() is TransferState.Playable)
            assertNotNull(repo.reader("a", video))
            // A lock stops the coroutine; the SDK record stays for the next start under the same operation.
            job.cancel()
            job.join()
            assertTrue(abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.cancel" })
            // The download marker is sealed: no message or conversation id is on disk in clear.
            val markers = root.walkTopDown().filter { it.isFile && (it.name.endsWith(".pending") || it.name == ".conversation") }.toList()
            assertEquals(2, markers.size)
            markers.forEach { marker ->
                val bytes = String(marker.readBytes(), Charsets.ISO_8859_1)
                assertFalse(bytes.contains("message-secret") || bytes.contains("conversation-secret"))
            }
            val pending = repo.pendingDownloads("a").single()
            assertEquals("message-secret", pending.attachment.messageId)
            assertEquals("conversation-secret", pending.attachment.conversation)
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
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("application/octet-stream", "clip.mp4"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("application/octet-stream", "CLIP.MOV"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("application/octet-stream", "clip.m4v"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("application/octet-stream", "clip.webm"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("application/octet-stream", "clip.mkv"))
        assertEquals(MediaKind.VIDEO, MediaAttachment.kindOf("", "camera.3gp"))
        // Negative controls: non-video extensions and explicit non-generic MIMEs stay FILE.
        assertEquals(MediaKind.FILE, MediaAttachment.kindOf("application/octet-stream", "report.pdf"))
        assertEquals(MediaKind.FILE, MediaAttachment.kindOf("application/octet-stream", "mp4"))
        assertEquals(MediaKind.FILE, MediaAttachment.kindOf("application/octet-stream", ".mp4"))
        assertEquals(MediaKind.FILE, MediaAttachment.kindOf("text/plain", "clip.mp4"))
    }

    @Test fun anUploadTheSdkStartedPausedIsResumedButNeverForAPersonsPauseOrALockedAccount() = runTest(timeout = 10.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        // The calls arrive on the SDK's threads; they are recorded in a list that is safe to read meanwhile.
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                methods += frame["method"]?.jsonPrimitive?.content.orEmpty()
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.prepare.begin" -> json("""{"prepare_id":"p1","generation":1,"state":"accepting"}""")
                    "attachment.transfer.list" -> json("""{"transfers":[{"direction":"upload","prepare_id":"p1","paused":true}]}""")
                    "conversation.send" -> json("""{"message_id":"m","conversation_id":"c","delivery_state":"submitted"}""")
                    else -> json("""{"state":"accepted"}""")
                }
            }
        }
        val client = open(abi, "/test/media-system-pause")
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val transport = Gated(SdkRepositoryTransport { client }, "conversation.send", entered, gate)
            val events = kotlinx.coroutines.flow.MutableSharedFlow<TransferEvent>(extraBufferCapacity = 8)
            val checks = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repo = DefaultMediaRepository(
                transport, root, digest, cipher, pause = { checks.await() }, transferEvents = { events }, checkWaits = listOf(1L),
            )
            repo.gate.open("a")
            val staged = File(repo.outbox("a"), "f").apply { writeBytes(ByteArray(10)) }
            val prepared = mutableListOf<List<String>>()
            val states = mutableListOf<TransferState>()
            val send = backgroundScope.launch {
                repo.send("a", MediaDestination("c", null), "", listOf(StagedMedia(staged, "f.bin", "application/pdf")), "op", { sent -> prepared += sent.prepares; ClientResult.Ready(Unit) }) { states += it }
            }
            entered.await()
            while (events.subscriptionCount.value == 0) kotlinx.coroutines.yield()
            assertEquals(listOf(listOf("p1")), prepared)
            fun count(method: String) = methods.count { it == method }
            fun paused() = TransferEvent(true, "p1", null, null, "paused", 1, 3, 10, null, true)

            // The replay after a lock drain starts paused: it is resumed at once and shown as uploading.
            events.emit(paused())
            while (states.last() != TransferState.Uploading(.3f)) kotlinx.coroutines.yield()
            assertEquals(1, count("attachment.transfer.resume"))

            // The person's own pause holds.
            assertTrue(repo.pauseUpload("a", "op", true) is ClientResult.Ready)
            events.emit(paused())
            kotlinx.coroutines.yield()
            assertEquals(1, count("attachment.transfer.resume"))
            assertEquals(TransferState.Paused(.3f), states.last())
            assertTrue(repo.pauseUpload("a", "op", false) is ClientResult.Ready)
            assertEquals(2, count("attachment.transfer.resume"))

            // Locked: the drain's paused snapshot is not resumed and nothing is listed for the account any more.
            repo.gate.close("a")
            events.emit(paused())
            checks.complete(Unit)
            repeat(20) { kotlinx.coroutines.yield() }
            assertEquals(2, count("attachment.transfer.resume"))
            assertEquals(0, count("attachment.transfer.list"))
            assertTrue(repo.pauseUpload("a", "op", true) is ClientResult.Failed)
            assertEquals(1, count("attachment.transfer.pause"))
            gate.complete(Unit)
            send.join()
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun aMissedPausedSnapshotIsFoundInTheTransferList() = runTest(timeout = 10.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        val resumed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                if (frame["method"]?.jsonPrimitive?.content == "attachment.transfer.resume") {
                    resumed += frame["body"]!!.jsonObject["prepare_id"]?.jsonPrimitive?.content.orEmpty()
                }
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.prepare.begin" -> json("""{"prepare_id":"p1","generation":1,"state":"accepting"}""")
                    "attachment.transfer.list" -> json(
                        """{"transfers":[{"direction":"upload","prepare_id":"p1","paused":true},{"direction":"upload","prepare_id":"other","paused":true}]}""",
                    )
                    "conversation.send" -> json("""{"message_id":"m","conversation_id":"c","delivery_state":"submitted"}""")
                    else -> json("""{"state":"accepted"}""")
                }
            }
        }
        val client = open(abi, "/test/media-list-check")
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val transport = Gated(SdkRepositoryTransport { client }, "conversation.send", entered, gate)
            val repo = DefaultMediaRepository(
                transport, root, digest, cipher, pause = {}, transferEvents = { kotlinx.coroutines.flow.emptyFlow() }, checkWaits = listOf(1L),
            )
            repo.gate.open("a")
            val staged = File(repo.outbox("a"), "f").apply { writeBytes(ByteArray(10)) }
            val send = backgroundScope.launch {
                repo.send("a", MediaDestination("c", null), "", listOf(StagedMedia(staged, "f.bin", "application/pdf")), "op")
            }
            entered.await()
            while (resumed.isEmpty()) kotlinx.coroutines.yield()
            // Only this send's prepare is resumed, not another send's.
            assertEquals(listOf("p1"), resumed.toList())
            gate.complete(Unit)
            send.join()
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun signOutCancelsTheAccountsDownloadsAndAFinishingDownloadDoesNotWriteItBack() = runTest(timeout = 10.seconds) {
        val root = Files.createTempDirectory("media").toFile()
        var ready = false
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                val body = frame["body"]?.jsonObject
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.import.begin" -> json("""{"import_id":"i9","generation":1,"state":"pending","plaintext_length":3}""")
                    "attachment.import.status" -> json(if (ready) """{"state":"ready"}""" else """{"state":"pending"}""")
                    "attachment.transfer.list" -> json("""{"transfers":[{"direction":"download","import_id":"i-listed"}],"next_cursor":null}""")
                    "attachment.import.export" -> json("{}").also { File(body!!["path"]!!.jsonPrimitive.content).apply { parentFile?.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3)) }
                    else -> json("""{"enabled":true}""")
                }
            }
        }
        val client = open(abi, "/test/media-purge")
        try {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val polling = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {
                polling.complete(Unit)
                gate.await()
            })
            repo.gate.open("a")
            val file = MediaAttachment("m", 0, MediaKind.FILE, "application/pdf", "", 3, conversation = "c")
            val download = backgroundScope.async { repo.download("a", file) }
            polling.await()
            val accountRoot = root.listFiles()!!.single().listFiles()!!.single()
            assertTrue(accountRoot.exists())
            repo.purgeAccount("a")
            val cancelled = abi.submitted.filter { it["method"]?.jsonPrimitive?.content == "attachment.import.cancel" }
                .map { it["body"]!!.jsonObject["import_id"]?.jsonPrimitive?.content }
            assertEquals(setOf("i9", "i-listed"), cancelled.toSet())
            assertFalse(accountRoot.exists())
            // The import becomes ready while the account is gone: nothing of it is written back.
            ready = true
            gate.complete(Unit)
            assertFalse(download.await() is TransferState.Ready)
            assertFalse(accountRoot.exists())
            assertNull(repo.outbox("a"))
            assertTrue(abi.submitted.none { it["method"]?.jsonPrimitive?.content == "attachment.import.export" })
            // A later sign-in admits the account again.
            repo.gate.open("a")
            repo.admit("a")
            assertNotNull(repo.outbox("a"))
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun asyncPendingMediaSendAcceptsPendingAndPreservesStagedFile() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media-pending").toFile()
        val abi = FakeAbi().apply {
            onSubmitted = { frame ->
                completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "attachment.enable" -> json("""{"enabled":true,"source":"node","authority_generation":1}""")
                    "attachment.limits" -> json("""{"max_devices":64,"encoded_ceiling":60000}""")
                    "attachment.prepare.begin" -> json(
                        """{"prepare_id":"p1","generation":1,"max_chunk":524288,"state":"accepting","accepted_through":0}""",
                    )
                    "attachment.prepare.chunk", "attachment.prepare.finish" -> json("""{"prepare_id":"p1","state":"accepted"}""")
                    "conversation.send" -> json(
                        """{"client_message_id":"VT3bvEhz","conversation_id":"dm:OXhDd7a","deliveries":[],""" +
                            """"delivery_state":"pending","message_id":null,"reason":"submitting"}""",
                    )
                    else -> json("{}")
                }
            }
        }
        val client = open(abi, "/test/media-send-pending")
        try {
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {})
            repo.gate.open("a")
            val staged = File(repo.outbox("a"), "IMG_pending.jpg").apply { writeBytes(ByteArray(128) { 5 }) }
            val item = StagedMedia(staged, "IMG_pending.jpg", "image/jpeg")
            val sent = repo.send("a", MediaDestination("dm:OXhDd7a", null), "cap", listOf(item), "lat-media")
            val receipt = (sent as ClientResult.Ready).value
            assertTrue(receipt.pending)
            assertNull(receipt.messageId)
            assertEquals("VT3bvEhz", receipt.clientMessageId)
            assertEquals("submitting", receipt.reason)
            assertTrue("staged file must stay until conversation.send.changed settles", staged.exists())
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun conversationStorageBytesMeasuresOnlyTargetConversationAndInvalidatesOnPurge() = runTest(timeout = 5.seconds) {
        val root = Files.createTempDirectory("media-conv-bytes").toFile()
        val abi = FakeAbi()
        val client = open(abi, "/test/media-conv-bytes")
        try {
            var nowMs = 1_000_000L
            val repo = DefaultMediaRepository(SdkRepositoryTransport { client }, root, digest, cipher, pause = {}).apply {
                storageClockMs = { nowMs }
            }
            repo.gate.open("a")
            val stagedA1 = File(repo.outbox("a"), "a1.bin").apply { writeBytes(ByteArray(300) { 1 }) }
            val stagedA2 = File(repo.outbox("a"), "a2.bin").apply { writeBytes(ByteArray(200) { 2 }) }
            val stagedB1 = File(repo.outbox("a"), "b1.bin").apply { writeBytes(ByteArray(9_000) { 3 }) }
            repo.persistOutbound(
                "a",
                "conv-target",
                "msg-a1",
                listOf(
                    StagedMedia(stagedA1, "a1.bin", "application/octet-stream"),
                    StagedMedia(stagedA2, "a2.bin", "application/octet-stream"),
                ),
            )
            repo.persistOutbound(
                "a",
                "conv-other",
                "msg-b1",
                listOf(StagedMedia(stagedB1, "b1.bin", "application/octet-stream")),
            )

            // Positive control: target conversation sums ONLY its own stored files (300 + 200 = 500),
            // excluding conv-other (9000), outbox files, and sealed .conversation/.digest sidecars!
            assertEquals(500L, repo.conversationStorageBytes("a", "conv-target"))
            assertEquals(9_000L, repo.conversationStorageBytes("a", "conv-other"))
            // Negative control: unknown conversation returns 0 without creating directories.
            assertEquals(0L, repo.conversationStorageBytes("a", "conv-missing"))

            // storage(account) caches flat directory counts and invalidates on purgeConversation.
            val beforePurge = repo.storage("a")
            assertEquals(500L, beforePurge.conversations.first { it.conversation == "conv-target" }.bytes)
            assertEquals(9_000L, beforePurge.conversations.first { it.conversation == "conv-other" }.bytes)
            assertNotNull(repo.cachedStorage("a"))

            repo.purgeConversation("a", "conv-target")
            assertNull("purgeConversation must invalidate cached MediaStorage", repo.cachedStorage("a"))
            assertEquals(0L, repo.conversationStorageBytes("a", "conv-target"))
            assertEquals("other conversation files must remain intact", 9_000L, repo.conversationStorageBytes("a", "conv-other"))

            val afterPurge = repo.storage("a")
            assertTrue(afterPurge.conversations.none { it.conversation == "conv-target" })
            assertEquals(9_000L, afterPurge.conversations.single().bytes)

            // TTL expiry expires cachedStorage.
            nowMs += 20_000L
            assertNull(repo.cachedStorage("a"))
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    /** Holds every call of [method] until [gate] opens, after telling [entered]; the rest go through. */
    private class Gated(
        private val inner: RepositoryTransport,
        private val method: String,
        private val entered: kotlinx.coroutines.CompletableDeferred<Unit>,
        private val gate: kotlinx.coroutines.CompletableDeferred<Unit>,
    ) : RepositoryTransport by inner {
        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            if (request.method == method) {
                entered.complete(Unit)
                gate.await()
            }
            return inner.executeSecret(request)
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    /** Answers chosen calls with a stable refusal code, as the SDK's error frame carries it; the rest go through. */
    private class Refusing(private val inner: RepositoryTransport, private val refuse: (String, Int) -> String?) : RepositoryTransport by inner {
        val counts: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap()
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
