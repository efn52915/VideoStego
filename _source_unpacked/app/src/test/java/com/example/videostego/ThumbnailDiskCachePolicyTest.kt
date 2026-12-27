package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailDiskCachePolicyTest {
    @Test
    fun removesOnlyOldTemporaryFiles() {
        val now = 10L * ThumbnailDiskCachePolicy.STALE_TEMP_AGE_MS
        assertTrue(ThumbnailDiskCachePolicy.isStaleTemporaryFile("partial.tmp", now - ThumbnailDiskCachePolicy.STALE_TEMP_AGE_MS, now))
        assertFalse(ThumbnailDiskCachePolicy.isStaleTemporaryFile("partial.tmp", now - 1_000L, now))
        assertFalse(ThumbnailDiskCachePolicy.isStaleTemporaryFile("image.jpg", now - ThumbnailDiskCachePolicy.STALE_TEMP_AGE_MS, now))
        assertFalse(ThumbnailDiskCachePolicy.isStaleTemporaryFile("partial.tmp", 0L, now))
    }

    @Test
    fun trimTargetIsBelowHardLimit() {
        assertTrue(ThumbnailDiskCachePolicy.TRIM_TARGET_BYTES < ThumbnailDiskCachePolicy.MAX_BYTES)
    }
}
