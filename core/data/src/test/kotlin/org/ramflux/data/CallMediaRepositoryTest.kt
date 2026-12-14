// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.sdk.CoreClient
import org.ramflux.sdk.CoreError
import org.ramflux.sdk.CoreRequest
import org.ramflux.sdk.CoreResult
import org.ramflux.sdk.CoreUpdate
import org.ramflux.sdk.FakeAbi
import org.ramflux.sdk.NativeCore
import org.ramflux.sdk.NativeReply
import org.ramflux.sdk.SecretReply
import org.ramflux.sdk.SecretRequest
import org.ramflux.sdk.SubscriptionFilter

@OptIn(ExperimentalCoroutinesApi::class)
class CallMediaRepositoryTest {
    private class MediaOracle(val abi: FakeAbi = FakeAbi()) : NativeCore by abi {
        var ioGen = 1uL
        var capturedCalls = 0
        var renderedCalls = 0

        private fun mediaRow(): JsonObject = Json.parseToJsonElement(
            """
            {
              "call_id": "call-1",
              "call_seq": "42",
              "media_token": "99",
              "io_generation": "$ioGen",
              "status_revision": "1",
              "phase": "ready",
              "authorized": true,
              "gate_reason": null,
              "audio_active": true,
              "muted": false,
              "route_generation": "1",
              "route": "receiver",
              "aec": "enabled",
              "microphone_permission": "granted",
              "pcm": {"sample_format":"s16_native","sample_rate_hz":48000,"channels":1,"frame_samples":960}
            }
            """.trimIndent()
        ).jsonObject

        override fun submit(core: Long, request: ByteArray, ownership: LongArray): NativeReply {
            val frame = Json.parseToJsonElement(request.decodeToString()).jsonObject
            val method = frame.getValue("method").jsonPrimitive.content
            if (method == "bus.subscribe" || method == "subscription.open") {
                abi.completionBody = Json.parseToJsonElement("""{"subscription_generation":"1"}""").jsonObject
                return abi.submit(core, request, ownership)
            }
            if (method == "call.media.audio_route") ioGen++
            abi.completionBody = if (method == "call.media.close") {
                Json.parseToJsonElement("""{"media_token":"99","phase":"closed","drained":true}""").jsonObject
            } else {
                mediaRow()
            }
            return abi.submit(core, request, ownership)
        }

        override fun mediaCapture(core: Long, mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int {
            capturedCalls++
            return 0
        }

        override fun mediaRender(core: Long, mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int {
            renderedCalls++
            return 0
        }
    }

    @Test fun encodesEveryU64MediaFieldAsDecimalStringAndDelegatesPcmBridge() = runTest(timeout = 5.seconds) {
        val oracle = MediaOracle()
        val client = (CoreClient.open(oracle, "/test/call-media", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })

            val opened = (repo.mediaOpen("acct", "call-1", 42uL) as ClientResult.Ready).value
            assertEquals(99uL, opened.mediaToken)
            assertEquals(1uL, opened.ioGeneration)
            val openBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertTrue((openBody["expected_seq"] as JsonPrimitive).isString)
            assertEquals("42", openBody["expected_seq"]!!.jsonPrimitive.content)

            val routed = (
                repo.mediaAudioRoute(
                    account = "acct",
                    mediaToken = 99uL,
                    ioGeneration = 1uL,
                    routeGeneration = 1uL,
                    route = CallAudioRoute.RECEIVER,
                    aec = CallAecState.ENABLED,
                    microphonePermission = CallMicPermission.GRANTED,
                ) as ClientResult.Ready
                ).value
            assertEquals(2uL, routed.ioGeneration)
            val routeBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertTrue((routeBody["media_token"] as JsonPrimitive).isString)
            assertTrue((routeBody["io_generation"] as JsonPrimitive).isString)
            assertTrue((routeBody["route_generation"] as JsonPrimitive).isString)
            assertEquals("receiver", routeBody["route"]!!.jsonPrimitive.content)
            assertEquals("enabled", routeBody["aec"]!!.jsonPrimitive.content)
            assertEquals("granted", routeBody["microphone_permission"]!!.jsonPrimitive.content)

            val active = (repo.mediaAudioActive("acct", 99uL, routed.ioGeneration, true) as ClientResult.Ready).value
            assertTrue(active.audioActive)
            val activeBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertTrue((activeBody["media_token"] as JsonPrimitive).isString)
            assertTrue((activeBody["io_generation"] as JsonPrimitive).isString)
            assertEquals("2", activeBody["io_generation"]!!.jsonPrimitive.content)

            val muted = (repo.mediaSetMuted("acct", 99uL, routed.ioGeneration, true) as ClientResult.Ready).value
            assertEquals(99uL, muted.mediaToken)
            val mutedBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertTrue((mutedBody["media_token"] as JsonPrimitive).isString)
            assertTrue((mutedBody["io_generation"] as JsonPrimitive).isString)

            val pcm = ShortArray(960)
            assertEquals(0, repo.mediaCapture(99uL, routed.ioGeneration, pcm, 960))
            assertEquals(0, repo.mediaRender(99uL, routed.ioGeneration, pcm, 960))
            assertEquals(1, oracle.capturedCalls)
            assertEquals(1, oracle.renderedCalls)

            val closed = repo.mediaClose("acct", 99uL)
            assertTrue(closed is ClientResult.Ready)
            val closeBody = oracle.abi.submitted.last()["body"]!!.jsonObject
            assertTrue((closeBody["media_token"] as JsonPrimitive).isString)
            assertEquals("99", closeBody["media_token"]!!.jsonPrimitive.content)
        } finally {
            client.close()
        }
    }

