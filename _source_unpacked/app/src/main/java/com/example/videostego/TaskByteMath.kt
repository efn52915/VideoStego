package com.example.videostego

/** Overflow-safe byte accounting shared by foreground and legacy extraction workers. */
internal object TaskByteMath {
    fun add(left: Long, right: Long): Long {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE
        if (right < 0L && left < Long.MIN_VALUE - right) return Long.MIN_VALUE
        return left + right
    }

    fun total(values: Iterable<Long>): Long = values.fold(0L) { sum, value ->
        add(sum, value.coerceAtLeast(0L))
    }.coerceAtLeast(1L)

    fun mebibytesCeil(bytes: Long): Long {
        val safe = bytes.coerceAtLeast(0L)
        return safe / (1024L * 1024L) + if (safe % (1024L * 1024L) == 0L) 0L else 1L
    }

    /** Returns floor(completed / total * scale), without overflowing Long multiplication. */
    fun scaled(completed: Long, total: Long, scale: Int): Long {
        if (scale <= 0 || total <= 0L) return 0L
        val bounded = completed.coerceIn(0L, total)
        return ((bounded.toDouble() / total.toDouble()) * scale.toDouble())
            .toLong().coerceIn(0L, scale.toLong())
    }
}
