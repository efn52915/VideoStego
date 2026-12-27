package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailDecodePolicyTest {
    @Test fun acceptsReasonableStillImageDimensions() {
        assertTrue(ThumbnailDecodePolicy.isSafeImageDimensions(12_000, 8_000))
        assertTrue(ThumbnailDecodePolicy.isSafeImageDimensions(
            ThumbnailDecodePolicy.MAX_IMAGE_SOURCE_DIMENSION,
            1
        ))
    }

    @Test fun rejectsInvalidAndDecompressionBombImageDimensions() {
        assertFalse(ThumbnailDecodePolicy.isSafeImageDimensions(0, 100))
        assertFalse(ThumbnailDecodePolicy.isSafeImageDimensions(-1, 100))
        assertFalse(ThumbnailDecodePolicy.isSafeImageDimensions(
            ThumbnailDecodePolicy.MAX_IMAGE_SOURCE_DIMENSION + 1, 1
        ))
        assertFalse(ThumbnailDecodePolicy.isSafeImageDimensions(40_000, 30_000))
    }

    @Test fun acceptsNormalEmbeddedArtwork() {
        assertTrue(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(2 * 1024 * 1024, 6000, 6000))
    }

    @Test fun rejectsOversizedEmbeddedPayload() {
        assertFalse(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(
            ThumbnailDecodePolicy.MAX_AUDIO_ARTWORK_BYTES + 1, 1200, 1200
        ))
    }

    @Test fun rejectsInvalidOrExtremeDimensions() {
        assertFalse(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(1024, 0, 1200))
        assertFalse(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(1024, 65_537, 100))
        assertFalse(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(1024, 30_000, 30_000))
    }

    @Test fun acceptsExactConfiguredBoundaries() {
        assertTrue(ThumbnailDecodePolicy.isSafeAudioArtworkPayload(
            ThumbnailDecodePolicy.MAX_AUDIO_ARTWORK_BYTES,
            25_000,
            20_000
        ))
    }
}
