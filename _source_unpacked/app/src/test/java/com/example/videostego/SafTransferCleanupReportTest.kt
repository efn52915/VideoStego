package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class SafTransferCleanupReportTest {
    @Test
    fun emptyRollbackHasNoFailures() {
        assertEquals(SafTransferCleanupReport.EMPTY, SafTransferCleanupReport.from(emptyList()))
    }

    @Test
    fun reportCountsOnlyConfirmedDeletions() {
        val report = SafTransferCleanupReport.from(listOf(
            SafTransferCleanupReport.Outcome("SAF", true),
            SafTransferCleanupReport.Outcome("local", false),
            SafTransferCleanupReport.Outcome("SAF", true)
        ))
        assertEquals(3, report.inspected)
        assertEquals(2, report.deleted)
        assertEquals(1, report.failed)
    }

    @Test
    fun failedCleanupIsNotReportedAsSuccessful() {
        val report = SafTransferCleanupReport.from(listOf(
            SafTransferCleanupReport.Outcome("provider refused delete", false)
        ))
        assertEquals(0, report.deleted)
        assertEquals(1, report.failed)
    }
}
