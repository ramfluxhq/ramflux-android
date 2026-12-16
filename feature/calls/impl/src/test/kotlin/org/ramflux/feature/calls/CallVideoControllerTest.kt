// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.CallDirectoryRepository
import org.ramflux.data.CallRecord
import org.ramflux.data.CallSignal
import org.ramflux.data.CallVideoResult
import org.ramflux.data.ClientFeature
import org.ramflux.data.ClientResult
import org.ramflux.data.UnavailableReason

class CallVideoControllerTest {
    private open class BaseVideoRepo : CallDirectoryRepository {
        override suspend fun list(account: String): ClientResult<List<CallRecord>> = ClientResult.Ready(emptyList())
        override suspend fun signal(account: String, attempt: CallSignal): ClientResult<CallRecord> =
            ClientResult.Unavailable(ClientFeature.CALLS, UnavailableReason.UNSUPPORTED_BY_CORE)
        override fun pending(account: String): CallSignal? = null
        override fun updates(account: String): Flow<ClientResult<Unit>> = MutableSharedFlow()
        override suspend fun audioAvailability(): ClientResult<Unit> = ClientResult.Ready(Unit)
    }

    private fun sampleAvccIdr(): ByteArray {
        val idr = byteArrayOf(0x65, 0x11, 0x22, 0x33)
        return byteArrayOf(0, 0, 0, idr.size.toByte()) + idr
    }

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.sleep(10L)
        }
        return predicate()
    }

    @Test fun voiceInitiatedSessionPollsVideoTakeAcrossMidCallUpgradeWithoutOpeningCamera() {
        val notEnabledLatch = CountDownLatch(2)
        val deliverFrame = AtomicBoolean(false)
        val takeCalls = AtomicInteger(0)
        val avcc = sampleAvccIdr()
        val repo = object : BaseVideoRepo() {
            override fun videoTake(account: String, callId: String, metaOut: LongArray, auOut: ByteArray): Int {
                takeCalls.incrementAndGet()
                if (!deliverFrame.get()) {
                    notEnabledLatch.countDown()
                    return CallVideoResult.NOT_ENABLED.code
                }
                avcc.copyInto(auOut)
                metaOut[0] = 1L
                metaOut[1] = 33_000L
                metaOut[2] = 1L
                metaOut[3] = 1L
                metaOut[4] = 2L
                metaOut[5] = (H264AvccCodec.FLAG_IDR or H264AvccCodec.FLAG_CONFIG).toLong()
                metaOut[6] = avcc.size.toLong()
                return CallVideoResult.ADMITTED.code
            }
        }
        val cameraPermissionChecked = AtomicBoolean(false)
        val cameraManagerRequested = AtomicBoolean(false)
        val controller = CallVideoController(
            calls = repo,
            hasCameraPermission = {
                cameraPermissionChecked.set(true)
                true
            },
            cameraManagerProvider = {
                cameraManagerRequested.set(true)
                null
            }
        )
        try {
            controller.startSession("acct", "voice-call")
            assertTrue("expected videoTake polling on active voice call", notEnabledLatch.await(2, TimeUnit.SECONDS))
            assertFalse(controller.remoteVideoActive.value)

            // Remote peer upgrades voice call to video: remote frames activate without touching local camera.
            deliverFrame.set(true)
            controller.setPeerVideoEnabled(true)
            assertTrue(
                "expected remoteVideoActive after mid-call videoTake delivery",
                awaitCondition { controller.remoteVideoActive.value }
            )
            assertEquals(2, controller.remoteRotation.value)
            assertTrue(takeCalls.get() >= 3)
            assertFalse("remote video must never check camera permission", cameraPermissionChecked.get())
            assertFalse("remote video must never open CameraManager", cameraManagerRequested.get())

            // Turning off peer video clears stale remote video state immediately.
            deliverFrame.set(false)
            controller.setPeerVideoEnabled(false)
            assertFalse(controller.remoteVideoActive.value)
            assertEquals(0, controller.remoteRotation.value)
        } finally {
            controller.stop()
        }
    }

    @Test fun setPeerVideoEnabledRestartsDecodeLoopAfterHandleClosedWithoutOpeningCamera() {
        val closedLatch = CountDownLatch(1)
        val upgraded = AtomicBoolean(false)
        val avcc = sampleAvccIdr()
        val repo = object : BaseVideoRepo() {
            override fun videoTake(account: String, callId: String, metaOut: LongArray, auOut: ByteArray): Int {
                if (!upgraded.get()) {
                    closedLatch.countDown()
                    return CallVideoResult.HANDLE_CLOSED.code
                }
                avcc.copyInto(auOut)
                metaOut[0] = 2L
                metaOut[1] = 66_000L
                metaOut[2] = 1L
                metaOut[3] = 1L
                metaOut[4] = 1L
                metaOut[5] = H264AvccCodec.FLAG_IDR.toLong()
                metaOut[6] = avcc.size.toLong()
                return CallVideoResult.ADMITTED.code
            }
        }
        val cameraPermissionChecked = AtomicBoolean(false)
        val cameraManagerRequested = AtomicBoolean(false)
        val controller = CallVideoController(
            calls = repo,
            hasCameraPermission = {
                cameraPermissionChecked.set(true)
                true
            },
            cameraManagerProvider = {
                cameraManagerRequested.set(true)
                null
            }
        )
        try {
            controller.startSession("acct", "voice-call")
            assertTrue(closedLatch.await(2, TimeUnit.SECONDS))
            // Allow the decode thread to exit after HANDLE_CLOSED before simulating Wave C remote video activation.
            Thread.sleep(50L)
            assertFalse(controller.remoteVideoActive.value)

            upgraded.set(true)
            controller.setPeerVideoEnabled(true)
            assertTrue(
                "expected setPeerVideoEnabled(true) to restart videoTake decode loop",
                awaitCondition { controller.remoteVideoActive.value }
            )
            assertEquals(1, controller.remoteRotation.value)
            assertFalse(cameraPermissionChecked.get())
            assertFalse(cameraManagerRequested.get())
        } finally {
            controller.stop()
        }
    }
}
