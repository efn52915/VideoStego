package com.example.videostego.archive

/** Limits high-frequency byte-loop progress callbacks without suppressing completion updates. */
internal class ArchiveEditProgress(
    private val callback: (Int, Int, String) -> Unit,
    private val minIntervalNanos: Long = 120_000_000L,
    private val clockNanos: () -> Long = System::nanoTime
) {
    private var lastDispatchNanos = Long.MIN_VALUE

    fun emit(percent: Int, total: Int, label: String) {
        val bounded = percent.coerceIn(0, 100)
        val now = clockNanos()
        val first = lastDispatchNanos == Long.MIN_VALUE
        val intervalElapsed = first || now - lastDispatchNanos >= minIntervalNanos
        if (first || intervalElapsed || bounded >= 100) {
            callback(bounded, total, label)
            lastDispatchNanos = now
        }
    }
}
