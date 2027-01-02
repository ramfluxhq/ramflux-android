// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ramflux.designsystem.LocalRFTheme

enum class KitAvatarKind { Person, Agent, Channel }

/** Canonical avatar container shape: rounded square (squircle) for AI agents, circle for people and groups. */
fun avatarShapeFor(kind: KitAvatarKind, size: Float): Shape = if (kind == KitAvatarKind.Agent) shapeOf(agentRadius(size)) else CircleShape

/**
 * Bounded in-memory LRU cache for decoded, downsampled avatar bitmaps. Avatar cache file paths
 * include their revision (`subject_epoch_seq.png`), so cache keys need zero main-thread disk `stat()`.
 */
object AvatarBitmapCache {
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024
    private const val MIN_TARGET_PX = 64

    private val budget = minOf(
        MAX_CACHE_BYTES,
        (Runtime.getRuntime().maxMemory() / 16L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1024 * 1024)
    )

    private val cache = object : LruCache<String, Bitmap>(budget) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    internal fun keyOf(path: String, targetPx: Int, cacheKey: String? = null): String {
        val cleanKey = cacheKey?.takeIf { it.isNotBlank() }
        return if (cleanKey == null) path + ":" + targetPx else path + ":" + cleanKey + ":" + targetPx
    }

    /** Pure in-memory lookup; performs zero disk I/O and is safe on the composition/main thread. */
    fun peek(path: String, targetPx: Int, cacheKey: String? = null): ImageBitmap? {
        val bucket = bucketPx(targetPx)
        return cache.get(keyOf(path, bucket, cacheKey))?.asImageBitmap()
    }

    /** Decodes and downsamples [path] to at most [targetPx] on [Dispatchers.IO], storing it in the bounded LRU cache. */
    suspend fun load(path: String, targetPx: Int, cacheKey: String? = null): ImageBitmap? {
        val bucket = bucketPx(targetPx)
        val key = keyOf(path, bucket, cacheKey)
        cache.get(key)?.let { return it.asImageBitmap() }
        val decoded = withContext(Dispatchers.IO) { decodeSampled(path, bucket) } ?: return null
        cache.put(key, decoded)
        return decoded.asImageBitmap()
    }

    /** Drops every cached avatar bitmap on memory trim or account lock. */
    fun clear() {
        cache.evictAll()
    }

    internal fun bucketPx(targetPx: Int): Int {
        val wanted = targetPx.coerceAtLeast(MIN_TARGET_PX)
        var bucket = MIN_TARGET_PX
        while (bucket < wanted && bucket < 512) {
            bucket = bucket shl 1
        }
        return bucket
    }

    internal fun computeSampleSize(srcWidth: Int, srcHeight: Int, targetPx: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetPx <= 0) return 1
        var sample = 1
        var halfW = srcWidth / 2
        var halfH = srcHeight / 2
        while (halfW >= targetPx && halfH >= targetPx) {
            sample = sample shl 1
            halfW /= 2
            halfH /= 2
        }
        return sample
    }

    private fun decodeSampled(path: String, targetPx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(path, options)
    }.getOrNull()
}

@Composable
private fun rememberAvatarBitmap(imagePath: String?, sizeDp: Float, cacheKey: String? = null): ImageBitmap? {
    val targetPx = with(LocalDensity.current) { dp(sizeDp).roundToPx().coerceAtLeast(1) }
    val normalized = imagePath?.takeIf { it.isNotBlank() }
    val normalizedKey = cacheKey?.takeIf { it.isNotBlank() }
    val cached = remember(normalized, normalizedKey, targetPx) {
        normalized?.let { AvatarBitmapCache.peek(it, targetPx, normalizedKey) }
    }
    val loaded by produceState<ImageBitmap?>(cached, normalized, normalizedKey, targetPx) {
        value = when {
            normalized == null -> null
            cached != null -> cached
            else -> AvatarBitmapCache.load(normalized, targetPx, normalizedKey)
        }
    }
    return loaded
}

