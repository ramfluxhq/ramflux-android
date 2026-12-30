// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Owns the supplied allocation. A single borrowed access always wipes it, including on failure. */
class SecretBytes private constructor(private var bytes: ByteArray?) : Closeable {
    @Synchronized fun <T> useOnce(block: (ByteArray) -> T): T {
        val owned = bytes ?: throw IllegalStateException("secret already consumed")
        bytes = null
        return try { block(owned) } finally { owned.fill(0) }
    }
    @Synchronized override fun close() { bytes?.fill(0); bytes = null }
    override fun toString(): String = "SecretBytes(<redacted>)"
    companion object {
        /** Ownership transfers: the caller must not retain or mutate the array afterwards. */
        fun take(bytes: ByteArray): SecretBytes = SecretBytes(bytes)

        /** The UTF-8 bytes of [value]. [value] is erased before return; the encoder buffer is erased too. */
        fun utf8Of(value: CharArray): SecretBytes {
            val encoded = java.nio.ByteBuffer.allocate(value.size * 4)
            try {
                val result = Charsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value), encoded, true)
                // A lone surrogate is malformed input: refuse it as an argument error, never as an IOException.
                require(!result.isError) { "phrase is not well-formed UTF-16" }
                require(!result.isOverflow)
                encoded.flip()
                return take(ByteArray(encoded.remaining()).also { encoded.get(it) })
            } finally {
                encoded.array().fill(0)
                value.fill('\u0000')
            }
        }
    }
}

/** A JSON body supplied as owned UTF-8 bytes, never an immutable secret String/JsonPrimitive. */
class SecretBody private constructor(
    internal val storage: SecretBytes,
    private val publicMethod: String? = null,
    private val publicSource: kotlinx.serialization.json.JsonObject? = null,
) : Closeable {
    override fun close() = storage.close()
    override fun toString() = "SecretBody(<redacted>)"

    /**
     * Builds a fresh single-use [SecretBody] only when this instance was constructed via [publicJson] for [method]
     * and the pinned method policy classifies [method] as `secretInput == false`. Always returns null for secret inputs.
     */
    fun copyPublic(method: String): SecretBody? {
        val source = publicSource ?: return null
        if (publicMethod != method) return null
        if (SdkMethodPolicy.methods[method]?.secretInput != false) return null
        return publicJson(method, source)
    }

    companion object {
        fun takeJson(bytes: ByteArray): SecretBody = SecretBody(SecretBytes.take(bytes))
        /** Only for SDK methods whose generated policy says secret_input=false. */
        fun publicJson(method: String, body: kotlinx.serialization.json.JsonObject): SecretBody {
            require(SdkMethodPolicy.methods[method]?.secretInput == false)
            require(BoundedJson.accepts(body))
            return SecretBody(SecretBytes.take(body.toString().toByteArray()), method, body)
        }
        fun fields(block: SecretFields.() -> Unit): SecretBody {
            val fields = SecretFields()
            return try { fields.block(); takeJson(fields.finish()) } finally { fields.close() }
        }
    }
}

