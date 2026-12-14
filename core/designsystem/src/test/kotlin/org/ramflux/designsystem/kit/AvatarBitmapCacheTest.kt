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
}
