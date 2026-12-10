// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaTransfersTest {
    private class GatedMedia : MediaRepository by UnavailableMediaRepository() {
        val gates = HashMap<String, CompletableDeferred<TransferState>>()
        val sendGate = CompletableDeferred<ClientResult<SendReceipt>>()
        val sends = mutableListOf<String>()
        var sending = 0
        override suspend fun send(
            account: String,
            destination: MediaDestination,
            caption: String,
            items: List<StagedMedia>,
            operationId: String,
            prepared: suspend (PreparedSend) -> ClientResult<Unit>,
            delivered: (String) -> Unit,
            progress: (TransferState) -> Unit
        ): ClientResult<SendReceipt> {
            sending++
            prepared(PreparedSend(listOf("p-$operationId"), listOf(1L), "{}"))
            progress(TransferState.Preparing(.5f))
            progress(TransferState.Uploading(.2f))
            try {
                return sendGate.await().also { sends.add(operationId) }
            } finally {
                sending--
            }
        }
        var running = 0
        var peak = 0
        val pauses = mutableListOf<Pair<String, Boolean>>()
        val cancels = mutableListOf<String>()
        var pending = emptyList<PendingDownload>()
        val accountsRunning = mutableListOf<String>()
        override suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit): TransferState {
            running++
            accountsRunning += account
            peak = maxOf(peak, running)
            progress(TransferState.Downloading(.4f))
            try {
                return gates.getOrPut(attachment.messageId) { CompletableDeferred() }.await()
            } finally {
                running--
                accountsRunning -= account
            }
        }

        override suspend fun pauseDownload(account: String, attachment: MediaAttachment, paused: Boolean): ClientResult<Unit> {
            pauses += attachment.messageId to paused
            return ClientResult.Ready(Unit)
        }

        override suspend fun cancelDownload(account: String, attachment: MediaAttachment) {
            cancels += attachment.messageId
        }

        override suspend fun pauseUpload(account: String, operationId: String, paused: Boolean): ClientResult<Unit> {
            pauses += operationId to paused
            return ClientResult.Ready(Unit)
        }

        override fun requestStop(account: String, operationId: String): SendStop = object : SendStop {
            override suspend fun settle(): Boolean {
                cancels += operationId
                sendGate.complete(ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "cancelled")))
                return true
            }
        }

        val purged = mutableListOf<String>()
        override suspend fun purgeAccount(account: String, prepares: Map<String, Long>) {
            // Every job of the account has ended before the store is erased, and the account is closed.
            assertFalse(account in accountsRunning)
            assertEquals(null, gate.epoch(account))
            purged += account
        }

        override suspend fun pendingDownloads(account: String): List<PendingDownload> = pending
    }

    private class Session : ClientSessionRepository {
        override val status = MutableStateFlow(open())
        override suspend fun foreground() = Unit
        override suspend fun background() = Unit
        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private fun item(id: String) = MediaAttachment(id, 0, MediaKind.IMAGE, "image/jpeg", "x.jpg", 1)

    private companion object {
        /** The session with account "a" shown and its app lock read open. */
        fun open(generation: Long = 1) = ClientSnapshot(ClientPhase.OPEN, generation, appLock = AppLockPhase.OPEN, shownAccount = "a")
    }

    @Test fun atMostThreeImportsRunPerAccountAndTheRestWaitInOrder() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        runCurrent()
        (1..5).forEach { queue.download("a", item("m$it")) }
        runCurrent()
        assertEquals(3, media.running)
        assertTrue(queue.active.value)
        media.gates.getValue("m1").complete(TransferState.Ready(File("/tmp/m1")))
        runCurrent()
        assertEquals(3, media.running)
        assertEquals(3, media.peak)
        val ready = queue.current.value[MediaTransfers.key("a", item("m1"))]
        assertTrue(ready is TransferState.Ready)
    }

    @Test fun closingTheSessionCancelsEveryTransfer() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val session = Session()
        val queue = MediaTransfers(media, session, backgroundScope)
        runCurrent()
        queue.openAccount("b")
        queue.download("a", item("m1"))
        queue.download("b", item("m2"))
        runCurrent()
        assertEquals(2, media.running)
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 1)
        runCurrent()
        assertEquals(0, media.running)
        assertTrue(queue.current.value.isEmpty())
        assertFalse(queue.active.value)
    }

    @Test fun anUploadGoesOnWhenItsCallerLeavesAndEndsWithTheSession() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val session = Session()
        val queue = MediaTransfers(media, session, backgroundScope)
        val caller = launch { queue.upload("a", MediaDestination("c", null), "", emptyList(), "op-1") }
        runCurrent()
        assertTrue(queue.active.value)
        caller.cancel()
        runCurrent()
        assertEquals(1, media.sending)
        assertTrue(queue.active.value)
        media.sendGate.complete(ClientResult.Ready(SendReceipt("m")))
        runCurrent()
        assertEquals(listOf("op-1"), media.sends)
        assertFalse(queue.active.value)

        val second = GatedMedia()
        val closing = MediaTransfers(second, session, backgroundScope)
        launch { runCatching { closing.upload("a", MediaDestination("c", null), "", emptyList(), "op-2") } }
        runCurrent()
        assertEquals(1, second.sending)
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 1)
        runCurrent()
        assertEquals(0, second.sending)
        assertFalse(closing.active.value)
    }

    @Test fun aDownloadPausesResumesAndCancelsThroughTheRepository() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        runCurrent()
        val video = MediaAttachment("v", 0, MediaKind.VIDEO, "video/mp4", "", 1)
        val key = MediaTransfers.key("a", video)
        queue.download("a", video)
        runCurrent()
        assertEquals(TransferState.Downloading(.4f), queue.current.value[key])
        queue.pause("a", video)
        runCurrent()
        // The percent holds while paused; a paused download does not keep the foreground service.
        assertEquals(TransferState.Paused(.4f), queue.current.value[key])
        assertFalse(queue.active.value)
        queue.resume("a", video)
        runCurrent()
        assertEquals(TransferState.Playable(.4f), queue.current.value[key])
        assertEquals(listOf("v" to true, "v" to false), media.pauses)
        queue.cancel("a", video)
        runCurrent()
        assertEquals(null, queue.current.value[key])
        assertEquals(listOf("v"), media.cancels)
        assertEquals(0, media.running)
    }

    @Test fun pendingDownloadsResumeOncePerSessionAndPausedOnesWait() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val session = Session()
        media.pending = listOf(PendingDownload(item("p"), paused = true, fraction = .3f), PendingDownload(item("r"), paused = false, fraction = null))
        val queue = MediaTransfers(media, session, backgroundScope)
        runCurrent()
        // The opening's own pass resumed them already; a second call changes nothing.
        queue.resumePending("a")
        runCurrent()
        assertEquals(TransferState.Paused(.3f), queue.current.value[MediaTransfers.key("a", item("p"))])
        assertEquals(1, media.running)
        // A lock ends the session's transfers; the next unlock resumes again.
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 1)
        runCurrent()
        assertEquals(0, media.running)
        session.status.value = open(2)
        runCurrent()
        assertEquals(1, media.running)
        assertTrue(queue.current.value[MediaTransfers.key("a", item("p"))] is TransferState.Paused)
    }

    @Test fun anUploadReportsItsStateAndPausesResumesAndCancels() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        val key = MediaTransfers.uploadKey("a", "op-9")
        val caller = launch { runCatching { queue.upload("a", MediaDestination("c", null), "", emptyList(), "op-9") } }
        runCurrent()
        assertTrue(queue.uploadRunning("a", "op-9"))
        assertEquals(TransferState.Uploading(.2f), queue.current.value[key])
        assertTrue(queue.pauseUpload("a", "op-9"))
        assertEquals(TransferState.Paused(.2f), queue.current.value[key])
        assertTrue(queue.resumeUpload("a", "op-9"))
        assertEquals(TransferState.Uploading(.2f), queue.current.value[key])
        assertEquals(listOf("op-9" to true, "op-9" to false), media.pauses)
        // Its prepares were stored, so its request may have left: the local cancel reads it issued and stops nothing.
        assertEquals(PendingMark.ISSUED, queue.cancelPending("a", "op-9") { PendingMark.ISSUED })
        assertTrue(media.cancels.isEmpty())
        assertTrue(queue.uploadRunning("a", "op-9"))
        media.sendGate.complete(ClientResult.Ready(SendReceipt("m")))
        caller.join()
    }

    @Test fun aSendOfTheSameKeyJoinsTheOneRunningHere() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        val first = backgroundScope.async { queue.upload("a", MediaDestination("c", null), "", emptyList(), "op") }
        val second = backgroundScope.async { queue.upload("a", MediaDestination("c", null), "", emptyList(), "op") }
        runCurrent()
        // A reopened chat resends its restored entry: it waits for the running send instead of starting a second.
        assertEquals(1, media.sending)
        media.sendGate.complete(ClientResult.Ready(SendReceipt("m")))
        assertEquals(first.await(), second.await())
        assertEquals(listOf("op"), media.sends)
    }

    @Test fun aSealedAccountStopsItsWorkAndAPurgeWaitsForIt() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        runCurrent()
        queue.openAccount("b")
        queue.download("a", item("m1"))
        queue.download("b", item("m2"))
        runCurrent()
        assertEquals(2, media.running)
        queue.seal("a")
        runCurrent()
        assertEquals(null, media.gate.epoch("a"))
        assertEquals(1, media.running)
        // Nothing starts for a sealed account.
        queue.download("a", item("m3"))
        queue.resumePending("a")
        runCurrent()
        assertEquals(1, media.running)
        queue.admit("a")
        queue.download("a", item("m3"))
        runCurrent()
        assertEquals(2, media.running)
        // Sign-out: the account's jobs end first, then the store is erased.
        queue.purgeAccount("a")
        assertEquals(listOf("a"), media.purged)
        assertEquals(1, media.running)
    }

    @Test fun theAppLockSealsItsAccountUntilTheAppUnlocks() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val session = Session()
        val queue = MediaTransfers(media, session, backgroundScope)
        runCurrent()
        queue.download("a", item("m1"))
        runCurrent()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        runCurrent()
        assertEquals(null, media.gate.epoch("a"))
        assertEquals(0, media.running)
        queue.download("a", item("m2"))
        runCurrent()
        assertEquals(0, media.running)
        session.status.value = open()
        runCurrent()
        queue.download("a", item("m2"))
        runCurrent()
        assertEquals(1, media.running)
    }

    /** A repository whose cancel steps log their start and end and wait for [release] in between. */
    private class SerialMedia(val log: MutableList<String>) : MediaRepository by UnavailableMediaRepository() {
        val release = CompletableDeferred<Unit>()
        var deleteName = "delete"

        suspend fun step(name: String) {
            log += "$name:start"
            release.await()
            log += "$name:end"
        }

        override suspend fun send(
            account: String,
            destination: MediaDestination,
            caption: String,
            items: List<StagedMedia>,
            operationId: String,
            prepared: suspend (PreparedSend) -> ClientResult<Unit>,
            delivered: (String) -> Unit,
            progress: (TransferState) -> Unit
        ): ClientResult<SendReceipt> = when (val stored = prepared(PreparedSend(listOf("p1"), listOf(1L), "{}"))) {
            is ClientResult.Ready -> ClientResult.Ready(SendReceipt("m"))
            is ClientResult.Failed -> stored
            is ClientResult.Unavailable -> stored
        }

        override suspend fun retireForNewKey(account: String, prepares: List<String>): NewKey {
            step("newKey")
            return NewKey.STAY
        }

        override suspend fun runDelete(job: DeleteJob, epoch: Long, known: () -> String?, learn: suspend (String) -> Unit): DeleteEnd {
            step(deleteName)
            return DeleteEnd.UNDECIDED
        }
    }

    @Test fun everyCancelSequencePairIsSerialised() {
        // The local cancel, the commit point, the new-key decision, the delete, its continuation at an opening and
        // Remove, two at a time on one send: the second starts only after the first ended.
        val kinds = listOf("cancel", "commit", "newKey", "delete", "continuation", "remove")
        for (first in kinds) for (second in kinds) {
            // The continuation is the pass of an opening: it can only come first here (a second opening would close
            // the account and cancel the first sequence, which the seal test covers).
            if (first == second || (first in DELETES && second in DELETES) || second == "continuation") continue
            runTest(timeout = 5.seconds) {
                val log = java.util.concurrent.CopyOnWriteArrayList<String>()
                val media = SerialMedia(log)
                val journal = MemoryDeleteJournal()
                val job = DeleteJob("a", "local:op", "op", "c", null, "", 1, listOf("p1"), body = "{}")
                if (first == "continuation") {
                    media.deleteName = "continuation"
                    journal.saveDeletes("a", listOf(job))
                }
                val queue = MediaTransfers(media, Session(), backgroundScope, journal)
                runCurrent()
                fun start(kind: String) {
                    when (kind) {
                        "cancel" -> backgroundScope.launch { queue.cancelPending("a", "op") { media.step("cancel"); PendingMark.MARKED } }
                        "commit" -> backgroundScope.launch {
                            queue.upload("a", MediaDestination("c", null), "", emptyList(), "op") { media.step("commit"); ClientResult.Ready(Unit) }
                        }
                        "newKey" -> backgroundScope.launch { queue.retireForNewKey("a", "op", { listOf("p1") }) {} }
                        "delete" -> backgroundScope.launch {
                            media.deleteName = "delete"
                            queue.startDelete(job)
                        }
                        "continuation" -> Unit
                        "remove" -> backgroundScope.launch { queue.locked("a", "op") { media.step("remove") } }
                    }
                }
                start(first)
                runCurrent()
                assertEquals("$first first", listOf("$first:start"), log.toList())
                start(second)
                runCurrent()
                assertEquals("$second waits for $first", listOf("$first:start"), log.toList())
                media.release.complete(Unit)
                runCurrent()
                // After a delete for everyone holds the key, a commit or a new key reads it and does nothing.
                val expected = if (first in DELETES && second in setOf("commit", "newKey")) {
                    listOf("$first:start", "$first:end")
                } else {
                    listOf("$first:start", "$first:end", "$second:start", "$second:end")
                }
                assertEquals("$first then $second", expected, log.toList())
            }
        }
    }

    private val DELETES = setOf("delete", "continuation")

    /** A repository that lists [listed] as paused uploads at each opening and records which of them the pass resumes. */
    private class ListedMedia(private val listed: Set<String>) : MediaRepository by UnavailableMediaRepository() {
        val resumed = CompletableDeferred<List<String>>()
        override suspend fun refreshListed(account: String, epoch: Long): Set<String> = listed
        override suspend fun resumeListed(account: String, epoch: Long, prepares: Collection<String>, held: (String) -> Boolean) {
            resumed.complete(prepares.filterNot(held))
        }
    }

    @Test fun theOpeningPassNeverResumesTheUploadOfASendBlockedByAReview() = runTest(timeout = 5.seconds) {
        val root = java.nio.file.Files.createTempDirectory("held").toFile()
        try {
            val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val store = EncryptedChatOutboxRepository(root, AesGcmDraftCipher { key })
            store.save(
                "a",
                "c",
                listOf(
                    QueuedSend("local:1", "op-1", "", 1, prepares = listOf("p-blocked"), generations = listOf(1), body = "{}", blocked = true),
                    QueuedSend("local:2", "op-2", "", 2, prepares = listOf("p-free"), generations = listOf(1), body = "{}")
                )
            )
            val media = ListedMedia(setOf("p-blocked", "p-free"))
            // The queue reads the one outbox of the process: the store behind its gate.
            MediaTransfers(media, Session(), backgroundScope, ChatOutboxCoordinator(store, backgroundScope))
            runCurrent()
            assertEquals(listOf("p-free"), media.resumed.await())
        } finally {
            root.deleteRecursively()
        }
    }
}
