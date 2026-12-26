package com.example.videostego.archive

/** Overflow-safe progress arithmetic shared by archive writers and task adapters. */
internal object ArchiveProgressMath {
    fun percent(completed: Long, total: Long, maximum: Int = 99): Int {
        if (total <= 0L) return 0
        if (completed <= 0L) return 0
        if (completed >= total) return maximum.coerceIn(0, 100)
        // Double division avoids Long multiplication overflow on multi-terabyte jobs.
        return ((completed.toDouble() / total.toDouble()) * 100.0)
            .toInt().coerceIn(0, maximum.coerceIn(0, 100))
    }
}
