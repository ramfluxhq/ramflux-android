// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StickerGuardTest {
    @Test
    fun acceptsValidStaticWebpAndPngStickers() {
        assertEquals("rf-sticker-fluent3d-rofl.webp", StickerGuard.fileName("fluent3d", "rofl"))
        assertTrue(
            StickerGuard.isStickerMessage(
                text = "",
                attachmentCount = 1,
                fileName = "rf-sticker-fluent3d-rofl.webp",
                mimeType = "image/webp",
                width = 256,
                height = 256,
                sizeBytes = 7_242L,
            ),
        )
        assertTrue(
            StickerGuard.isStickerMessage(
                text = "   ",
                attachmentCount = 1,
                fileName = "rf-sticker-blobs-thumbs-up.png",
                mimeType = "image/png",
                width = 512,
                height = 256,
                sizeBytes = StickerGuard.MAX_SIZE_BYTES,
            ),
        )
        assertTrue(
            StickerGuard.isStickerMessage(
                text = null,
                attachmentCount = 1,
                fileName = "rf-sticker-blobs-happy.webp",
                mimeType = "image/webp",
                width = 512,
                height = 1024,
                sizeBytes = 10_000L,
            ),
        )
    }

    @Test
    fun rejectsTextWithStickerOrMultipleAttachments() {
        assertFalse(
            StickerGuard.isStickerMessage(
                text = "hello",
                attachmentCount = 1,
                fileName = "rf-sticker-fluent3d-rofl.webp",
                mimeType = "image/webp",
                width = 256,
                height = 256,
                sizeBytes = 7_242L,
            ),
        )
        assertFalse(
            StickerGuard.isStickerMessage(
                text = "",
                attachmentCount = 2,
                fileName = "rf-sticker-fluent3d-rofl.webp",
                mimeType = "image/webp",
                width = 256,
                height = 256,
                sizeBytes = 7_242L,
            ),
        )
        assertFalse(
            StickerGuard.isStickerMessage(
                text = "",
                attachmentCount = 0,
                fileName = "rf-sticker-fluent3d-rofl.webp",
                mimeType = "image/webp",
                width = 256,
                height = 256,
                sizeBytes = 7_242L,
            ),
        )
    }

    @Test
    fun rejectsInvalidFilenameMimeDimensionsAndOversizedPayloads() {
        // Invalid filenames
        assertFalse(StickerGuard.isStickerAttachment("IMG_20261214.webp", "image/webp", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-Fluent3D-rofl.webp", "image/webp", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-fluent3d-rofl.jpg", "image/webp", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-onlyone.webp", "image/webp", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("../rf-sticker-blobs-happy.webp", "image/webp", 256, 256, 4096L))

        // Invalid MIME types
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/jpeg", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/gif", 256, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "application/octet-stream", 256, 256, 4096L))

        // Missing or out-of-range dimensions and aspect ratios
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", null, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 256, null, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 0, 256, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 1025, 1024, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 600, 200, 4096L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 200, 600, 4096L))

        // Oversized (> 512 KiB) or negative size
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 256, 256, 524_289L))
        assertFalse(StickerGuard.isStickerAttachment("rf-sticker-blobs-happy.webp", "image/webp", 256, 256, -1L))
    }
}