/** Bounded JSON writer; secret characters are escaped/encoded directly into a wipeable buffer. */
class SecretFields internal constructor() : Closeable {
    private val output = ByteArray(1 shl 20)
    private var position = 1
    private var fields = 0
    init { output[0] = 123 }
    private fun put(value: Int) { require(position < output.size); output[position++] = value.toByte() }
    fun charArrays(name: String, values: Array<CharArray>) {
        try {
            if (fields++ > 0) put(44)
            writeChars(name.toCharArray())
            put(58)
            put(91)
            values.forEachIndexed { index, value ->
                if (index > 0) put(44)
                writeChars(value)
            }
            put(93)
        } finally {
            values.forEach { it.fill('\u0000') }
        }
    }
    fun chars(name: String, value: CharArray) {
        try {
            if (fields++ > 0) put(44)
            writeChars(name.toCharArray()); put(58)
            writeChars(value)
        } finally { value.fill('\u0000') }
    }
    fun publicText(name: String, value: String) = chars(name, value.toCharArray())
    fun publicUnsigned(name: String, value: ULong) {
        if (fields++ > 0) put(44)
        writeChars(name.toCharArray()); put(58)
        value.toString().forEach { put(it.code) }
    }
    fun publicFlag(name: String, value: Boolean) {
        if (fields++ > 0) put(44)
        writeChars(name.toCharArray()); put(58)
        (if (value) "true" else "false").forEach { put(it.code) }
    }
    fun publicNull(name: String) {
        if (fields++ > 0) put(44)
        writeChars(name.toCharArray()); put(58)
        "null".forEach { put(it.code) }
    }
    /** Embeds a validated JSON object from owned UTF-8 bytes without creating an immutable String. Consumes [raw]. */
    fun rawJsonObject(name: String, raw: SecretBytes) {
        raw.useOnce { bytes ->
            var start = 0
            var end = bytes.size
            while (start < end && isAsciiWhitespace(bytes[start])) start++
            while (end > start && isAsciiWhitespace(bytes[end - 1])) end--
            require(end > start) { "empty json object" }
            val trimmed = bytes.copyOfRange(start, end)
            try {
                val root = ByteJson(trimmed).parse()
                require(root.kind == 123) { "expected json object" }
                if (fields++ > 0) put(44)
                writeChars(name.toCharArray())
                put(58)
                require(position + trimmed.size <= output.size)
                trimmed.copyInto(output, position)
                position += trimmed.size
            } finally {
                trimmed.fill(0)
            }
        }
    }
    private fun isAsciiWhitespace(b: Byte): Boolean = b == 32.toByte() || b == 9.toByte() || b == 10.toByte() || b == 13.toByte()
    fun publicObject(name: String, block: SecretFields.() -> Unit) {
        val nested = SecretFields()
        try {
            nested.block()
            val encoded = nested.finish()
            try {
                if (fields++ > 0) put(44)
                writeChars(name.toCharArray()); put(58)
                require(position + encoded.size <= output.size)
                encoded.copyInto(output, position)
                position += encoded.size
            } finally {
                encoded.fill(0)
            }
        } finally {
            nested.close()
        }
    }
    private fun writeChars(value: CharArray) {
        put(34)
        val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        val encoded = ByteBuffer.allocate((value.size.toLong() * 4).coerceAtMost(output.size.toLong()).toInt())
        try {
            val result = encoder.encode(CharBuffer.wrap(value), encoded, true)
            require(!result.isOverflow)
            result.throwExceptionIfError()
            encoded.flip()
            while (encoded.hasRemaining()) {
                val byte = encoded.get().toInt() and 255
                when (byte) {
                    34, 92 -> { put(92); put(byte) }
                    in 0..31 -> {
                        put(92); put(117); put(48); put(48)
                        put("0123456789abcdef"[byte shr 4].code); put("0123456789abcdef"[byte and 15].code)
                    }
                    else -> put(byte)
                }
            }
        } finally { encoded.array().fill(0) }
        put(34)
    }
    internal fun finish(): ByteArray { put(125); return output.copyOf(position) }
    override fun close() = output.fill(0)
}

private fun java.nio.charset.CoderResult.throwExceptionIfError() { if (isError) throwException() }

class SecretReply internal constructor(private val storage: SecretBytes) : Closeable {
    fun <T> useOnce(block: (ByteArray) -> T): T = storage.useOnce(block)
    /** One disclosure. The host draws the characters and must not make an immutable String. */
    fun textAndLong(textField: String, numberField: String): Pair<String, Long> = storage.useOnce { raw ->
        val parser = ByteJson(raw)
        val root = parser.parse()
        val text = parser.chars(parser.field(root, textField) ?: throw IllegalArgumentException("missing field"))
        try {
            val number = parser.integer(parser.field(root, numberField) ?: throw IllegalArgumentException("missing field"))
            String(text) to number.toLong()
        } finally { text.fill('\u0000') }
    }
    fun ints(field: String): IntArray = storage.useOnce { raw ->
        val parser = ByteJson(raw)
        val node = parser.field(parser.parse(), field) ?: throw IllegalArgumentException("missing field")
        require(node.kind == 91 && node.children.size in 1..8)
        IntArray(node.children.size) { parser.integer(node.children[it]) }
    }
    fun twoTexts(first: String, second: String): Pair<String, String> = storage.useOnce { raw ->
        val parser = ByteJson(raw)
        val root = parser.parse()
        fun text(name: String): String {
            val chars = parser.chars(parser.field(root, name) ?: throw IllegalArgumentException("missing field"))
            return try { String(chars) } finally { chars.fill('\u0000') }
        }
        text(first) to text(second)
    }
    fun <T> consumeChars(field: String, block: (CharArray) -> T): T = storage.useOnce { raw ->
        val parser = ByteJson(raw)
        val root = parser.parse()
        val node = parser.field(root, field) ?: throw IllegalArgumentException("missing secret field")
        val chars = parser.chars(node)
        try { block(chars) } finally { chars.fill('\u0000') }
    }
    override fun close() = storage.close()
    override fun toString() = "SecretReply(<redacted>)"
    companion object {
        fun fromPublicJson(json: kotlinx.serialization.json.JsonObject): SecretReply =
            SecretReply(SecretBytes.take(json.toString().toByteArray(Charsets.UTF_8)))
    }
}

class SecretRequest(
    val method: String,
    val sdkApi: String,
    val accountId: String?,
    val operationId: String?,
    val body: SecretBody,
    val deadlineUnixMs: Long = 0,
) {
    override fun toString() = "SecretRequest(method=$method, body=<redacted>)"
}
