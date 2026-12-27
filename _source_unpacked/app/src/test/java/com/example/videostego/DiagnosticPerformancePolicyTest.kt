package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticPerformancePolicyTest {
    @Test fun samplesImmediatelyThenAtOneMinuteIntervals() {
        assertTrue(DiagnosticPerformancePolicy.shouldCapture(10_000L, 0L))
        assertFalse(DiagnosticPerformancePolicy.shouldCapture(69_999L, 10_000L))
        assertTrue(DiagnosticPerformancePolicy.shouldCapture(70_000L, 10_000L))
        assertFalse(DiagnosticPerformancePolicy.shouldCapture(9_000L, 10_000L))
        assertFalse(DiagnosticPerformancePolicy.shouldCapture(-1L, 0L))
    }

    @Test fun computesHeapAndCpuMetricsSafely() {
        assertEquals(50, DiagnosticPerformancePolicy.heapUsagePercent(50L, 100L))
        assertEquals(0, DiagnosticPerformancePolicy.heapUsagePercent(5L, 0L))
        assertEquals(125, DiagnosticPerformancePolicy.cpuSingleCorePercent(1_250L, 1_000L))
        assertEquals(0, DiagnosticPerformancePolicy.cpuSingleCorePercent(100L, 0L))
    }

    @Test fun archiveTaskMetricsRemainIndividuallySearchable() {
        val detail = DiagnosticPerformancePolicy.archiveTaskMetrics(
            elapsedMs = 2_000L,
            bytes = 10_000L,
            entryCount = 4
        )
        assertEquals("archiveTask", DiagnosticEventFields.value(detail, "performanceKind"))
        assertEquals("2000", DiagnosticEventFields.value(detail, "elapsedMs"))
        assertEquals("10000", DiagnosticEventFields.value(detail, "bytes"))
        assertEquals("4", DiagnosticEventFields.value(detail, "entries"))
        assertEquals("5000", DiagnosticEventFields.value(detail, "averageBytesPerSecond"))

        val safe = DiagnosticPerformancePolicy.archiveTaskMetrics(-5L, -10L, -2)
        assertEquals("1", DiagnosticEventFields.value(safe, "elapsedMs"))
        assertEquals("0", DiagnosticEventFields.value(safe, "bytes"))
        assertEquals("0", DiagnosticEventFields.value(safe, "entries"))
    }

    @Test fun classifiesMemoryAndStoragePressure() {
        assertEquals("ERROR", DiagnosticPerformancePolicy.severity(true, 2_000_000_000L))
        assertEquals("ERROR", DiagnosticPerformancePolicy.severity(false, 64L * 1024L * 1024L))
        assertEquals("WARN", DiagnosticPerformancePolicy.severity(false, 256L * 1024L * 1024L))
        assertEquals("INFO", DiagnosticPerformancePolicy.severity(false, 2L * 1024L * 1024L * 1024L))
        assertEquals("ERROR", DiagnosticPerformancePolicy.severity(false, 0L))
    }
}
