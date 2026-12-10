// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

/**
 * Cancel before the request is issued, one cancel sequence per send at a time, and stored before sent: the repository
 * and the application queue against a fake that behaves like core. Every test ends with no call for a closed account and
 * no delivery caused by the client after a delete was confirmed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaCancelTest {
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmDraftCipher { key }

    private class Session : ClientSessionRepository {
        override val status = MutableStateFlow(ClientSnapshot(ClientPhase.OPEN, 1, appLock = AppLockPhase.OPEN, shownAccount = "a"))
        override suspend fun foreground() = Unit
        override suspend fun background() = Unit
        override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    /**
     * The client side of the SDK boundary: every call is logged in order; a call made for a closed account is a violation;
     * the n-th call of a method can be held until released.
     */
    private class Holds(private val inner: RepositoryTransport, private val closed: (String) -> Boolean) : RepositoryTransport by inner {
        val violations = CopyOnWriteArrayList<String>()
        val log = CopyOnWriteArrayList<String>()
        private val counts = ConcurrentHashMap<String, Int>()
        private val holds = ConcurrentHashMap<String, Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()

        /** Holds the [nth] call of [method]: the first deferred completes when it arrives, the call goes on when the second does. */
        fun hold(method: String, nth: Int = 1): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> =
            (CompletableDeferred<Unit>() to CompletableDeferred<Unit>()).also { holds["$method#$nth"] = it }

        private suspend fun check(method: String, account: String?) {
            if (account != null && closed(account)) violations += method
            val n = counts.merge(method, 1, Int::plus)!!
            log += method
            holds["$method#$n"]?.let { (entered, release) ->
                entered.complete(Unit)
                release.await()
            }
        }

        override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> {
            check(request.method, request.accountId)
            return inner.execute(request)
        }

        override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> {
            check(request.method, request.accountId)
            return inner.executeSecret(request)
        }
    }

    private inner class Engine(scope: TestScope, journal: MediaDeleteJournal? = null) {
        val abi = FakeAbi()
        val mock = CoreMock(abi)
        val root: File = Files.createTempDirectory("media-cancel").toFile()
        lateinit var client: CoreClient
        private var gate: MediaGate? = null
        val held = Holds(SdkRepositoryTransport { client }) { gate?.epoch(it) == null }
        val repo = DefaultMediaRepository(held, root, { digest() }, cipher, pause = {}, checkWaits = emptyList())
        val session = Session()
        val memory = MemoryDeleteJournal()
        val journal: MediaDeleteJournal = journal ?: memory
        val queue: MediaTransfers by lazy { MediaTransfers(repo, session, scope.backgroundScope, this.journal) }
        val dest = MediaDestination("c", null)

        init {
            gate = repo.gate
        }

        fun staged(name: String, bytes: Int) = StagedMedia(File(repo.outbox("a"), name).apply { writeBytes(ByteArray(bytes)) }, "$name.bin", "application/pdf")

        fun cancels(prepare: String) = mock.of("attachment.prepare.cancel").count { it["body"]!!.jsonObject["prepare_id"]!!.jsonPrimitive.content == prepare }

        suspend fun close() {
            assertEquals("no call for a closed account", emptyList<String>(), held.violations.toList())
            assertEquals("no delivery caused by the client after the confirm", 0, mock.clientDeliveriesAfterA0)
            client.close()
            root.deleteRecursively()
        }
    }

    private fun engine(journal: MediaDeleteJournal? = null, block: suspend Engine.(TestScope) -> Unit) = runTest(timeout = 20.seconds) {
        val engine = Engine(this, journal)
        engine.client = (CoreClient.open(engine.abi, engine.root.path, "a".repeat(64)) as CoreResult.Success).value
        engine.queue
        try {
            settle()
            until("opened") { engine.repo.gate.epoch("a") != null }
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
        repeat(100) {
            yield()
            Thread.sleep(1)
        }
    }

    private fun digest() = object : PlaintextDigest {
        override fun update(bytes: ByteArray, offset: Int, length: Int) = Unit
        override fun hex() = "d".repeat(64)
    }

    private fun body(vararg prepares: String) =
        """{"conversation_id":"c","text":"cap","prepares":[${prepares.joinToString(",") { """{"prepare_id":"$it"}""" }}]}"""

    private fun job(vararg prepares: String) = DeleteJob("a", "local:op", "op", "c", null, "cap", 1, prepares.toList(), body = body(*prepares))

    private val chunk = 524_288

    @Test fun cancelDuringFirstUploadThenUploadCompletesNeverSends() = engine { scope ->
        // Two items; the third chunk of item 0 is held when the person taps Cancel.
        val (entered, release) = held.hold("attachment.prepare.chunk", 3)
        val log = CopyOnWriteArrayList<String>()
        val send = scope.backgroundScope.async {
            queue.upload("a", dest, "", listOf(staged("f0", chunk * 3 + 1), staged("f1", 10)), "op") {
                log += "commit"
                ClientResult.Ready(Unit)
            }
        }
        entered.await()
        // The choice is stored while the chunk is still in flight; the row may change right after.
        val mark = queue.cancelPending("a", "op") {
            log += "stored"
            PendingMark.MARKED
        }
        assertEquals(PendingMark.MARKED, mark)
        release.complete(Unit)
        val result = send.await()
        until("cancelled") { cancels("p-1") == 1 }
        settle()
        assertEquals(MediaTransfers.STOPPED_HERE, (result as ClientResult.Failed).problem.statusName)
        assertEquals(listOf("stored"), log.toList())
        // Item 0's prepare is read once and cancelled once; it ends fenced. Nothing more of it, nothing of item 1.
        assertEquals(1, mock.count("attachment.prepare.begin"))
        assertEquals(3, mock.count("attachment.prepare.chunk"))
        assertEquals(0, mock.count("attachment.prepare.finish"))
        assertEquals(1, mock.count("attachment.prepare.status"))
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        assertEquals("fenced", mock.rows.getValue("p-1").state)
        assertEquals(0, mock.count("conversation.send"))
        until("lock released") { queue.locks.size() == 0 }
    }

    @Test fun cancelWhileBeginInFlightCancelsTheLateId() = engine { scope ->
        // The begin's answer is held when the person taps Cancel; it answers with id P afterwards.
        val (entered, release) = held.hold("attachment.prepare.begin")
        val send = scope.backgroundScope.async { queue.upload("a", dest, "", listOf(staged("f0", 10)), "op") { ClientResult.Ready(Unit) } }
        entered.await()
        assertEquals(PendingMark.MARKED, queue.cancelPending("a", "op") { PendingMark.MARKED })
        release.complete(Unit)
        assertTrue(send.await() is ClientResult.Failed)
        until("cancelled") { cancels("p-1") == 1 }
        assertEquals(1, mock.count("attachment.prepare.status"))
        assertEquals("fenced", mock.rows.getValue("p-1").state)
        assertEquals(0, mock.count("attachment.prepare.chunk"))
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun cancelRacingTheCommitPointFindsTheRowIssued() = engine { scope ->
        // At the queue: the commit holds the lock while it stores; the cancel waits, then reads the entry issued.
        val storing = CompletableDeferred<Unit>()
        val stored = CompletableDeferred<Unit>()
        var issued = false
        val send = scope.backgroundScope.async {
            queue.upload("a", dest, "", listOf(staged("f0", 10)), "op") {
                storing.complete(Unit)
                stored.await()
                issued = true
                ClientResult.Ready(Unit)
            }
        }
        storing.await()
        val cancel = scope.backgroundScope.async { queue.cancelPending("a", "op") { if (issued) PendingMark.ISSUED else PendingMark.MARKED } }
        settle()
        assertFalse(cancel.isCompleted)
        stored.complete(Unit)
        assertEquals(PendingMark.ISSUED, cancel.await())
        assertTrue(send.await() is ClientResult.Ready)
        // The cancel did not touch the prepares of an issued send.
        assertEquals(0, mock.count("attachment.prepare.cancel"))
    }

    @Test fun newKeyAndDeleteRunOneAtATime() = engine { scope ->
        // An issued row refused `expired`, rows granted, the journal pending (one device has it). K starts; the
        // delete is confirmed while K's read is held.
        mock.devices += "peer-2"
        mock.rows["p1"] = CoreMock.Row("granted")
        mock.interrupt("op", Json.parseToJsonElement(body("p1")).jsonObject, 1)
        val (entered, release) = held.hold("attachment.prepare.status")
        var decided: NewKey? = null
        val k = scope.backgroundScope.async { queue.retireForNewKey("a", "op", { listOf("p1") }) { decided = it } }
        entered.await()
        mock.markA0()
        val delete = scope.backgroundScope.async { queue.startDelete(job("p1")) }
        settle()
        release.complete(Unit)
        assertEquals(NewKey.STAY, k.await())
        assertEquals(NewKey.STAY, decided)
        assertTrue(delete.await())
        until("delete ended") { queue.deleting.value.values.singleOrNull()?.outcome == DeleteOutcome.UNDECIDED }
        // Exactly one cancel; no forged `fenced`, no new key, no "never delivered".
        assertEquals(1, cancels("p1"))
        assertEquals("cleaning", mock.rows.getValue("p1").state)
        assertEquals(1, mock.deliveries.count { it.first == "op" })
    }

    @Test fun secondRequesterReadsBeforeItCancels() = engine { scope ->
        // The first holder's cancel turns the row `cleaning` while a delete waits for the lock.
        mock.rows["p1"] = CoreMock.Row("committed")
        mock.journal["op"] = CoreMock.Journal(CoreMock.fingerprint(Json.parseToJsonElement(body("p1"))))
        val (entered, release) = held.hold("attachment.prepare.cancel")
        val k = scope.backgroundScope.async { queue.retireForNewKey("a", "op", { listOf("p1") }) {} }
        entered.await()
        mock.markA0()
        val delete = scope.backgroundScope.async { queue.startDelete(job("p1")) }
        settle()
        val before = held.log.size
        release.complete(Unit)
        k.await()
        assertTrue(delete.await())
        until("delete ended") { queue.deleting.value.values.singleOrNull()?.outcome == DeleteOutcome.UNDECIDED }
        val after = held.log.drop(before).filter { it.startsWith("attachment.prepare.") || it == "conversation.send" }
        assertEquals("attachment.prepare.status", after.first())
        assertEquals(1, mock.count("attachment.prepare.cancel"))
    }

    @Test fun restartContinuationNeverCancelsAgain() = engine {
        // The delete journal reads WORKING and the dead process's cancel already applied (`cleaning`).
        queue.closeAccount("a")
        memory.saveDeletes("a", listOf(job("p1")))
        mock.rows["p1"] = CoreMock.Row("cleaning")
        mock.journal["op"] = CoreMock.Journal(CoreMock.fingerprint(Json.parseToJsonElement(body("p1"))))
        mock.journal.getValue("op").completed =
            Json.parseToJsonElement("""{"message_id":"m1","conversation_id":"c","delivery_state":"submitted","deliveries":[]}""").jsonObject
        mock.markA0()
        queue.openAccount("a")
        until("deleted") { mock.deletes.isNotEmpty() && queue.deleting.value.isEmpty() }
        assertEquals(0, mock.count("attachment.prepare.cancel"))
        assertEquals(1, mock.count("attachment.prepare.status"))
        assertEquals(1, mock.count("conversation.send"))
        assertEquals(listOf("m1" to "delete:op"), mock.deletes)
    }

    @Test fun entryLockIsReleasedWhenTheAccountSeals() = engine { scope ->
        // A holder blocked in a gated call and a waiter queued; the account seals.
        mock.rows["p1"] = CoreMock.Row("granted")
        val (entered, release) = held.hold("attachment.prepare.status")
        val holder = scope.backgroundScope.async { queue.retireForNewKey("a", "op", { listOf("p1") }) {} }
        entered.await()
        var waiterRead = false
        val waiter = scope.backgroundScope.async { queue.retireForNewKey("a", "op", { waiterRead = true; listOf("p1") }) {} }
        settle()
        queue.closeAccount("a")
        release.complete(Unit)
        // The holder's answer arrives after the seal: dropped, nothing decided, the lock released.
        assertEquals(NewKey.UNKNOWN, holder.await())
        // The waiter gets the lock, sees the closed account and makes no call.
        assertNull(waiter.await())
        assertFalse(waiterRead)
        assertEquals(0, mock.count("attachment.prepare.cancel"))
        assertEquals(0, queue.locks.size())
        // After the unlock exactly one sequence runs.
        queue.openAccount("a")
        assertEquals(NewKey.STAY, queue.retireForNewKey("a", "op", { listOf("p1") }) {})
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        // A holder whose task is cancelled by the seal (a local cancel waiting in its mark) releases the lock too.
        val marking = CompletableDeferred<Unit>()
        val cancel = scope.backgroundScope.async { queue.cancelPending("a", "op2") { marking.complete(Unit); CompletableDeferred<Unit>().await(); PendingMark.MARKED } }
        marking.await()
        val queued = scope.backgroundScope.async { queue.retireForNewKey("a", "op2", { emptyList() }) {} }
        settle()
        queue.closeAccount("a")
        assertEquals(PendingMark.LOCKED, cancel.await())
        // The waiter queued behind it gets the lock, sees the closed account, and makes no call.
        assertNull(queued.await())
        queue.openAccount("a")
        assertEquals(NewKey.ALLOWED, queue.retireForNewKey("a", "op2", { emptyList() }) {})
        assertEquals(0, queue.locks.size())
    }

    @Test fun failingCommitWriteSendsNothingAndASameKeyRetryReusesThePrepares() = engine {
        // In the repository: the commit point could not store; no request goes and no prepare is cancelled.
        val file = staged("f0", chunk + 1)
        val refused = queue.upload("a", dest, "", listOf(file), "op") {
            ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        }
        assertEquals(ClientFailureKind.STORAGE, (refused as ClientResult.Failed).problem.kind)
        assertEquals(0, mock.count("conversation.send"))
        assertEquals(0, mock.count("attachment.prepare.cancel"))
        val chunks = mock.count("attachment.prepare.chunk")
        // Retry under the same key: the accepted prepare comes back from its begin, no chunk is sent again.
        val sent = queue.upload("a", dest, "", listOf(file), "op") { ClientResult.Ready(Unit) }
        assertTrue(sent is ClientResult.Ready)
        assertEquals(chunks, mock.count("attachment.prepare.chunk"))
        assertEquals(1, mock.count("conversation.send"))
        assertEquals(1, mock.deliveries.size)
    }

    @Test fun aCommitAfterAStopOrADeleteStoresAndSendsNothing() = engine { scope ->
        // The commit point re-checks the stop and the journal holding the lock.
        val (entered, release) = held.hold("attachment.prepare.finish")
        var stored = 0
        val send = scope.backgroundScope.async { queue.upload("a", dest, "", listOf(staged("f0", 10)), "op") { stored++; ClientResult.Ready(Unit) } }
        entered.await()
        repo.requestStop("a", "op")
        release.complete(Unit)
        assertTrue(send.await() is ClientResult.Failed)
        assertEquals(0, stored)
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun aStopAfterTheSendsOwnCheckIsRefusedAtTheCommitPoint() = engine { scope ->
        // The send passes its own stop check after `quiet`, then waits for the lock another sequence holds; the stop lands
        // meanwhile and that sequence stores nothing (its mark write failed). The commit point alone refuses it.
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = scope.backgroundScope.async { queue.locked("a", "op") { holding.complete(Unit); release.await() } }
        holding.await()
        var stored = 0
        val send = scope.backgroundScope.async { queue.upload("a", dest, "", listOf(staged("f0", 10)), "op") { stored++; ClientResult.Ready(Unit) } }
        until("waiting at the commit point") { queue.locks.users("a", "op") == 2 }
        assertTrue(repo.requestStop("a", "op") != null)
        release.complete(Unit)
        holder.await()
        assertTrue(send.await() is ClientResult.Failed)
        assertEquals(0, stored)
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun refusedDeleteJournalMakesNoCoreCall() {
        // The journal refuses the record written before any SDK call.
        val refusing = object : MediaDeleteJournal by MemoryDeleteJournal() {
            override suspend fun updateDeletes(account: String, change: (List<DeleteJob>) -> List<DeleteJob>): ClientResult<Unit> =
                ClientResult.Failed(ClientProblem(ClientFailureKind.STORAGE, 8, ClientOutcome.NONE))
        }
        engine(refusing) {
            mock.rows["p1"] = CoreMock.Row("committed")
            val before = mock.calls.size
            assertFalse(queue.startDelete(job("p1")))
            settle()
            assertEquals(before, mock.calls.size)
            assertTrue(queue.deleting.value.isEmpty())
            // The confirm can be repeated: it asks again, and is refused again.
            assertFalse(queue.startDelete(job("p1")))
            assertEquals(before, mock.calls.size)
        }
    }

    @Test fun purgeCancelsQueuedSendsWithTheirStoredGenerations() = engine {
        // The sign-out purge also cancels the prepares of queued issued sends, with the generation stored with them.
        memory.queued["a"] = mapOf("q1" to 3L)
        memory.saveDeletes("a", listOf(job("d1")))
        mock.rows["q1"] = CoreMock.Row("granted", generation = 3)
        mock.rows["d1"] = CoreMock.Row("committed")
        queue.purgeAccount("a")
        held.violations.removeAll { it in setOf("attachment.prepare.cancel", "attachment.transfer.list", "attachment.import.cancel") }
        assertEquals(0, mock.count("attachment.prepare.status"))
        assertEquals("cleaning", mock.rows.getValue("q1").state)
        assertEquals("cleaning", mock.rows.getValue("d1").state)
        assertEquals(0, queue.locks.size())
    }
}
