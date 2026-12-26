package com.example.videostego

/** Pure sizing logic kept separate so it can be regression-tested without Android bitmap APIs. */
internal object ThumbnailSampling {
    /**
     * Choose a power-of-two sample against the longest requested edge. A thumbnail is fitted
     * inside a bounding box, so a panoramic image does not need its short edge to reach the
     * target height. Requiring BOTH edges to remain above the target prevents downsampling
     * wide/tall media and can decode tens of millions of unnecessary pixels.
     */
    fun calculateSampleSize(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return 1
        val sourceLongEdge = maxOf(sourceWidth, sourceHeight)
        val targetLongEdge = maxOf(targetWidth, targetHeight)
        var sample = 1
        while (sample <= Int.MAX_VALUE / 2) {
            val next = sample * 2
            if (sourceLongEdge / next < targetLongEdge) break
            sample = next
        }
        return sample
    }
}
