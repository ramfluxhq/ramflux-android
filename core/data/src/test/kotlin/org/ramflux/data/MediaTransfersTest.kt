// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.data

import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            progress: (TransferState) -> Unit
        ): ClientResult<SendReceipt> {
            sending++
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
        override suspend fun download(account: String, attachment: MediaAttachment, progress: (TransferState) -> Unit): TransferState {
            running++
            peak = maxOf(peak, running)
            progress(TransferState.Downloading(.4f))
            try {
                return gates.getOrPut(attachment.messageId) { CompletableDeferred() }.await()
            } finally {
                running--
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

        override suspend fun cancelUpload(account: String, operationId: String): String? {
            cancels += operationId
            return "sent-message"
        }

        override suspend fun pendingDownloads(account: String): List<PendingDownload> = pending
    }

    private class Session : ClientSessionRepository {
        override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1))
        override suspend fun foreground() = Unit
        override suspend fun background() = Unit
        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private fun item(id: String) = MediaAttachment(id, 0, MediaKind.IMAGE, "image/jpeg", "x.jpg", 1)

    @Test fun atMostThreeImportsRunPerAccountAndTheRestWaitInOrder() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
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
        val queue = MediaTransfers(media, session, backgroundScope)
        media.pending = listOf(PendingDownload(item("p"), paused = true, fraction = .3f), PendingDownload(item("r"), paused = false, fraction = null))
        queue.resumePending("a")
        queue.resumePending("a")
        runCurrent()
        assertEquals(TransferState.Paused(.3f), queue.current.value[MediaTransfers.key("a", item("p"))])
        assertEquals(1, media.running)
        // A lock ends the session's transfers; the next unlock resumes again.
        session.status.value = ClientSnapshot(ClientPhase.CLOSED, 1)
        runCurrent()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 2)
        runCurrent()
        queue.resumePending("a")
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
        // Cancel retires the prepares first and hands back the message id for the delete for everyone.
        assertEquals("sent-message", queue.cancelUpload("a", "op-9"))
        runCurrent()
        assertEquals(listOf("op-9"), media.cancels)
        assertFalse(queue.uploadRunning("a", "op-9"))
        assertEquals(null, queue.current.value[key])
        assertFalse(queue.pauseUpload("a", "op-9"))
        caller.join()
    }
}
