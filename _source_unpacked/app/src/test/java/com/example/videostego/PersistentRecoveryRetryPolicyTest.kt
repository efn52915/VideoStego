package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class PersistentRecoveryRetryPolicyTest {
    @Test fun allowsInitialAttemptAndFiveRetries() {
        for (attempt in 0 until PersistentRecoveryRetryPolicy.MAX_RETRIES) {
            assertEquals(PersistentRecoveryRetryPolicy.Decision.RETRY,
                PersistentRecoveryRetryPolicy.decide(attempt, retryable = true))
        }
    }

    @Test fun stopsAfterRetryBudgetIsExhausted() {
        assertEquals(PersistentRecoveryRetryPolicy.Decision.STOP,
            PersistentRecoveryRetryPolicy.decide(PersistentRecoveryRetryPolicy.MAX_RETRIES, retryable = true))
        assertEquals(PersistentRecoveryRetryPolicy.Decision.STOP,
            PersistentRecoveryRetryPolicy.decide(Int.MAX_VALUE, retryable = true))
    }

    @Test fun permanentFailuresNeverRetry() {
        assertEquals(PersistentRecoveryRetryPolicy.Decision.STOP,
            PersistentRecoveryRetryPolicy.decide(0, retryable = false))
    }

    @Test fun negativeAttemptIsRejected() {
        assertEquals(PersistentRecoveryRetryPolicy.Decision.STOP,
            PersistentRecoveryRetryPolicy.decide(-1, retryable = true))
    }

    @Test fun terminalCleanupPendingDoesNotChangeBusinessOutcome() {
        assertEquals(TaskCenterRecoveryStatus.CLEANUP_PENDING,
            taskCenterRecoveryStatus(hasValidTerminalReceipt = true, automaticRetryExhausted = false))
        assertEquals(TaskCenterRecoveryStatus.AUTOMATIC_RETRY_EXHAUSTED,
            taskCenterRecoveryStatus(hasValidTerminalReceipt = true, automaticRetryExhausted = true))
        assertEquals(TaskCenterRecoveryStatus.NONE,
            taskCenterRecoveryStatus(hasValidTerminalReceipt = false, automaticRetryExhausted = true))
    }
}
