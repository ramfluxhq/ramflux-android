// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.ramflux.data.StickerGuard

/** Root manifest (`stickers/manifest.json`, schema version 1) for bundled offline sticker packs. */
@Immutable
@Serializable
data class StickerManifest(
    @SerialName("schema_version") val schemaVersion: Int = SCHEMA_VERSION,
    val packs: List<StickerPack> = emptyList()
) {
    fun find(packId: String, stickerId: String): Pair<StickerPack, StickerEntry>? {
        val pack = packs.firstOrNull { it.id == packId } ?: return null
        val sticker = pack.stickers.firstOrNull { it.id == stickerId } ?: return null
        return pack to sticker
    }

    companion object {
        const val SCHEMA_VERSION = 1
        val EMPTY = StickerManifest(SCHEMA_VERSION, emptyList())
    }
}

/** One curated open-source sticker pack in [StickerManifest]. */
@Immutable
@Serializable
data class StickerPack(
    val id: String,
    val license: String,
    @SerialName("source_repo") val sourceRepo: String,
    val names: Map<String, String> = emptyMap(),
    @SerialName("icon_id") val iconId: String,
    val stickers: List<StickerEntry> = emptyList()
) {
    val iconSticker: StickerEntry?
        get() = stickers.firstOrNull { it.id == iconId } ?: stickers.firstOrNull()

    fun localizedName(locale: Locale): String = StickerCatalog.resolveLocale(names, locale, id)
}

/** One static RGBA WebP sticker in [StickerPack]. */
@Immutable
@Serializable
data class StickerEntry(
    val id: String,
    val file: String,
    val thumb: String,
    val width: Int,
    val height: Int,
    val bytes: Int,
    @SerialName("thumb_bytes") val thumbBytes: Int,
    val sha256: String,
    val emoji: String = "",
    val labels: Map<String, String> = emptyMap()
) {
    fun localizedLabel(locale: Locale): String = StickerCatalog.resolveLocale(labels, locale, id)

    fun assetPath(): String = "${StickerCatalog.ASSET_ROOT}/$file"

    fun thumbAssetPath(): String = "${StickerCatalog.ASSET_ROOT}/$thumb"
}

/**
 * Loads and caches the bundled sticker catalog (`stickers/manifest.json`) and decodes bundled WebP
 * sticker previews off the main thread into [MediaImages]'s bounded memory cache.
 */
object StickerCatalog {
    const val ASSET_ROOT = "stickers"
    const val MANIFEST_ASSET = "$ASSET_ROOT/manifest.json"
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private const val MAX_ASSET_BYTES = 512 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cached: StickerManifest? = null

    fun load(context: Context): StickerManifest {
        cached?.let { return it }
        val loaded = try {
            context.applicationContext.assets.open(MANIFEST_ASSET).use { stream ->
                val bytes = readBounded(stream, MAX_MANIFEST_BYTES + 1)
                if (bytes.size > MAX_MANIFEST_BYTES) StickerManifest.EMPTY else parse(bytes.decodeToString())
            }
        } catch (_: IOException) {
            StickerManifest.EMPTY
        }
        if (loaded.packs.isNotEmpty()) cached = loaded
        return loaded
    }

    fun parse(raw: String): StickerManifest = try {
        val parsed = json.decodeFromString<StickerManifest>(raw)
        if (parsed.schemaVersion != StickerManifest.SCHEMA_VERSION) {
            StickerManifest.EMPTY
        } else {
            val sanitizedPacks = parsed.packs.mapNotNull { pack ->
                if (!StickerGuard.isValidId(pack.id)) return@mapNotNull null
                val validStickers = pack.stickers.filter { sticker ->
                    StickerGuard.isValidId(sticker.id) &&
                        isSafeRelativePath(sticker.file) &&
                        isSafeRelativePath(sticker.thumb) &&
                        sticker.width in 1..StickerGuard.MAX_DIMENSION &&
                        sticker.height in 1..StickerGuard.MAX_DIMENSION &&
                        sticker.bytes in 1..StickerGuard.MAX_SIZE_BYTES.toInt() &&
                        sticker.thumbBytes in 1..StickerGuard.THUMB_MAX_BYTES
                }
                if (validStickers.isEmpty()) null else pack.copy(stickers = validStickers)
            }
            StickerManifest(parsed.schemaVersion, sanitizedPacks)
        }
    } catch (_: SerializationException) {
        StickerManifest.EMPTY
    } catch (_: IllegalArgumentException) {
        StickerManifest.EMPTY
    }

    /** Decodes a bundled sticker asset off the main thread and caches it in [MediaImages]. */
    suspend fun decodeAsset(context: Context, assetPath: String, targetPx: Int): ImageBitmap? {
        if (!assetPath.startsWith("$ASSET_ROOT/") || assetPath.contains("..")) return null
        val bytes = withContext(Dispatchers.IO) {
            try {
                context.applicationContext.assets.open(assetPath).use { stream ->
                    val data = readBounded(stream, MAX_ASSET_BYTES + 1)
                    if (data.size in 1..MAX_ASSET_BYTES) data else null
                }
            } catch (_: IOException) {
                null
            }
        } ?: return null
        return MediaImages.bytes("asset:$assetPath", bytes, targetPx)
    }

    /** Resolves a localized label or pack name across all shipped beta locales with English fallback. */
    fun resolveLocale(map: Map<String, String>, locale: Locale, fallback: String): String {
        if (map.isEmpty()) return fallback
        val tag = locale.toLanguageTag()
        map[tag]?.takeIf { it.isNotBlank() }?.let { return it }
        if (locale.country.isNotEmpty()) {
            map["${locale.language}-${locale.country}"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (locale.language.equals("zh", ignoreCase = true)) {
            val traditional = locale.script.equals("Hant", ignoreCase = true) ||
                locale.country.uppercase(Locale.ROOT) in TRADITIONAL_CHINESE_REGIONS
            val key = if (traditional) "zh-TW" else "zh-CN"
            map[key]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        map[locale.language]?.takeIf { it.isNotBlank() }?.let { return it }
        map["en"]?.takeIf { it.isNotBlank() }?.let { return it }
        return fallback
    }

    internal fun isSafeRelativePath(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && !path.contains("..") && !path.contains("\\")

    internal fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private val TRADITIONAL_CHINESE_REGIONS = setOf("TW", "HK", "MO")
}

/** Decodes a bundled sticker asset off the main thread for Compose grids and pack strip icons. */
@Composable
fun rememberStickerAsset(assetPath: String?, targetPx: Int): ImageBitmap? {
    val context = LocalContext.current
    return produceState<ImageBitmap?>(null, assetPath, targetPx, context) {
        value = assetPath?.let { StickerCatalog.decodeAsset(context, it, targetPx) }
    }.value
}
