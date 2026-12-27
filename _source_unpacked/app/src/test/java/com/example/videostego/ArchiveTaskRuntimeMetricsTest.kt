package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTaskRuntimeMetricsTest {
    @Test
    fun summarizesRealCounterDeltasAndSampledPeaks() {
        val start = ArchiveRuntimeSnapshot(100L, 200L, 80L, 2_000L, 8, 1_000L, 2_000L)
        val end = ArchiveRuntimeSnapshot(1_100L, 950L, 90L, 3_000L, 10, 4_500L, 7_500L)
        val peak = ArchiveRuntimeSnapshot(850L, 800L, 140L, 8_000L, 14, 3_000L, 5_000L)
        val summary = ArchiveRuntimeMetricsMath.summarize(start, end, peak, cpuCores = 4)
        assertEquals(1_000L, summary.wallTimeMs)
        assertEquals(750L, summary.processCpuTimeMs)
        assertEquals(0.75, summary.averageCpuCores, 0.0001)
        assertEquals(18.75, summary.deviceCpuPercent, 0.0001)
        assertEquals(140L, summary.peakPssKb)
        assertEquals(8_000L, summary.peakHeapUsedBytes)
        assertEquals(14, summary.peakThreadCount)
        assertEquals(3_500L, summary.readBytes)
        assertEquals(5_500L, summary.writeBytes)
        assertTrue(summary.toDiagnosticText().contains("scope=process_window_shared"))
    }

    @Test
    fun missingOrResetIoCountersAreNotInvented() {
        val start = ArchiveRuntimeSnapshot(5L, 10L, null, 100L, null, null, 20L)
        val end = ArchiveRuntimeSnapshot(5L, 9L, null, 80L, null, 30L, 10L)
        val summary = ArchiveRuntimeMetricsMath.summarize(start, end, end, cpuCores = 0)
        assertEquals(1L, summary.wallTimeMs)
        assertEquals(0L, summary.processCpuTimeMs)
        assertNull(summary.peakPssKb)
        assertNull(summary.peakThreadCount)
        assertNull(summary.readBytes)
        assertEquals(0L, summary.writeBytes)
    }
}