    @Test fun updatesAndMediaUpdatesSubscribeToExactCallTopics() = runTest(timeout = 5.seconds) {
        val oracle = MediaOracle()
        val client = (CoreClient.open(oracle, "/test/call-topics", "a".repeat(64), StandardTestDispatcher(testScheduler)) as CoreResult.Success).value
        try {
            val repo = DefaultCallDirectoryRepository(SdkRepositoryTransport { client })
            val mediaJob = backgroundScope.launch { repo.mediaUpdates("acct").collect { } }
            val callJob = backgroundScope.launch { repo.updates("acct").collect { } }
            runCurrent()
            val subTopics = oracle.abi.submitted
                .filter {
                    val m = it["method"]?.jsonPrimitive?.content
                    m == "bus.subscribe" || m == "subscription.open"
                }
                .flatMap {
                    val arr = it["body"]?.jsonObject?.get("topics") as? kotlinx.serialization.json.JsonArray
                    arr?.map { el -> el.jsonPrimitive.content } ?: emptyList()
                }
                .toSet()
            assertTrue("expected call.changed subscription, got $subTopics", "call.changed" in subTopics)
            assertTrue("expected call.media.changed subscription, got $subTopics", "call.media.changed" in subTopics)
            callJob.cancel()
            mediaJob.cancel()
        } finally {
            client.close()
        }
    }

    @Test fun appLockRefusalTransportForwardsAudioAndVideoNativeBridgeCalls() {
        var captureCalls = 0
        var renderCalls = 0
        var submitCalls = 0
        var takeCalls = 0
        var statusCalls = 0
        var lastTrackRevision = -1
        val inner = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Failure(CoreError.Closed())
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = CoreResult.Failure(CoreError.Closed())
            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = flowOf()
            override fun mediaCapture(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int {
                captureCalls++
                return 0
            }
            override fun mediaRender(mediaToken: Long, ioGeneration: Long, pcm: ShortArray, samples: Int): Int {
                renderCalls++
                return 0
            }
            override fun videoSubmit(
                account: ByteArray,
                callId: ByteArray,
                frameId: Long,
                ptsUs: Long,
                trackRevision: Int,
                configRevision: Int,
                rotation: Int,
                flags: Int,
                au: ByteArray,
                auLen: Int,
            ): Int {
                submitCalls++
                lastTrackRevision = trackRevision
                return 0
            }
            override fun videoTake(account: ByteArray, callId: ByteArray, metaOut: LongArray, auOut: ByteArray): Int {
                takeCalls++
                metaOut[0] = 42L
                metaOut[6] = 4L
                return 0
            }
            override fun videoStatus(account: ByteArray, callId: ByteArray, statusOut: IntArray): Int {
                statusCalls++
                statusOut[0] = 500_000
                statusOut[1] = 3
                return 0
            }
        }
        val wrapped = AppLockRefusalTransport(inner) {}
        val pcm = ShortArray(960)
        assertEquals(0, wrapped.mediaCapture(1L, 2L, pcm, 960))
        assertEquals(0, wrapped.mediaRender(1L, 2L, pcm, 960))
        assertEquals(
            0,
            wrapped.videoSubmit(
                "acct".toByteArray(),
                "call-1".toByteArray(),
                1L,
                33_333L,
                7,
                2,
                1,
                3,
                byteArrayOf(0, 0, 0, 1),
                4
            )
        )
        val meta = LongArray(7)
        val auOut = ByteArray(16)
        assertEquals(0, wrapped.videoTake("acct".toByteArray(), "call-1".toByteArray(), meta, auOut))
        val statusOut = IntArray(3)
        assertEquals(0, wrapped.videoStatus("acct".toByteArray(), "call-1".toByteArray(), statusOut))

        assertEquals(1, captureCalls)
        assertEquals(1, renderCalls)
        assertEquals(1, submitCalls)
        assertEquals(7, lastTrackRevision)
        assertEquals(1, takeCalls)
        assertEquals(42L, meta[0])
        assertEquals(1, statusCalls)
        assertArrayEquals(intArrayOf(500_000, 3, 0), statusOut)
    }

    @Test fun mediaUpdatesEmitsResyncOnTerminalStreamReset() = runTest(timeout = 5.seconds) {
        val transport = object : RepositoryTransport {
            override suspend fun execute(request: CoreRequest): CoreResult<JsonObject> = CoreResult.Failure(CoreError.Closed())
            override suspend fun executeSecret(request: SecretRequest): CoreResult<SecretReply> = CoreResult.Failure(CoreError.Closed())
            override fun updates(filter: SubscriptionFilter): Flow<CoreUpdate> = flowOf(CoreUpdate.Terminal("stream.lagged", null, 1uL))
        }
        val repo = DefaultCallDirectoryRepository(transport)
        val emitted = repo.mediaUpdates("acct").toList()
        assertEquals(listOf(CallMediaUpdate.Resync), emitted)
    }
}
