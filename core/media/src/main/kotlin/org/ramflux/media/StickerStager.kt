// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.File
import java.io.InputStream
import java.util.UUID
import org.ramflux.data.MediaThumbnail
import org.ramflux.data.StagedMedia
import org.ramflux.data.StickerGuard

/**
 * Direct send staging path for curated static WebP stickers (STICKER-MEDIA-SPEC-01 section 2).
 * Copies the pre-encoded RGBA WebP payload and pre-baked transparent WebP thumbnail straight into
 * the outbox without touching [MediaNormalizer] or re-encoding to JPEG.
 */
object StickerStager {
    fun stage(
        outbox: File,
        packId: String,
        stickerId: String,
        manifest: StickerManifest,
        openAsset: (String) -> InputStream
    ): StagedMedia? {
        val (pack, entry) = manifest.find(packId, stickerId) ?: return null
        outbox.mkdirs()
        val target = File(outbox, "stage-sticker-${UUID.randomUUID()}.webp")
        return try {
            val copied = openAsset(entry.assetPath()).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            if (copied <= 0L || copied > StickerGuard.MAX_SIZE_BYTES) {
                target.delete()
                return null
            }
            val thumbBytes = openAsset(entry.thumbAssetPath()).use { input ->
                StickerCatalog.readBounded(input, StickerGuard.THUMB_MAX_BYTES + 1)
            }
            if (thumbBytes.isEmpty() || thumbBytes.size > StickerGuard.THUMB_MAX_BYTES) {
                target.delete()
                return null
            }
            val thumbnail = MediaThumbnail(
                mime = StickerGuard.STICKER_MIME,
                width = StickerGuard.THUMB_EDGE,
                height = StickerGuard.THUMB_EDGE,
                bytes = thumbBytes
            )
            StagedMedia(
                file = target,
                fileName = StickerGuard.fileName(pack.id, entry.id),
                mime = StickerGuard.STICKER_MIME,
                width = entry.width,
                height = entry.height,
                animated = false,
                thumbnail = thumbnail
            )
        } catch (_: Exception) {
            target.delete()
            null
        }
    }
}
