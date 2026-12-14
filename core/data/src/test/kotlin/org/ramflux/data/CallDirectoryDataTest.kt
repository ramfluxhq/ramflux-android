// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.ramflux.sdk.*
@OptIn(ExperimentalCoroutinesApi::class)
class CallDirectoryDataTest {
    private class Oracle(val abi: FakeAbi = FakeAbi()) : NativeCore by abi {
        var sequence = 7uL
        var generation = 3uL
        var state = "incoming_ringing"
        var reason = "missed"
        var wrongReply = false
        var hold = false
        fun row(peer: String = "peer") = Json.parseToJsonElement("""{"call_id":"call","conversation_id":"conversation","peer_id":"$peer","direction":"incoming","state":"$state","seq":"$sequence","media_generation":"$generation","created_at":1700000000,"answered_at":null,"ended_at":null,"end_reason":"${if(state == "ended") reason else ""}"}""").jsonObject
        override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
            val method = Json.parseToJsonElement(request.decodeToString()).jsonObject.getValue("method").jsonPrimitive.content
            abi.pendingRequests = hold && method != "call.list"
            abi.completionBody = if(method == "call.list") buildJsonObject { put("calls", buildJsonArray { add(row()) }) }
            else { state = "ended"; sequence++; row(if(wrongReply) "wrong-peer" else "peer") }
            return abi.submit(core, request, ownership)
        }
    }
    @Test fun realBridgeKeepsExactVersionsRechecksTargetAndDoesNotActivateAudio() = runTest(timeout = 5.seconds) {
        val native = Oracle()
        val client = (CoreClient.open(native, "/test/call-list", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            native.sequence = ULong.MAX_VALUE; native.generation = ULong.MAX_VALUE
            assertEquals(ULong.MAX_VALUE, (repo.list("account") as ClientResult.Ready).value.single().sequence)
            native.sequence = 7u
            val expected = (repo.list("account") as ClientResult.Ready).value.single()
            val count = native.abi.submitted.size
            assertTrue(repo.audioAvailability() is ClientResult.Ready)
            assertEquals(count, native.abi.submitted.size)
            // Advancing sequence on a live call must NOT block hangup or decline when identity and phase remain valid.
            native.sequence = 8u
            val advancedDecline = (repo.signal("account", CallSignal("advanced-seq-decline", expected, true)) as ClientResult.Ready).value
            assertEquals(CallPhase.ENDED, advancedDecline.phase)
            // Already-ended call returns the authoritative ended row without submitting a second mutation.
            native.state = "ended"
            val beforeAlreadyEnded = native.abi.submitted.size
            val actual = (repo.signal("account", CallSignal("already-ended", expected, true)) as ClientResult.Ready).value
            assertEquals("missed", actual.endReason)
            assertEquals(CallPhase.ENDED, actual.phase)
            assertEquals(beforeAlreadyEnded + 1, native.abi.submitted.size) // only call.list
        } finally { client.close() }
    }

    @Test fun hangupSucceedsAfterSequenceAndPhaseAdvanceAndSupersedesUnknownRetry() = runTest(timeout = 5.seconds) {
        val native = Oracle()
        val client = (CoreClient.open(native, "/test/call-hangup-retry", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            native.state = "connecting"
            native.sequence = 7u
            val expected = (repo.list("account") as ClientResult.Ready).value.single()

            // First hangup attempt gets a malformed acknowledgement -> settled UNKNOWN outcome.
            native.state = "active"
            native.sequence = 12u
            native.generation = 9u
            native.wrongReply = true
            val first = repo.signal("account", CallSignal("hangup-1", expected, false))
            assertEquals(ClientOutcome.UNKNOWN, (first as ClientResult.Failed).problem.outcome)
            assertEquals("hangup-1", repo.pending("account")?.operationId)

            // Same operationId replays UNKNOWN, whereas an explicit retry with a fresh operationId supersedes it.
            val sameOp = repo.signal("account", CallSignal("hangup-1", expected, false))
            assertEquals(ClientOutcome.UNKNOWN, (sameOp as ClientResult.Failed).problem.outcome)

            native.state = "active"
            native.sequence = 15u
            native.wrongReply = false
            val retried = repo.signal("account", CallSignal("hangup-2", expected, false)) as ClientResult.Ready
            assertEquals(CallPhase.ENDED, retried.value.phase)
            assertNull(repo.pending("account"))

            // Decline is rejected once the call is no longer incoming_ringing.
            native.state = "incoming_ringing"
            native.sequence = 20u
            val ringing = (repo.list("account") as ClientResult.Ready).value.single()
            native.state = "active"
            native.sequence = 21u
            assertTrue(repo.signal("account", CallSignal("late-decline", ringing, true)) is ClientResult.Failed)
        } finally { client.close() }
    }
    @Test fun publishedTerminalReasonsSurviveHistorySignalAndReadbackThroughRealBridge() = runTest(timeout = 5.seconds) {
        val native = Oracle()
        val client = (CoreClient.open(native, "/test/call-reasons", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            for (reason in listOf("completed", "cancelled", "answered_elsewhere", "busy", "timeout", "failed")) {
                native.state = "incoming_ringing"; native.reason = reason
                val expected = (repo.list("account") as ClientResult.Ready).value.single()
                val result = repo.signal("account", CallSignal("end-${native.sequence}", expected, true)) as ClientResult.Ready
                assertEquals(reason, result.value.endReason)
                assertEquals(reason, (repo.list("account") as ClientResult.Ready).value.single().endReason)
            }
        } finally { client.close() }
    }
    @Test fun endSignalHasExactScopeAndMalformedAcknowledgementStaysUnknownUntilReadback() = runTest(timeout = 5.seconds) {
        val native = Oracle()
        val client = (CoreClient.open(native, "/test/call-signal", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            val expected = (repo.list("account") as ClientResult.Ready).value.single()
            native.wrongReply = true
            val attempt = CallSignal("decline-id", expected, true)
            assertEquals(ClientOutcome.UNKNOWN, (repo.signal("account", attempt) as ClientResult.Failed).problem.outcome)
            assertEquals(attempt, repo.pending("account"))
            val frame = native.abi.submitted.last()
            assertEquals("call.reject", frame["method"]?.jsonPrimitive?.content)
            assertEquals("account", frame["account_id"]?.jsonPrimitive?.content)
            assertEquals("decline-id", frame["operation_id"]?.jsonPrimitive?.content)
            assertEquals("call", frame["body"]?.jsonObject?.get("call_id")?.jsonPrimitive?.content)
            repo.list("account")
            assertNull(repo.pending("account"))
            assertFalse(native.abi.submitted.any { it["method"]?.jsonPrimitive?.content in setOf("call.invite", "call.answer") })
        } finally { client.close() }
    }
    @Test fun admittedCancellationRetainsOriginalSignalAndClosesItsNativeWaiter() = runTest(timeout = 5.seconds) {
        val native = Oracle()
        val client = (CoreClient.open(native, "/test/call-cancel", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            val expected = (repo.list("account") as ClientResult.Ready).value.single()
            val attempt = CallSignal("end-id", expected, false)
            native.hold = true
            val job = launch { repo.signal("account", attempt) }
            runCurrent()
            val core = native.abi.handles.single(); val operation = native.abi.client(core).operations.keys.single()
            native.abi.admit(core, operation); job.cancelAndJoin()
            assertEquals(attempt, repo.pending("account"))
            assertTrue(operation in native.abi.cancelled); assertTrue(operation in native.abi.released)
        } finally { client.close() }
    }

    @Test fun listParsesEndedSummaryRowsNestedVideoAndMediaHeldAnswer() = runTest(timeout = 5.seconds) {
        val delegate = FakeAbi()
        val abi = object : NativeCore by delegate {
            override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
                val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
                delegate.completionBody = when (frame["method"]?.jsonPrimitive?.content) {
                    "call.list" -> Json.parseToJsonElement(
                        """{"calls":[
                            {"call_id":"ended-1","conversation_id":"dm:1","caller_principal_id":"alice","callee_principal_id":"bob","direction":"incoming","state":"ended","created_at":1700000000,"ended_at":1700000010,"end_reason":"hangup"},
                            {"call_id":"live-1","conversation_id":"dm:2","peer_id":"carol","direction":"incoming","state":"incoming_ringing","seq":2,"media_generation":1,"created_at":1700000020,"video":{"offered":true,"negotiated":false,"local_enabled":false,"peer_enabled":true}}
                        ]}"""
                    ).jsonObject
                    "call.answer" -> Json.parseToJsonElement(
                        """{"call_id":"live-1","conversation_id":"dm:2","peer_id":"carol","direction":"incoming","state":"incoming_ringing","seq":2,"media_generation":1,"created_at":1700000020,"video":{"offered":true,"negotiated":true,"local_enabled":true,"peer_enabled":true}}"""
                    ).jsonObject
                    else -> buildJsonObject {}
                }
                return delegate.submit(core, request, ownership)
            }
        }
        val client = (CoreClient.open(abi, "/test/call-wire", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            val rows = (repo.list("account") as ClientResult.Ready).value
            assertEquals(2, rows.size)
            val ended = rows[0]
            assertEquals("ended-1", ended.id)
            assertEquals("alice", ended.peer)
            assertEquals(0uL, ended.sequence)
            assertEquals(0uL, ended.mediaGeneration)
            assertEquals(CallPhase.ENDED, ended.phase)
            val live = rows[1]
            assertEquals("live-1", live.id)
            assertTrue(live.video.offered)
            assertFalse(live.videoNegotiated)
            assertFalse(live.localVideoEnabled)
            assertTrue(live.peerVideoEnabled)
            val answered = (repo.answer("account", live, "ans-1", video = true) as ClientResult.Ready).value
            assertEquals(CallPhase.INCOMING_RINGING, answered.phase)
            assertTrue(answered.videoNegotiated)
            assertTrue(answered.localVideoEnabled)
        } finally { client.close() }
    }
}
