package com.example.videostego

/**
 * Pure scroll-idle prefetch scheduling for the file browser.
 *
 * The policy is deliberately free of Android/bitmap APIs so the window math can be
 * regression-tested on the JVM. Callers decide *what* is prefetchable (image/video/etc.),
 * this only decides *which positions* are worth decoding once scrolling goes quiet.
 */
internal object ThumbnailPrefetchPolicy {
    /** Scrolling stops for this long before the ±window warm-up runs. */
    const val IDLE_DELAY_MS = 200L
    const val DEFAULT_DISTANCE = 8
    const val DEFAULT_MAX_ITEMS = 8
    private const val MAX_DISTANCE = 40
    private const val MAX_MAX_ITEMS = 24

    data class Request(
        val firstVisible: Int,
        val visibleCount: Int,
        val total: Int,
        val distance: Int = DEFAULT_DISTANCE,
        val maxItems: Int = DEFAULT_MAX_ITEMS
    )

    /** Positions to warm, ordered nearest-first. Empty when there is nothing to prefetch. */
    fun indices(request: Request): IntArray {
        if (request.total <= 0 || request.visibleCount <= 0) return IntArray(0)
        val total = request.total
        val first = request.firstVisible.coerceIn(0, total - 1)
        val visibleEnd = (first + request.visibleCount).coerceAtMost(total)
        val distance = request.distance.coerceIn(0, MAX_DISTANCE)
        val budget = request.maxItems.coerceIn(0, MAX_MAX_ITEMS)
        if (budget == 0) return IntArray(0)

        val picked = ArrayList<Int>(minOf(budget, (distance + 1) * 2))
        var ring = 0
        while (picked.size < budget && ring < distance) {
            val left = first - 1 - ring
            if (left >= 0) picked.add(left)
            if (picked.size < budget) {
                val right = visibleEnd + ring
                if (right < total) picked.add(right)
            }
            ring++
        }
        val seen = HashSet<Int>(picked.size)
        val ordered = IntArray(minOf(picked.size, budget))
        var out = 0
        for (index in picked) {
            if (seen.add(index) && out < ordered.size) ordered[out++] = index
        }
        return if (out == ordered.size) ordered else ordered.copyOf(out)
    }
}
