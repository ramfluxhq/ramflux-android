// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSanitizerTest {
    private val folder = Files.createTempDirectory("sanitize").toFile()

    @After fun clean() {
        folder.deleteRecursively()
    }

    private fun strip(bytes: ByteArray, format: MediaSanitizer.Format = MediaSanitizer.format(bytes)!!): ByteArray? {
        val target = File(folder, "out-" + System.nanoTime())
        val ok = MediaSanitizer.strip(ByteArrayInputStream(bytes), format, target)
        if (!ok) {
            assertFalse("a failed clean leaves no file", target.exists())
            return null
        }
        return target.readBytes()
    }

    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun gif(extensions: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write("GIF89a".toByteArray())
        // 1x1 screen with a two-entry global colour table.
        write(bytes(1, 0, 1, 0, 0x80, 0, 0))
        write(bytes(0, 0, 0, 0xFF, 0xFF, 0xFF))
        write(extensions)
        // Graphic control, then one image with its data sub-blocks.
        write(bytes(0x21, 0xF9, 4, 0, 10, 0, 0, 0))
        write(bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0))
        write(bytes(2, 2, 0x44, 0x01, 0))
        write(0x3B)
    }.toByteArray()

    private fun application(name: String, payload: String): ByteArray = ByteArrayOutputStream().apply {
        write(bytes(0x21, 0xFF, 11))
        write(name.toByteArray())
        write(payload.length)
        write(payload.toByteArray())
        write(0)
    }.toByteArray()

    private fun comment(text: String) = bytes(0x21, 0xFE, text.length) + text.toByteArray() + bytes(0)

    @Test fun gifKeepsFramesAndLoopingButDropsCommentsXmpAndOtherApplications() {
        val loop = application("NETSCAPE2.0", "\u0001\u0000\u0000")
        val xmp = application("XMP DataXMP", "<x:gps lat='1'/>")
        val metadata = comment("taken at home") + xmp + application("ICCRGBG1012", "profile text")
        val source = gif(loop + metadata)
        val clean = strip(source)!!
        assertFalse(clean.has("taken at home"))
        assertFalse(clean.has("gps"))
        assertFalse(clean.has("XMP DataXMP"))
        assertFalse(clean.has("ICCRGBG1012"))
        assertTrue(clean.has("NETSCAPE2.0"))
        assertArrayEquals(gif(loop), clean)
    }

    private fun chunk(name: String, payload: ByteArray): ByteArray {
        val size = payload.size
        val pad = if (size % 2 == 1) bytes(0) else ByteArray(0)
        return name.toByteArray() + bytes(size and 0xFF, size shr 8 and 0xFF, size shr 16 and 0xFF, size shr 24 and 0xFF) + payload + pad
    }

    private fun riff(body: ByteArray): ByteArray {
        val size = body.size + 4
        val length = bytes(size and 0xFF, size shr 8 and 0xFF, size shr 16 and 0xFF, size shr 24 and 0xFF)
        return "RIFF".toByteArray() + length + "WEBP".toByteArray() + body
    }

    @Test fun animatedWebpDropsExifXmpIccAndUnknownChunksAndClearsTheirFlags() {
        val frame = chunk("ANMF", ByteArray(16) { 1 } + chunk("VP8L", ByteArray(5) { 7 }) + chunk("JUNK", "nested note".toByteArray()))
        val source = riff(
            chunk("VP8X", bytes(0x2C or 0x02 or 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0)) +
                chunk("ICCP", "icc profile".toByteArray()) +
                chunk("ANIM", ByteArray(6)) +
                frame +
                chunk("EXIF", "GPS 41.7N".toByteArray()) +
                chunk("XMP ", "<xmp location/>".toByteArray())
        )
        val clean = strip(source)!!
        assertFalse(clean.has("GPS"))
        assertFalse(clean.has("xmp"))
        assertFalse(clean.has("icc profile"))
        assertFalse(clean.has("nested note"))
        val expected = riff(
            chunk("VP8X", bytes(0x02 or 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0)) + chunk("ANIM", ByteArray(6)) +
                chunk("ANMF", ByteArray(16) { 1 } + chunk("VP8L", ByteArray(5) { 7 }))
        )
        assertArrayEquals(expected, clean)
    }

    private fun png(vararg chunks: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        write(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        for ((name, payload) in chunks) {
            val size = payload.size
            write(bytes(size shr 24 and 0xFF, size shr 16 and 0xFF, size shr 8 and 0xFF, size and 0xFF))
            write(name.toByteArray())
            write(payload)
            write(bytes(1, 2, 3, 4))
        }
    }.toByteArray()

    @Test fun apngKeepsAnimationChunksAndDropsTextExifAndProfiles() {
        val kept =
            arrayOf(
                "IHDR" to ByteArray(13),
                "acTL" to ByteArray(8),
                "fcTL" to ByteArray(26),
                "IDAT" to ByteArray(9) { 5 },
                "IEND" to ByteArray(0)
            )
        val source = png(
            kept[0], "iCCP" to "profile".toByteArray(), "tEXt" to "Comment\u0000home".toByteArray(), kept[1], kept[2],
            "eXIf" to "GPS".toByteArray(), kept[3], "zzZz" to "private".toByteArray(), kept[4]
        )
        val clean = strip(source)!!
        assertArrayEquals(png(*kept), clean)
    }

    @Test fun largeImagesAreCleanedFileToFile() {
        val payload = ByteArray(3 * 1024 * 1024 + 1) { (it % 251).toByte() }
        val source = riff(chunk("VP8X", ByteArray(10)) + chunk("EXIF", "GPS".toByteArray()) + chunk("VP8L", payload))
        val clean = strip(source)!!
        assertEquals(source.size - chunk("EXIF", "GPS".toByteArray()).size, clean.size)
        assertFalse(clean.has("GPS"))
    }

    @Test fun hostileAndTruncatedInputsFailClosed() {
        val good = gif(ByteArray(0))
        // Truncated anywhere: no trailer, inside a sub-block, inside the colour table.
        assertNull(strip(good.copyOf(good.size - 1)))
        assertNull(strip(good.copyOf(good.size - 4)))
        assertNull(strip(good.copyOf(16)))
        // A comment whose sub-block claims more bytes than there are.
        assertNull(strip(gif(bytes(0x21, 0xFE, 200, 1, 2, 3))))
        // An unknown block introducer.
        assertNull(strip(gif(bytes(0x99))))
        // WebP: a chunk larger than the RIFF body, a RIFF size beyond the file, a frame shorter than its header.
        assertNull(
            strip(
                riff(chunk("VP8X", ByteArray(10))).also {
                    it[16] = 0x7F
                    it[17] = 0x7F
                }
            )
        )
        val oversized = riff(chunk("VP8L", ByteArray(4))).also {
            it[4] = 0xFF.toByte()
            it[5] = 0xFF.toByte()
            it[6] = 0xFF.toByte()
        }
        assertNull(strip(oversized))
        assertNull(strip(riff(chunk("ANMF", ByteArray(8)))))
        assertNull(strip(riff(chunk("VP8X", ByteArray(2)))))
        assertNull(strip(riff(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0, 0, 0, 0))))
        // PNG: a length field beyond 2^31, a chunk type with a non-letter, no IEND.
        assertNull(strip(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0xFF, 0xFF, 0xFF, 0xFF) + "IDAT".toByteArray()))
        assertNull(strip(png("ID1T" to ByteArray(1), "IEND" to ByteArray(0))))
        assertNull(strip(png("IHDR" to ByteArray(13))))
        // Not an image of the claimed format.
        assertNull(strip("hello world, not an image".toByteArray(), MediaSanitizer.Format.GIF))
        assertNull(MediaSanitizer.format("plain".toByteArray()))
        // An existing target is never overwritten.
        val existing = File(folder, "taken").apply { writeText("x") }
        assertFalse(MediaSanitizer.strip(ByteArrayInputStream(good), MediaSanitizer.Format.GIF, existing))
        assertEquals("x", existing.readText())
    }
}
