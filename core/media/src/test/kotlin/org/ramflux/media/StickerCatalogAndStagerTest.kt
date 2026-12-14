// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.media

import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ramflux.data.StickerGuard

class StickerCatalogAndStagerTest {
    private val assetsRoot = File("src/main/assets")
    private val stickersRoot = File(assetsRoot, StickerCatalog.ASSET_ROOT)
    private val requiredLocales = listOf("en", "zh-CN", "zh-TW", "ja", "ko", "es")

    @Test
    fun manifestBundles48StickersAcross2PacksAndAll6LocalesWithValidWebpAssets() {
        val manifestFile = File(stickersRoot, "manifest.json")
        assertTrue("Expected bundled manifest at ${manifestFile.path}", manifestFile.isFile)
        val manifest = StickerCatalog.parse(manifestFile.readText())
        assertEquals(StickerManifest.SCHEMA_VERSION, manifest.schemaVersion)
        assertEquals(2, manifest.packs.size)
        assertEquals(listOf("fluent3d", "blobs"), manifest.packs.map { it.id })

        val totalStickers = manifest.packs.sumOf { it.stickers.size }
        assertEquals(48, totalStickers)

        for (pack in manifest.packs) {
            assertEquals(24, pack.stickers.size)
            assertNotNull("Pack ${pack.id} must have a valid icon sticker", pack.iconSticker)
            for (locale in requiredLocales) {
                assertTrue(
                    "Pack ${pack.id} missing locale $locale",
                    !pack.names[locale].isNullOrBlank()
                )
            }
            for (entry in pack.stickers) {
                val wireName = StickerGuard.fileName(pack.id, entry.id)
                assertTrue("Invalid wire name $wireName", StickerGuard.FILENAME_REGEX.matches(wireName))
                assertEquals(256, entry.width)
                assertEquals(256, entry.height)
                for (locale in requiredLocales) {
                    assertTrue(
                        "Sticker ${pack.id}/${entry.id} missing locale $locale",
                        !entry.labels[locale].isNullOrBlank()
                    )
                }

                val fullFile = File(assetsRoot, entry.assetPath())
                assertTrue("Missing bundled sticker ${fullFile.path}", fullFile.isFile)
                val fullBytes = fullFile.readBytes()
                assertEquals(entry.bytes, fullBytes.size)
                assertTrue("Full sticker must be WebP RIFF", isWebp(fullBytes))
                assertTrue(fullBytes.size <= StickerGuard.MAX_SIZE_BYTES)

                val thumbFile = File(assetsRoot, entry.thumbAssetPath())
                assertTrue("Missing bundled thumb ${thumbFile.path}", thumbFile.isFile)
                val thumbBytes = thumbFile.readBytes()
                assertEquals(entry.thumbBytes, thumbBytes.size)
                assertTrue("Thumb sticker must be WebP RIFF", isWebp(thumbBytes))
                assertTrue("Thumb exceeds 16 KiB cap: ${thumbBytes.size}", thumbBytes.size <= StickerGuard.THUMB_MAX_BYTES)
            }
        }
    }

    @Test
    fun localeResolutionHandlesScriptAndRegionVariants() {
        val manifest = StickerCatalog.parse(File(stickersRoot, "manifest.json").readText())
        val fluent = manifest.packs.first { it.id == "fluent3d" }
        assertEquals("Fluent 3D", fluent.localizedName(Locale.US))
        assertEquals("立体表情", fluent.localizedName(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals("立體表情", fluent.localizedName(Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals("立體表情", fluent.localizedName(Locale.forLanguageTag("zh-HK")))
        val rofl = fluent.stickers.first { it.id == "rofl" }
        assertEquals("大爆笑", rofl.localizedLabel(Locale.JAPAN))
        assertEquals("데굴데굴 웃음", rofl.localizedLabel(Locale.KOREA))
        assertEquals("Muerto de risa", rofl.localizedLabel(Locale.forLanguageTag("es-ES")))
        assertEquals("ROFL", rofl.localizedLabel(Locale.GERMAN))
    }

    @Test
    fun directStickerStagingPreservesWebpPayloadFilenameAndWebpThumbnailWithoutJpegReencoding() {
        val manifest = StickerCatalog.parse(File(stickersRoot, "manifest.json").readText())
        val outbox = Files.createTempDirectory("sticker-stage-test").toFile()
        try {
            val staged = StickerStager.stage(outbox, "fluent3d", "rofl", manifest) { relPath ->
                File(assetsRoot, relPath).inputStream()
            }
            assertNotNull(staged)
            val media = staged!!
            assertEquals("rf-sticker-fluent3d-rofl.webp", media.fileName)
            assertEquals("image/webp", media.mime)
            assertEquals(256, media.width)
            assertEquals(256, media.height)
            assertEquals(false, media.animated)

            val expectedPayload = File(stickersRoot, "packs/fluent3d/rofl.webp").readBytes()
            val expectedThumb = File(stickersRoot, "packs/fluent3d/rofl.thumb.webp").readBytes()
            assertArrayEquals(expectedPayload, media.file.readBytes())
            assertTrue(isWebp(media.file.readBytes()))

            val thumb = media.thumbnail
            assertNotNull(thumb)
            assertEquals("image/webp", thumb!!.mime)
            assertEquals(192, thumb.width)
            assertEquals(192, thumb.height)
            assertTrue(thumb.bytes.size <= StickerGuard.THUMB_MAX_BYTES)
            assertArrayEquals(expectedThumb, thumb.bytes)
            assertTrue(isWebp(thumb.bytes))

            assertTrue(
                StickerGuard.isStickerMessage(
                    text = "",
                    attachmentCount = 1,
                    fileName = media.fileName,
                    mimeType = media.mime,
                    width = media.width,
                    height = media.height,
                    sizeBytes = media.size
                )
            )
        } finally {
            outbox.deleteRecursively()
        }
    }

    @Test
    fun recentsDeduplicatesMovesToFrontAndCapsAt16() {
        var list = emptyList<StickerRef>()
        for (i in 1..20) {
            list = StickerRecents.push(list, "fluent3d", "item-$i")
        }
        assertEquals(StickerRecents.MAX_RECENTS, list.size)
        assertEquals(StickerRef("fluent3d", "item-20"), list.first())
        assertFalse(list.contains(StickerRef("fluent3d", "item-1")))

        // Re-sending an existing entry moves it to front without duplicating.
        list = StickerRecents.push(list, "fluent3d", "item-10")
        assertEquals(StickerRecents.MAX_RECENTS, list.size)
        assertEquals(StickerRef("fluent3d", "item-10"), list.first())
        assertEquals(1, list.count { it == StickerRef("fluent3d", "item-10") })

        val roundTrip = StickerRecents.parse(StickerRecents.encode(list))
        assertEquals(list, roundTrip)
    }

    private fun isWebp(bytes: ByteArray): Boolean = bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
}
