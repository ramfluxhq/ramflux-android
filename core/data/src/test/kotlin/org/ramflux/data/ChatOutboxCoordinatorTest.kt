// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOutboxCoordinatorTest {
    private class Store : ChatOutboxRepository {
        val stored = mutableMapOf<String, List<QueuedSend>>()
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun load(account: String, conversation: String) = stored["$account/$conversation"].orEmpty()
        override suspend fun save(account: String, conversation: String, sends: List<QueuedSend>): ClientResult<Unit> {
            gate?.await()
            if (sends.isEmpty()) stored.remove("$account/$conversation") else stored["$account/$conversation"] = sends
            return ClientResult.Ready(Unit)
        }
        override suspend fun clearAccount(account: String) {
            stored.keys.removeAll { it.startsWith("$account/") }
        }
    }

    private fun refused() = ClientResult.Failed(
        ClientProblem(ClientFailureKind.FAILED, 4, ClientOutcome.REFUSED, statusName = SendBlock.IDENTITY_CHANGE_PENDING)
    )

    private fun accepted(): ClientResult<SendReceipt> = ClientResult.Ready(SendReceipt("sent"))
    private fun row(id: String = "l-1", operation: String = "op-1", blocked: Boolean = false) = QueuedSend(id, operation, "t", 1L, blocked = blocked)

    private fun TestScope.coordinator(store: Store) = ChatOutboxCoordinator(store, backgroundScope)

    @Test fun aRefusedSendMarksTheStoredRowBlockedAndALaterUnblockedSaveKeepsIt() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        val result = coordinator.send("a", "c", "l-1", "op-1") { refused() }
        assertTrue(result is ClientResult.Failed)
        assertTrue(store.stored["a/c"].orEmpty().single().blocked)
        coordinator.save("a", "c", listOf(row(blocked = false)))
        runCurrent()
        assertTrue("a stale unblocked snapshot never undoes the refusal", store.stored["a/c"].orEmpty().single().blocked)
    }

    @Test fun aSecondSendWithARefusedKeyReturnsTheRefusalWithoutCalling() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        var calls = 0
        coordinator.send("a", "c", "l-1", "op-1") { calls++; refused() }
        val again = coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals(1, calls)
        assertEquals(SendBlock.IDENTITY_CHANGE_PENDING, (again as ClientResult.Failed).problem.statusName)
        assertEquals(ClientOutcome.REFUSED, again.problem.outcome)
    }

    @Test fun twoConcurrentSendsWithTheSameKeyInvokeTheCallOnce() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val first = async(UnconfinedTestDispatcher(testScheduler)) { coordinator.send("a", "c", "l-1", "op-1") { calls++; gate.await(); refused() } }
        val second = async(UnconfinedTestDispatcher(testScheduler)) { coordinator.send("a", "c", "l-1", "op-1") { calls++; gate.await(); refused() } }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, calls)
        assertTrue(first.await() is ClientResult.Failed)
        assertTrue(second.await() is ClientResult.Failed)
    }

    @Test fun cancellingTheCallerDuringTheCallStillRecordsTheRefusal() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        val gate = CompletableDeferred<Unit>()
        val caller = launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.send("a", "c", "l-1", "op-1") { gate.await(); refused() } }
        runCurrent()
        caller.cancelAndJoin()
        gate.complete(Unit)
        runCurrent()
        assertTrue(store.stored["a/c"].orEmpty().single().blocked)
    }

    @Test fun aCancelledCallRecordsNothing() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        val gate = CompletableDeferred<Unit>()
        val caller = launch(UnconfinedTestDispatcher(testScheduler)) { coordinator.send("a", "c", "l-1", "op-1") { gate.await(); refused() } }
        runCurrent()
        gate.cancel()
        runCurrent()
        caller.cancelAndJoin()
        assertFalse(store.stored["a/c"].orEmpty().single().blocked)
        var calls = 0
        coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals("no refusal was seen, so the key is free", 1, calls)
    }

    @Test fun aNewCoordinatorOverABlockedRowLoadsItBlockedAndRefusesItsKey() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row(blocked = true)) }
        val coordinator = coordinator(store)
        assertTrue(coordinator.load("a", "c").single().blocked)
        var calls = 0
        val result = coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals(0, calls)
        assertTrue(result is ClientResult.Failed)
    }

    @Test fun theSameRowIdWithANewOperationIsNotForcedBlocked() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        coordinator.send("a", "c", "l-1", "op-1") { refused() }
        coordinator.save("a", "c", listOf(row(operation = "op-2")))
        runCurrent()
        val saved = store.stored["a/c"].orEmpty().single()
        assertEquals("op-2", saved.operation)
        assertFalse(saved.blocked)
        var calls = 0
        coordinator.send("a", "c", "l-1", "op-2") { calls++; accepted() }
        assertEquals(1, calls)
    }

    @Test fun aRefusalWithNoStoredRowWritesNothingButStillGuardsReplays() = runTest(timeout = 5.seconds) {
        val store = Store()
        val coordinator = coordinator(store)
        coordinator.send("a", "c", "l-1", "op-1") { refused() }
        assertTrue(store.stored.isEmpty())
        var calls = 0
        coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals(0, calls)
    }

    @Test fun clearAccountEmptiesTheStoreAndDropsTheRefusedKeys() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()); stored["b/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        coordinator.send("a", "c", "l-1", "op-1") { refused() }
        coordinator.clearAccount("a")
        assertTrue(store.stored["a/c"] == null)
        assertEquals(1, store.stored["b/c"].orEmpty().size)
        var calls = 0
        coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals(1, calls)
    }

    @Test fun aSuspendedStoreSaveSerialisesLoadBehindTheRefusalWrite() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row()) }
        val coordinator = coordinator(store)
        store.gate = CompletableDeferred()
        val sending = async(UnconfinedTestDispatcher(testScheduler)) { coordinator.send("a", "c", "l-1", "op-1") { refused() } }
        runCurrent()
        val loading = async(UnconfinedTestDispatcher(testScheduler)) { coordinator.load("a", "c") }
        runCurrent()
        assertFalse("load waits for the refusal write", loading.isCompleted)
        store.gate?.complete(Unit)
        runCurrent()
        sending.await()
        assertTrue(loading.await().single().blocked)
    }

    @Test fun anEditOrUpdateThatWritesARefusedOperationStoresItBlocked() = runTest(timeout = 5.seconds) {
        val store = Store()
        val coordinator = coordinator(store)
        coordinator.send("a", "c", "l-1", "op-1") { refused() }
        // A write that lands after the refusal (a snapshot taken before it) never stores the refused key unblocked.
        coordinator.edit("a", "c") { it + row() }
        assertTrue(store.stored["a/c"].orEmpty().single().blocked)
        store.stored["a/c"] = listOf(row())
        coordinator.update("a", "c") { it.map { r -> r.copy(text = "edited") } }
        assertTrue(store.stored["a/c"].orEmpty().single().blocked)
        assertTrue(coordinator.load("a", "c").single().blocked)
    }

    @Test fun aDeliveredSendLeavesTheStoreBeforeItAnswers() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row(), row(id = "l-2", operation = "op-2")) }
        val coordinator = coordinator(store)
        val result = coordinator.send("a", "c", "l-1", "op-1") { accepted() }
        assertTrue(result is ClientResult.Ready)
        assertEquals(listOf("l-2"), store.stored["a/c"].orEmpty().map { it.id })
    }

    @Test fun aRowStoredBlockedRefusesItsKeyEvenWhenThisProcessNeverLoadedIt() = runTest(timeout = 5.seconds) {
        val store = Store().apply { stored["a/c"] = listOf(row(blocked = true)) }
        val coordinator = coordinator(store)
        var calls = 0
        val result = coordinator.send("a", "c", "l-1", "op-1") { calls++; accepted() }
        assertEquals(0, calls)
        assertEquals(SendBlock.IDENTITY_CHANGE_PENDING, (result as ClientResult.Failed).problem.statusName)
        assertTrue(store.stored["a/c"].orEmpty().single().blocked)
    }

    @Test fun reconcilePrunesDeliveredAndCancelledSendsWhileKeepingPending() = runTest(timeout = 5.seconds) {
        val store = Store().apply {
            stored["a/c"] = listOf(
                row(id = "l-1", operation = "op-delivered"),
                row(id = "l-2", operation = "op-cancelled"),
                row(id = "l-3", operation = "op-pending"),
                row(id = "l-4", operation = "op-failed")
            )
        }
        val coordinator = coordinator(store)
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String) = ClientResult.Ready(emptyList<TimelineSummary>())
            override suspend fun header(account: String, conversation: String) =
                ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun sendAvailability() = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String) = accepted()
            override suspend fun pendingSends(account: String, cursor: String?, limit: Int) = ClientResult.Ready(
                PendingSendPage(
                    listOf(PendingSendSummary("op-pending", "m-3", "uploading", false, true, 9_999_999L, "c", listOf("p-1"))),
                    null
                )
            )
            override suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> = when (operationId) {
                "op-delivered" -> ClientResult.Ready(SendStatusSummary("completed", true, "delivered", false, "m-1"))
                "op-cancelled" -> ClientResult.Ready(SendStatusSummary("cleaning", false, "none", true, null))
                "op-failed" -> ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null))
                else -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_found"))
            }
        }
        val remaining = coordinator.reconcile("a", "c", history)
        assertEquals(listOf("l-3", "l-4"), remaining.map { it.id })
        assertEquals(listOf("l-3", "l-4"), store.stored["a/c"].orEmpty().map { it.id })
    }

    @Test fun pendingAsyncSendStaysInStoreUntilCompletePendingAndReconcileDetailedClassifiesFailed() = runTest(timeout = 5.seconds) {
        val store = Store().apply {
            stored["a/c"] = listOf(
                row(id = "l-1", operation = "op-async"),
                row(id = "l-2", operation = "op-failed"),
                row(id = "l-3", operation = "op-completed"),
                row(id = "l-4", operation = "op-delivering")
            )
        }
        val coordinator = coordinator(store)
        val pendingReceipt = coordinator.send("a", "c", "l-1", "op-async") {
            ClientResult.Ready(SendReceipt(messageId = null, pending = true, clientMessageId = "VT3bvEhz", reason = "submitting"))
        }
        assertTrue(pendingReceipt is ClientResult.Ready && pendingReceipt.value.pending)
        assertTrue("pending async send must remain stored until settled", store.stored["a/c"].orEmpty().any { it.id == "l-1" })

        coordinator.completePending("a", "c", "op-async")
        assertFalse(store.stored["a/c"].orEmpty().any { it.id == "l-1" })

        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String) = ClientResult.Ready(emptyList<TimelineSummary>())
            override suspend fun header(account: String, conversation: String) =
                ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun sendAvailability() = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String) = accepted()
            override suspend fun pendingSends(account: String, cursor: String?, limit: Int) = ClientResult.Ready(PendingSendPage(emptyList(), null))
            override suspend fun sendStatus(account: String, operationId: String): ClientResult<SendStatusSummary> = when (operationId) {
                "op-completed" -> ClientResult.Ready(SendStatusSummary("completed", true, "submitted", false, "n7TX9YtG"))
                "op-failed" -> ClientResult.Ready(SendStatusSummary("failed", false, "none", false, null))
                "op-delivering" -> ClientResult.Ready(SendStatusSummary("delivering", false, "none", false, null))
                else -> ClientResult.Failed(ClientProblem(ClientFailureKind.FAILED, 1, ClientOutcome.NONE, statusName = "not_found"))
            }
        }
        val reconciled = coordinator.reconcileDetailed("a", "c", history)
        assertEquals(listOf("l-2", "l-4"), reconciled.sends.map { it.id })
        assertEquals(listOf("l-3"), reconciled.pruned.map { it.id })
        assertEquals(ReconciledSendState.FAILED, reconciled.states["op-failed"])
        assertEquals(ReconciledSendState.IN_FLIGHT, reconciled.states["op-delivering"])
    }

    @Test fun triggerFlushFlushesQueuedSendsWhenAlreadyOpenAndSlowSendDoesNotBlockSiblingConversation() = runTest(timeout = 5.seconds) {
        val store = Store().apply {
            stored["a/conv-slow"] = listOf(row(id = "l-slow", operation = "op-slow"))
            stored["a/conv-fast"] = listOf(row(id = "l-fast", operation = "op-fast"))
        }
        val coordinator = coordinator(store)
        // Seed knownConversations via load (mirroring persisted outbox discovery).
        coordinator.load("a", "conv-slow")
        coordinator.load("a", "conv-fast")

        val slowGate = CompletableDeferred<Unit>()
        val delivered = mutableListOf<String>()
        val history = object : MessageHistoryRepository {
            override suspend fun read(account: String, conversation: String) = ClientResult.Ready(emptyList<TimelineSummary>())
            override suspend fun header(account: String, conversation: String) =
                ClientResult.Unavailable(ClientFeature.CHAT, UnavailableReason.UNSUPPORTED_BY_CORE)
            override suspend fun sendAvailability() = ClientResult.Ready(Unit)
            override suspend fun send(account: String, conversation: String, text: String, operationId: String): ClientResult<SendReceipt> {
                if (operationId == "op-slow") slowGate.await()
                delivered += operationId
                return accepted()
            }
        }
        val session = object : ClientSessionRepository {
            override val status = MutableStateFlow(
                ClientSnapshot(phase = ClientPhase.OPEN, suspended = false, appLock = AppLockPhase.OPEN, shownAccount = "a")
            )
            override suspend fun foreground() = Unit
            override suspend fun background() = Unit
            override suspend fun availability(feature: ClientFeature): ClientResult<Unit> = ClientResult.Ready(Unit)
        }

        coordinator.triggerFlush(session, NetworkConnectivity { true }, history)
        runCurrent()

        // conv-fast completes immediately even while conv-slow is still waiting on slowGate.
        assertEquals(listOf("op-fast"), delivered)
        assertTrue(store.stored["a/conv-fast"].orEmpty().isEmpty())
        assertEquals(1, store.stored["a/conv-slow"].orEmpty().size)

        slowGate.complete(Unit)
        runCurrent()
        assertEquals(setOf("op-fast", "op-slow"), delivered.toSet())
        assertTrue(store.stored["a/conv-slow"].orEmpty().isEmpty())
    }
}
