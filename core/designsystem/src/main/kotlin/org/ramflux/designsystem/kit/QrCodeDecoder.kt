// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Decodes QR codes from Camera2 YUV_420_888 frames or album [Bitmap] images using ZXing core,
 * and validates contact-card payloads before handing them to the contacts flow.
 */
object QrCodeDecoder {
    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.CHARACTER_SET to "utf-8"
    )

    /** Decodes a QR code from the luminance (Y) plane of a YUV_420_888 camera frame. */
    fun decodeYuv420(yPlane: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        val required = rowStride.toLong() * (height - 1).toLong() + width.toLong()
        if (required > yPlane.size.toLong()) return null
        val source = PlanarYUVLuminanceSource(yPlane, rowStride, height, 0, 0, width, height, false)
        return decodeSource(source)
    }

    /** Decodes a QR code from a [Bitmap], downsampling large photos safely without recycling [bitmap]. */
    fun decodeBitmap(bitmap: Bitmap): String? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        var software: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { software = it } ?: return null
            } else {
                bitmap
            }
            val longest = max(readable.width, readable.height)
            val target = if (longest > MAX_DECODE_DIMENSION) {
                val scale = MAX_DECODE_DIMENSION.toFloat() / longest.toFloat()
                val newW = (readable.width * scale).roundToInt().coerceAtLeast(1)
                val newH = (readable.height * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(readable, newW, newH, true).also { scaled = it }
            } else {
                readable
            }
            val w = target.width
            val h = target.height
            val pixels = IntArray(w * h)
            target.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
            return decodeSource(source)
        } finally {
            scaled?.recycle()
            software?.recycle()
        }
    }

    /**
     * Validates a scanned QR payload as a Ramflux contact target (`ramflux://contact/...`,
     * `ramflux-card:...`, `@username`, or a principal identifier / commitment). Rejects arbitrary
     * URLs or unrelated QR codes with `null`.
     */
    fun parseContactQr(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_CONTACT_PAYLOAD) return null
        if (trimmed.any { it.code < MIN_PRINTABLE || it.code == DEL_CHAR || it.isWhitespace() }) return null
        if (trimmed.startsWith(CONTACT_LINK_PREFIX)) {
            return trimmed.takeIf { it.length > CONTACT_LINK_PREFIX.length }
        }
        if (trimmed.startsWith(CONTACT_CARD_PREFIX)) {
            return trimmed.takeIf { it.length > CONTACT_CARD_PREFIX.length }
        }
        if (trimmed.startsWith(USERNAME_CHAR)) {
            val handle = trimmed.substring(1)
            return trimmed.takeIf { handle.length in 1..MAX_USERNAME_LENGTH && handle.all(::isUsernameChar) }
        }
        if (trimmed.startsWith(PRINCIPAL_PREFIX)) {
            val body = trimmed.substring(PRINCIPAL_PREFIX.length)
            return trimmed.takeIf { body.length >= MIN_PRINCIPAL_BODY && body.all(::isAsciiLowerAlnum) }
        }
        if (trimmed.length == HEX_COMMITMENT_LENGTH && trimmed.all(::isHexChar)) {
            return trimmed
        }
        if ((trimmed.length == BASE32_UNPADDED_LENGTH || trimmed.length == BASE32_PADDED_LENGTH) &&
            trimmed.all(::isBase32Char)
        ) {
            return trimmed
        }
        return null
    }

    private fun decodeSource(source: LuminanceSource): String? {
        val reader = QRCodeReader()
        val inverted = source.invert()
        val attempts = arrayOf(
            BinaryBitmap(HybridBinarizer(source)),
            BinaryBitmap(HybridBinarizer(inverted)),
            BinaryBitmap(GlobalHistogramBinarizer(source)),
            BinaryBitmap(GlobalHistogramBinarizer(inverted))
        )
        for (candidate in attempts) {
            try {
                val text = reader.decode(candidate, hints).text
                if (!text.isNullOrEmpty()) return text
            } catch (_: ReaderException) {
                // Try the next binarizer or inverted polarity.
            } finally {
                reader.reset()
            }
        }
        return null
    }

    private fun isUsernameChar(ch: Char): Boolean =
        (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '.' || ch == '_' || ch == '-'

    private fun isAsciiLowerAlnum(ch: Char): Boolean = (ch in 'a'..'z') || (ch in '0'..'9')

    private fun isHexChar(ch: Char): Boolean = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')

    private fun isBase32Char(ch: Char): Boolean = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '2'..'7') || ch == '='

    private const val MAX_DECODE_DIMENSION = 1280
    private const val MAX_CONTACT_PAYLOAD = 64 * 1024
    private const val MAX_USERNAME_LENGTH = 64
    private const val MIN_PRINCIPAL_BODY = 8
    private const val HEX_COMMITMENT_LENGTH = 64
    private const val BASE32_UNPADDED_LENGTH = 52
    private const val BASE32_PADDED_LENGTH = 56
    private const val MIN_PRINTABLE = 0x20
    private const val DEL_CHAR = 0x7F
    private const val USERNAME_CHAR = '@'
    private const val CONTACT_LINK_PREFIX = "ramflux://contact/"
    private const val CONTACT_CARD_PREFIX = "ramflux-card:"
    private const val PRINCIPAL_PREFIX = "rfp1"
}
