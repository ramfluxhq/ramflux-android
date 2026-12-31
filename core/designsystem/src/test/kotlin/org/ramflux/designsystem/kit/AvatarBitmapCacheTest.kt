// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.designsystem.kit

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AvatarBitmapCacheTest {
    @After fun clearCache() {
        AvatarBitmapCache.clear()
    }

    @Test fun sampleSizeDownsamplesLargeImagesToTargetBucket() {
        assertEquals(1, AvatarBitmapCache.computeSampleSize(64, 64, 64))
        assertEquals(2, AvatarBitmapCache.computeSampleSize(256, 256, 128))
        assertEquals(4, AvatarBitmapCache.computeSampleSize(512, 512, 128))
        assertEquals(64, AvatarBitmapCache.bucketPx(32))
        assertEquals(128, AvatarBitmapCache.bucketPx(96))
    }

    @Test fun peekNeverTouchesDiskAndLoadPopulatesBoundedLruCache() = runTest(timeout = 5.seconds) {
        val dir = Files.createTempDirectory("rf-kit-avatar-test").toFile()
        val file = File(dir, "avatar_1_1.png")
        try {
            val source = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            FileOutputStream(file).use { out -> source.compress(Bitmap.CompressFormat.PNG, 100, out) }
            source.recycle()

            // Before load, pure memory peek returns null without touching disk.
            assertNull(AvatarBitmapCache.peek(file.absolutePath, 64))

            // Load decodes off main thread and populates LRU cache.
            val loaded = AvatarBitmapCache.load(file.absolutePath, 64)
            assertNotNull(loaded)
            assertTrue(loaded!!.width > 0)

            // Subsequent peek hits memory directly even after the backing file is removed.
            assertTrue(file.delete())
            assertNotNull(AvatarBitmapCache.peek(file.absolutePath, 64))

            // Memory trim evicts all cached bitmaps.
            AvatarBitmapCache.clear()
            assertNull(AvatarBitmapCache.peek(file.absolutePath, 64))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun distinctCacheKeyBustsIdenticalFilePathImmediatelyWhileSameCacheKeyKeepsPriorBitmap() = runTest(timeout = 5.seconds) {
        val dir = Files.createTempDirectory("rf-kit-avatar-bust").toFile()
        val samePathFile = File(dir, "group_avatar_fixed.png")
        try {
            val redBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.RED)
            }
            FileOutputStream(samePathFile).use { out -> redBmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            redBmp.recycle()

            val first = AvatarBitmapCache.load(samePathFile.absolutePath, 64, cacheKey = "av-1")
            assertNotNull(first)
            val firstPixel = IntArray(1)
            first!!.readPixels(firstPixel, startX = 32, startY = 32, width = 1, height = 1)

            // Overwrite the exact same local file path in place with a solid BLUE PNG.
            val blueBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.BLUE)
            }
            FileOutputStream(samePathFile).use { out -> blueBmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            blueBmp.recycle()

            // Negative sensitivity proof: querying under old `av-1` key hits memory cache and still returns RED.
            val staleKeyHit = AvatarBitmapCache.peek(samePathFile.absolutePath, 64, cacheKey = "av-1")
            assertNotNull(staleKeyHit)
            val stalePixel = IntArray(1)
            staleKeyHit!!.readPixels(stalePixel, startX = 32, startY = 32, width = 1, height = 1)
            assertEquals(firstPixel[0], stalePixel[0])

            // Positive cache-bust proof: new `av-2` key misses `av-1` and decodes the updated BLUE PNG from the same path.
            assertNull(AvatarBitmapCache.peek(samePathFile.absolutePath, 64, cacheKey = "av-2"))
            val replaced = AvatarBitmapCache.load(samePathFile.absolutePath, 64, cacheKey = "av-2")
            assertNotNull(replaced)
            val secondPixel = IntArray(1)
            replaced!!.readPixels(secondPixel, startX = 32, startY = 32, width = 1, height = 1)
            org.junit.Assert.assertNotEquals(firstPixel[0], secondPixel[0])
        } finally {
            dir.deleteRecursively()
        }
    }
}
