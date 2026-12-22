// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.sdk

/** Internal bounded field access. Only typed method-specific readers may opt display fields in. */
internal class DisplayFields(raw: ByteArray) {
    private val parser = ByteJson(raw)
    val root = parser.parse()
    fun field(row: ByteJson.Node, key: String) = parser.field(row, key)

    /** The raw UTF-8 of a node as owned bytes, for a secret the caller wraps in [SecretBytes] at once. */
    fun copy(node: ByteJson.Node): ByteArray = parser.copy(node)

    /** The raw UTF-8 of a non-secret structural node, such as an opaque paging cursor object. */
    fun raw(node: ByteJson.Node): String {
        val bytes = parser.copy(node)
        return try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) }
    }
    fun text(row: ByteJson.Node, key: String, required: Boolean = false): String? {
        val value = field(row, key)
        if (value == null || value.kind == 110) { require(!required); return null }
        val chars = parser.chars(value)
        return try { require(chars.size <= 65536 && (!required || chars.isNotEmpty())); chars.concatToString() }
        finally { chars.fill('\u0000') }
    }

    /** Decodes an unpadded Base64URL string field directly into bytes and wipes intermediate buffers. */
    fun base64UrlBytes(row: ByteJson.Node, key: String, maxEncoded: Int): ByteArray {
        val value = field(row, key) ?: throw IllegalArgumentException("missing bytes")
        require(value.kind == 34)
        val chars = parser.chars(value)
        val ascii = ByteArray(chars.size)
        return try {
            require(chars.size <= maxEncoded && chars.size % 4 != 1)
            for (index in chars.indices) {
                val c = chars[index]
                require(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_')
                ascii[index] = c.code.toByte()
            }
            if (ascii.isEmpty()) ByteArray(0) else java.util.Base64.getUrlDecoder().decode(ascii)
        } finally {
            chars.fill('\u0000')
            ascii.fill(0)
        }
    }
    fun unsigned(row: ByteJson.Node, key: String): ULong {
        val value = field(row, key) ?: throw IllegalArgumentException("missing count")
        if (value.kind == 34) return parser.unsignedDecimal(value)
        require(value.kind in 48..57)
        val raw = parser.copy(value)
        return try {
            var number = 0uL
            for (byte in raw) {
                val digit = byte.toInt() - 48
                require(digit in 0..9 && number <= (ULong.MAX_VALUE - digit.toUInt()) / 10u)
                number = number * 10u + digit.toUInt()
            }
            number
        } finally { raw.fill(0) }
    }

    fun optionalSigned(row: ByteJson.Node, key: String): Long? {
        val value = field(row, key) ?: return null
        if (value.kind == 110) return null
        require(value.kind == 45 || value.kind in 48..57)
        val raw = parser.copy(value)
        return try {
            val negative = raw.firstOrNull()?.toInt() == 45
            val start = if (negative) 1 else 0
            require(raw.size > start)
            val limit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
            var number = 0L
            for (index in start until raw.size) {
                val digit = raw[index].toInt() - 48
                require(digit in 0..9 && number >= limit / 10)
                number *= 10
                require(number >= limit + digit)
                number -= digit
            }
            if (negative) number else -number
        } finally { raw.fill(0) }
    }
    fun texts(row: ByteJson.Node, key: String, bound: Int, minimum: Int = 1, maximum: Int = 128): List<String> {
        val array = requireNotNull(field(row, key))
        require(array.kind == 91 && array.children.size in minimum..bound)
        return array.children.map { node ->
            val chars = parser.chars(node)
            try { require(chars.size in 1..maximum); chars.concatToString() } finally { chars.fill('\u0000') }
        }
    }
    /** A flat object of text values read once into a map (no per-key rescans); duplicate keys are rejected. */
    fun textMap(node: ByteJson.Node, bound: Int, maximum: Int = 4096): Map<String, String> {
        require(node.kind == 123 && node.children.size / 2 <= bound)
        val out = HashMap<String, String>(node.children.size)
        for (index in node.children.indices step 2) {
            val key = parser.chars(node.children[index])
            val value = node.children[index + 1]
            require(value.kind == 34)
            val text = parser.chars(value)
            try {
                require(key.size in 1..maximum && text.size in 1..maximum)
                require(out.put(key.concatToString(), text.concatToString()) == null) { "duplicate field" }
            } finally {
                key.fill('\u0000')
                text.fill('\u0000')
            }
        }
        return out
    }
    fun boolean(row: ByteJson.Node, key: String): Boolean {
        val value = field(row, key) ?: throw IllegalArgumentException("missing flag")
        require(value.kind in listOf(116, 102))
        return value.kind == 116
    }
    fun optionalBoolean(row: ByteJson.Node, key: String): Boolean? {
        val value = field(row, key) ?: return null
        if (value.kind == 110) return null
        require(value.kind in listOf(116, 102))
        return value.kind == 116
    }
    /** Absent and null are absent. Values above [Long.MAX_VALUE] are not a timestamp. */
    fun optionalUnsigned(row: ByteJson.Node, key: String): Long? {
        val value = field(row, key) ?: return null
        if (value.kind == 110) return null
        val number = unsigned(row, key)
        if (number > Long.MAX_VALUE.toULong()) return null
        return number.toLong()
    }
    fun rowsAt(row: ByteJson.Node, key: String, bound: Int): List<ByteJson.Node> {
        val value = requireNotNull(field(row, key))
        require(value.kind == 91 && value.children.size <= bound)
        return value.children
    }
    fun rows(key: String, bound: Int = 100): List<ByteJson.Node> {
        val value = field(root, key) ?: throw IllegalArgumentException("missing rows")
        require(value.kind == 91 && value.children.size <= bound)
        return value.children
    }
}
