package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class FileThumbnailDecoderSamplingTest {
    @Test fun keepsEnoughPixelsForSquareImages() {
        assertEquals(8, ThumbnailSampling.calculateSampleSize(4000, 3000, 360, 360))
    }

    @Test fun downsamplesWideImagesUsingTheDisplayedLongEdge() {
        assertEquals(8, ThumbnailSampling.calculateSampleSize(4000, 1000, 360, 360))
    }

    @Test fun downsamplesTallImagesUsingTheDisplayedLongEdge() {
        assertEquals(8, ThumbnailSampling.calculateSampleSize(1000, 4000, 360, 360))
    }

    @Test fun respectsNonSquareTargetBounds() {
        assertEquals(4, ThumbnailSampling.calculateSampleSize(3000, 1200, 640, 360))
    }

    @Test fun doesNotUpsampleSmallImages() {
        assertEquals(1, ThumbnailSampling.calculateSampleSize(240, 180, 360, 360))
    }

    @Test fun rejectsInvalidDimensionsSafely() {
        assertEquals(1, ThumbnailSampling.calculateSampleSize(0, 100, 100, 100))
        assertEquals(1, ThumbnailSampling.calculateSampleSize(100, 100, 0, 100))
    }
}
