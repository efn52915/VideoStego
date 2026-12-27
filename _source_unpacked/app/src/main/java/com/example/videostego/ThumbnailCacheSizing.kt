package com.example.videostego

/** Memory accounting shared by bitmap caches and JVM-testable without Android Bitmap instances. */
internal object ThumbnailCacheSizing {
    /** Convert allocated bitmap bytes to KiB, rounding up and avoiding integer overflow. */
    fun kilobytes(allocationBytes: Int): Int {
        val safeBytes = allocationBytes.coerceAtLeast(0).toLong()
        return ((safeBytes + 1023L) / 1024L).coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
