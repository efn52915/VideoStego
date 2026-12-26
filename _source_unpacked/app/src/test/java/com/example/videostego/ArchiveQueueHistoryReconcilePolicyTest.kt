package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveQueueHistoryReconcilePolicyTest {
    @Test fun mapsOnlyKnownTerminalQueueStates() {
        assertEquals(FileTaskHistory.State.FINISHED, ArchiveQueueHistoryReconcilePolicy.terminalState("finished"))
        assertEquals(FileTaskHistory.State.CANCELLED, ArchiveQueueHistoryReconcilePolicy.terminalState("cancelled"))
        assertEquals(FileTaskHistory.State.FAILED, ArchiveQueueHistoryReconcilePolicy.terminalState("failed"))
        assertEquals(FileTaskHistory.State.INTERRUPTED, ArchiveQueueHistoryReconcilePolicy.terminalState("interrupted"))
        assertEquals(null, ArchiveQueueHistoryReconcilePolicy.terminalState("running"))
    }

    @Test fun onlyUniqueActiveHistoryRowsAreAutomaticallyReconciled() {
        assertTrue(ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
            "finished", 1, FileTaskHistory.State.RUNNING
        ))
        assertTrue(ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
            "cancelled", 1, FileTaskHistory.State.QUEUED
        ))
        assertFalse(ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
            "finished", 2, FileTaskHistory.State.RUNNING
        ))
        assertFalse(ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
            "finished", 1, FileTaskHistory.State.FAILED
        ))
        assertFalse(ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
            "queued", 1, FileTaskHistory.State.RUNNING
        ))
    }
}
