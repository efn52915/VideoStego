package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailPrefetchPolicyTest {
    @Test
    fun defaultWarmupWindowIsBoundedForLargeDirectories() {
        val indices = ThumbnailPrefetchPolicy.indices(
            ThumbnailPrefetchPolicy.Request(
                firstVisible = 10_000,
                visibleCount = 12,
                total = 100_000
            )
        )
        assertEquals(ThumbnailPrefetchPolicy.DEFAULT_MAX_ITEMS, indices.size)
        assertTrue(indices.all { it in 0 until 100_000 })
        assertEquals(indices.size, indices.toSet().size)
    }

    @Test
    fun explicitBudgetIsNeverExceeded() {
        val indices = ThumbnailPrefetchPolicy.indices(
            ThumbnailPrefetchPolicy.Request(
                firstVisible = 0,
                visibleCount = 20,
                total = 50,
                distance = 40,
                maxItems = 3
            )
        )
        assertEquals(3, indices.size)
    }
}
