// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Validated joiner-initiated QR rendezvous payload (`ramflux-pair-qr-v2:<unpadded_base64url>`).
 * [canonicalPayload] is ready to forward to `device.pair.begin` as `rendezvous_qr`.
 * Never log [canonicalPayload] or raw scanned text.
 */
class ParsedRendezvousQr(
    val canonicalPayload: String,
    val origin: String,
    val expiresAt: Long,
) {
    override fun equals(other: Any?): Boolean = other is ParsedRendezvousQr &&
        canonicalPayload == other.canonicalPayload &&
        origin == other.origin &&
        expiresAt == other.expiresAt

    override fun hashCode(): Int {
        var result = canonicalPayload.hashCode()
        result = 31 * result + origin.hashCode()
        result = 31 * result + expiresAt.hashCode()
        return result
    }

    override fun toString(): String = "ParsedRendezvousQr(<redacted>)"
}

/**
 * Pure parser/validator for `ramflux-pair-qr-v2:<unpadded_base64url>` desktop rendezvous QR codes.
 * Rejects arbitrary QR codes (such as contact cards or URLs) without logging the input.
 */
object PairingRendezvousQr {
    const val PREFIX = "ramflux-pair-qr-v2:"

    private const val URI_PREFIX = "ramflux://pair-qr?"
    private const val MAX_INPUT_LENGTH = 4096
    private const val MAX_JSON_BYTES = 2048
    private const val MAX_ORIGIN_LENGTH = 512
    private const val EXPECTED_VERSION = 2L
    private const val BASE64URL_32B_LENGTH = 43
    private const val EXPECTED_KEY_BYTES = 32
    private const val MIN_PRINTABLE = 0x20
    private const val DEL_CHAR = 0x7F
    private val REQUIRED_KEYS = setOf("v", "o", "nk", "rid", "jpk", "exp")

    /**
     * Parses and validates [raw]. Returns null if [raw] is not a well-formed v2 rendezvous QR payload.
     */
    fun parse(raw: String): ParsedRendezvousQr? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_INPUT_LENGTH) return null
        if (trimmed.any { it.code < MIN_PRINTABLE || it.code == DEL_CHAR || it.isWhitespace() }) return null
        val canonical = unwrapCanonical(trimmed) ?: return null
        if (!canonical.startsWith(PREFIX)) return null
        val encoded = canonical.substring(PREFIX.length)
        if (encoded.isEmpty() || !encoded.all(::isUnpaddedBase64UrlChar)) return null
        val decoded = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.isEmpty() || decoded.size > MAX_JSON_BYTES) return null
        // Verify canonical unpadded base64url (rejects non-canonical trailing bits).
        val reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)
        if (reencoded != encoded) return null
        val jsonText = decodeStrictUtf8(decoded) ?: return null
        val root = try {
            Json.parseToJsonElement(jsonText) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        if (root.keys != REQUIRED_KEYS) return null
        val version = root.strictLong("v") ?: return null
        if (version != EXPECTED_VERSION) return null
        val origin = root.strictString("o") ?: return null
        if (!isValidOrigin(origin)) return null
        val nodeKey = root.strictString("nk") ?: return null
        val rendezvousId = root.strictString("rid") ?: return null
        val joinerPubkey = root.strictString("jpk") ?: return null
        if (!isBase64Url32Bytes(nodeKey) || !isBase64Url32Bytes(rendezvousId) || !isBase64Url32Bytes(joinerPubkey)) {
            return null
        }
        val exp = root.strictLong("exp") ?: return null
        if (exp <= 0L) return null
        return ParsedRendezvousQr(
            canonicalPayload = PREFIX + encoded,
            origin = origin,
            expiresAt = exp,
        )
    }

    private fun unwrapCanonical(trimmed: String): String? {
        if (trimmed.startsWith(PREFIX)) return trimmed
        if (!trimmed.startsWith(URI_PREFIX)) return null
        val query = trimmed.substring(URI_PREFIX.length)
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = pair.substring(0, idx)
            if (key != "qr" && key != "payload") continue
            val rawValue = pair.substring(idx + 1)
            val decoded = try {
                URLDecoder.decode(rawValue, Charsets.UTF_8.name()).trim()
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (decoded.startsWith(PREFIX)) return decoded
            if (decoded.isNotEmpty() && decoded.all(::isUnpaddedBase64UrlChar)) return PREFIX + decoded
            return null
        }
        return null
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.strictString(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun JsonObject.strictLong(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (!primitive.isString) primitive.longOrNull else null
    }

    private fun isValidOrigin(origin: String): Boolean {
        if (origin.isBlank() || origin.length > MAX_ORIGIN_LENGTH) return false
        if (origin.any { it.code < MIN_PRINTABLE || it.code == DEL_CHAR || it.isWhitespace() }) return false
        val rest = when {
            origin.startsWith("https://") -> origin.substring("https://".length)
            origin.startsWith("http://") -> origin.substring("http://".length)
            else -> return false
        }
        return rest.isNotEmpty()
    }

    private fun isBase64Url32Bytes(value: String): Boolean {
        if (value.length != BASE64URL_32B_LENGTH || !value.all(::isUnpaddedBase64UrlChar)) return false
        val decoded = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (decoded.size != EXPECTED_KEY_BYTES) return false
        return Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == value
    }

    private fun isUnpaddedBase64UrlChar(ch: Char): Boolean =
        (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_'
}
