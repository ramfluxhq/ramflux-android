// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk
import org.junit.Assert.*
import org.junit.Test
class CallMetadataTest {
    @Test fun signalingProjectionKeepsExactVersionAndNeverMaterializesMediaKeys() {
        val raw = """{"calls":[{"call_id":"call","conversation_id":"c","peer_id":"peer","direction":"incoming","state":"incoming_ringing","seq":18446744073709551615,"media_generation":"18446744073709551615","created_at":1700000000,"answered_at":null,"ended_at":null,"end_reason":null,"media_key":"must-not-copy"}]}""".toByteArray()
        val row = (CallMetadataReader.list(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value.single()
        assertEquals(ULong.MAX_VALUE, row.sequence); assertEquals(ULong.MAX_VALUE, row.generation)
        assertFalse(row.toString().contains("must-not-copy")); assertTrue(raw.all { it == 0.toByte() })
    }
    @Test fun malformedOrDuplicateRowsFailInsteadOfAnInventedEmptyHistory() {
        val raw = """{"calls":[{"call_id":"c","created_at":-1}]}""".toByteArray()
        assertTrue(CallMetadataReader.list(SecretReply(SecretBytes.take(raw))) is CoreResult.Failure)
        assertTrue(raw.all { it == 0.toByte() })
    }

    @Test fun optionalVideoFlagsDefaultToFalseWhenAbsentAndParseWhenPresent() {
        val absent = """{"calls":[{"call_id":"v0","conversation_id":"c","peer_id":"peer","direction":"outgoing","state":"active","seq":1,"media_generation":1,"created_at":1700000000,"answered_at":1700000001,"ended_at":null,"end_reason":null}]}""".toByteArray()
        val row0 = (CallMetadataReader.list(SecretReply(SecretBytes.take(absent))) as CoreResult.Success).value.single()
        assertFalse(row0.videoNegotiated)
        assertFalse(row0.localVideoEnabled)
        assertFalse(row0.peerVideoEnabled)

        val present = """{"calls":[{"call_id":"v1","conversation_id":"c","peer_id":"peer","direction":"incoming","state":"active","seq":2,"media_generation":1,"created_at":1700000000,"answered_at":1700000001,"ended_at":null,"end_reason":null,"video_negotiated":true,"local_video_enabled":false,"peer_video_enabled":true}]}""".toByteArray()
        val row1 = (CallMetadataReader.list(SecretReply(SecretBytes.take(present))) as CoreResult.Success).value.single()
        assertTrue(row1.videoNegotiated)
        assertFalse(row1.localVideoEnabled)
        assertTrue(row1.peerVideoEnabled)
    }
}
