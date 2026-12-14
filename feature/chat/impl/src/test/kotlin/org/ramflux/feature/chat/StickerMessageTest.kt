// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.designsystem.UiText

class StickerMessageTest {
    private fun stickerAttachment(
        fileName: String = "rf-sticker-fluent3d-rofl.webp",
        mime: String = "image/webp",
        size: Long = 7_242L,
        width: Int? = 256,
        height: Int? = 256,
        animatedFlag: Boolean? = false
    ) = AttachmentItem(
        messageId = "m1",
        index = 0,
        kind = AttachmentKind.IMAGE,
        fileName = fileName,
        size = size,
        aspect = 1f,
        status = AttachmentStatus.READY,
        localPath = "/private/m1-0.webp",
        mime = mime,
        width = width,
        height = height,
        animatedFlag = animatedFlag
    )

    @Test
    fun acceptsValidChromelessStickerMessage() {
        val row = MessageItem(
            id = "m1",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment())
        )
        assertTrue(isStickerMessage(row))
    }

    @Test
    fun rejectsSpoofedOrNonStickerMessages() {
        val withText = MessageItem(
            id = "m2",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data("look at this"),
            attachments = persistentListOf(stickerAttachment())
        )
        assertFalse(isStickerMessage(withText))

        val twoAttachments = MessageItem(
            id = "m3",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment(), stickerAttachment(fileName = "rf-sticker-blobs-happy.webp"))
        )
        assertFalse(isStickerMessage(twoAttachments))

        val oversized = MessageItem(
            id = "m4",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment(size = 600_000L))
        )
        assertFalse(isStickerMessage(oversized))

        val wrongMime = MessageItem(
            id = "m5",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment(mime = "image/jpeg"))
        )
        assertFalse(isStickerMessage(wrongMime))

        val badFilename = MessageItem(
            id = "m6",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment(fileName = "photo.webp"))
        )
        assertFalse(isStickerMessage(badFilename))

        val missingDimensions = MessageItem(
            id = "m7",
            sender = "Peer",
            own = false,
            deleted = false,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment(width = null, height = null))
        )
        assertFalse(isStickerMessage(missingDimensions))

        val deletedRow = MessageItem(
            id = "m8",
            sender = "Peer",
            own = false,
            deleted = true,
            content = UiText.Data(""),
            attachments = persistentListOf(stickerAttachment())
        )
        assertFalse(isStickerMessage(deletedRow))
    }
}
