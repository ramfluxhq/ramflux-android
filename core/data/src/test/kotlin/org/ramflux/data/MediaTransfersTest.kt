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
            prepared: suspend (List<String>) -> Unit,
            progress: (TransferState) -> Unit
        ): ClientResult<SendReceipt> {
            sending++
            prepared(listOf("p-$operationId"))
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

        /** What the send answers once its prepares are cancelled; core's answer is a definite `cancelled`. */
        var stopped: ClientResult<SendReceipt> = ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.REFUSED, statusName = "cancelled"))

        override suspend fun stopUpload(account: String, operationId: String): Boolean {
            cancels += operationId
            sendGate.complete(stopped)
            return true
        }

        var resolution: DeleteResolution = DeleteResolution.NeverSent
        val resolved = mutableListOf<Boolean>()
        override suspend fun resolveDelete(
            account: String,
            destination: MediaDestination,
            caption: String,
            prepares: List<String>,
            operationId: String,
            knownNotSent: Boolean
        ): DeleteResolution {
            resolved += knownNotSent
            return resolution
        }

        val sealedAccounts = mutableListOf<String>()
        val purged = mutableListOf<String>()
        override fun seal(account: String) {
            sealedAccounts += account
        }

        override suspend fun purgeAccount(account: String) {
            // Every job of the account has ended before the store is erased.
            assertFalse(account in accountsRunning)
            purged += account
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
        // Cancel while it prepares stops the prepares and the waiting call.
        queue.cancelUpload("a", "op-9")
        runCurrent()
        assertEquals(listOf("op-9"), media.cancels)
        assertFalse(queue.uploadRunning("a", "op-9"))
        assertEquals(null, queue.current.value[key])
        assertFalse(queue.pauseUpload("a", "op-9"))
        caller.join()
    }

    @Test fun aDeleteOfASendRunningHereUsesItsOwnResult() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        launch { runCatching { queue.upload("a", MediaDestination("c", null), "cap", emptyList(), "op") } }
        runCurrent()
        // Delivered just before the cancel landed: the send's own answer names the message, which is erased.
        media.stopped = ClientResult.Ready(SendReceipt("delivered"))
        val erased = mutableListOf<String>()
        assertTrue(queue.deleteSend("a", MediaDestination("c", null), "cap", listOf("p-op"), "op") { erased += it; true })
        assertEquals(listOf("delivered"), erased)
        assertEquals(listOf("op"), media.cancels)
        assertTrue(media.resolved.isEmpty())
    }

    @Test fun aDeleteThatStoppedTheSendDefinitelyKnowsItWasNotSent() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        launch { runCatching { queue.upload("a", MediaDestination("c", null), "cap", emptyList(), "op") } }
        runCurrent()
        val erased = mutableListOf<String>()
        assertTrue(queue.deleteSend("a", MediaDestination("c", null), "cap", listOf("p-op"), "op") { erased += it; true })
        assertEquals(listOf(true), media.resolved)
        assertTrue(erased.isEmpty())
        // Not running here (after a restart): the prepares decide, and an undecided state is not reported as done.
        media.resolution = DeleteResolution.Undecided
        assertFalse(queue.deleteSend("a", MediaDestination("c", null), "cap", listOf("p-x"), "x") { erased += it; true })
        assertEquals(listOf(true, false), media.resolved)
        media.resolution = DeleteResolution.Sent("admitted")
        assertTrue(queue.deleteSend("a", MediaDestination("c", null), "cap", listOf("p-x"), "x") { erased += it; true })
        assertEquals(listOf("admitted"), erased)
    }

    @Test fun aSealedAccountStopsItsWorkAndAPurgeWaitsForIt() = runTest(timeout = 5.seconds) {
        val media = GatedMedia()
        val queue = MediaTransfers(media, Session(), backgroundScope)
        queue.download("a", item("m1"))
        queue.download("b", item("m2"))
        runCurrent()
        assertEquals(2, media.running)
        queue.seal("a")
        runCurrent()
        assertEquals(listOf("a"), media.sealedAccounts)
        assertEquals(1, media.running)
        // Nothing starts for a sealed account, and no delete runs for it.
        queue.download("a", item("m3"))
        queue.resumePending("a")
        runCurrent()
        assertEquals(1, media.running)
        assertFalse(queue.deleteSend("a", MediaDestination("c", null), "", listOf("p"), "op") { true })
        assertTrue(media.resolved.isEmpty())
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
        queue.download("a", item("m1"))
        runCurrent()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        runCurrent()
        assertEquals(listOf("a"), media.sealedAccounts)
        assertEquals(0, media.running)
        queue.download("a", item("m2"))
        runCurrent()
        assertEquals(0, media.running)
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.OPEN)
        runCurrent()
        queue.download("a", item("m2"))
        runCurrent()
        assertEquals(1, media.running)
    }
}
