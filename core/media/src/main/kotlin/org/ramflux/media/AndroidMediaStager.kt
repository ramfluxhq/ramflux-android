// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.Context
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.data.MediaRepository
import org.ramflux.data.MediaStager
import org.ramflux.data.StageRefusal
import org.ramflux.data.StageResult
import org.ramflux.data.StagedMedia

/** Copies picker results into the account outbox at once, because content URIs are not durable. */
class AndroidMediaStager(context: Context, private val media: MediaRepository) : MediaStager {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override suspend fun visual(account: String, uri: String, progress: (Float) -> Unit): StageResult {
        val outbox = media.outbox(account) ?: return StageResult.Refused(StageRefusal.UNREADABLE)
        val parsed = uri.toUri()
        val mime = withContext(Dispatchers.IO) { resolver.getType(parsed) }.orEmpty()
        val isVideo = mime.startsWith("video/") || (
            (mime.isBlank() || mime == "application/octet-stream") &&
                withContext(Dispatchers.IO) { MediaVideo.probe(app, parsed) != null }
            )
        val staged = when {
            isVideo -> return when (val outcome = MediaVideo.transcode(app, parsed, outbox, progress)) {
                is VideoOutcome.Staged -> StageResult.Staged(outcome.media)
                VideoOutcome.TooLong -> StageResult.Refused(StageRefusal.VIDEO_TOO_LONG)
                VideoOutcome.TooLarge -> StageResult.Refused(StageRefusal.VIDEO_TOO_LARGE)
                VideoOutcome.Failed -> StageResult.Refused(StageRefusal.UNREADABLE)
            }
            // Animations are cleaned of their metadata at any size; one that cannot be cleaned is refused, never sent as is.
            MediaNormalizer.animated(resolver, parsed) -> return MediaNormalizer.animatedCopy(resolver, parsed, outbox)
            else -> MediaNormalizer.image(resolver, parsed, outbox)
        }
        return staged?.let { StageResult.Staged(it) } ?: StageResult.Refused(StageRefusal.UNREADABLE)
    }

    override suspend fun image(account: String, uri: String): StagedMedia? {
        val outbox = media.outbox(account) ?: return null
        return MediaNormalizer.image(resolver, uri.toUri(), outbox)
    }

    override suspend fun file(account: String, uri: String): StagedMedia? {
        val outbox = media.outbox(account) ?: return null
        return MediaNormalizer.file(resolver, uri.toUri(), outbox)
    }

    /** The camera wrote EXIF (possibly with location); only the re-encoded pixels leave, the capture is removed. */
    override suspend fun camera(account: String, uri: String): StagedMedia? {
        val parsed = uri.toUri()
        return try {
            image(account, uri)
        } finally {
            withContext(Dispatchers.IO) { runCatching { resolver.delete(parsed, null, null) } }
        }
    }

    /** Copies a bundled static RGBA WebP sticker and its WebP thumbnail straight into the outbox. */
    override suspend fun sticker(account: String, packId: String, stickerId: String): StagedMedia? {
        val outbox = media.outbox(account) ?: return null
        return withContext(Dispatchers.IO) {
            val manifest = StickerCatalog.load(app)
            StickerStager.stage(outbox, packId, stickerId, manifest) { path -> app.assets.open(path) }
        }
    }

    override fun dropMemory() = MediaImages.clear()
}
