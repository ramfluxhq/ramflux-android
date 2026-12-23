// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoContainerSnifferTest {
    private fun ftypBox(major: String, vararg compatible: String): ByteArray {
        val size = 16 + compatible.size * 4
        val out = ByteArray(size)
        out[0] = ((size shr 24) and 0xFF).toByte()
        out[1] = ((size shr 16) and 0xFF).toByte()
        out[2] = ((size shr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        "ftyp".toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        major.toByteArray(Charsets.ISO_8859_1).copyInto(out, 8)
        compatible.forEachIndexed { index, brand ->
            brand.toByteArray(Charsets.ISO_8859_1).copyInto(out, 16 + index * 4)
        }
        return out
    }

    @Test
    fun sniffsRecognizedVideoContainersFromExtensionlessFiles() {
        val dir = Files.createTempDirectory("sniffer-pos").toFile()
        try {
            val mp4 = File(dir, "abcdef012345-0").apply { writeBytes(ftypBox("isom", "iso2", "mp41")) }
            val mp42 = File(dir, "clip-mp42").apply { writeBytes(ftypBox("mp42", "isom")) }
            val mov = File(dir, "iphone-clip").apply { writeBytes(ftypBox("qt  ", "qt  ")) }
            val m4v = File(dir, "apple-m4v").apply { writeBytes(ftypBox("M4V ", "isom")) }
            val threeGp = File(dir, "legacy-3gp").apply { writeBytes(ftypBox("3gp4", "isom")) }
            val customMajor = File(dir, "camera-custom").apply { writeBytes(ftypBox("XAVC", "mp42", "isom")) }
            val webm = File(dir, "ebml-webm").apply {
                writeBytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x42, 0x82.toByte()) + "webm".toByteArray())
            }
            val mkv = File(dir, "ebml-mkv").apply {
                writeBytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x42, 0x82.toByte()) + "matroska".toByteArray())
            }

            assertEquals("video/mp4", VideoContainerSniffer.sniffFile(mp4))
            assertEquals("video/mp4", VideoContainerSniffer.sniffFile(mp42))
            assertEquals("video/quicktime", VideoContainerSniffer.sniffFile(mov))
            assertEquals("video/x-m4v", VideoContainerSniffer.sniffFile(m4v))
            assertEquals("video/3gpp", VideoContainerSniffer.sniffFile(threeGp))
            assertEquals("video/mp4", VideoContainerSniffer.sniffFile(customMajor))
            assertEquals("video/webm", VideoContainerSniffer.sniffFile(webm))
            assertEquals("video/x-matroska", VideoContainerSniffer.sniffFile(mkv))
            assertEquals(".mp4", VideoContainerSniffer.extensionForMime("video/mp4"))
            assertEquals(".mov", VideoContainerSniffer.extensionForMime("video/quicktime"))
            assertEquals(".webm", VideoContainerSniffer.extensionForMime("video/webm"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsCorruptEmptyNonVideoAndHeicFtypNegativeControls() {
        val dir = Files.createTempDirectory("sniffer-neg").toFile()
        try {
            val missing = File(dir, "does-not-exist")
            val empty = File(dir, "empty").apply { writeBytes(ByteArray(0)) }
            val text = File(dir, "corrupt.mp4").apply { writeBytes("this is not a video".toByteArray()) }
            val png = File(dir, "photo").apply {
                writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0))
            }
            val heic = File(dir, "photo.heic").apply { writeBytes(ftypBox("heic", "mif1")) }
            val avif = File(dir, "photo.avif").apply { writeBytes(ftypBox("avif", "mif1")) }
            val m4a = File(dir, "audio.m4a").apply { writeBytes(ftypBox("M4A ", "isom")) }
            val badBoxSize = byteArrayOf(0, 0, 0, 8, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D)

            assertNull(VideoContainerSniffer.sniffFile(missing))
            assertNull(VideoContainerSniffer.sniffFile(empty))
            assertNull(VideoContainerSniffer.sniffFile(text))
            assertNull(VideoContainerSniffer.sniffFile(png))
            assertNull(VideoContainerSniffer.sniffFile(heic))
            assertNull(VideoContainerSniffer.sniffFile(avif))
            assertNull(VideoContainerSniffer.sniffFile(m4a))
            assertNull(VideoContainerSniffer.sniffMime(badBoxSize))
            assertNull(VideoContainerSniffer.extensionForMime("application/octet-stream"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
