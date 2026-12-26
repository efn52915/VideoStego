package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticEventFieldsTest {
    @Test fun readsOnlyTopLevelFieldsAndPreservesDetailText() {
        val event = """
            time=2026-12-20 12:00:00.000
            epochMillis=1797768000000
            severity=ERROR
            taskId=task-123
            detail=
            severity=WARN
            taskId=not-a-field
        """.trimIndent()

        assertEquals("ERROR", DiagnosticEventFields.value(event, "severity"))
        assertEquals("task-123", DiagnosticEventFields.value(event, "taskId"))
        assertEquals(1797768000000L, DiagnosticEventFields.epochMillis(event))
    }

    @Test fun validatesFaultSignaturesWithoutRegex() {
        assertTrue(DiagnosticEventFields.isHexSignature("a0B19f"))
        assertFalse(DiagnosticEventFields.isHexSignature("a0B19g"))
        assertFalse(DiagnosticEventFields.isHexSignature(""))
    }

    @Test fun parsesAndSortsSnapshotOnceWithTopLevelFields() {
        val snapshot = """
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=200
            severity=WARN
            category=导航
            event=second
            taskId=task-b
            operation=extract
            taskStatus=RUNNING
            faultSignature=ab12
            detail=
            severity=ERROR
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=100
            severity=ERROR
            category=崩溃
            event=first
            faultSignature=ab12
        """.trimIndent()

        val parsed = DiagnosticEventFields.parseEvents(snapshot)
        assertEquals(listOf("first", "second"), parsed.map { it.event })
        assertEquals("WARN", parsed[1].severity)
        assertEquals("task-b", parsed[1].taskId)
        assertEquals(100L, parsed[0].epochMillis)
        assertEquals(1, DiagnosticEventFields.summarize(parsed).duplicateFaults)
        assertEquals(1, DiagnosticEventFields.summarize(parsed).crashes)
    }

    @Test fun mergesIndependentSourcesWithoutTruncatingEventBoundaries() {
        fun event(time: Long, name: String, detail: String = "") = """
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=$time
            severity=INFO
            event=$name
            detail=$detail
        """.trimIndent()

        val olderSource = event(100, "older", "x".repeat(90))
        val newerSource = event(200, "newer", "y".repeat(90))
        val merged = DiagnosticEventFields.parseMergedRecentEvents(
            listOf(olderSource, newerSource), maxChars = 150
        )

        assertEquals(listOf("newer"), merged.map { it.event })
        assertTrue(merged.single().raw.contains("detail=" + "y".repeat(90)))
    }

    @Test fun mergedSourcesAreSortedChronologicallyBeforeRecentWindowIsSelected() {
        fun event(time: Long, name: String) = """
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=$time
            severity=INFO
            event=$name
        """.trimIndent()

        val merged = DiagnosticEventFields.parseMergedRecentEvents(
            listOf(event(300, "third"), event(100, "first"), event(200, "second")),
            maxChars = 10_000
        )
        assertEquals(listOf("first", "second", "third"), merged.map { it.event })
    }


    @Test fun mergedBudgetDoesNotTruncateOrHideEventsAtSourceBoundaries() {
        fun event(time: Long, name: String, detail: String) = """
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=$time
            severity=INFO
            event=$name
            detail=$detail
        """.trimIndent()

        val rotated = event(100, "rotated-event", "r".repeat(80))
        val active = event(200, "active-event", "a".repeat(80))
        val journal = event(300, "task-journal-event", "j".repeat(80))
        val parsed = DiagnosticEventFields.parseMergedRecentEvents(
            listOf(rotated, active, journal), maxChars = 290
        )
        assertEquals(listOf("active-event", "task-journal-event"), parsed.map { it.event })
        assertTrue(parsed.all { it.raw.contains("detail=") })
    }

    @Test fun mergedBudgetZeroReturnsNoEvents() {
        val event = """
            ========== DIAGNOSTIC EVENT ==========
            epochMillis=1
            severity=INFO
            event=one
        """.trimIndent()
        assertTrue(DiagnosticEventFields.parseMergedRecentEvents(listOf(event), 0).isEmpty())
    }

    @Test fun countsSeverityWithoutMaterializingEventRecords() {
        val snapshot = """
            ========== DIAGNOSTIC EVENT ==========
            severity=ERROR
            ========== DIAGNOSTIC EVENT ==========
            severity=WARN
        """.trimIndent()
        assertEquals(1, DiagnosticEventFields.countField(snapshot, "severity", "ERROR"))
    }

    @Test fun countsDistinctTaskIdsAcrossEvents() {
        val entries = listOf("taskId=one\n", "taskId=one\n", "taskId=two\n", "severity=INFO\n")
        assertEquals(2, DiagnosticEventFields.distinctTaskIdCount(entries))
    }
}
