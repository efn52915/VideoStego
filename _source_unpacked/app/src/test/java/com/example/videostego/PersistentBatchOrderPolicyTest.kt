package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersistentBatchOrderPolicyTest {
    private data class Sample(val id: String, val label: String)

    @Test
    fun ordersAsynchronousResultsByOriginalRequestKeys() {
        val requested = listOf("third", "first", "second")
        val available = listOf(
            Sample("first", "A"),
            Sample("second", "B"),
            Sample("third", "C")
        )

        val ordered = PersistentBatchOrderPolicy.ordered(requested, available) { it.id }

        assertEquals(listOf("C", "A", "B"), ordered.map { it?.label })
    }

    @Test
    fun preservesMissingSlotsInsteadOfShiftingFollowingResults() {
        val requested = listOf("first", "missing", "third")
        val available = listOf(
            Sample("third", "C"),
            Sample("first", "A")
        )

        val ordered = PersistentBatchOrderPolicy.ordered(requested, available) { it.id }

        assertEquals(listOf("A", null, "C"), ordered.map { it?.label })
        assertNull(ordered[1])
    }

    @Test
    fun emptyRequestProducesEmptyResult() {
        assertEquals(emptyList<Sample?>(), PersistentBatchOrderPolicy.ordered(emptyList(), listOf(Sample("a", "A"))) { it.id })
    }
}