@Composable
fun KitAvatar(
    label: String,
    size: Float,
    kind: KitAvatarKind,
    modifier: Modifier = Modifier,
    icon: String = "orbit",
    ring: Boolean = false,
    tag: String? = null,
    imagePath: String? = null,
    imageCacheKey: String? = null
) {
    val theme = LocalRFTheme.current
    val shape = avatarShapeFor(kind, size)
    val fill = when (kind) {
        KitAvatarKind.Person -> theme.avatar_person
        KitAvatarKind.Agent -> theme.agent_av
        KitAvatarKind.Channel -> theme.surface
    }
    val loaded = rememberAvatarBitmap(imagePath, size, imageCacheKey)
    Box(
        modifier
            .size(dp(size))
            .kitBackdrop()
            .clip(shape)
            .background(fill)
            .then(if (ring) Modifier.border(dp(RfMetrics.emphasis), theme.text, shape) else Modifier)
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            when (kind) {
                // The initial is part of a fixed avatar image, so it does not follow the font scale.
                KitAvatarKind.Person -> FixedText {
                    KitText(label, style = kitStyle(personInitial(size), FontWeight.SemiBold, theme.text, RfMetrics.lineTitle))
                }
                KitAvatarKind.Agent -> KitIcon(icon, agentGlyph(size), theme.on_agent_av)
                KitAvatarKind.Channel -> KitIcon("hash", agentGlyph(size), theme.secondary)
            }
        }
    }
}

/**
 * A local account's avatar. Its tone is derived from [accountId], so an account looks the same whether its name is known or
 * not (core leaves the name out of an app-locked account's row) and two unnamed accounts are told apart at a glance. The
 * tones are existing theme tokens, not new colours. With a known [name] it shows the initial; without one it shows the
 * person glyph, the one fallback used on every screen (never a letter taken from the placeholder word "Account").
 */
@Composable
fun KitAccountAvatar(
    name: String?,
    accountId: String?,
    size: Float,
    modifier: Modifier = Modifier,
    tag: String? = null,
    imagePath: String? = null
) {
    val theme = LocalRFTheme.current
    val tones = listOf(theme.avatar_person, theme.line_strong, theme.control, theme.secondary)
    val fill = accountId?.let { tones[Math.floorMod(it.hashCode(), tones.size)] } ?: theme.avatar_person
    // The ink is whichever of the text and page tones reads better on the fill, in light and dark themes.
    val ink = if (contrast(fill, theme.text) >= contrast(fill, theme.bg)) theme.text else theme.bg
    val initial = name?.trim()?.takeIf { it.isNotEmpty() }?.let { String(Character.toChars(it.codePointAt(0))) }
    val loaded = rememberAvatarBitmap(imagePath, size)
    Box(
        modifier
            .size(dp(size))
            .kitBackdrop()
            .clip(CircleShape)
            .background(fill)
            .kitTag(tag),
        contentAlignment = Alignment.Center
    ) {
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else if (initial != null) {
            // The initial is part of a fixed avatar image, so it does not follow the font scale: it is a fixed share of the
            // disc at every size and every font scale.
            FixedText {
                KitText(initial, style = kitStyle(size * ACCOUNT_GLYPH, FontWeight.SemiBold, ink, RfMetrics.lineTitle))
            }
        } else {
            KitIcon("user-round", size * ACCOUNT_GLYPH, ink)
        }
    }
}

/** The initial's and the person glyph's share of an account avatar's disc. */
private const val ACCOUNT_GLYPH = 0.42f

/**
 * Draws [content] at font scale 1, so a text size in sp is the same number of dp at every font scale. Dividing the size by
 * the font scale is wrong where Android scales large text less than small text (non-linear font scaling from API 34).
 */
@Composable
private fun FixedText(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, 1f), content = content)
}

private fun contrast(a: Color, b: Color): Float {
    val la = a.luminance()
    val lb = b.luminance()
    return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
}
