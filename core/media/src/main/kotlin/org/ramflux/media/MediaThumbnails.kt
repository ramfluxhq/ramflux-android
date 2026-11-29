// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import org.ramflux.data.MediaThumbnail

/**
 * The inline thumbnail carried in `attachment.prepare.finish` (common rule 4.4): made on this device from the
 * sender's own pixels only, JPEG, long edge at most [EDGE] px and at most [MAX_BYTES] bytes. The SDK checks that the
 * declared size matches the JPEG header, so the size is the encoded bitmap's.
 */
object MediaThumbnails {
    const val EDGE = 320
    const val MAX_BYTES = 16_384
    private val QUALITIES = intArrayOf(70, 55, 40, 30)

    /** A thumbnail of [source], or null when no encoding fits the byte cap. [source] is not recycled. */
    fun of(source: Bitmap): MediaThumbnail? {
        if (source.width <= 0 || source.height <= 0) return null
        var edge = EDGE
        while (edge >= MIN_EDGE) {
            val scale = (edge.toFloat() / max(source.width, source.height)).coerceAtMost(1f)
            val width = max(1, (source.width * scale).roundToInt())
            val height = max(1, (source.height * scale).roundToInt())
            // Drawn over white: JPEG has no alpha, and transparent pixels would otherwise turn black.
            val flat = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                Canvas(flat).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(source, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                }
                for (quality in QUALITIES) {
                    val out = ByteArrayOutputStream()
                    if (!flat.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                    val bytes = out.toByteArray()
                    if (bytes.size <= MAX_BYTES) return MediaThumbnail("image/jpeg", width, height, bytes)
                }
            } finally {
                flat.recycle()
            }
            edge = edge * 3 / 4
        }
        return null
    }

    private const val MIN_EDGE = 64
}
