package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveEditProgressTest {
    @Test
    fun throttlesRapidUpdatesButAlwaysDispatchesCompletion() {
        var now = 1_000L
        val received = mutableListOf<Int>()
        val progress = ArchiveEditProgress(
            callback = { percent, _, _ -> received += percent },
            minIntervalNanos = 100L,
            clockNanos = { now }
        )

        progress.emit(1, 10, "a")
        now += 20L
        progress.emit(2, 10, "a")
        now += 20L
        progress.emit(3, 10, "a")
        now += 60L
        progress.emit(4, 10, "a")
        now += 1L
        progress.emit(100, 10, "done")

        assertEquals(listOf(1, 4, 100), received)
    }

    @Test
    fun clampsProgressToValidRange() {
        val received = mutableListOf<Int>()
        val progress = ArchiveEditProgress(
            callback = { percent, _, _ -> received += percent },
            clockNanos = { 0L }
        )
        progress.emit(-5, 1, "start")
        progress.emit(140, 1, "done")
        assertEquals(listOf(0, 100), received)
    }
}
