package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailCacheSizingTest {
    @Test fun roundsExactKilobytesWithoutExtraCharge() {
        assertEquals(1, ThumbnailCacheSizing.kilobytes(1024))
        assertEquals(2, ThumbnailCacheSizing.kilobytes(2048))
    }

    @Test fun roundsPartialKilobytesUp() {
        assertEquals(1, ThumbnailCacheSizing.kilobytes(1))
        assertEquals(2, ThumbnailCacheSizing.kilobytes(1025))
        assertEquals(3, ThumbnailCacheSizing.kilobytes(2048 + 1))
    }

    @Test fun handlesZeroAndLargeValuesSafely() {
        assertEquals(1, ThumbnailCacheSizing.kilobytes(0))
        assertEquals(2_097_152, ThumbnailCacheSizing.kilobytes(Int.MAX_VALUE))
    }
}
