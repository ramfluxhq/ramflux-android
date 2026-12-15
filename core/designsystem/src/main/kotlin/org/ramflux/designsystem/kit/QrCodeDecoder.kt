// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.core.graphics.scale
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
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/** Which compact form was selected to encode in the user's contact card QR code. */
enum class ContactCardQrKind { USERNAME, FULL_LINK, PRINCIPAL_ID }

/** Selected QR payload for the user's own contact card and the reason it was chosen. */
@Immutable
data class ContactCardQr(
    val payload: String,
    val kind: ContactCardQrKind
)

/**
 * Decodes QR codes from Camera2 YUV_420_888 frames or album [Bitmap] images using ZXing core,
 * validates contact-card payloads before handing them to the contacts flow, and selects a compact
 * scannable QR payload for born-v3 post-quantum contact cards.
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
                readable.scale(newW, newH).also { scaled = it }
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
     * `ramflux-card:...`, `@username`, born-v3 `principal-...`, or a principal identifier /
     * commitment). Rejects arbitrary URLs or unrelated QR codes with `null`.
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
        if (trimmed.startsWith(BORN_V3_PRINCIPAL_PREFIX)) {
            val body = trimmed.substring(BORN_V3_PRINCIPAL_PREFIX.length)
            return trimmed.takeIf {
                body.length in MIN_PRINCIPAL_BODY..MAX_BORN_V3_PRINCIPAL_BODY &&
                    body.all(::isBase64UrlChar)
            }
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

    /**
     * Extracts `"body":{"principal_id":"..."}` from a base64url-encoded ContactCardV3 string
     * (`ramflux://contact/v3/...` or `ramflux-card:v3:...`). Safe against malformed, oversized,
     * or deeply nested input; returns `null` if unavailable or invalid.
     */
    fun extractV3CardPrincipalId(cardOrLink: String): String? {
        val json = decodeV3CardJson(cardOrLink) ?: return null
        val candidate = JsonFieldExtractor(json).extractBodyStringField(JSON_PRINCIPAL_ID_KEY) ?: return null
        if (candidate.startsWith(CONTACT_LINK_PREFIX) ||
            candidate.startsWith(CONTACT_CARD_PREFIX) ||
            candidate.startsWith(USERNAME_CHAR)
        ) {
            return null
        }
        return parseContactQr(candidate)
    }

    /**
     * Extracts `"body":{"display_name":"..."}` from a base64url-encoded ContactCardV3 string
     * (`ramflux://contact/v3/...` or `ramflux-card:v3:...`). Used as a fallback display name when
     * the local account summary has no label yet. Returns `null` if absent, blank, or malformed.
     */
    fun extractV3CardDisplayName(cardOrLink: String): String? {
        val json = decodeV3CardJson(cardOrLink) ?: return null
        val candidate = JsonFieldExtractor(json).extractBodyStringField(JSON_DISPLAY_NAME_KEY)?.trim() ?: return null
        if (candidate.isEmpty() || candidate.length > MAX_DISPLAY_NAME_LENGTH) return null
        if (candidate.any { it.code < MIN_PRINTABLE || it.code == DEL_CHAR }) return null
        return candidate
    }

    private fun decodeV3CardJson(cardOrLink: String): String? {
        val trimmed = cardOrLink.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_V3_CARD_EXTRACT_BYTES) return null
        val encoded = when {
            trimmed.startsWith(CONTACT_LINK_V3_PREFIX) -> trimmed.substring(CONTACT_LINK_V3_PREFIX.length)
            trimmed.startsWith(CONTACT_CARD_V3_PREFIX) -> trimmed.substring(CONTACT_CARD_V3_PREFIX.length)
            else -> return null
        }
        if (encoded.isEmpty() || encoded.length > MAX_V3_CARD_EXTRACT_BYTES) return null
        val decoded = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.isEmpty() || decoded.size > MAX_V3_CARD_EXTRACT_BYTES) return null
        return String(decoded, Charsets.UTF_8)
    }

    /**
     * Selects the most compact scannable QR payload for the user's own contact card:
     * 1. Claimed `@username` (QR Version 1-2) when non-blank and valid.
     * 2. Full `ramflux://contact/...` link when within [COMPACT_QR_LINK_MAX_BYTES] UTF-8 bytes.
     * 3. Born-v3 `principal_id` extracted from the v3 contact card JSON (~53 bytes, QR Version 3).
     * 4. Fallback to [link] if none of the above apply.
     */
    fun selectContactCardQrPayload(link: String, text: String, username: String?): ContactCardQr {
        val handle = username?.trim()?.trimStart(USERNAME_CHAR).orEmpty()
        if (handle.isNotEmpty()) {
            val normalized = USERNAME_CHAR + handle
            if (parseContactQr(normalized) != null) {
                return ContactCardQr(normalized, ContactCardQrKind.USERNAME)
            }
        }
        if (link.toByteArray(Charsets.UTF_8).size <= COMPACT_QR_LINK_MAX_BYTES) {
            return ContactCardQr(link, ContactCardQrKind.FULL_LINK)
        }
        val principalId = extractV3CardPrincipalId(link) ?: extractV3CardPrincipalId(text)
        if (principalId != null) {
            return ContactCardQr(principalId, ContactCardQrKind.PRINCIPAL_ID)
        }
        return ContactCardQr(link, ContactCardQrKind.FULL_LINK)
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

    private fun isBase64UrlChar(ch: Char): Boolean = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-'

    private fun isAsciiLowerAlnum(ch: Char): Boolean = (ch in 'a'..'z') || (ch in '0'..'9')

    private fun isHexChar(ch: Char): Boolean = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')

    private fun isBase32Char(ch: Char): Boolean = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '2'..'7') || ch == '='

    private const val MAX_DECODE_DIMENSION = 1280
    private const val MAX_CONTACT_PAYLOAD = 64 * 1024
    private const val MAX_V3_CARD_EXTRACT_BYTES = 256 * 1024
    private const val COMPACT_QR_LINK_MAX_BYTES = 1500
    private const val MAX_USERNAME_LENGTH = 64
    private const val MAX_DISPLAY_NAME_LENGTH = 256
    private const val MIN_PRINCIPAL_BODY = 8
    private const val MAX_BORN_V3_PRINCIPAL_BODY = 128
    private const val HEX_COMMITMENT_LENGTH = 64
    private const val BASE32_UNPADDED_LENGTH = 52
    private const val BASE32_PADDED_LENGTH = 56
    private const val MIN_PRINTABLE = 0x20
    private const val DEL_CHAR = 0x7F
    private const val USERNAME_CHAR = '@'
    private const val CONTACT_LINK_PREFIX = "ramflux://contact/"
    private const val CONTACT_LINK_V3_PREFIX = "ramflux://contact/v3/"
    private const val CONTACT_CARD_PREFIX = "ramflux-card:"
    private const val CONTACT_CARD_V3_PREFIX = "ramflux-card:v3:"
    private const val BORN_V3_PRINCIPAL_PREFIX = "principal-"
    private const val PRINCIPAL_PREFIX = "rfp1"
    private const val JSON_BODY_KEY = "body"
    private const val JSON_PRINCIPAL_ID_KEY = "principal_id"
    private const val JSON_DISPLAY_NAME_KEY = "display_name"
    private const val MAX_JSON_DEPTH = 16
    private const val QUOTE_CHAR = '\u0022'

    /**
     * Minimal, allocation-light, bounded recursive-descent JSON reader that extracts a string value
     * at top-level `body.<targetKey>` without relying on Android-only `org.json` stubs.
     */
    private class JsonFieldExtractor(private val src: String) {
        private var pos = 0

        fun extractBodyStringField(targetKey: String): String? {
            skipWhitespace()
            if (!consume('{')) return null
            skipWhitespace()
            if (peek() == '}') return null
            while (pos < src.length) {
                val key = readString() ?: return null
                skipWhitespace()
                if (!consume(':')) return null
                skipWhitespace()
                if (key == JSON_BODY_KEY) {
                    return extractStringFieldFromObject(targetKey)
                }
                if (!skipValue(0)) return null
                skipWhitespace()
                if (consume(',')) {
                    skipWhitespace()
                } else {
                    break
                }
            }
            return null
        }

        private fun extractStringFieldFromObject(targetKey: String): String? {
            if (!consume('{')) return null
            skipWhitespace()
            if (peek() == '}') return null
            while (pos < src.length) {
                val key = readString() ?: return null
                skipWhitespace()
                if (!consume(':')) return null
                skipWhitespace()
                if (key == targetKey) {
                    return readString()
                }
                if (!skipValue(0)) return null
                skipWhitespace()
                if (consume(',')) {
                    skipWhitespace()
                } else {
                    break
                }
            }
            return null
        }

        private fun skipValue(depth: Int): Boolean {
            if (depth > MAX_JSON_DEPTH || pos >= src.length) return false
            return when (src[pos]) {
                QUOTE_CHAR -> readString() != null
                '{' -> skipContainer('{', '}', depth + 1, isObject = true)
                '[' -> skipContainer('[', ']', depth + 1, isObject = false)
                else -> skipPrimitive()
            }
        }

        private fun skipContainer(open: Char, close: Char, depth: Int, isObject: Boolean): Boolean {
            if (!consume(open)) return false
            skipWhitespace()
            if (consume(close)) return true
            while (pos < src.length) {
                if (isObject) {
                    if (readString() == null) return false
                    skipWhitespace()
                    if (!consume(':')) return false
                    skipWhitespace()
                }
                if (!skipValue(depth)) return false
                skipWhitespace()
                if (consume(',')) {
                    skipWhitespace()
                } else {
                    return consume(close)
                }
            }
            return false
        }

        private fun skipPrimitive(): Boolean {
            val start = pos
            while (pos < src.length) {
                val ch = src[pos]
                if (ch == ',' || ch == '}' || ch == ']' || ch.isWhitespace()) break
                pos++
            }
            return pos > start
        }

        private fun readString(): String? {
            if (!consume(QUOTE_CHAR)) return null
            val out = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when {
                    ch == QUOTE_CHAR -> return out.toString()
                    ch == '\\' -> {
                        if (pos >= src.length) return null
                        val esc = src[pos++]
                        when (esc) {
                            QUOTE_CHAR, '\\', '/' -> out.append(esc)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    ch.code < MIN_PRINTABLE -> return null
                    else -> out.append(ch)
                }
            }
            return null
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private fun consume(expected: Char): Boolean {
            if (pos < src.length && src[pos] == expected) {
                pos++
                return true
            }
            return false
        }
    }
}
