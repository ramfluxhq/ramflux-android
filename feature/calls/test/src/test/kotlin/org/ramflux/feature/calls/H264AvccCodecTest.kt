// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.calls

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.CallVideoResult

class H264AvccCodecTest {
    @Test fun annexBToAvccConvertsAndSetsIdrAndConfigFlags() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x01, 0x02)
        val annexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps + byteArrayOf(0, 0, 0, 1) + idr

        val avcc = H264AvccCodec.annexBToAvcc(annexB)
        assertNotNull(avcc)
        assertEquals(H264AvccCodec.FLAG_IDR or H264AvccCodec.FLAG_CONFIG, avcc!!.flags)
        assertTrue(avcc.isIdr)
        assertTrue(avcc.hasConfig)
        assertEquals(2, avcc.configNalus.size)

        val roundTrip = H264AvccCodec.avccToAnnexB(avcc.bytes)
        assertNotNull(roundTrip)
        val expectedAnnexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps + byteArrayOf(0, 0, 0, 1) + idr
        assertArrayEquals(expectedAnnexB, roundTrip)
    }

    @Test fun bareIdrPrependsCachedConfigAndSetsBothFlags() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1E)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr = byteArrayOf(0x65, 0x11, 0x22)
        val bareIdr = byteArrayOf(0, 0, 0, 1) + idr

        val avcc = H264AvccCodec.annexBToAvcc(bareIdr, cachedConfigNalus = listOf(sps, pps))
        assertNotNull(avcc)
        assertEquals(H264AvccCodec.FLAG_IDR or H264AvccCodec.FLAG_CONFIG, avcc!!.flags)
        val nalus = H264AvccCodec.splitAnnexBNalus(H264AvccCodec.avccToAnnexB(avcc.bytes)!!)
        assertEquals(3, nalus.size)
        assertArrayEquals(sps, nalus[0])
        assertArrayEquals(pps, nalus[1])
        assertArrayEquals(idr, nalus[2])
    }

    @Test fun enforcesStrict48000ByteAccessUnitCap() {
        val exactPayload = ByteArray(H264AvccCodec.MAX_AU_BYTES - 4) { 0x41 }
        exactPayload[0] = 0x41 // non-IDR slice
        val exactAnnexB = byteArrayOf(0, 0, 0, 1) + exactPayload
        val exactAvcc = H264AvccCodec.annexBToAvcc(exactAnnexB)
        assertNotNull(exactAvcc)
        assertEquals(H264AvccCodec.MAX_AU_BYTES, exactAvcc!!.bytes.size)
        assertNotNull(H264AvccCodec.avccToAnnexB(exactAvcc.bytes))

        val oversizePayload = ByteArray(H264AvccCodec.MAX_AU_BYTES - 3) { 0x41 }
        oversizePayload[0] = 0x41
        val oversizeAnnexB = byteArrayOf(0, 0, 0, 1) + oversizePayload
        assertNull(H264AvccCodec.annexBToAvcc(oversizeAnnexB))
        assertNull(H264AvccCodec.avccToAnnexB(ByteArray(H264AvccCodec.MAX_AU_BYTES + 1)))
    }

    @Test fun statusTrackerAdaptsBitrateAndHandlesKeyframeRequestRevision() {
        val tracker = VideoStatusTracker()
        val first = tracker.onStatus(videoTargetBps = 600_000, keyframeRequestRevision = 0)
        assertEquals(600_000, first.newBitrateBps)
        assertFalse(first.requestSyncFrame)

        val same = tracker.onStatus(videoTargetBps = 600_000, keyframeRequestRevision = 0)
        assertNull(same.newBitrateBps)
        assertFalse(same.requestSyncFrame)

        val keyframeReq = tracker.onStatus(videoTargetBps = 450_000, keyframeRequestRevision = 1)
        assertEquals(450_000, keyframeReq.newBitrateBps)
        assertTrue(keyframeReq.requestSyncFrame)

        val duplicateReq = tracker.onStatus(videoTargetBps = 450_000, keyframeRequestRevision = 1)
        assertNull(duplicateReq.newBitrateBps)
        assertFalse(duplicateReq.requestSyncFrame)

        val nextReq = tracker.onStatus(videoTargetBps = 450_000, keyframeRequestRevision = 2)
        assertNull(nextReq.newBitrateBps)
        assertTrue(nextReq.requestSyncFrame)
    }

    @Test
    fun avccToAnnexBRejectsMaxIntLengthWithoutOverflow() {
        val malformed = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x65)
        assertNull(H264AvccCodec.avccToAnnexB(malformed, malformed.size))
    }

    @Test fun callVideoResultMapsAllFinalizedCodes() {
        assertEquals(CallVideoResult.ADMITTED, CallVideoResult.of(0))
        assertEquals(CallVideoResult.DROPPED, CallVideoResult.of(32))
        assertEquals(CallVideoResult.KEYFRAME_NEEDED, CallVideoResult.of(33))
        assertEquals(CallVideoResult.TOO_FAST, CallVideoResult.of(34))
        assertEquals(CallVideoResult.INVALID_FRAME, CallVideoResult.of(35))
        assertEquals(CallVideoResult.NOT_ENABLED, CallVideoResult.of(36))
        assertEquals(CallVideoResult.HANDLE_CLOSED, CallVideoResult.of(37))
        assertEquals(CallVideoResult.BUSY, CallVideoResult.of(38))
        assertEquals(CallVideoResult.BANDWIDTH_LIMITED, CallVideoResult.of(39))
        assertNull(CallVideoResult.of(1))
        assertNull(CallVideoResult.of(26))
        assertNull(CallVideoResult.of(40))
    }

    @Test fun submitResultReactionsCoverAllFinalizedVideoResultCodes() {
        val tracker = VideoStatusTracker(minBitrateBps = 150_000, maxBitrateBps = 2_500_000, initialBitrateBps = 500_000)

        // 0: admitted
        assertEquals(VideoSubmitAction(), tracker.onSubmitResult(0))

        // 32: dropped -> request next IDR cleanly, do not tear down
        assertEquals(VideoSubmitAction(requestSyncFrame = true), tracker.onSubmitResult(32))

        // 33: keyframeNeeded -> force next IDR cleanly, do not tear down
        assertEquals(VideoSubmitAction(requestSyncFrame = true), tracker.onSubmitResult(33))

        // 34: tooFast -> skip cleanly
        assertEquals(VideoSubmitAction(), tracker.onSubmitResult(34))

        // 35: invalidFrame -> skip cleanly
        assertEquals(VideoSubmitAction(), tracker.onSubmitResult(35))

        // 36: notEnabled -> pause submit, do not tear down
        assertEquals(VideoSubmitAction(pauseSubmit = true), tracker.onSubmitResult(36))

        // 37: handleClosed -> stop video pump cleanly
        assertEquals(VideoSubmitAction(stopPump = true), tracker.onSubmitResult(37))

        // 38: busy -> skip cleanly, retry next frame
        assertEquals(VideoSubmitAction(), tracker.onSubmitResult(38))

        // 39: bandwidthLimited -> step down bitrate + force next IDR cleanly
        val bw1 = tracker.onSubmitResult(39)
        assertEquals(VideoSubmitAction(requestSyncFrame = true, newBitrateBps = 375_000), bw1)

        // Repeated bandwidthLimited steps down further until clamping at minBitrateBps
        val bw2 = tracker.onSubmitResult(39)
        assertEquals(VideoSubmitAction(requestSyncFrame = true, newBitrateBps = 281_250), bw2)

        tracker.onStatus(videoTargetBps = 150_000, keyframeRequestRevision = 0)
        val bwAtFloor = tracker.onSubmitResult(39)
        assertEquals(VideoSubmitAction(requestSyncFrame = true, newBitrateBps = null), bwAtFloor)

        // Generic ABI closed (26) stops pump; bad buffer (1) skips cleanly
        assertEquals(VideoSubmitAction(stopPump = true), tracker.onSubmitResult(26))
        assertEquals(VideoSubmitAction(), tracker.onSubmitResult(1))
    }

    @Test fun readLoopStopsOnlyOnHandleClosedOrAbiClosed() {
        val tracker = VideoStatusTracker()
        assertTrue(tracker.shouldStopPumpOnRead(37))
        assertTrue(tracker.shouldStopPumpOnRead(26))
        for (code in listOf(0, 1, 32, 33, 34, 35, 36, 38, 39)) {
            assertFalse("Code $code should not tear down read loop", tracker.shouldStopPumpOnRead(code))
        }
    }
}
