package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTaskCancellationGuardTest {
    @Test fun blockedQueuedTaskIsNotEligibleForExecution() {
        val taskId = "11111111-1111-4111-8111-111111111111"
        assertFalse(ArchiveTaskCancellationGuard.isBlocked(taskId))
        ArchiveTaskCancellationGuard.block(taskId)
        assertTrue(ArchiveTaskCancellationGuard.isBlocked(taskId))
    }

    @Test fun blankIdsAreIgnored() {
        ArchiveTaskCancellationGuard.block("")
        assertFalse(ArchiveTaskCancellationGuard.isBlocked(""))
    }
}
