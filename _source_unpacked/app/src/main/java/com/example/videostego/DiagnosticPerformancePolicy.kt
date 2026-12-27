package com.example.videostego

/** Side-effect-free thresholds for low-overhead runtime diagnostics. */
internal object DiagnosticPerformancePolicy {
    const val SAMPLE_INTERVAL_MS = 60_000L
    const val WARN_STORAGE_BYTES = 512L * 1024L * 1024L
    const val ERROR_STORAGE_BYTES = 128L * 1024L * 1024L

    fun shouldCapture(nowElapsedMs: Long, lastCaptureElapsedMs: Long): Boolean {
        if (nowElapsedMs < 0L) return false
        if (lastCaptureElapsedMs <= 0L) return true
        return nowElapsedMs >= lastCaptureElapsedMs &&
            nowElapsedMs - lastCaptureElapsedMs >= SAMPLE_INTERVAL_MS
    }

    fun heapUsagePercent(usedBytes: Long, maxBytes: Long): Int {
        if (maxBytes <= 0L) return 0
        return ((usedBytes.coerceAtLeast(0L).toDouble() * 100.0) / maxBytes.toDouble())
            .toInt().coerceIn(0, 100)
    }

    /** Single-core equivalent; values above 100 mean concurrent use of multiple cores. */
    fun cpuSingleCorePercent(cpuDeltaMs: Long, wallDeltaMs: Long): Int {
        if (wallDeltaMs <= 0L) return 0
        return ((cpuDeltaMs.coerceAtLeast(0L).toDouble() * 100.0) / wallDeltaMs.toDouble())
            .toInt().coerceAtLeast(0)
    }

    /** Stable line-oriented fields so the diagnostics index can display throughput metrics. */
    fun archiveTaskMetrics(elapsedMs: Long, bytes: Long, entryCount: Int): String {
        val safeElapsed = elapsedMs.coerceAtLeast(1L)
        val safeBytes = bytes.coerceAtLeast(0L)
        val safeEntries = entryCount.coerceAtLeast(0)
        val throughput = (safeBytes.toDouble() * 1000.0 / safeElapsed.toDouble()).toLong()
        return buildString {
            append("performanceKind=archiveTask\\n")
            append("elapsedMs=").append(safeElapsed).append('\\n')
            append("bytes=").append(safeBytes).append('\\n')
            append("entries=").append(safeEntries).append('\\n')
            append("averageBytesPerSecond=").append(throughput)
        }
    }

    fun severity(lowSystemMemory: Boolean, availableInternalBytes: Long): String = when {
        lowSystemMemory -> "ERROR"
        availableInternalBytes in 0 until ERROR_STORAGE_BYTES -> "ERROR"
        availableInternalBytes in ERROR_STORAGE_BYTES until WARN_STORAGE_BYTES -> "WARN"
        else -> "INFO"
    }
}
