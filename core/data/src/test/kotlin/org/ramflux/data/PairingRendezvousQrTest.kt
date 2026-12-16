// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PairingRendezvousQrTest {
    private val key32A = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val key32B = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 33).toByte() })
    private val key32C = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 65).toByte() })

    private fun encodeJson(json: String): String =
        PairingRendezvousQr.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    private fun validJson(
        v: String = "2",
        origin: String = "\"https://vd2-rf.sylvode.org:8443\"",
        nk: String = "\"$key32A\"",
        rid: String = "\"$key32B\"",
        jpk: String = "\"$key32C\"",
        exp: String = "1765872000",
        extra: String = "",
    ): String = """{"exp":$exp,"jpk":$jpk,"nk":$nk,"o":$origin,"rid":$rid,"v":$v$extra}"""

    @Test
    fun parsesCanonicalPayloadAndRedactsToString() {
        val raw = encodeJson(validJson())
        val parsed = PairingRendezvousQr.parse(raw)
        assertNotNull(parsed)
        assertEquals(raw, parsed!!.canonicalPayload)
        assertEquals("https://vd2-rf.sylvode.org:8443", parsed.origin)
        assertEquals(1765872000L, parsed.expiresAt)
        val rendered = parsed.toString()
        assertFalse(rendered.contains(key32A))
        assertFalse(rendered.contains(key32B))
        assertFalse(rendered.contains(key32C))
        assertFalse(rendered.contains("vd2-rf.sylvode.org"))
        assertFalse(rendered.contains(PairingRendezvousQr.PREFIX))
    }

    @Test
    fun trimsLeadingAndTrailingWhitespaceAndUnwrapsUri() {
        val raw = encodeJson(validJson())
        val trimmed = PairingRendezvousQr.parse("  \n\t$raw\r\n  ")
        assertNotNull(trimmed)
        assertEquals(raw, trimmed!!.canonicalPayload)

        val wrapped = PairingRendezvousQr.parse("ramflux://pair-qr?qr=$raw")
        assertNotNull(wrapped)
        assertEquals(raw, wrapped!!.canonicalPayload)

        val encodedOnly = raw.removePrefix(PairingRendezvousQr.PREFIX)
        val wrappedPayload = PairingRendezvousQr.parse("ramflux://pair-qr?payload=$encodedOnly")
        assertNotNull(wrappedPayload)
        assertEquals(raw, wrappedPayload!!.canonicalPayload)
    }

    @Test
    fun rejectsWrongPrefixContactCardsAndPadding() {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(validJson().toByteArray(Charsets.UTF_8))
        assertNull(PairingRendezvousQr.parse(""))
        assertNull(PairingRendezvousQr.parse("   "))
        assertNull(PairingRendezvousQr.parse("ramflux-pair-v2:$encoded"))
        assertNull(PairingRendezvousQr.parse("ramflux://contact/v3/$encoded"))
        assertNull(PairingRendezvousQr.parse("@alice"))
        assertNull(PairingRendezvousQr.parse("https://vd2-rf.sylvode.org"))
        assertNull(PairingRendezvousQr.parse("${PairingRendezvousQr.PREFIX}$encoded="))
        assertNull(PairingRendezvousQr.parse("${PairingRendezvousQr.PREFIX}not!valid!base64"))
        assertNull(PairingRendezvousQr.parse("${PairingRendezvousQr.PREFIX}ab cd"))
    }

    @Test
    fun rejectsInvalidJsonMissingFieldsWrongVersionOrBadKeyLengths() {
        assertNull(PairingRendezvousQr.parse(encodeJson("not-json")))
        assertNull(PairingRendezvousQr.parse(encodeJson("[]")))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(v = "1"))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(v = "\"2\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(origin = "\"\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(origin = "\"ftp://example.org\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(exp = "0"))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(exp = "-5"))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(exp = "\"1765872000\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(extra = ",\"x\":1"))))

        val shortKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { 1 })
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(nk = "\"$shortKey\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(rid = "\"$shortKey\""))))
        assertNull(PairingRendezvousQr.parse(encodeJson(validJson(jpk = "\"$shortKey\""))))

        val missingRid = """{"exp":1765872000,"jpk":"$key32C","nk":"$key32A","o":"https://node.ramflux.org","v":2}"""
        assertNull(PairingRendezvousQr.parse(encodeJson(missingRid)))
    }
}
