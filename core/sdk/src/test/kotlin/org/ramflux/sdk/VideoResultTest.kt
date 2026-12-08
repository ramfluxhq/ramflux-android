// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoResultTest {
    @Test fun mapsAllFinalizedVideoResultCodes() {
        assertEquals(VideoResult.ADMITTED, VideoResult.of(0))
        assertEquals(VideoResult.DROPPED, VideoResult.of(32))
        assertEquals(VideoResult.KEYFRAME_NEEDED, VideoResult.of(33))
        assertEquals(VideoResult.TOO_FAST, VideoResult.of(34))
        assertEquals(VideoResult.INVALID_FRAME, VideoResult.of(35))
        assertEquals(VideoResult.NOT_ENABLED, VideoResult.of(36))
        assertEquals(VideoResult.HANDLE_CLOSED, VideoResult.of(37))
        assertEquals(VideoResult.BUSY, VideoResult.of(38))
        assertEquals(VideoResult.BANDWIDTH_LIMITED, VideoResult.of(39))
        assertEquals(9, VideoResult.entries.size)
    }

    @Test fun genericAndOutOfRangeCodesReturnNull() {
        for (code in listOf(-1, 1, 16, 26, 31, 40, Int.MAX_VALUE)) {
            assertNull("Expected null for code $code", VideoResult.of(code))
        }
    }
}
