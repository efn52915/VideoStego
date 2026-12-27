package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTerminalCleanupPolicyTest {
    @Test fun successfulCommitAllowsCleanup() {
        assertTrue(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.FINISHED, true))
    }
    @Test fun cancelledCommitAllowsCleanup() {
        assertTrue(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.CANCELLED, true))
    }
    @Test fun failedHistoryCommitBlocksCleanup() {
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.FINISHED, false))
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.CANCELLED, false))
    }
    @Test fun recoveryAnchorRequiresHistoryArtifactsAndRequiredReceipt() {
        assertTrue(TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(true, true, false, false))
        assertTrue(TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(true, true, true, true))
        assertFalse(TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(false, true, true, true))
        assertFalse(TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(true, false, true, true))
        assertFalse(TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(true, true, true, false))
    }

    @Test fun retryableStatesNeverAllowTerminalCleanup() {
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.FAILED, true))
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.INTERRUPTED, true))
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.PAUSED, true))
        assertFalse(TaskTerminalCleanupPolicy.mayCleanup(FileTaskHistory.State.RUNNING, true))
    }
}
