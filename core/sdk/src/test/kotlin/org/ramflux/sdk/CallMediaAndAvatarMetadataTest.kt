// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallMediaAndAvatarMetadataTest {
    @Test fun decodesCallMediaMRowAndRedactsToString() {
        val raw = """
            {
              "call_id": "c-1",
              "call_seq": "12",
              "media_token": "9007199254740993",
              "io_generation": "4",
              "status_revision": "7",
              "phase": "ready",
              "authorized": true,
              "gate_reason": null,
              "audio_active": true,
              "muted": false,
              "route_generation": "2",
              "route": "speaker",
              "aec": "enabled",
              "microphone_permission": "granted",
              "pcm": {
                "sample_format": "s16_native",
                "sample_rate_hz": 48000,
                "channels": 1,
                "frame_samples": 960
              },
              "stats": {
                "captured_frames": "10",
                "sent_packets": "10"
              }
            }
        """.trimIndent().toByteArray()
        val parsed = (CallMetadataReader.media(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals("c-1", parsed.callId)
        assertEquals(12uL, parsed.callSeq)
        assertEquals(9007199254740993uL, parsed.mediaToken)
        assertEquals(4uL, parsed.ioGeneration)
        assertEquals("ready", parsed.phase)
        assertTrue(parsed.authorized)
        assertNull(parsed.gateReason)
        assertTrue(parsed.audioActive)
        assertFalse(parsed.muted)
        assertEquals(2uL, parsed.routeGeneration)
        assertEquals("speaker", parsed.route)
        assertEquals("enabled", parsed.aec)
        assertEquals("granted", parsed.microphonePermission)
        assertEquals(48000, parsed.sampleRateHz)
        assertEquals(1, parsed.channels)
        assertEquals(960, parsed.frameSamples)
        assertFalse(parsed.toString().contains("9007199254740993"))
    }

    @Test fun decodesCallMediaChangedEventAndCloseReply() {
        val eventRaw = """
            {
              "method": "call.media.changed",
              "body": {
                "call_id": "c-2",
                "call_seq": "3",
                "media_token": "77",
                "io_generation": "9",
                "status_revision": "11",
                "phase": "ready",
                "authorized": true,
                "gate_reason": "audio_inactive",
                "audio_active": false,
                "muted": true,
                "route_generation": "1",
                "route": "wired",
                "aec": "bypassed",
                "microphone_permission": "granted",
                "pcm": {"sample_format":"s16_native","sample_rate_hz":48000,"channels":1,"frame_samples":960}
              }
            }
        """.trimIndent().toByteArray()
        val event = CallMetadataReader.event(SecretReply(SecretBytes.take(eventRaw))) as CallEventDisplay.MediaChanged
        assertEquals(77uL, event.media.mediaToken)
        assertEquals(9uL, event.media.ioGeneration)
        assertEquals("audio_inactive", event.media.gateReason)

        val closeRaw = """{"media_token":"77","phase":"closed","drained":true}""".toByteArray()
        val closed = (CallMetadataReader.mediaClose(SecretReply(SecretBytes.take(closeRaw))) as CoreResult.Success).value
        assertEquals(77uL, closed.mediaToken)
        assertEquals("closed", closed.phase)
        assertTrue(closed.drained)
    }

    @Test fun decodesOwnAndContactAvatarRepliesAndRedactsBase64() {
        val ownRaw = """
            {
              "avatar": {
                "revision": {"writer_epoch": "1", "seq": "5"},
                "has_avatar": true,
                "availability": "ready",
                "mime": "image/png",
                "byte_len": 123,
                "width": 128,
                "height": 128
              },
              "publication": "published",
              "bytes_base64": "AQID"
            }
        """.trimIndent().toByteArray()
        val own = (AvatarMetadataReader.own(SecretReply(SecretBytes.take(ownRaw))) as CoreResult.Success).value
        assertEquals("1", own.avatar.revision.writerEpoch)
        assertEquals(5uL, own.avatar.revision.seq)
        assertTrue(own.avatar.hasAvatar)
        assertEquals("published", own.publication)
        assertEquals("AQID", own.bytesBase64)
        assertFalse(own.toString().contains("AQID"))

        val removeJson = Json.parseToJsonElement(
            """{"avatar":{"revision":{"writer_epoch":"1","seq":"6"},"has_avatar":false,"availability":"none","mime":null,"byte_len":0,"width":0,"height":0},"publication":"pending"}"""
        ).jsonObject
        val removed = (AvatarMetadataReader.ownJson(removeJson) as CoreResult.Success).value
        assertFalse(removed.avatar.hasAvatar)
        assertEquals(6uL, removed.avatar.revision.seq)

        val contactRaw = """
            {
              "avatar": {
                "revision": {"writer_epoch": "2", "seq": "9"},
                "has_avatar": true,
                "availability": "ready",
                "mime": "image/png",
                "byte_len": 64,
                "width": 64,
                "height": 64
              },
              "bytes_base64": "BAUG"
            }
        """.trimIndent().toByteArray()
        val contact = (AvatarMetadataReader.contact(SecretReply(SecretBytes.take(contactRaw))) as CoreResult.Success).value
        assertEquals("2", contact.avatar.revision.writerEpoch)
        assertEquals(9uL, contact.avatar.revision.seq)
        assertEquals("ready", contact.avatar.availability)
        assertEquals("BAUG", contact.bytesBase64)
        assertFalse(contact.toString().contains("BAUG"))
    }
}
