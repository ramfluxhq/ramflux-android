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
    @Test fun eventTopicIsReadAloneAndTheFrameIsWiped() {
        val raw = """{"method":"contact.changed","body":{"display_name":"must-not-copy"}}""".toByteArray()
        assertEquals("contact.changed", EventTopicReader.topic(SecretReply(SecretBytes.take(raw))))
        assertTrue(raw.all { it == 0.toByte() })
    }

    @Test fun voiceCallCapableIsDecodedFromContactListAndIdentityDirectoryWithFalseDefault() = runBlocking {
        val contactsRaw = (
            """{"contacts":[""" +
                """{"link_id":"l1","principal_id":"principal-a1","state":"accepted","blocked":false,"verified":true,""" +
                """"ai_flag":true,"voice_call_capable":true},""" +
                """{"link_id":"l2","principal_id":"principal-a2","state":"accepted","blocked":false,"verified":true,""" +
                """"ai_flag":true,"voice_call_capable":false},""" +
                """{"link_id":"l3","principal_id":"principal-a3","state":"accepted","blocked":false,"verified":true,""" +
                """"ai_flag":true}""" +
                """]}"""
            ).toByteArray()
        val contacts = (ContactDirectoryMetadataReader.contacts(SecretReply(SecretBytes.take(contactsRaw))) as CoreResult.Success).value
        assertEquals(listOf(true, false, false), contacts.map { it.voiceCallCapable })
        assertEquals(listOf(true, true, true), contacts.map { it.ai })
        assertTrue(contactsRaw.all { it == 0.toByte() })

        val identityRaw = (
            """{"identities":[""" +
                """{"id":"principal-a1","principal_id":"principal-a1","display_name":"Voice Bot",""" +
                """"root_commitment":"root-a1","verified_classification":"ai_agent","voice_call_capable":true,""" +
                """"safety_number":"must-not-copy"},""" +
                """{"id":"principal-a2","principal_id":"principal-a2","display_name":"Silent Bot",""" +
                """"root_commitment":"root-a2","verified_classification":"ai_agent","voice_call_capable":false}""" +
                """],"next_cursor":"id-cur-2"}"""
            ).toByteArray()
        val identityPage = (IdentityDirectoryMetadataReader.read(SecretReply(SecretBytes.take(identityRaw))) as CoreResult.Success).value
        assertEquals("id-cur-2", identityPage.nextCursor)
        assertEquals(listOf(true, false), identityPage.rows.map { it.voiceCallCapable })
        assertEquals(listOf(true, true), identityPage.rows.map { it.ai })
        assertFalse(identityPage.rows.toString().contains("must-not-copy"))
        assertTrue(identityRaw.all { it == 0.toByte() })

        // Negative control: duplicate identity row ids fail closed and wipe frame bytes.
        val dupRaw = """{"identities":[{"id":"p1","voice_call_capable":true},{"id":"p1","voice_call_capable":true}]}""".toByteArray()
        assertTrue(IdentityDirectoryMetadataReader.read(SecretReply(SecretBytes.take(dupRaw))) is CoreResult.Failure)
        assertTrue(dupRaw.all { it == 0.toByte() })
    }

    @Test fun identityDirectorySkipsSelfRowsAndConversationDirectoryReadsSelfPrincipalId() = runBlocking {
        val identityRaw = (
            """{"identities":[""" +
                """{"id":"principal-self","principal_id":"principal-self","display_name":"QA-iOS-H1",""" +
                """"is_self":true,"ai_flag":false,"voice_call_capable":true},""" +
                """{"id":"principal-bot","principal_id":"principal-bot","display_name":"QA-Bot-R4",""" +
                """"is_self":false,"verified_classification":"ai_agent","voice_call_capable":false}""" +
                """]}"""
            ).toByteArray()
        val identityPage = (IdentityDirectoryMetadataReader.read(SecretReply(SecretBytes.take(identityRaw))) as CoreResult.Success).value
        assertEquals(1, identityPage.rows.size)
        val bot = identityPage.rows.single()
        assertEquals("principal-bot", bot.id)
        assertEquals("QA-Bot-R4", bot.name)
        assertTrue(bot.ai)
        assertFalse(bot.voiceCallCapable)
        assertTrue(identityRaw.all { it == 0.toByte() })

        val convRaw = (
            """{"conversations":[{"id":"dm:bot","unread_count":0,"archived":false,"hidden":false,""" +
                """"is_unread":false,"kind":"direct","self_principal_id":"principal-self",""" +
                """"participants":["principal-self","principal-bot"]}]}"""
            ).toByteArray()
        val conv = (ConversationDirectoryMetadataReader.read(SecretReply(SecretBytes.take(convRaw))) as CoreResult.Success)
            .value.rows.single()
        assertEquals("principal-self", conv.selfPrincipalId)
        assertEquals(listOf("principal-self", "principal-bot"), conv.participants)
        assertTrue(convRaw.all { it == 0.toByte() })
    }
}
