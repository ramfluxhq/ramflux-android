// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.min

/**
 * Shared square-crop + static PNG encoder (`64..512 px`, `<= 40,960` B) used by both
 * own profile avatars (`profile.avatar.set`) and MLS group avatars (`group.avatar.set`).
 */
object AvatarImageCodec {
    const val MIN_PX = 64
    const val MAX_PX = 512
    const val MAX_BYTES = 40_960
    const val MIME = "image/png"

    /** Center-crops and scales [inputBytes] down until the static PNG fits within [MAX_BYTES] and 64..512 px. */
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
                    val scaled = if (target == cropped.width) {
                        cropped
                    } else {
                        Bitmap.createScaledBitmap(cropped, target, target, true)
                    }
                    try {
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                        val bytes = out.toByteArray()
                        if (bytes.size <= MAX_BYTES) return bytes
                    } finally {
                        if (scaled !== cropped) scaled.recycle()
                    }
                    val next = (target * 3) / 4
                    target = if (target > MIN_PX && next < MIN_PX) MIN_PX else next
                }
                return null
            } finally {
                if (cropped !== decoded) cropped.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    /** Canonical standard base64 (`+`, `/`, `=` padding, no line wraps) required by `profile.avatar.set`. */
    fun encodeCanonicalBase64(pngBytes: ByteArray): String = Base64.getEncoder().encodeToString(pngBytes)

    /** Decodes canonical standard base64 PNG bytes; returns null on invalid input or oversized payload. */
    fun decodeCanonicalBase64(encoded: String): ByteArray? = runCatching {
        val bytes = Base64.getDecoder().decode(encoded)
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        if (Base64.getEncoder().encodeToString(bytes) != encoded) return null
        bytes
    }.getOrNull()
}
