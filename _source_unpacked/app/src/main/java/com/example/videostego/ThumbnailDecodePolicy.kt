package com.example.videostego

/** Defensive source-size limits applied before thumbnail bitmap allocation. */
internal object ThumbnailDecodePolicy {
    const val MAX_AUDIO_ARTWORK_BYTES = 16 * 1024 * 1024
    const val MAX_SOURCE_DIMENSION = 65_536
    const val MAX_SOURCE_PIXELS = 500_000_000L
    const val MAX_IMAGE_SOURCE_DIMENSION = 131_072
    const val MAX_IMAGE_SOURCE_PIXELS = 1_000_000_000L

    fun isSafeImageDimensions(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width > MAX_IMAGE_SOURCE_DIMENSION || height > MAX_IMAGE_SOURCE_DIMENSION) return false
        return width.toLong() * height.toLong() <= MAX_IMAGE_SOURCE_PIXELS
    }

    fun isSafeAudioArtworkPayload(byteCount: Int, width: Int, height: Int): Boolean {
        if (byteCount <= 0 || byteCount > MAX_AUDIO_ARTWORK_BYTES) return false
        if (width <= 0 || height <= 0) return false
        if (width > MAX_SOURCE_DIMENSION || height > MAX_SOURCE_DIMENSION) return false
        return width.toLong() * height.toLong() <= MAX_SOURCE_PIXELS
    }
}
