package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiagnosticTaskCorrelationStoreTest {
    @Test
    fun taskIdsAreNormalizedForStableLookup() {
        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            DiagnosticTaskCorrelationStore.normalizeTaskId(" 550E8400-E29B-41D4-A716-446655440000 ")
        )
    }

    @Test
    fun malformedOrOversizedTaskIdsAreRejected() {
        assertNull(DiagnosticTaskCorrelationStore.normalizeTaskId(""))
        assertNull(DiagnosticTaskCorrelationStore.normalizeTaskId("../private"))
        assertNull(DiagnosticTaskCorrelationStore.normalizeTaskId("id with spaces"))
        assertNull(DiagnosticTaskCorrelationStore.normalizeTaskId("x".repeat(81)))
    }
}
