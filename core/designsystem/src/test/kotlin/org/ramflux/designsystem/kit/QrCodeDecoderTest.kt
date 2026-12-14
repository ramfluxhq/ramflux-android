// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertNull(QrCodeDecoder.parseContactQr("WIFI:S:MyNet;T:WPA;P:pass;;"))
        assertNull(QrCodeDecoder.parseContactQr("hello world"))
        assertNull(QrCodeDecoder.parseContactQr("ramflux://group/join?token=abc"))
    }
}
