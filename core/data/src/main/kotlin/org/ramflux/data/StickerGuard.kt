// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

/**
 * Wire naming and strict anti-spoofing presentation guard for curated static stickers
 * (STICKER-MEDIA-SPEC-01 sections 2 and 3). Pure Kotlin; safe across JVM and Android.
 */
object StickerGuard {
    /** Deterministic filename convention: `rf-sticker-<pack>-<id>.webp` (or `.png`). */
    val FILENAME_REGEX = Regex("^rf-sticker-[a-z0-9-]+-[a-z0-9-]+\\.(webp|png)$")

    /** Valid pack or sticker slug component. */
    val ID_REGEX = Regex("^[a-z0-9-]+$")

    val ALLOWED_MIMES = setOf("image/webp", "image/png")

    const val STICKER_MIME = "image/webp"
    const val STICKER_EDGE = 256
    const val THUMB_EDGE = 192
    const val THUMB_MAX_BYTES = 16_384
    const val MAX_SIZE_BYTES = 524_288L
    const val MAX_DIMENSION = 1024
    const val MIN_ASPECT = 0.5
    const val MAX_ASPECT = 2.0

    fun isValidId(value: String): Boolean = value.isNotEmpty() && ID_REGEX.matches(value)

    fun fileName(packId: String, stickerId: String): String {
        require(isValidId(packId) && isValidId(stickerId))
        return "rf-sticker-$packId-$stickerId.webp"
    }

    /**
     * Strict attachment check (STICKER-MEDIA-SPEC-01 section 3, conditions 3-6):
     * - filename matches `^rf-sticker-[a-z0-9-]+-[a-z0-9-]+\.(webp|png)$`
     * - mime is `image/webp` or `image/png`
     * - `width` and `height` are both present, `0.5 <= width / height <= 2.0`, `max <= 1024`
     * - `sizeBytes <= 524_288` (512 KiB)
     */
    fun isStickerAttachment(
        fileName: String,
        mimeType: String,
        width: Int?,
        height: Int?,
        sizeBytes: Long,
    ): Boolean {
        if (!FILENAME_REGEX.matches(fileName)) return false
        if (mimeType.lowercase() !in ALLOWED_MIMES) return false
        if (width == null || height == null || width <= 0 || height <= 0) return false
        if (maxOf(width, height) > MAX_DIMENSION) return false
        val ratio = width.toDouble() / height.toDouble()
        if (ratio < MIN_ASPECT || ratio > MAX_ASPECT) return false
        if (sizeBytes < 0L || sizeBytes > MAX_SIZE_BYTES) return false
        return true
    }

    /**
     * Strict message check (STICKER-MEDIA-SPEC-01 section 3, conditions 1-6):
     * empty/blank text, exactly 1 attachment, and the attachment passes [isStickerAttachment].
     */
    fun isStickerMessage(
        text: String?,
        attachmentCount: Int,
        fileName: String,
        mimeType: String,
        width: Int?,
        height: Int?,
        sizeBytes: Long,
    ): Boolean {
        if (!text.isNullOrBlank()) return false
        if (attachmentCount != 1) return false
        return isStickerAttachment(fileName, mimeType, width, height, sizeBytes)
    }

    fun isStickerAttachment(attachment: MediaAttachment): Boolean = isStickerAttachment(
        fileName = attachment.fileName,
        mimeType = attachment.declaredMime,
        width = attachment.width,
        height = attachment.height,
        sizeBytes = attachment.size,
    )
}
