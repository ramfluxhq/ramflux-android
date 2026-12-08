// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Cleans a GIF, PNG (APNG included) or WebP file into another file without re-encoding it and without reading it whole:
 * block and chunk headers are read one at a time and kept payloads are copied in bounded pieces, so a file of any size
 * needs well under a megabyte of memory. An allow-list decides what stays: only what draws pixels or animation. Unknown
 * chunks, ICC profiles, EXIF, XMP, text and comments, time stamps and GIF application extensions other than the loop
 * count are dropped. Anything malformed or truncated fails, and the caller then refuses to send the image.
 */
object MediaSanitizer {
    enum class Format { GIF, PNG, WEBP }

    /** PNG chunks that carry pixels, animation, transparency or colour space; no `iCCP`, text, `eXIf`, time or private chunk. */
    private val KEPT_PNG =
        setOf("IHDR", "PLTE", "IDAT", "IEND", "acTL", "fcTL", "fdAT", "tRNS", "gAMA", "cHRM", "sRGB", "sBIT", "bKGD", "pHYs", "cICP")

    /** Top-level WebP chunks; `ICCP`, `EXIF`, `XMP ` and unknown chunks go. */
    private val KEPT_WEBP = setOf("VP8X", "ANIM", "ANMF", "ALPH", "VP8 ", "VP8L")

    /** Chunks kept inside one animation frame (`ANMF`). */
    private val KEPT_FRAME = setOf("ALPH", "VP8 ", "VP8L")

    /** GIF application extensions kept: looping only. */
    private val KEPT_APPLICATIONS = setOf("NETSCAPE2.0", "ANIMEXTS1.0")
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val PIECE = 1 shl 16

