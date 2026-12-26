package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentRecoveryDecisionTest {
    private fun decide(
        requested: String = "task-uuid",
        registered: String = "task-uuid",
        paused: Boolean = false,
        state: String? = "RUNNING",
        hasRequest: Boolean = true
    ) = PersistentRecoveryDecision.decide(requested, registered, paused, state, hasRequest)

    @Test fun runningTaskWithDurableRequestContinuesAfterProcessRestart() {
        assertEquals(PersistentRecoveryDecision.Action.CONTINUE, decide())
    }

    @Test fun explicitPauseIsPreserved() {
        assertEquals(PersistentRecoveryDecision.Action.KEEP_PAUSED, decide(paused = true))
        assertEquals(PersistentRecoveryDecision.Action.KEEP_PAUSED, decide(state = "PAUSED"))
    }

    @Test fun mismatchedRecoveryRequestCannotClearAnotherTasksRegistry() {
        assertEquals(PersistentRecoveryDecision.Action.EXIT_MISMATCH, decide(requested = "other-task"))
    }

    @Test fun terminalHistoryRequestsStaleRegistryCleanup() {
        listOf("FINISHED", "CANCELLED", "FAILED", "INTERRUPTED").forEach { state ->
            assertEquals(PersistentRecoveryDecision.Action.CLEAR_TERMINAL, decide(state = state))
        }
    }

    @Test fun terminalHistoryOverridesStalePauseLatch() {
        assertEquals(PersistentRecoveryDecision.Action.CLEAR_TERMINAL, decide(paused = true, state = "FINISHED"))
    }

    @Test fun missingDurableRequestBecomesInterruptedInsteadOfSilentlyStayingActive() {
        assertEquals(
            PersistentRecoveryDecision.Action.INTERRUPT_MISSING_REQUEST,
            decide(state = "RUNNING", hasRequest = false)
        )
    }

    @Test fun absentHistoryStillRecoversWhenRequestExists() {
        assertEquals(PersistentRecoveryDecision.Action.CONTINUE, decide(state = null))
    }

    @Test
    fun onlyFinishedOrCancelledTasksMayDiscardRetryArtifacts() {
        assertTrue(PersistentRecoveryDecision.shouldCleanupArtifacts("FINISHED"))
        assertTrue(PersistentRecoveryDecision.shouldCleanupArtifacts("CANCELLED"))
        assertFalse(PersistentRecoveryDecision.shouldCleanupArtifacts("FAILED"))
        assertFalse(PersistentRecoveryDecision.shouldCleanupArtifacts("INTERRUPTED"))
        assertFalse(PersistentRecoveryDecision.shouldCleanupArtifacts("PAUSED"))
        assertFalse(PersistentRecoveryDecision.shouldCleanupArtifacts(null))
    }

}
