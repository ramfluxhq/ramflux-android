// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFileHandoverTest {
    private fun minimalMp4Bytes(): ByteArray = byteArrayOf(
        0x00, 0x00, 0x00, 0x14, 0x66, 0x74, 0x79, 0x70,
        0x69, 0x73, 0x6F, 0x6D, 0x00, 0x00, 0x02, 0x00,
        0x69, 0x73, 0x6F, 0x6D,
        0x00, 0x00, 0x00, 0x08, 0x6D, 0x6F, 0x6F, 0x76
    )

    @Test
    fun resolvesMimeFromExtensionAndContainerWhenGenericOrBlankAndAppendsMissingExtension() {
        val dir = Files.createTempDirectory("handover-mime").toFile()
        try {
            val pdfBytes = File(dir, "opaque-pdf").apply { writeBytes("%PDF-1.7\n".toByteArray()) }
            val mp4Bytes = File(dir, "opaque-mp4").apply { writeBytes(minimalMp4Bytes()) }
            val audioBytes = File(dir, "opaque-audio").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

            // Positive controls: octet-stream and blank MIME infer concrete MIME from extension or video container bytes.
            assertEquals("application/pdf", ChatFileHandover.resolveMime(pdfBytes.path, "application/octet-stream", "report.pdf"))
            assertEquals("video/mp4", ChatFileHandover.resolveMime(mp4Bytes.path, "", "clip.mp4"))
            assertEquals("video/mp4", ChatFileHandover.resolveMime(mp4Bytes.path, "application/octet-stream", "extensionless"))
            assertEquals("audio/mp4", ChatFileHandover.resolveMime(audioBytes.path, "application/octet-stream", "memo.m4a"))
            assertEquals("audio/mpeg", ChatFileHandover.resolveMime(audioBytes.path, "", "track.mp3"))

            // Missing extension is appended from resolved MIME for PDF, audio, video, and images.
            assertEquals("report.pdf", ChatFileHandover.handoverFileName("report", "application/pdf"))
            assertEquals("memo.m4a", ChatFileHandover.handoverFileName("memo", "audio/mp4"))
            assertEquals("clip.mp4", ChatFileHandover.handoverFileName("clip", "video/mp4"))
            assertEquals("notes.txt", ChatFileHandover.handoverFileName("notes", "text/plain"))
            // Existing safe extension is preserved without duplication.
            assertEquals("report.pdf", ChatFileHandover.handoverFileName("report.pdf", "application/pdf"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stageCopyPreservesEarlierOpenFilesAndPrunesBoundedLruRing() {
        val dir = Files.createTempDirectory("handover-ring").toFile()
        try {
            val handover = File(dir, "media-handover")
            val firstSource = File(dir, "first.pdf").apply { writeBytes("first-pdf-content".toByteArray()) }
            val secondSource = File(dir, "second.pdf").apply { writeBytes("second-pdf-content".toByteArray()) }

            // Positive control: opening a second file (even with the same handover filename) NEVER deletes or overwrites the first.
            val staged1 = ChatFileHandover.stageCopy(handover, firstSource, "report.pdf", maxFiles = 8)
            val staged2 = ChatFileHandover.stageCopy(handover, secondSource, "report.pdf", maxFiles = 8)
            assertNotNull(staged1)
            assertNotNull(staged2)
            assertNotEquals(staged1!!.absolutePath, staged2!!.absolutePath)
            assertTrue("first open file must remain intact after second open", staged1.isFile)
            assertTrue("second open file must exist", staged2.isFile)
            assertEquals("report.pdf", staged1.name)
            assertEquals("report.pdf", staged2.name)
            assertArrayEquals("first-pdf-content".toByteArray(), staged1.readBytes())
            assertArrayEquals("second-pdf-content".toByteArray(), staged2.readBytes())

            // Bounded ring cap: staging 10 total files with maxFiles = 8 keeps newest 8 and prunes oldest 2.
            val stagedAll = mutableListOf(staged1, staged2)
            for (i in 3..10) {
                val src = File(dir, "f$i.pdf").apply { writeBytes("file-$i".toByteArray()) }
                val out = ChatFileHandover.stageCopy(handover, src, "doc$i.pdf", maxFiles = 8)
                assertNotNull(out)
                stagedAll += out!!
            }
            assertEquals(8, handover.listFiles()?.size)
            assertFalse("oldest entry #1 must be pruned", stagedAll[0].exists())
            assertFalse("oldest entry #2 must be pruned", stagedAll[1].exists())
            for (index in 2 until 10) {
                assertTrue("recent entry #${index + 1} must stay retained", stagedAll[index].isFile)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun negativeControlsSanitizePathTraversalBlockedExtensionsAndMissingSources() {
        val dir = Files.createTempDirectory("handover-neg").toFile()
        try {
            val handover = File(dir, "media-handover")
            val src = File(dir, "src.bin").apply { writeBytes("payload".toByteArray()) }

            // Path traversal names never escape handover directory and strip dot-segments/separators.
            assertEquals("passwd.pdf", ChatFileHandover.handoverFileName("../../etc/passwd", "application/pdf"))
            assertEquals("secret.pdf", ChatFileHandover.handoverFileName("..\\..\\secret.pdf", "application/pdf"))
            assertEquals("attachment.pdf", ChatFileHandover.handoverFileName("..", "application/pdf"))
            assertEquals("attachment.pdf", ChatFileHandover.handoverFileName(".", "application/pdf"))
            assertEquals("attachment", ChatFileHandover.handoverFileName("../../../", "application/octet-stream"))

            val stagedTraversal = ChatFileHandover.stageCopy(handover, src, "../../outside.pdf")
            assertNotNull(stagedTraversal)
            assertTrue(stagedTraversal!!.canonicalPath.startsWith(handover.canonicalPath + File.separator))
            assertEquals("outside.pdf", stagedTraversal.name)

            // Unsafe / blocked executable extensions are neutralized and never resolve to APK install MIME.
            assertEquals("application/octet-stream", ChatFileHandover.resolveMime(src.path, "application/octet-stream", "update.apk"))
            assertEquals(
                "application/octet-stream",
                ChatFileHandover.resolveMime(src.path, "application/vnd.android.package-archive", "update.apk")
            )
            val sanitizedApk = ChatFileHandover.handoverFileName("update.apk", "application/octet-stream")
            assertFalse("blocked .apk extension must be neutralized: $sanitizedApk", sanitizedApk.endsWith(".apk"))
            val sanitizedSh = ChatFileHandover.handoverFileName("run.sh", "application/octet-stream")
            assertFalse("blocked .sh extension must be neutralized: $sanitizedSh", sanitizedSh.endsWith(".sh"))
            val sanitizedWeirdExt = ChatFileHandover.handoverFileName("doc.pdf;rm -rf", "application/pdf")
            assertTrue(
                "malformed extension should be neutralized and safe MIME ext appended: $sanitizedWeirdExt",
                sanitizedWeirdExt.endsWith(".pdf")
            )
            assertFalse(sanitizedWeirdExt.contains(';'))

            // Missing source file fails closed without staging anything.
            assertNull(ChatFileHandover.stageCopy(handover, File(dir, "missing.pdf"), "report.pdf"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
