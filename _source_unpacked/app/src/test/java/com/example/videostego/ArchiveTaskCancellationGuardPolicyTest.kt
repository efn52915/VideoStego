package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTaskCancellationGuardPolicyTest {
    @Test fun staleTombstonesAreRemovedWhenQueueRowsNoLongerExist() {
        val live = setOf("live-a", "live-b")
        assertEquals(setOf("live-a"), ArchiveTaskCancellationGuardPolicy.retainLive(
            setOf("live-a", "pruned-old", "pruned-new"), live
        ))
    }

    @Test fun duplicateMarkerDoesNotConsumeAnotherCapacitySlot() {
        val full = setOf("a", "b")
        assertTrue(ArchiveTaskCancellationGuardPolicy.canAdd(full, "a", 2))
        assertFalse(ArchiveTaskCancellationGuardPolicy.canAdd(full, "c", 2))
    }

    @Test fun capacityMustBePositiveAndUnfilled() {
        assertFalse(ArchiveTaskCancellationGuardPolicy.canAdd(emptySet(), "a", 0))
        assertTrue(ArchiveTaskCancellationGuardPolicy.canAdd(setOf("a"), "a", 0))
        assertTrue(ArchiveTaskCancellationGuardPolicy.canAdd(setOf("a"), "b", 2))
    }
}