    /** The format from the first bytes; null for anything else. */
    fun format(head: ByteArray): Format? = when {
        head.size >= 6 && (head.startsWith("GIF87a") || head.startsWith("GIF89a")) -> Format.GIF
        head.size >= 8 && head.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE) -> Format.PNG
        head.size >= 12 && head.startsWith("RIFF") && String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> Format.WEBP
        else -> null
    }

    /**
     * Writes the cleaned copy of [input] (a [format] image) to [target], which must not exist. False, with no file left at
     * [target], when the input is not a well-formed image of that format or cannot be written.
     */
    fun strip(input: InputStream, format: Format, target: File): Boolean {
        if (target.exists()) return false
        val clean = try {
            RandomAccessFile(target, "rw").use { file ->
                val reader = Reader(input)
                val writer = Writer(file)
                val ok = when (format) {
                    Format.GIF -> gif(reader, writer)
                    Format.PNG -> png(reader, writer)
                    Format.WEBP -> webp(reader, writer)
                }
                if (ok) file.fd.sync()
                ok
            }
        } catch (_: Exception) {
            false
        }
        if (!clean) target.delete()
        return clean
    }

    /** Sequential input: exact reads or nothing. */
    private class Reader(private val input: InputStream) {
        fun read(count: Int): ByteArray? {
            if (count < 0) return null
            val bytes = ByteArray(count)
            var done = 0
            while (done < count) {
                val read = input.read(bytes, done, count - done)
                if (read < 0) return null
                done += read
            }
            return bytes
        }

        /** Copies [count] bytes to [output], or skips them when it is null, in bounded pieces. */
        fun pass(count: Long, output: Writer?): Boolean {
            if (count < 0) return false
            var left = count
            while (left > 0) {
                val piece = minOf(left, PIECE.toLong()).toInt()
                val bytes = read(piece) ?: return false
                output?.write(bytes)
                left -= piece
            }
            return true
        }
    }

    /** Output that can patch a size field written earlier. */
    private class Writer(private val file: RandomAccessFile) {
        val count: Long get() = file.filePointer

        fun write(bytes: ByteArray) = file.write(bytes)

        fun patch(bytes: ByteArray, at: Long): Boolean {
            if (at < 0 || at + bytes.size > count) return false
            val end = count
            file.seek(at)
            file.write(bytes)
            file.seek(end)
            return true
        }
    }

    private fun png(input: Reader, output: Writer): Boolean {
        val signature = input.read(8) ?: return false
        if (!signature.contentEquals(PNG_SIGNATURE)) return false
        output.write(signature)
        while (true) {
            val header = input.read(8) ?: return false
            val length = big(header, 0)
            val type = header.copyOfRange(4, 8)
            if (length > 0x7FFF_FFFFL || !type.all { it in 0x41..0x5A || it in 0x61..0x7A }) return false
            val name = String(type, Charsets.ISO_8859_1)
            val keep = name in KEPT_PNG
            if (keep) output.write(header)
            // The payload and its CRC.
            if (!input.pass(length + 4, if (keep) output else null)) return false
            if (name == "IEND") return true
        }
    }

    private class Chunk(val name: String, val header: ByteArray, val size: Long, val pad: Long)

    private fun webp(input: Reader, output: Writer): Boolean {
        val head = input.read(12) ?: return false
        if (!head.startsWith("RIFF") || String(head, 8, 4, Charsets.ISO_8859_1) != "WEBP") return false
        val riff = little(head, 4)
        if (riff < 4) return false
        output.write(head)
        val left = longArrayOf(riff - 4)
        while (left[0] > 0) {
            val chunk = next(input, left) ?: return false
            when {
                chunk.name == "VP8X" -> {
                    if (chunk.size < 4 || chunk.size > 64) return false
                    val payload = input.read(chunk.size.toInt()) ?: return false
                    if (!input.pass(chunk.pad, null)) return false
                    // The ICC (0x20), EXIF (0x08) and XMP (0x04) flags announce chunks that are no longer there.
                    payload[0] = (payload[0].toInt() and 0x2C.inv()).toByte()
                    output.write(chunk.header)
                    output.write(payload)
                    if (chunk.size % 2 == 1L) output.write(byteArrayOf(0))
                }
                chunk.name == "ANMF" -> if (!frame(input, output, chunk)) return false
                chunk.name in KEPT_WEBP -> {
                    output.write(chunk.header)
                    if (!input.pass(chunk.size, output) || !input.pass(chunk.pad, null)) return false
                    if (chunk.size % 2 == 1L) output.write(byteArrayOf(0))
                }
                else -> if (!input.pass(chunk.size + chunk.pad, null)) return false
            }
        }
        val size = output.count - 8
        if (size <= 4 || size > 0xFFFF_FFFFL) return false
        return output.patch(littleBytes(size), 4)
    }

    /** One animation frame: its 16-byte header, then only the allowed nested chunks; its size is written again. */
    private fun frame(input: Reader, output: Writer, chunk: Chunk): Boolean {
        if (chunk.size < 16) return false
        val frameHeader = input.read(16) ?: return false
        val start = output.count
        output.write(chunk.header)
        output.write(frameHeader)
        val inner = longArrayOf(chunk.size - 16)
        while (inner[0] > 0) {
            val nested = next(input, inner) ?: return false
            if (nested.name in KEPT_FRAME) {
                output.write(nested.header)
                if (!input.pass(nested.size, output) || !input.pass(nested.pad, null)) return false
                if (nested.size % 2 == 1L) output.write(byteArrayOf(0))
            } else if (!input.pass(nested.size + nested.pad, null)) {
                return false
            }
        }
        if (!input.pass(chunk.pad, null)) return false
        return output.patch(littleBytes(output.count - start - 8), start + 4)
    }

    /** The next RIFF chunk inside [left] bytes; [left] loses the whole chunk with its padding (the last may omit it). */
    private fun next(input: Reader, left: LongArray): Chunk? {
        if (left[0] < 8) return null
        val header = input.read(8) ?: return null
        val size = little(header, 4)
        if (!(0 until 4).all { header[it] in 0x20..0x7E } || size > left[0] - 8) return null
        val pad = minOf(size and 1, left[0] - 8 - size)
        left[0] -= 8 + size + pad
        return Chunk(String(header, 0, 4, Charsets.ISO_8859_1), header, size, pad)
    }

    private fun gif(input: Reader, output: Writer): Boolean {
        val screen = input.read(13) ?: return false
        if (!(screen.startsWith("GIF87a") || screen.startsWith("GIF89a"))) return false
        output.write(screen)
        val flags = screen[10].toInt() and 0xFF
        if (flags and 0x80 != 0 && !input.pass(3L shl ((flags and 0x07) + 1), output)) return false
        while (true) {
            val introducer = input.read(1) ?: return false
            when (introducer[0].toInt() and 0xFF) {
                0x3B -> {
                    output.write(introducer)
                    return true
                }
                0x2C -> {
                    val descriptor = input.read(9) ?: return false
                    output.write(introducer)
                    output.write(descriptor)
                    val local = descriptor[8].toInt() and 0xFF
                    if (local and 0x80 != 0 && !input.pass(3L shl ((local and 0x07) + 1), output)) return false
                    // The LZW minimum code size, then the image data sub-blocks.
                    if (!input.pass(1, output) || !subBlocks(input, output)) return false
                }
                0x21 -> {
                    val label = input.read(1) ?: return false
                    val length = input.read(1) ?: return false
                    val first = input.read(length[0].toInt() and 0xFF) ?: return false
                    val keep = when (label[0].toInt() and 0xFF) {
                        // Graphic control (timing, transparency) and plain text drawn as pixels.
                        0xF9, 0x01 -> true
                        0xFF -> first.size == 11 && String(first, Charsets.ISO_8859_1) in KEPT_APPLICATIONS
                        else -> false
                    }
                    if (keep) {
                        output.write(introducer)
                        output.write(label)
                        output.write(length)
                        output.write(first)
                    }
                    // A first sub-block of length zero is already the terminator.
                    if (first.isNotEmpty() && !subBlocks(input, if (keep) output else null)) return false
                }
                else -> return false
            }
        }
    }

    /** Copies (or skips) a sub-block chain through its zero-length terminator. */
    private fun subBlocks(input: Reader, output: Writer?): Boolean {
        while (true) {
            val length = input.read(1) ?: return false
            output?.write(length)
            val size = length[0].toInt() and 0xFF
            if (size == 0) return true
            if (!input.pass(size.toLong(), output)) return false
        }
    }

    private fun ByteArray.startsWith(text: String): Boolean = size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }

    private fun little(bytes: ByteArray, at: Int): Long = (bytes[at].toLong() and 0xFF) or ((bytes[at + 1].toLong() and 0xFF) shl 8) or
        ((bytes[at + 2].toLong() and 0xFF) shl 16) or ((bytes[at + 3].toLong() and 0xFF) shl 24)

    private fun big(bytes: ByteArray, at: Int): Long =
        ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)

    private fun littleBytes(value: Long) = byteArrayOf(
        (value and 0xFF).toByte(),
        (value shr 8 and 0xFF).toByte(),
        (value shr 16 and 0xFF).toByte(),
        (value shr 24 and 0xFF).toByte()
    )
}
