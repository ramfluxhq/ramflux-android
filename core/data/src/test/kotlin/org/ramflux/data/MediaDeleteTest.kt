// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.nio.file.Files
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest

/**
 * The delete for everyone of a send that may have left this device, against a fake that behaves like core (cancel
 * transitions, the journal, parked copies, refusals without `effects`). Every test ends with no delivery caused by a
 * call the client made after the person confirmed, and no call for a closed account.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaDeleteTest {
    private val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmDraftCipher { key }

    /** The exact request a media send of [prepares] to conversation "c" carries, as the repository writes it. */
    private fun body(vararg prepares: String, text: String = "cap") =
        """{"conversation_id":"c","text":"$text","prepares":[${prepares.joinToString(",") { """{"prepare_id":"$it"}""" }}]}"""

    private fun job(vararg prepares: String, body: String? = body(*prepares), id: String? = null) =
        DeleteJob("a", "local:op", "op", "c", null, "cap", 1, prepares.toList(), body = body, messageId = id)

    private inner class Core(transport: (RepositoryTransport) -> RepositoryTransport = { it }) {
        val abi = FakeAbi()
        val mock = CoreMock(abi)
        val root = Files.createTempDirectory("media-delete").toFile()
        lateinit var client: CoreClient
        val waits = mutableListOf<Long>()
        private var gate: MediaGate? = null
        val watch = Watch(SdkRepositoryTransport { client }, { gate?.epoch(it) == null })
        val repo = DefaultMediaRepository(
            transport(watch), root, { error("no digest") }, cipher,
            pause = { waits += it }, checkWaits = emptyList(),
        )
        val epoch = repo.gate.open("a")
        val learned = mutableListOf<String>()

        init {
            gate = repo.gate
        }

        fun row(id: String, state: String, generation: Long = 1) {
            mock.rows[id] = CoreMock.Row(state, generation)
        }

        fun parsed(text: String) = Json.parseToJsonElement(text).jsonObject

        /** The journal of "op" as a completed send that delivered message [id] (or pending). */
        fun journal(text: String, completed: String? = null, state: String = "submitted") {
            val entry = CoreMock.Journal(CoreMock.fingerprint(parsed(text)))
            if (completed != null || state == "failed") {
                entry.completed = parsed(
                    """{"message_id":${completed?.let { "\"$it\"" } ?: "null"},"conversation_id":"c","client_message_id":"h","delivery_state":"$state","deliveries":[]}""",
                )
            }
            mock.journal["op"] = entry
        }

        suspend fun run(job: DeleteJob, known: () -> String? = { null }): DeleteEnd {
            mock.markA0()
            return repo.runDelete(job, epoch, known) { learned += it }
        }

        fun cancels() = mock.of("attachment.prepare.cancel").map { it["body"]!!.jsonObject["prepare_id"]!!.jsonPrimitive.content }

        suspend fun close() {
            assertEquals("no call for a closed account", emptyList<String>(), watch.violations.toList())
            assertEquals("no delivery caused by the client after the confirm", 0, mock.clientDeliveriesAfterA0)
            client.close()
            root.deleteRecursively()
        }
    }

    private fun core(transport: (RepositoryTransport) -> RepositoryTransport = { it }, block: suspend Core.() -> Unit) = runTest(timeout = 10.seconds) {
        val core = Core(transport)
        core.client = (CoreClient.open(core.abi, core.root.path, "a".repeat(64)) as CoreResult.Success).value
        try {
            core.block()
        } finally {
            core.close()
        }
    }

    @Test fun fencedAfterCancelIsRemovedWithoutDelete() = core {
        row("p1", "uploading")
        assertEquals(DeleteEnd.NEVER_DELIVERED, run(job("p1")))
        assertEquals(listOf("p1"), cancels())
        assertEquals(0, mock.count("conversation.send"))
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun twinThatDeliversBetweenReadAndCancelIsDeletedById() = core {
        row("p1", "uploading")
        // A send the app left in the background goes on in the SDK; its continuation runs before the cancel.
        mock.beforeCancel = { mock.finishTwin("op", parsed(body("p1"))) }
        assertEquals(DeleteEnd.DELETED, run(job("p1")))
        assertEquals("cleaning", mock.rows.getValue("p1").state)
        assertEquals(1, mock.count("conversation.send"))
        assertEquals(listOf("m-op" to "delete:op"), mock.deletes)
        assertEquals(listOf("m-op"), learned)
        assertEquals(1, mock.count("attachment.revoke"))
    }

    @Test fun twinInterruptedMidDeliveryIsUndecided() = core {
        mock.devices += "peer-2"
        row("p1", "uploading")
        mock.beforeCancel = { mock.finishTwin("op", parsed(body("p1")), complete = false) }
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun albumWithOneFencedIsNeverDelivered() = core {
        row("p1", "uploading")
        row("p2", "committed")
        assertEquals(DeleteEnd.NEVER_DELIVERED, run(job("p1", "p2")))
        assertEquals(listOf("fenced", "cleaning"), listOf(mock.rows.getValue("p1").state, mock.rows.getValue("p2").state))
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun allCommittedEndsUndecidedInA() = core {
        row("p1", "committed")
        journal(body("p1"))
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(1, mock.count("conversation.send"))
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun partialDeliveryUsesTheStoredId() = core {
        row("p1", "granted")
        journal(body("p1"), completed = "m1", state = "failed")
        assertEquals(DeleteEnd.DELETED, run(job("p1")))
        assertEquals(listOf("m1" to "delete:op"), mock.deletes)
    }

    @Test fun cancelAlwaysPrecedesTheReplay() = core {
        row("p1", "admitted")
        row("p2", "admitted")
        journal(body("p1", "p2"), completed = "m1")
        assertEquals(DeleteEnd.DELETED, run(job("p1", "p2")))
        val order = mock.calls.map { mock.method(it) }.filter { it in setOf("attachment.prepare.cancel", "conversation.send", "conversation.delete") }
        assertEquals(listOf("attachment.prepare.cancel", "attachment.prepare.cancel", "conversation.send", "conversation.delete"), order)
    }

    @Test fun noClientCallDeliversAfterTheDelete() {
        val states = listOf("accepting", "accepted", "reserved", "sealing", "bound", "uploading", "committed", "granted", "admitted", "cleaning", "fenced")
        for (state in states) for (completed in listOf(false, true)) for (twin in listOf("none", "parked", "continuation")) {
            core {
                mock.devices += "peer-2"
                row("p1", state)
                // A cancelled prepare has no copy left in the SDK: the earlier cancel drained it.
                val live = state !in setOf("cleaning", "fenced")
                if (twin == "parked" && live) mock.twins["op"] = listOf("p1")
                if (twin == "continuation" && live) {
                    mock.beforeCancel = { mock.finishTwin("op", parsed(body("p1")), complete = completed) }
                } else if (completed) {
                    journal(body("p1"), completed = "m1")
                } else {
                    journal(body("p1"))
                }
                val end = run(job("p1"))
                val atCancel = if (twin == "continuation" && live) "admitted" else state
                val expected = when {
                    atCancel == "fenced" || atCancel in setOf("accepting", "accepted", "reserved", "sealing", "bound", "uploading") -> DeleteEnd.NEVER_DELIVERED
                    completed -> DeleteEnd.DELETED
                    else -> DeleteEnd.UNDECIDED
                }
                assertEquals("$state/$completed/$twin", expected, end)
            }
        }
    }

    @Test fun cleaningIsNeverCancelledAgain() = core {
        row("p1", "cleaning")
        journal(body("p1"))
        // A second cancel would turn the row `fenced` and wrongly prove it was never delivered.
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertTrue(cancels().isEmpty())
    }

    @Test fun ownCallRefusedCancelledIsNoProof() = core {
        row("p1", "admitted")
        journal(body("p1"))
        // The send's own call already answered `cancelled`; the procedure ignores it and decides from core.
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun unknownCancelResultKeepsDeleting() = core {
        row("p1", "committed")
        mock.override = { method, _, _ -> if (method == "attachment.prepare.cancel") CoreMock.suspended(method) else null }
        assertEquals(DeleteEnd.STOPPED, run(job("p1")))
        assertEquals(0, mock.count("conversation.send"))
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun staleGenerationIsReadAgainOnce() = core {
        row("p1", "committed", generation = 2)
        // The first read is stale; the second read gives the new generation and the cancel goes through.
        mock.override = { method, _, count ->
            if (method == "attachment.prepare.status" && count == 1) CoreMock.ok(method, parsed("""{"prepare_id":"p1","generation":1,"state":"committed"}""")) else null
        }
        journal(body("p1"), completed = "m1")
        assertEquals(DeleteEnd.DELETED, run(job("p1")))
        assertEquals(2, mock.count("attachment.prepare.status"))
        assertEquals(2, mock.count("attachment.prepare.cancel"))
        // Stale twice: no answer, the delete waits.
        row("p2", "committed", generation = 5)
        mock.override = { method, _, _ ->
            if (method == "attachment.prepare.status") CoreMock.ok(method, parsed("""{"prepare_id":"p2","generation":1,"state":"committed"}""")) else null
        }
        assertEquals(DeleteEnd.STOPPED, repo.runDelete(job("p2"), epoch, { null }) {})
    }

    @Test fun replayCarriesTheIdenticalBody() = core {
        row("p1", "admitted")
        row("p2", "admitted")
        val original = body("p1", "p2", text = "  Café ́ ")
        journal(original, completed = "m1")
        assertEquals(DeleteEnd.DELETED, run(job("p1", "p2", body = original)))
        val replay = mock.of("conversation.send").single()
        assertEquals("op", replay["operation_id"]?.jsonPrimitive?.content)
        assertEquals(CoreMock.fingerprint(parsed(original)), CoreMock.fingerprint(replay["body"]!!))
    }

    @Test fun replayAfterRestartCarriesTheIdenticalBody() = runTest(timeout = 10.seconds) {
        // The send runs on one engine; the delete runs on a new one that reads the request back from the sealed journal.
        val core = Core()
        core.client = (CoreClient.open(core.abi, core.root.path, "a".repeat(64)) as CoreResult.Success).value
        try {
            with(core) {
                val sealed = EncryptedChatOutboxRepository(Files.createTempDirectory("journal").toFile(), cipher)
                row("p1", "admitted")
                val original = body("p1")
                journal(original, completed = "m1")
                sealed.saveDeletes("a", listOf(job("p1", body = original)))
                val restored = sealed.loadDeletes("a").single()
                assertEquals(original, restored.body)
                assertEquals(DeleteEnd.DELETED, run(restored))
                // A body that differs only by an explicit null group is another request: core refuses it.
                mock.journal["op2"] = CoreMock.Journal(CoreMock.fingerprint(parsed(original)), parsed("""{"message_id":"m2","conversation_id":"c"}"""))
                assertFalse(CoreMock.fingerprint(parsed(original)) == CoreMock.fingerprint(parsed(original.replace("\"text\"", "\"group_id\":null,\"text\""))))
            }
        } finally {
            core.close()
        }
    }

    @Test fun noPrepareIdsIsUndecided() = core {
        assertEquals(DeleteEnd.UNDECIDED, run(job(body = null)))
        assertTrue(mock.calls.isEmpty())
    }

    @Test fun missingBodyAllCleaningIsUndecided() = core {
        row("p1", "admitted")
        journal(body("p1"), completed = "m1")
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1", body = null)))
        assertEquals(0, mock.count("conversation.send"))
    }

    @Test fun deleteRetriesUnderTheSameKey() = core {
        row("p1", "admitted")
        journal(body("p1"), completed = "m1")
        mock.deleteAnswer = { count -> if (count == 1) CoreMock.suspended("conversation.delete") else null }
        assertEquals(DeleteEnd.STOPPED, run(job("p1")))
        assertEquals(listOf("m1"), learned)
        // The retry starts from the known id: no cancel after the delete step.
        val cancelsBefore = mock.count("attachment.prepare.cancel")
        assertEquals(DeleteEnd.DELETED, run(job("p1", id = "m1")))
        assertEquals(cancelsBefore, mock.count("attachment.prepare.cancel"))
        assertEquals(listOf("delete:op", "delete:op"), mock.of("conversation.delete").map { it["operation_id"]!!.jsonPrimitive.content })
        // A message already gone counts as deleted.
        assertEquals(DeleteEnd.DELETED, run(job("p1", id = "m1")))
    }

    @Test fun retryOfUndecidedNeverCancelsTwice() = core {
        row("p1", "committed")
        journal(body("p1"))
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(1, mock.count("attachment.prepare.cancel"))
        assertEquals(2, mock.count("conversation.send"))
        assertEquals("cleaning", mock.rows.getValue("p1").state)
    }

    @Test fun everyCancelSkipsCleaning() = core {
        row("p1", "cleaning")
        // The delete procedure, its retry, and a stop of a send still preparing all read first.
        run(job("p1"))
        run(job("p1"))
        assertFalse(repo.stopUpload("a", "missing"))
        assertTrue(cancels().isEmpty())
    }

    @Test fun reconciliationIsDetectedOnlyByReasonCode() = core {
        row("p1", "committed")
        journal(body("p1"))
        // Name and message say it, the reason code does not: an ordinary refusal, undecided without waiting.
        mock.override = { method, _, _ ->
            if (method == "conversation.send") {
                Json.parseToJsonElement(
                    """{"code":1,"response":{"ok":false,"method":"conversation.send","error":{"code":"OperationReconciliationRequired","name":"OperationReconciliationRequired","message":"OperationReconciliationRequired","reason_code":"other"}},"reason_code":"other"}""",
                ).jsonObject
            } else {
                null
            }
        }
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertTrue(waits.isEmpty())
        assertEquals(1, mock.count("conversation.send"))
        // The real one: waits of 2 s, 4 s and 8 s, then undecided.
        mock.override = { method, _, _ -> if (method == "conversation.send") CoreMock.reconcile(method) else null }
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(listOf(2_000L, 4_000L, 8_000L), waits)
        assertEquals(5, mock.count("conversation.send"))
    }

    @Test fun notSentAfterUnknownAttemptIsNotDiscardedLocally() = core {
        mock.devices += "peer-2"
        row("p1", "committed")
        // The first run reached one of two devices and left no record; a device joined; the next run was refused.
        mock.interrupt("op", parsed(body("p1")), 1)
        mock.devices += "peer-3"
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals("cleaning", mock.rows.getValue("p1").state)
        assertEquals(0, mock.count("conversation.delete"))
    }

    @Test fun aRevokeStillPendingIsAskedAgain() = core {
        row("p1", "admitted")
        journal(body("p1"), completed = "m1")
        mock.revokePending = true
        assertEquals(DeleteEnd.REVOKE_PENDING, run(job("p1")))
        mock.revokePending = false
        assertTrue(repo.revokeSettled("a", epoch, "m1"))
    }

    @Test fun aClosedAccountDecidesNothingAndCallsNothing() = core {
        row("p1", "uploading")
        repo.gate.close("a")
        assertEquals(DeleteEnd.STOPPED, run(job("p1")))
        assertTrue(mock.calls.isEmpty())
    }

    @Test fun theOwnCallsIdArrivingMidwayJumpsToTheDelete() = core {
        row("p1", "admitted")
        var known: String? = null
        mock.override = { method, _, _ ->
            if (method == "attachment.prepare.status") known = "m-own"
            null
        }
        assertEquals(DeleteEnd.DELETED, run(job("p1")) { known })
        assertEquals(0, mock.count("conversation.send"))
        assertEquals(listOf("m-own" to "delete:op"), mock.deletes)
    }

    @Test fun newKeyStaysWhenEveryPrepareIsCleaning() = core {
        mock.devices += "peer-2"
        row("p1", "committed")
        // An earlier run reached one of two devices and left no record; rows granted.
        mock.interrupt("op", parsed(body("p1")), 1)
        row("p0", "cleaning")
        assertEquals(NewKey.STAY, repo.retireForNewKey("a", listOf("p0", "p1")))
        // The skip rule: the cleaning prepare is not cancelled again.
        assertEquals(listOf("p1"), cancels())
        assertEquals(0, mock.count("attachment.prepare.begin"))
        assertEquals(NewKey.STAY, repo.retireForNewKey("a", emptyList()))
    }

    @Test fun expiredFromDrawStillReprepares() = core {
        // The draw deadline fenced the row before commit: the cancel-then-read proves the old key never delivered.
        row("p1", "fenced")
        row("p2", "accepted")
        assertEquals(NewKey.ALLOWED, repo.retireForNewKey("a", listOf("p1", "p2")))
        assertEquals(listOf("p2"), cancels())
    }

    @Test fun unknownCancelResultNeverMintsAKeyInTheStore() = core {
        row("p1", "uploading")
        mock.override = { method, _, _ -> if (method == "attachment.prepare.cancel") CoreMock.suspended(method) else null }
        assertEquals(NewKey.UNKNOWN, repo.retireForNewKey("a", listOf("p1")))
    }

    @Test fun pendingReplayResolvesViaSendStatusInsteadOfNoIdPrematurely() = core {
        row("p1", "cleaning")
        var statusPolls = 0
        mock.override = { method, _, _ ->
            when (method) {
                "conversation.send" -> CoreMock.ok(
                    method,
                    parsed(
                        """{"client_message_id":"VT3bvEhz","conversation_id":"c","deliveries":[],""" +
                            """"delivery_state":"pending","message_id":null,"reason":"submitting"}""",
                    ),
                )
                "conversation.send.status" -> {
                    statusPolls++
                    if (statusPolls == 1) {
                        CoreMock.ok(
                            method,
                            parsed("""{"phase":"delivering","delivered":false,"effects":"none","message_id":null,"cancelled":false,"attachments":[]}"""),
                        )
                    } else {
                        CoreMock.ok(
                            method,
                            parsed("""{"phase":"completed","delivered":true,"effects":"submitted","message_id":"n7TX9YtG","cancelled":false,"attachments":[]}"""),
                        )
                    }
                }
                else -> null
            }
        }
        assertEquals(DeleteEnd.DELETED, run(job("p1")))
        assertEquals(2, statusPolls)
        assertEquals(listOf("n7TX9YtG" to "delete:op"), mock.deletes)
        assertEquals(listOf("n7TX9YtG"), learned)
    }

    @Test fun pendingReplayWithFailedSendStatusEndsUndecidedWithoutDelete() = core {
        row("p1", "cleaning")
        mock.override = { method, _, _ ->
            when (method) {
                "conversation.send" -> CoreMock.ok(
                    method,
                    parsed(
                        """{"client_message_id":"VT3bvEhz","conversation_id":"c","deliveries":[],""" +
                            """"delivery_state":"pending","message_id":null,"reason":"submitting"}""",
                    ),
                )
                "conversation.send.status" -> CoreMock.ok(
                    method,
                    parsed("""{"phase":"failed","delivered":false,"effects":"none","message_id":null,"cancelled":false,"attachments":[]}"""),
                )
                else -> null
            }
        }
        assertEquals(DeleteEnd.UNDECIDED, run(job("p1")))
        assertEquals(0, mock.count("conversation.delete"))
    }
}
