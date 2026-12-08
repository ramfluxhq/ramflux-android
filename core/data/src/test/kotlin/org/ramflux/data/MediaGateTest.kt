// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

/**
 * The lock gate (deny by default, one check with an epoch per account, every way an account leaves) and the queue's
 * pass at each opening, with the repository over a fake that behaves like core.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaGateTest {
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmDraftCipher { key }

    private class Session(initial: ClientSnapshot) : ClientSessionRepository {
        override val status = MutableStateFlow(initial)
        override suspend fun foreground() = Unit
        override suspend fun background() = Unit
        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private fun shown(account: String = "a", generation: Long = 1) =
        ClientSnapshot(ClientPhase.OPEN, generation, appLock = AppLockPhase.OPEN, shownAccount = account)

    private inner class Engine(scope: TestScope, initial: ClientSnapshot = shown(), hold: String? = null) {
        val abi = FakeAbi()
        val mock = CoreMock(abi)
        val root: File = Files.createTempDirectory("media-gate").toFile()
        lateinit var client: CoreClient
        private var gate: MediaGate? = null
        val held = Watch(SdkRepositoryTransport { client }, { gate?.epoch(it) == null }, hold)
        val repo = DefaultMediaRepository(held, root, { digest() }, cipher, pause = {}, checkWaits = emptyList())
        val session = Session(initial)
        val journal = MemoryDeleteJournal()
        val queue: MediaTransfers by lazy { MediaTransfers(repo, session, scope.backgroundScope, journal) }

        init {
            gate = repo.gate
        }

        suspend fun close() {
            assertEquals("no call for a closed account", emptyList<String>(), held.violations.toList())
            assertEquals(0, mock.clientDeliveriesAfterA0)
            client.close()
            root.deleteRecursively()
        }
    }

    private fun engine(initial: ClientSnapshot = shown(), hold: String? = null, block: suspend Engine.(TestScope) -> Unit) = runTest(timeout = 15.seconds) {
        val engine = Engine(this, initial, hold)
        engine.client = (CoreClient.open(engine.abi, engine.root.path, "a".repeat(64)) as CoreResult.Success).value
        engine.queue
        try {
            // The queue reads the first session state before the test acts.
            settle()
            engine.block(this)
        } finally {
            engine.close()
        }
    }

    /** Waits for work on the SDK's threads and the test scheduler both. */
    private suspend fun until(what: String, condition: () -> Boolean) {
        repeat(4_000) {
            if (condition()) return
            yield()
            Thread.sleep(1)
        }
        fail("timed out: $what")
    }

    private suspend fun settle() {
        repeat(200) {
            yield()
            Thread.sleep(1)
        }
    }

    private fun body(vararg prepares: String) =
        """{"conversation_id":"c","text":"cap","prepares":[${prepares.joinToString(",") { """{"prepare_id":"$it"}""" }}]}"""

    private fun job(vararg prepares: String, account: String = "a") =
        DeleteJob(account, "local:op", "op", "c", null, "cap", 1, prepares.toList(), body = body(*prepares))

    @Test fun freshEngineMakesNoCallBeforeOpen() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        // Queued work, a listed pause and a delete in the journal, but the app lock was never read open.
        journal.saveDeletes("a", listOf(job("p1")))
        mock.rows["p1"] = CoreMock.Row("uploading")
        mock.paused += "p1"
        queue.download("a", MediaAttachment("m", 0, MediaKind.FILE, "application/pdf", "", 3, conversation = "c"))
        queue.resumePending("a")
        assertTrue(queue.startDelete(job("p1")))
        settle()
        assertNull(repo.gate.epoch("a"))
        assertTrue(mock.calls.isEmpty())
    }

    @Test fun unknownAppLockIsNeverOpen() = engine(ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.UNKNOWN, shownAccount = "a")) {
        // A shown account from an earlier read does not open while the lock is not read (return from the background).
        settle()
        assertNull(repo.gate.epoch("a"))
        queue.admit("a")
        settle()
        assertNull(repo.gate.epoch("a"))
        assertTrue(mock.calls.isEmpty())
    }

    @Test fun unlockPassSkipsAHeldUploadAndResumesTheOnesAfterIt() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        val epoch = repo.gate.epoch("a")!!
        mock.paused += setOf("held", "free")
        // The person's pause on the first listed upload is skipped; the SDK-paused one after it is resumed.
        repo.resumeListed("a", epoch, listOf("held", "free")) { it == "held" }
        val resumed = mock.of("attachment.transfer.resume").map { it.toString() }
        assertEquals(1, resumed.size)
        assertTrue(resumed.single().contains("free") && !resumed.single().contains("held"))
        assertTrue("held" in mock.paused)
        assertTrue("free" !in mock.paused)
    }

    @Test fun appLockedEventClosesTheAccount() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        val epoch = repo.gate.epoch("a")!!
        // A refusal the SDK raised covers the screens without naming the account: the account closes.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED)
        settle()
        assertNull(repo.gate.epoch("a"))
        mock.paused += "p1"
        val before = mock.calls.size
        repo.resumeListed("a", epoch, listOf("p1")) { false }
        assertEquals(before, mock.calls.size)
        // The timeout lock read on return names it: closed as well, after it opened again.
        session.status.value = shown()
        until("reopened") { repo.gate.epoch("a") != null }
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        settle()
        assertNull(repo.gate.epoch("a"))
        // The return from the background publishes an unread lock first: closed too.
        session.status.value = shown()
        until("reopened") { repo.gate.epoch("a") != null }
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.UNKNOWN)
        settle()
        assertNull(repo.gate.epoch("a"))
    }

    @Test fun resultOfACallInFlightAtLockIsNotActedOn() = engine(ClientSnapshot(ClientPhase.OPEN, 1), hold = "attachment.transfer.list") { scope ->
        val epoch = repo.gate.open("a")
        mock.paused += "p1"
        val listed = scope.backgroundScope.launch { assertNull("a list answered after the lock is dropped", repo.refreshListed("a", epoch)) }
        held.entered.await()
        repo.gate.close("a")
        held.release.complete(Unit)
        listed.join()
        settle()
        assertEquals(0, mock.count("attachment.transfer.resume"))
        assertEquals(1, mock.count("attachment.transfer.list"))
    }

    @Test fun refreshWithAStaleEpochMakesNoCall() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        val epoch = repo.gate.open("a")
        repo.gate.close("a")
        repo.gate.open("a")
        assertNull(repo.refreshListed("a", epoch))
        assertEquals(0, mock.count("attachment.transfer.list"))
    }

    @Test fun unlockPassStopsWhenLockedMidway() = engine(hold = "attachment.transfer.list") {
        journal.saveDeletes("a", listOf(job("p1")))
        mock.rows["p1"] = CoreMock.Row("uploading")
        mock.paused += "p2"
        held.entered.await()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        settle()
        held.release.complete(Unit)
        settle()
        // Nothing after the list: no resume, no delete step.
        assertEquals(0, mock.count("attachment.transfer.resume"))
        assertEquals(0, mock.count("attachment.prepare.status"))
    }

    @Test fun closingOneAccountKeepsAnothersPauses() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        mock.paused += "pa"
        repo.gate.open("b")
        queue.closeAccount("b")
        queue.openAccount("a")
        until("resumed") { mock.count("attachment.transfer.resume") == 1 }
        assertEquals("pa", mock.of("attachment.transfer.resume").single()["body"]!!.jsonObject["prepare_id"]!!.jsonPrimitive.content)
    }

    @Test fun unlockPassRunsOncePerOpen() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        mock.paused += "p1"
        queue.openAccount("a")
        // The admit of an unlock and the session's read both arrive for the same opening.
        queue.admit("a")
        session.status.value = shown()
        until("resumed") { mock.count("attachment.transfer.resume") == 1 }
        settle()
        assertEquals(1, mock.count("attachment.transfer.list"))
        assertEquals(1, mock.count("attachment.transfer.resume"))
    }

    @Test fun removalCancelsImportsAndPreparesThenNothingIsRecreated() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        journal.saveDeletes("a", listOf(job("p1")))
        mock.rows["p1"] = CoreMock.Row("committed")
        queue.purgeAccount("a")
        assertNull(repo.gate.epoch("a"))
        // The purge's own calls are allowed for a closed account; nothing else is.
        held.violations.removeAll { it in setOf("attachment.prepare.status", "attachment.prepare.cancel", "attachment.transfer.list", "attachment.import.cancel") }
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        assertNull(repo.outbox("a"))
    }

    @Test fun userPauseIsNeverResumedAutomatically() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        mock.paused += "p1"
        journal.held["a"] = setOf("p1")
        queue.openAccount("a")
        until("listed") { mock.count("attachment.transfer.list") == 1 }
        settle()
        assertEquals(0, mock.count("attachment.transfer.resume"))
    }

    @Test fun resumeInFlightThenUserPauseIsPausedAgain() = engine(ClientSnapshot(ClientPhase.OPEN, 1), hold = "attachment.transfer.resume") {
        mock.paused += "p1"
        queue.openAccount("a")
        held.entered.await()
        // The person pauses while the pass's resume runs: their pause wins.
        queue.hold("a", listOf("p1"), true)
        held.release.complete(Unit)
        until("paused again") { mock.count("attachment.transfer.pause") == 1 }
    }

    @Test fun aRefusedAutomaticResumeIsSilent() = engine(ClientSnapshot(ClientPhase.OPEN, 1)) {
        mock.paused += "p1"
        mock.refuseResume = true
        journal.saveDeletes("a", listOf(job("p2")))
        mock.rows["p2"] = CoreMock.Row("uploading")
        queue.openAccount("a")
        // The pass goes on after the refusal: the delete still runs to its end.
        until("delete ended") { queue.deleting.value.isEmpty() && mock.count("attachment.prepare.cancel") == 1 }
        assertEquals(1, mock.count("attachment.transfer.resume"))
    }

    @Test fun lockDuringDeleteResumesAtUnlock() = engine(hold = "conversation.send") {
        until("opened") { repo.gate.epoch("a") != null }
        mock.rows["p1"] = CoreMock.Row("admitted")
        mock.journal["op"] = CoreMock.Journal(CoreMock.fingerprint(kotlinx.serialization.json.Json.parseToJsonElement(body("p1"))))
        mock.journal.getValue("op").completed = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"message_id":"m1","conversation_id":"c","delivery_state":"submitted","deliveries":[]}""",
        ).jsonObject
        mock.markA0()
        assertTrue(queue.startDelete(job("p1")))
        held.entered.await()
        // Locked between the cancel and the replay: the replay's answer is dropped, and nothing else is called.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        settle()
        val whileClosed = mock.calls.size
        held.release.complete(Unit)
        settle()
        // The step that waited is cancelled with the account's work; at most the call already issued arrives.
        assertTrue(mock.calls.size <= whileClosed + 1)
        assertEquals(DeleteOutcome.WORKING, journal.loadDeletes("a").single().outcome)
        // Unlock: the pass continues it from the read, without a second cancel.
        session.status.value = shown()
        until("deleted") { mock.deletes.isNotEmpty() && queue.deleting.value.isEmpty() }
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        assertEquals(listOf("m1" to "delete:op"), mock.deletes)
    }

    @Test fun unknownCancelResultResumesAtTheNextOpen() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        mock.rows["p1"] = CoreMock.Row("uploading")
        var suspended = true
        mock.override = { method, _, _ -> if (method == "attachment.prepare.cancel" && suspended) CoreMock.suspended(method) else null }
        assertTrue(queue.startDelete(job("p1")))
        until("cancel tried") { mock.count("attachment.prepare.cancel") == 1 }
        settle()
        assertEquals(DeleteOutcome.WORKING, queue.deleting.value.values.single().outcome)
        suspended = false
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.UNKNOWN)
        settle()
        session.status.value = shown()
        until("removed") { queue.deleting.value.isEmpty() && mock.count("attachment.prepare.cancel") == 2 }
        assertEquals("fenced", mock.rows.getValue("p1").state)
    }

    @Test fun removeFromThisDeviceIsLocalOnly() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        mock.rows["p1"] = CoreMock.Row("committed")
        mock.journal["op"] = CoreMock.Journal(CoreMock.fingerprint(kotlinx.serialization.json.Json.parseToJsonElement(body("p1"))))
        assertTrue(queue.startDelete(job("p1")))
        until("undecided") { queue.deleting.value.values.singleOrNull()?.outcome == DeleteOutcome.UNDECIDED }
        val before = mock.calls.size
        assertTrue(queue.removeDelete("a", "op"))
        settle()
        assertEquals(before, mock.calls.size)
        assertTrue(queue.deleting.value.isEmpty())
        assertTrue(journal.loadDeletes("a").isEmpty())
    }

    @Test fun undecidedDeletesAreShownAgainAtTheNextOpen() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        journal.saveDeletes("a", listOf(job("p1").copy(outcome = DeleteOutcome.UNDECIDED)))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.UNKNOWN)
        settle()
        assertNull(repo.gate.epoch("a"))
        session.status.value = shown()
        until("loaded") { queue.deleting.value.isNotEmpty() }
        assertNotNull(queue.deleting.value.values.single())
    }

    @Test fun suspendBusyIsRetriedWithBackoff() = runTest(timeout = 5.seconds) {
        val waits = mutableListOf<Long>()
        var calls = 0
        val driver = object : ClientLifecycleDriver {
            override suspend fun open(): ClientResult<Unit> = ClientResult.Ready(Unit)
            override suspend fun suspend(): ClientResult<Unit> {
                calls++
                return if (calls <= 2) ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 18, ClientOutcome.NONE)) else ClientResult.Ready(Unit)
            }
            override suspend fun appLockRead() = AppLockReading(AppLockPhase.OPEN, enabled = false, account = "a")
        }
        val session = DefaultClientSessionRepository(driver, kotlinx.coroutines.Dispatchers.Unconfined, wait = { waits += it })
        session.foreground()
        session.background()
        assertEquals(3, calls)
        assertEquals(listOf(250L, 500L), waits)
        assertTrue(session.status.value.suspended)
        assertEquals(ClientPhase.OPEN, session.status.value.phase)
        assertNull(session.status.value.problem)
    }

    private fun digest() = object : PlaintextDigest {
        override fun update(bytes: ByteArray, offset: Int, length: Int) = Unit
        override fun hex() = "d".repeat(64)
    }

    @Test fun appLockSealsEveryOpenAccount() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        queue.openAccount("b")
        val epochB = repo.gate.epoch("b")!!
        // The lock names the shown account; the other account open here closes as well.
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        settle()
        assertNull(repo.gate.epoch("a"))
        assertNull(repo.gate.epoch("b"))
        assertTrue(queue.open.value.isEmpty())
        mock.paused += "pb"
        val before = mock.calls.size
        repo.resumeListed("b", epochB, listOf("pb")) { false }
        assertEquals(before, mock.calls.size)
    }

    @Test fun latePrepareRecordAfterLockDoesNotReloadTheSealedStore() = engine(hold = "attachment.prepare.finish") { scope ->
        until("opened") { repo.gate.epoch("a") != null }
        val staged = File(repo.outbox("a"), "f").apply { writeBytes(ByteArray(10)) }
        val recorded = mutableListOf<List<String>>()
        val sent = scope.backgroundScope.async {
            repo.send("a", MediaDestination("c", null), "", listOf(StagedMedia(staged, "f.bin", "application/pdf")), "op", { sent -> recorded += sent.prepares; ClientResult.Ready(Unit) })
        }
        held.entered.await()
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.LOCKED, appLockAccount = "a")
        settle()
        held.release.complete(Unit)
        val result = sent.await()
        // That finish was issued while open; nothing after it: no record of the prepares, no send.
        held.violations.remove("attachment.prepare.finish")
        assertTrue(result is ClientResult.Failed)
        assertTrue(recorded.isEmpty())
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun sealedStoreRefusesLoadOutsideUnlock() = runTest(timeout = 5.seconds) {
        var opens = 0
        val counting = object : DraftCipher by cipher {
            override fun open(sealed: ByteArray, associated: ByteArray): ByteArray {
                opens++
                return cipher.open(sealed, associated)
            }
        }
        val store = EncryptedChatOutboxRepository(Files.createTempDirectory("outbox").toFile(), counting)
        val send = QueuedSend("local:op", "op", "caption", 1, prepares = listOf("p1"), paused = true)
        store.save("a", "c", listOf(send))
        store.saveDeletes("a", listOf(job("p1")))
        store.seal("a")
        opens = 0
        // Sealed: the prepare record and progress writes are refused, and nothing is decrypted.
        assertTrue(!store.readable("a"))
        assertTrue(store.load("a", "c").isEmpty())
        assertTrue(store.update("a", "c") { it.map { s -> s.copy(prepares = listOf("p9")) } } is ClientResult.Failed)
        assertTrue(store.save("a", "c", emptyList()) is ClientResult.Failed)
        assertTrue(store.loadDeletes("a").isEmpty())
        assertTrue(store.heldPrepares("a").isEmpty())
        assertEquals(0, opens)
        // The explicit open of the unlock path: the same write succeeds.
        store.admit("a")
        assertTrue(store.update("a", "c") { it.map { s -> s.copy(fraction = .5f) } } is ClientResult.Ready)
        assertEquals(listOf(send.copy(fraction = .5f)), store.load("a", "c"))
        assertEquals(1, store.loadDeletes("a").size)
    }

    @Test fun accountLockSealsOnlyThatAccount() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        queue.openAccount("b")
        // Lock now of one account (or its session leaving): that account only.
        queue.seal("b")
        assertNull(repo.gate.epoch("b"))
        assertNotNull(repo.gate.epoch("a"))
        assertTrue("b" in journal.sealed)
        assertTrue("a" !in journal.sealed)
    }

    @Test fun removeOnAKnownIdRowIsScopeLocalAndGated() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        journal.saveDeletes("a", listOf(job("p1").copy(messageId = "m1", outcome = DeleteOutcome.NOT_DELETED)))
        queue.closeAccount("a")
        queue.openAccount("a")
        until("loaded") { queue.deleting.value.isNotEmpty() }
        assertTrue(queue.removeDelete("a", "op"))
        settle()
        val deletes = mock.of("conversation.delete")
        assertEquals(1, deletes.size)
        assertEquals("local", deletes.single()["body"]!!.jsonObject["scope"]!!.jsonPrimitive.content)
        assertEquals("remove:op", deletes.single()["operation_id"]!!.jsonPrimitive.content)
        assertEquals(0, mock.count("attachment.prepare.cancel"))
        assertTrue(journal.loadDeletes("a").isEmpty())
    }

    @Test fun purgeCancelsWithStoredGenerations() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        journal.saveDeletes("a", listOf(job("p1", "p2")))
        mock.rows["p1"] = CoreMock.Row("committed")
        mock.rows["p2"] = CoreMock.Row("committed", generation = 3)
        queue.purgeAccount("a")
        held.violations.removeAll { it in setOf("attachment.prepare.cancel", "attachment.transfer.list", "attachment.import.cancel") }
        // No status read; one cancel per prepare; the stale one is not retried.
        assertEquals(0, mock.count("attachment.prepare.status"))
        assertEquals(2, mock.count("attachment.prepare.cancel"))
        assertNull(repo.outbox("a"))
    }

    @Test fun drainedReplayStartsPausedAndIsResumed() = drained(clientResumes = true)

    @Test fun drainedReplayDoesNotCompleteWithoutAClientResume() = drained(clientResumes = false)

    /**
     * A replay after a lock drain starts paused in the SDK and stays paused until the client resumes it: the fake never
     * releases it by itself. With [clientResumes] false (the person paused it, so the client does not resume), it never
     * completes.
     */
    private fun drained(clientResumes: Boolean) = runTest(timeout = 15.seconds) {
        val abi = FakeAbi()
        val mock = CoreMock(abi)
        val root = Files.createTempDirectory("media-drain").toFile()
        val client = (CoreClient.open(abi, root.path, "a".repeat(64)) as CoreResult.Success).value
        val resumed = CompletableDeferred<Unit>()
        val events = kotlinx.coroutines.flow.MutableSharedFlow<TransferEvent>(extraBufferCapacity = 8)
        val transport = object : RepositoryTransport by SdkRepositoryTransport({ client }) {
            val inner = SdkRepositoryTransport { client }
            override suspend fun execute(request: org.ramflux.sdk.CoreRequest): CoreResult<kotlinx.serialization.json.JsonObject> {
                if (request.method == "attachment.transfer.resume") resumed.complete(Unit)
                return inner.execute(request)
            }
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
                // The paused start: no answer until the client resumed the transfer, however long that takes.
                if (request.method == "conversation.send") resumed.await()
                return inner.executeSecret(request)
            }
        }
        try {
            val repo = DefaultMediaRepository(transport, root, { digest() }, cipher, pause = {}, transferEvents = { events }, checkWaits = emptyList())
            repo.gate.open("a")
            val staged = File(repo.outbox("a"), "f").apply { writeBytes(ByteArray(10)) }
            var prepare = ""
            val send = backgroundScope.async {
                repo.send("a", MediaDestination("c", null), "", listOf(StagedMedia(staged, "f.bin", "application/pdf")), "op", { sent -> prepare = sent.prepares.single(); ClientResult.Ready(Unit) })
            }
            until("send issued") { prepare.isNotEmpty() && events.subscriptionCount.value > 0 }
            if (!clientResumes) repo.pauseUpload("a", "op", true)
            events.emit(TransferEvent(true, prepare, null, null, "paused", 1, 3, 10, null, true))
            if (clientResumes) {
                until("sent") { send.isCompleted }
                assertTrue(send.await() is ClientResult.Ready)
            } else {
                settle()
                settle()
                assertTrue(!send.isCompleted)
                assertEquals(0, mock.count("attachment.transfer.resume"))
                send.cancel()
            }
        } finally {
            client.close()
            root.deleteRecursively()
        }
    }

    @Test fun closingTheAccountSealsItsStore() = engine {
        until("opened") { repo.gate.epoch("a") != null }
        assertTrue(journal.readable("a"))
        session.status.value = ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.UNKNOWN)
        settle()
        assertTrue("a" in journal.sealed)
        session.status.value = shown()
        until("reopened") { repo.gate.epoch("a") != null }
        assertTrue(journal.readable("a"))
    }
}
