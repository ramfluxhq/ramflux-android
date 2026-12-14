// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import android.graphics.Color
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QrCodeDecoderTest {
    private fun renderYuv(
        qr: InvitationQr,
        scale: Int = 6,
        quiet: Int = 4,
        inverted: Boolean = false,
        stridePad: Int = 0
    ): Triple<ByteArray, Int, Int> {
        val side = (qr.modules + quiet * 2) * scale
        val stride = side + stridePad
        val bg = if (inverted) 16.toByte() else 245.toByte()
        val fg = if (inverted) 245.toByte() else 16.toByte()
        val yPlane = ByteArray(stride * side) { bg }
        qr.lend { dark ->
            for (my in 0 until qr.modules) {
                for (mx in 0 until qr.modules) {
                    if (dark(mx, my)) {
                        val px0 = (mx + quiet) * scale
                        val py0 = (my + quiet) * scale
                        for (dy in 0 until scale) {
                            val row = (py0 + dy) * stride
                            for (dx in 0 until scale) yPlane[row + px0 + dx] = fg
                        }
                    }
                }
            }
        }
        return Triple(yPlane, stride, side)
    }

    private fun renderBitmap(qr: InvitationQr, scale: Int = 6, quiet: Int = 4): Bitmap {
        val side = (qr.modules + quiet * 2) * scale
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        qr.lend { dark ->
            for (my in 0 until qr.modules) {
                for (mx in 0 until qr.modules) {
                    if (dark(mx, my)) {
                        val px0 = (mx + quiet) * scale
                        val py0 = (my + quiet) * scale
                        for (dy in 0 until scale) {
                            for (dx in 0 until scale) bitmap.setPixel(px0 + dx, py0 + dy, Color.BLACK)
                        }
                    }
                }
            }
        }
        return bitmap
    }

    @Test fun roundTripsContactLinkThroughYuvAndBitmapIncludingStrideAndInverted() {
        val payload = "ramflux://contact/v3/eyJ2IjozLCJub2RlIjoidmQyLXJmLnN5bHZvZGUub3JnOjg0NDMifQ"
        val qr = requireNotNull(InvitationQr.encode(payload.toCharArray()))
        try {
            val (yuv, stride, side) = renderYuv(qr, stridePad = 32)
            assertEquals(payload, QrCodeDecoder.decodeYuv420(yuv, stride, side, side))

            val (invertedYuv, invStride, invSide) = renderYuv(qr, inverted = true)
            assertEquals(payload, QrCodeDecoder.decodeYuv420(invertedYuv, invStride, invSide, invSide))

            val bitmap = renderBitmap(qr)
            try {
                assertEquals(payload, QrCodeDecoder.decodeBitmap(bitmap))
            } finally {
                bitmap.recycle()
            }
        } finally {
            qr.close()
        }
    }

    @Test fun roundTripsLargeDownsampledBitmap() {
        val payload = "ramflux-card:v3:abc123_XYZ-0987654321"
        val qr = requireNotNull(InvitationQr.encode(payload.toCharArray()))
        try {
            // Scale large enough (>1280px) to exercise safe downsampling.
            val bitmap = renderBitmap(qr, scale = 40, quiet = 4)
            try {
                assertEquals(payload, QrCodeDecoder.decodeBitmap(bitmap))
            } finally {
                bitmap.recycle()
            }
        } finally {
            qr.close()
        }
    }

    @Test fun parseContactQrAcceptsValidPayloadsAndRejectsArbitraryUrls() {
        assertEquals(
            "ramflux://contact/v3/abc123",
            QrCodeDecoder.parseContactQr("  ramflux://contact/v3/abc123 \n")
        )
        assertEquals(
            "ramflux-card:v3:payload_data",
            QrCodeDecoder.parseContactQr("ramflux-card:v3:payload_data")
        )
        assertEquals("@alice_01.dev-2", QrCodeDecoder.parseContactQr("@alice_01.dev-2"))
        assertEquals(
            "principal-AbCdEf0123456789_-AbCdEf0123456789_-AbCdEf0",
            QrCodeDecoder.parseContactQr("principal-AbCdEf0123456789_-AbCdEf0123456789_-AbCdEf0")
        )
        assertEquals("rfp1qpzry9x8gf2tvdw0s3jn54khce6mua7l", QrCodeDecoder.parseContactQr("rfp1qpzry9x8gf2tvdw0s3jn54khce6mua7l"))
        val hex64 = "0123456789abcdef".repeat(4)
        assertEquals(hex64, QrCodeDecoder.parseContactQr(hex64))
        val base32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567ABCDEFGHIJKLMNOPQRST"
        assertEquals(base32, QrCodeDecoder.parseContactQr(base32))

        assertNull(QrCodeDecoder.parseContactQr(""))
        assertNull(QrCodeDecoder.parseContactQr("   "))
        assertNull(QrCodeDecoder.parseContactQr("https://example.com/contact"))
        assertNull(QrCodeDecoder.parseContactQr("http://evil.invalid"))
        assertNull(QrCodeDecoder.parseContactQr("ramflux://contact/"))
        assertNull(QrCodeDecoder.parseContactQr("ramflux-card:"))
        assertNull(QrCodeDecoder.parseContactQr("@"))
        assertNull(QrCodeDecoder.parseContactQr("@bad name"))
        assertNull(QrCodeDecoder.parseContactQr("@bad/name"))
        assertNull(QrCodeDecoder.parseContactQr("principal-"))
        assertNull(QrCodeDecoder.parseContactQr("principal-short"))
        assertNull(QrCodeDecoder.parseContactQr("principal-" + "a".repeat(129)))
        assertNull(QrCodeDecoder.parseContactQr("principal-AbCdEf01+bad/chars="))
        assertNull(QrCodeDecoder.parseContactQr("WIFI:S:MyNet;T:WPA;P:pass;;"))
        assertNull(QrCodeDecoder.parseContactQr("hello world"))
        assertNull(QrCodeDecoder.parseContactQr("ramflux://group/join?token=abc"))
    }

    @Test fun extractsAndRoundTripsPrincipalIdFromLargeBornV3ContactCard() {
        val principal = "principal-AbCdEf0123456789_-AbCdEf0123456789_-AbCdEf0"
        val bigCert = "M".repeat(9_500)
        val json = """{"version":3,"meta":{"sig":"abc\"def"},""" +
            """"body":{"node":"vd2-rf.sylvode.org:8443","keys":["$bigCert"],""" +
            """"principal_id":"$principal","expires_at":1900000000},"signature":"sig"}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val link = "ramflux://contact/v3/$encoded"
        val text = "ramflux-card:v3:$encoded"
        assertTrue("v3 link must exceed 12 KB to match born-v3 PQ cards", link.length > 12_000)

        assertEquals(principal, QrCodeDecoder.extractV3CardPrincipalId(link))
        assertEquals(principal, QrCodeDecoder.extractV3CardPrincipalId(text))
        assertNull(QrCodeDecoder.extractV3CardPrincipalId("ramflux://contact/v3/not!base64"))
        assertNull(QrCodeDecoder.extractV3CardPrincipalId("https://example.com/v3/$encoded"))

        val selected = QrCodeDecoder.selectContactCardQrPayload(link, text, username = null)
        assertEquals(ContactCardQr(principal, ContactCardQrKind.PRINCIPAL_ID), selected)

        val qr = requireNotNull(InvitationQr.encode(selected.payload.toCharArray()))
        try {
            val (yuv, stride, side) = renderYuv(qr)
            val decodedYuv = QrCodeDecoder.decodeYuv420(yuv, stride, side, side)
            assertEquals(principal, decodedYuv)
            assertEquals(principal, QrCodeDecoder.parseContactQr(requireNotNull(decodedYuv)))

            val bitmap = renderBitmap(qr)
            try {
                val decodedBitmap = QrCodeDecoder.decodeBitmap(bitmap)
                assertEquals(principal, decodedBitmap)
                assertEquals(principal, QrCodeDecoder.parseContactQr(requireNotNull(decodedBitmap)))
            } finally {
                bitmap.recycle()
            }
        } finally {
            qr.close()
        }
    }

    @Test fun selectContactCardQrPayloadPrioritizesUsernameThenCompactLinkThenPrincipalId() {
        val principal = "principal-AbCdEf0123456789_-AbCdEf0123456789_-AbCdEf0"
        val bigJson = """{"body":{"principal_id":"$principal","cert":"${"X".repeat(8_000)}"}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bigJson.toByteArray(Charsets.UTF_8))
        val bigLink = "ramflux://contact/v3/$encoded"
        val bigText = "ramflux-card:v3:$encoded"

        assertEquals(
            ContactCardQr("@alice", ContactCardQrKind.USERNAME),
            QrCodeDecoder.selectContactCardQrPayload(bigLink, bigText, username = "alice")
        )
        assertEquals(
            ContactCardQr("@alice", ContactCardQrKind.USERNAME),
            QrCodeDecoder.selectContactCardQrPayload(bigLink, bigText, username = "  @alice ")
        )
        assertEquals(
            ContactCardQr("ramflux://contact/v3/short", ContactCardQrKind.FULL_LINK),
            QrCodeDecoder.selectContactCardQrPayload("ramflux://contact/v3/short", "ramflux-card:v3:short", username = null)
        )
        assertEquals(
            ContactCardQr(principal, ContactCardQrKind.PRINCIPAL_ID),
            QrCodeDecoder.selectContactCardQrPayload(bigLink, bigText, username = "   ")
        )
    }

    @Test fun extractsDisplayNameFromV3ContactCardAndRejectsMalformedInput() {
        val json = """{"version":3,"body":{"principal_id":"principal-AbCdEf0123456789","display_name":"  Ada Lovelace  "}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        assertEquals("Ada Lovelace", QrCodeDecoder.extractV3CardDisplayName("ramflux://contact/v3/$encoded"))
        assertEquals("Ada Lovelace", QrCodeDecoder.extractV3CardDisplayName("ramflux-card:v3:$encoded"))

        val blankJson = """{"version":3,"body":{"display_name":"   "}}"""
        val blankEncoded = Base64.getUrlEncoder().withoutPadding().encodeToString(blankJson.toByteArray(Charsets.UTF_8))
        assertNull(QrCodeDecoder.extractV3CardDisplayName("ramflux://contact/v3/$blankEncoded"))

        val missingJson = """{"version":3,"body":{"principal_id":"principal-AbCdEf0123456789"}}"""
        val missingEncoded = Base64.getUrlEncoder().withoutPadding().encodeToString(missingJson.toByteArray(Charsets.UTF_8))
        assertNull(QrCodeDecoder.extractV3CardDisplayName("ramflux://contact/v3/$missingEncoded"))

        assertNull(QrCodeDecoder.extractV3CardDisplayName("ramflux://contact/v3/not!base64"))
        assertNull(QrCodeDecoder.extractV3CardDisplayName("https://example.com/v3/$encoded"))
    }
}
