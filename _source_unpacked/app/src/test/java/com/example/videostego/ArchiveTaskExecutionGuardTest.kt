package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTaskExecutionGuardTest {
    @Test fun onlyOneRunnerCanOwnATaskAtATime() {
        val taskId = "archive-guard-test"
        ArchiveTaskExecutionGuard.release(taskId)
        assertTrue(ArchiveTaskExecutionGuard.tryAcquire(taskId))
        assertTrue(ArchiveTaskExecutionGuard.isActive(taskId))
        assertFalse(ArchiveTaskExecutionGuard.tryAcquire(taskId))
        ArchiveTaskExecutionGuard.release(taskId)
        assertFalse(ArchiveTaskExecutionGuard.isActive(taskId))
        assertTrue(ArchiveTaskExecutionGuard.tryAcquire(taskId))
        ArchiveTaskExecutionGuard.release(taskId)
    }

    @Test fun blankTaskIdsCannotBeClaimed() {
        assertFalse(ArchiveTaskExecutionGuard.tryAcquire(""))
    }
}
