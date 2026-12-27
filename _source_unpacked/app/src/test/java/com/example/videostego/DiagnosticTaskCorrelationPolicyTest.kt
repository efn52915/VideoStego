package com.example.videostego

import org.junit.Assert.*
import org.junit.Test

class DiagnosticTaskCorrelationPolicyTest {
    private val a = "550e8400-e29b-41d4-a716-446655440000"
    private val b = "550e8400-e29b-41d4-a716-446655440001"

    @Test fun exactDuplicateIsIdempotent() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        assertEquals(DiagnosticTaskCorrelationPolicy.LinkDecision.ALREADY_LINKED,
            DiagnosticTaskCorrelationPolicy.decideLink(links, a, 12L))
    }

    @Test fun taskCannotBeRelinkedToAnotherHistoryId() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        assertEquals(DiagnosticTaskCorrelationPolicy.LinkDecision.CONFLICT,
            DiagnosticTaskCorrelationPolicy.decideLink(links, a, 13L))
    }

    @Test fun historyIdCannotBeClaimedByAnotherTask() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        assertEquals(DiagnosticTaskCorrelationPolicy.LinkDecision.CONFLICT,
            DiagnosticTaskCorrelationPolicy.decideLink(links, b, 12L))
    }

    @Test fun legacyAmbiguousHistoryDoesNotResolveArbitrarily() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L), DiagnosticTaskCorrelationPolicy.Link(b, 12L))
        val result = DiagnosticTaskCorrelationPolicy.resolveTaskId(links, 12L)
        assertNull(result.value)
        assertTrue(result.conflict)
    }

    @Test fun legacyAmbiguousTaskDoesNotResolveArbitrarily() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L), DiagnosticTaskCorrelationPolicy.Link(a, 13L))
        val result = DiagnosticTaskCorrelationPolicy.resolveHistoryId(links, a)
        assertNull(result.value)
        assertTrue(result.conflict)
    }

    @Test fun recordedConflictBlocksOtherwiseUniqueHistoryLookup() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        val conflicts = listOf(DiagnosticTaskCorrelationPolicy.Conflict(b, 12L))
        val result = DiagnosticTaskCorrelationPolicy.resolveTaskId(links, 12L, conflicts)
        assertNull(result.value)
        assertTrue(result.conflict)
    }

    @Test fun recordedConflictBlocksOtherwiseUniqueTaskLookup() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        val conflicts = listOf(DiagnosticTaskCorrelationPolicy.Conflict(a, 13L))
        val result = DiagnosticTaskCorrelationPolicy.resolveHistoryId(links, a, conflicts)
        assertNull(result.value)
        assertTrue(result.conflict)
    }

    @Test fun conflictOnOneSideQuarantinesTheExistingCounterpart() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        val conflicts = listOf(DiagnosticTaskCorrelationPolicy.Conflict(a, 13L))
        val historyResult = DiagnosticTaskCorrelationPolicy.resolveTaskId(links, 12L, conflicts)
        val taskResult = DiagnosticTaskCorrelationPolicy.resolveHistoryId(links, a, conflicts)
        assertTrue(historyResult.conflict)
        assertTrue(taskResult.conflict)
    }

    @Test fun exactUniquePairResolvesBothWays() {
        val links = listOf(DiagnosticTaskCorrelationPolicy.Link(a, 12L))
        assertEquals(a, DiagnosticTaskCorrelationPolicy.resolveTaskId(links, 12L).value)
        assertEquals(12L, DiagnosticTaskCorrelationPolicy.resolveHistoryId(links, a).value)
    }
}
