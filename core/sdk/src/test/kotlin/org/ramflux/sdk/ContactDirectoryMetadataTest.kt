// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk
import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
class ContactDirectoryMetadataTest {
    @Test fun narrowContactFactsIgnoreRoutingAndIdentitySecretsAndWipeBytes() = runBlocking {
        val raw = """{"contacts":[{"link_id":"link","principal_id":"peer","state":"accepted","blocked":false,"verified":false,"display_name":"Name","root_commitment":"public-root","capabilities":{"credential":"must-not-copy"}}]}""".toByteArray()
        val rows = (ContactDirectoryMetadataReader.contacts(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals(ContactDisplayEntry("link", "peer", "Name", "accepted", false, false, "public-root"), rows.single())
        assertFalse(rows.toString().contains("must-not-copy"))
        assertTrue(raw.all { it == 0.toByte() })
    }
    @Test fun publishedRequestShapePreservesDirectionStateExactCountAndExpiry() = runBlocking {
        val raw = """{"requests":[{"request_id":"request","principal_id":"peer","display_name":null,"direction":"inbound","state":"pending","note":"Peer note","message_count":18446744073709551615,"expires_at":1700000000,"preview":{"encrypted_body":"must-not-copy"},"root_commitment":"public-root","safety_number":"must-not-copy"}],"authority_floors":{"token":"must-not-copy"}}""".toByteArray()
        val row = (ContactDirectoryMetadataReader.requests(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value.single()
        assertEquals(ULong.MAX_VALUE, row.count)
        assertEquals(1700000000L, row.expiresAt)
        assertEquals("inbound", row.direction)
        assertEquals("Peer note", row.note)
        assertFalse(row.toString().contains("Peer note"))
        assertTrue(raw.all { it == 0.toByte() })
    }
    @Test fun missingFactsAndDuplicateIdsFailInsteadOfInventingEmptyList() = runBlocking {
        val row = """{"link_id":"link","principal_id":"peer","state":"accepted","blocked":false,"verified":false}"""
        for (body in listOf("{}", """{"contacts":[$row,$row]}""", """{"contacts":[{"link_id":"link"}]}""")) {
            val raw = body.toByteArray()
            assertTrue(ContactDirectoryMetadataReader.contacts(SecretReply(SecretBytes.take(raw))) is CoreResult.Failure)
            assertTrue(raw.all { it == 0.toByte() })
        }
    }
    @Test fun safetyReaderKeepsStateAndTheStampVerbatimAndRejectsANonObjectStamp() {
        val stamp = """{"contact_identity_commitment":"root","safety_number_hash":"h"}"""
        val raw = """{"contact_identity_commitment":"root","safety_number":["1234"],"fingerprint_hex":"ab","verification_state":"changed","expected":$stamp}""".toByteArray()
        val read = (ContactSafetyMetadataReader.read(SecretReply(SecretBytes.take(raw))) as CoreResult.Success).value
        assertEquals("changed", read.state)
        assertEquals(stamp, read.expected)
        val bad = """{"contact_identity_commitment":"root","safety_number":["1234"],"fingerprint_hex":"ab","expected":"x"}""".toByteArray()
        assertTrue(ContactSafetyMetadataReader.read(SecretReply(SecretBytes.take(bad))) is CoreResult.Failure)
    }
    @Test fun eventTopicIsReadAloneAndTheFrameIsWiped() {
        val raw = """{"method":"contact.changed","body":{"display_name":"must-not-copy"}}""".toByteArray()
        assertEquals("contact.changed", EventTopicReader.topic(SecretReply(SecretBytes.take(raw))))
        assertTrue(raw.all { it == 0.toByte() })
    }
}
