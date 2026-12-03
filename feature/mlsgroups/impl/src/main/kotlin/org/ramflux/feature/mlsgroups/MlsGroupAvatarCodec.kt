// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.feature.mlsgroups

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Encodes a picked group avatar image into a static square PNG matching Core `bd16a383d`'s `group.avatar.set` contract:
 * MIME `image/png`, static square `64..512 px`, `<= 40,960` bytes.
 */
object MlsGroupAvatarCodec {
    const val MIN_PX = 64
    const val MAX_PX = 512
    const val MAX_BYTES = 40_960
    const val MIME = "image/png"

    /** Center-crops and scales [inputBytes] down until the PNG fits within [MAX_BYTES] and 64..512 px. */
    fun encodeSquarePng(inputBytes: ByteArray): ByteArray? {
        val decoded = BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size) ?: return null
        try {
            val side = min(decoded.width, decoded.height)
            if (side < MIN_PX) return null
            val x = (decoded.width - side) / 2
            val y = (decoded.height - side) / 2
            val cropped = Bitmap.createBitmap(decoded, x, y, side, side)
            try {
                var target = min(side, MAX_PX)
                while (target >= MIN_PX) {
                    val scaled = if (target == cropped.width) cropped else cropped.scale(target, target)
                    try {
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                        val bytes = out.toByteArray()
                        if (bytes.size <= MAX_BYTES) return bytes
                    } finally {
                        if (scaled !== cropped) scaled.recycle()
                    }
                    target = (target * 3) / 4
                }
                return null
            } finally {
                if (cropped !== decoded) cropped.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}
