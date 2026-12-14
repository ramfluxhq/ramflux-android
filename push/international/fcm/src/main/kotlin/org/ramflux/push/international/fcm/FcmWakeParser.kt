// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.push.international.fcm

import org.ramflux.push.api.WakeClass
import org.ramflux.push.api.WakeSignal

/**
 * Parses a zero-content FCM data payload (`data["rf"] = {"v":1,"c":"m"|"call"|"x"|"t","t":routeTag,"w":wakeId}`).
 * Pure Kotlin so it runs identically in JVM unit tests and on Android without extra dependencies.
 * Never logs any field value.
 */
internal object FcmWakeParser {
    private const val PAYLOAD_KEY = "rf"
    private const val MAX_PAYLOAD_LEN = 1024
    private const val MAX_TAG_LEN = 64
    private const val MAX_WAKE_ID_LEN = 128
    private const val QUOTE = 34.toChar()
    private const val BACKSLASH = 92.toChar()

    fun parse(data: Map<String, String>, highPriority: Boolean, downgraded: Boolean): WakeSignal? {
        val raw = data[PAYLOAD_KEY] ?: return null
        if (raw.isEmpty() || raw.length > MAX_PAYLOAD_LEN) return null
        val fields = parseFlatJsonObject(raw) ?: return null
        val version = fields["v"] as? Long ?: return null
        if (version != 1L) return null
        val cls = fields["c"] as? String ?: return null
        val routeTag = (fields["t"] as? String)?.takeIf { it.isNotEmpty() && it.length <= MAX_TAG_LEN } ?: return null
        val wakeId = (fields["w"] as? String).orEmpty()
        if (wakeId.length > MAX_WAKE_ID_LEN) return null
        val wakeClass = when (cls) {
            "m" -> WakeClass.MESSAGE
            "call" -> WakeClass.CALL
            "x" -> WakeClass.CLEAR
            "t" -> WakeClass.TEST
            else -> WakeClass.UNKNOWN
        }
        return WakeSignal(
            wakeClass = wakeClass,
            routeTag = routeTag,
            wakeId = wakeId,
            highPriority = highPriority,
            downgraded = downgraded
        )
    }

    private fun parseFlatJsonObject(raw: String): Map<String, Any>? {
        val parser = Cursor(raw)
        parser.skipWhitespace()
        if (!parser.consume('{')) return null
        val result = HashMap<String, Any>(4)
        parser.skipWhitespace()
        if (parser.peek() == '}') {
            parser.index++
            parser.skipWhitespace()
            return if (parser.eof()) result else null
        }
        while (true) {
            parser.skipWhitespace()
            val key = parser.readString() ?: return null
            parser.skipWhitespace()
            if (!parser.consume(':')) return null
            parser.skipWhitespace()
            val value: Any = when (val ch = parser.peek()) {
                QUOTE -> parser.readString() ?: return null
                in '0'..'9', '-' -> parser.readLong() ?: return null
                else -> if (ch == 't' || ch == 'f' || ch == 'n') {
                    parser.skipLiteral() ?: return null
                } else {
                    return null
                }
            }
            result[key] = value
            parser.skipWhitespace()
            when (parser.peek()) {
                ',' -> parser.index++
                '}' -> {
                    parser.index++
                    parser.skipWhitespace()
                    return if (parser.eof()) result else null
                }
                else -> return null
            }
        }
    }

    private class Cursor(private val text: String) {
        var index: Int = 0

        fun eof(): Boolean = index >= text.length

        fun peek(): Char = if (index < text.length) text[index] else '\u0000'

        fun skipWhitespace() {
            while (index < text.length && text[index] <= ' ') index++
        }

        fun consume(expected: Char): Boolean {
            if (index >= text.length || text[index] != expected) return false
            index++
            return true
        }

        fun readString(): String? {
            if (!consume(QUOTE)) return null
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when (ch) {
                    QUOTE -> return out.toString()
                    BACKSLASH -> {
                        if (index >= text.length) return null
                        when (val esc = text[index++]) {
                            QUOTE, BACKSLASH, '/' -> out.append(esc)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) return null
                                val code = text.substring(index, index + 4).toIntOrNull(16) ?: return null
                                out.append(code.toChar())
                                index += 4
                            }
                            else -> return null
                        }
                    }
                    else -> {
                        if (ch < ' ') return null
                        out.append(ch)
                    }
                }
            }
            return null
        }

        fun readLong(): Long? {
            val start = index
            if (peek() == '-') index++
            if (index >= text.length || text[index] !in '0'..'9') return null
            while (index < text.length && text[index] in '0'..'9') index++
            return text.substring(start, index).toLongOrNull()
        }

        fun skipLiteral(): Any? = when {
            text.startsWith("true", index) -> {
                index += 4
                true
            }
            text.startsWith("false", index) -> {
                index += 5
                false
            }
            text.startsWith("null", index) -> {
                index += 4
                Unit
            }
            else -> null
        }
    }
}
