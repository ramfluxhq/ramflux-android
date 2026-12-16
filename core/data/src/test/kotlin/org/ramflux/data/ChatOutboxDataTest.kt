// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatOutboxDataTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val sends = listOf(
        QueuedSend("local:1", "op-1", "unsent words", 1_700_000_000L),
        QueuedSend("local:2", "op-2", "caption", 1_700_000_001L, definite = true, media = listOf(QueuedMedia("/outbox/stage1.png", "photo.png", "image/png"))),
        // A paused video send keeps its pause, its percent and the finish metadata across a restart.
        QueuedSend(
            "local:3", "op-3", "", 1_700_000_002L, media = listOf(
                QueuedMedia(
                    "/outbox/stage2.mp4", "VID_1.mp4", "video/mp4", 1280, 720, 30_500L, null,
                    MediaThumbnail("image/jpeg", 320, 180, byteArrayOf(1, 2, 3))
                )
            ),
            paused = true, fraction = .42f
        )
    )

    @Test fun queuedSendsAreSealedRestoredWithTheirOperationIdsAndErased() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            assertTrue(outbox.load("a", "c-id").isEmpty())
            assertTrue(outbox.save("a", "c-id", sends) is ClientResult.Ready)
            val stored = root.walkTopDown().filter { it.isFile }.toList()
            assertEquals(1, stored.size)
            val bytes = String(stored.single().readBytes(), Charsets.ISO_8859_1)
            assertFalse(bytes.contains("unsent") || bytes.contains("op-1") || bytes.contains("photo"))
            assertFalse(stored.single().relativeTo(root).path.contains("c-id"))
            // A fresh instance over the same files restores the queue, as after process death or a lock.
            assertEquals(sends, EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).load("a", "c-id"))
            assertTrue(outbox.load("a", "other").isEmpty())
            outbox.save("a", "c-id", sends.take(1))
            assertEquals(sends.take(1), outbox.load("a", "c-id"))
            outbox.save("a", "c-id", emptyList())
            assertTrue(root.walkTopDown().none { it.isFile })
            outbox.save("a", "c", sends)
            outbox.save("a", "d", sends)
            outbox.clearAccount("a")
            assertTrue(outbox.load("a", "d").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aBlockedSendKeepsItsBlockedFlagAndOlderRowsDecodeAsNotBlocked() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            val blocked = QueuedSend("local:3", "op-3", "held back", 1_700_000_002L, definite = true, blocked = true)
            outbox.save("a", "c", listOf(blocked, sends[0]))
            val restored = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).load("a", "c")
            assertEquals(listOf(true, false), restored.map { it.blocked })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun unreadableStoreIsNeverOverwritten() = runTest {
        // A file that does not decrypt (a Keystore glitch, a replaced key) reads as empty, but nothing is written
        // over it and it is never deleted: a later update fails and leaves the same bytes.
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val issued = sends.map { it.copy(prepares = listOf("p-" + it.operation), body = "{}") }
            EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).save("a", "c", issued)
            val files = root.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
            val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val glitched = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { other })
            assertTrue(glitched.load("a", "c").isEmpty())
            assertTrue(glitched.update("a", "c") { it + QueuedSend("local:9", "op-9", "", 1) } is ClientResult.Failed)
            assertTrue(glitched.save("a", "c", emptyList()) is ClientResult.Failed)
            assertTrue(glitched.edit("a", "c") { emptyList() } is ClientResult.Failed)
            assertEquals(files, root.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() })
            assertTrue(files.isNotEmpty())
            // With the right key everything is still there.
            assertEquals(issued, EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).load("a", "c"))
            assertTrue(EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).save("", "c", sends) is ClientResult.Failed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun unreadableJournalIsNeverOverwritten() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val job = DeleteJob("a", "local:1", "op-1", "c", null, "", 1, listOf("p1"))
            EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).saveDeletes("a", listOf(job))
            val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val glitched = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { other })
            assertTrue(glitched.loadDeletes("a").isEmpty())
            assertTrue(glitched.updateDeletes("a") { it + job.copy(operation = "op-2") } is ClientResult.Failed)
            assertEquals(listOf(job), EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).loadDeletes("a"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun wholeListWritesKeepMonotonicFields() = runTest {
        // An off-screen commit stores the body; a stale whole-list save of a reopened chat (without it) runs later.
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            val queued = QueuedSend("local:1", "op-1", "caption", 1, media = listOf(QueuedMedia("/outbox/s", "a.jpg", "image/jpeg")))
            val other = QueuedSend("local:2", "op-2", "x", 2, cancelled = true)
            assertTrue(outbox.save("a", "c", listOf(queued, other)) is ClientResult.Ready)
            assertTrue(
                outbox.edit("a", "c") { list ->
                    list.map { if (it.id == "local:1") it.copy(prepares = listOf("p1"), generations = listOf(3), body = "{\"b\":1}") else it }
                } is ClientResult.Ready
            )
            assertTrue(outbox.save("a", "c", listOf(queued.copy(paused = true), other.copy(cancelled = false))) is ClientResult.Ready)
            val stored = outbox.load("a", "c")
            assertEquals(listOf("p1"), stored[0].prepares)
            assertEquals(listOf(3L), stored[0].generations)
            assertEquals("{\"b\":1}", stored[0].body)
            assertTrue(stored[0].paused)
            assertTrue(stored[1].cancelled)
            // Removing the entry clears them, and so does a new key.
            outbox.save("a", "c", listOf(queued.copy(operation = "op-new")))
            assertEquals(emptyList<String>(), outbox.load("a", "c").single().prepares)
            assertNull(outbox.load("a", "c").single().body)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun storeCapRefusesInsteadOfDropping() = runTest {
        // 64 pending deletes for everyone and a full outbox; one more is refused with a typed failure, nothing dropped.
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            val jobs = (1..64).map { DeleteJob("a", "local:$it", "op-$it", "c", null, "", it.toLong(), listOf("p$it")) }
            assertTrue(outbox.updateDeletes("a") { jobs } is ClientResult.Ready)
            val refused = outbox.updateDeletes("a") { it + jobs.first().copy(operation = "op-65") }
            assertEquals("store_full", (refused as ClientResult.Failed).problem.statusName)
            assertEquals(jobs, outbox.loadDeletes("a"))
            val full = (1..64).map { QueuedSend("local:$it", "op-$it", "t", it.toLong()) }
            assertTrue(outbox.save("a", "c", full) is ClientResult.Ready)
            assertTrue(outbox.edit("a", "c") { it + QueuedSend("local:65", "op-65", "t", 65) } is ClientResult.Failed)
            assertEquals(full, outbox.load("a", "c"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun queuedPreparesAreIndexedWithTheirGenerationsForThePurge() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            outbox.save("a", "c", listOf(QueuedSend("local:1", "op-1", "", 1, prepares = listOf("p1", "p2"), generations = listOf(1, 4), body = "{}")))
            outbox.save("a", "d", listOf(QueuedSend("local:2", "op-2", "", 2, prepares = listOf("p3"), generations = listOf(2), body = "{}", paused = true)))
            assertEquals(mapOf("p1" to 1L, "p2" to 4L, "p3" to 2L), outbox.queuedPrepares("a"))
            assertEquals(setOf("p3"), outbox.heldPrepares("a"))
            outbox.save("a", "c", emptyList())
            assertEquals(mapOf("p3" to 2L), outbox.queuedPrepares("a"))
            outbox.seal("a")
            assertTrue(outbox.queuedPrepares("a").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aBlockedFlagSurvivesAStaleSaveAndItsPreparesAreHeld() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            val issued = QueuedSend("local:1", "op-1", "", 1, prepares = listOf("p1"), generations = listOf(1), body = "{}")
            assertTrue(outbox.save("a", "c", listOf(issued.copy(blocked = true))) is ClientResult.Ready)
            assertEquals("a blocked send's prepares are held like a paused one's", setOf("p1"), outbox.heldPrepares("a"))
            // A stale whole-list save of a reopened chat (without the flag) never clears it.
            assertTrue(outbox.save("a", "c", listOf(issued)) is ClientResult.Ready)
            assertTrue(outbox.load("a", "c").single().blocked)
            assertEquals(setOf("p1"), outbox.heldPrepares("a"))
            // A new key, written by the new-key procedure after the review, starts unblocked and is not held.
            assertTrue(outbox.save("a", "c", listOf(QueuedSend("local:1", "op-2", "", 1))) is ClientResult.Ready)
            assertFalse(outbox.load("a", "c").single().blocked)
            assertTrue(outbox.heldPrepares("a").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sentAtMsRoundTripsAndLegacyRowsDecodeWithoutIt() = runTest {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            val outbox = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            val withMs = QueuedSend("local:1", "op-1", "precise", 1_700_000_000L, sentAtMs = 1_700_000_000_450L)
            val withoutMs = QueuedSend("local:2", "op-2", "legacy", 1_700_000_001L)
            assertTrue(outbox.save("a", "c", listOf(withMs, withoutMs)) is ClientResult.Ready)
            val restored = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key }).load("a", "c")
            assertEquals(listOf(1_700_000_000_450L, null), restored.map { it.sentAtMs })
        } finally {
            root.deleteRecursively()
        }
    }
}
