package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalReceiptReconcilePolicyTest {
    @Test fun missingHistoryCanBeRestoredFromReceipt() {
        assertEquals(TerminalReceiptReconcilePolicy.Action.RESTORE_MISSING_HISTORY,
            TerminalReceiptReconcilePolicy.decide(0, null, FileTaskHistory.State.FINISHED))
    }

    @Test fun matchingTerminalHistoryIsAlreadyCommitted() {
        assertEquals(TerminalReceiptReconcilePolicy.Action.MATCHED,
            TerminalReceiptReconcilePolicy.decide(1, FileTaskHistory.State.CANCELLED, FileTaskHistory.State.CANCELLED))
    }

    @Test fun activeHistoryCanBeFinishedFromReceipt() {
        assertEquals(TerminalReceiptReconcilePolicy.Action.FINISH_ACTIVE_HISTORY,
            TerminalReceiptReconcilePolicy.decide(1, FileTaskHistory.State.RUNNING, FileTaskHistory.State.FINISHED))
    }

    @Test fun duplicateHistoryIdsAreNeverChosenSilently() {
        assertEquals(TerminalReceiptReconcilePolicy.Action.CONFLICT_DUPLICATE_HISTORY_ID,
            TerminalReceiptReconcilePolicy.decide(2, FileTaskHistory.State.RUNNING, FileTaskHistory.State.FINISHED))
    }

    @Test fun conflictingTerminalHistoryIsNeverOverwritten() {
        assertEquals(TerminalReceiptReconcilePolicy.Action.CONFLICT_TERMINAL_STATE,
            TerminalReceiptReconcilePolicy.decide(1, FileTaskHistory.State.FAILED, FileTaskHistory.State.FINISHED))
    }
    @Test fun automaticSchedulingRejectsDuplicateHistoryRows() {
        assertEquals(false, TerminalReceiptReconcilePolicy.canSchedule(
            2, FileTaskHistory.State.FINISHED, FileTaskHistory.State.FINISHED
        ))
    }

    @Test fun automaticSchedulingRejectsConflictingTerminalHistory() {
        assertEquals(false, TerminalReceiptReconcilePolicy.canSchedule(
            1, FileTaskHistory.State.FAILED, FileTaskHistory.State.FINISHED
        ))
    }

    @Test fun automaticSchedulingAllowsMissingHistoryForReceiptRestoration() {
        assertEquals(true, TerminalReceiptReconcilePolicy.canSchedule(
            0, null, FileTaskHistory.State.FINISHED
        ))
    }

    @Test fun automaticSchedulingAllowsMatchingOrActiveHistory() {
        assertEquals(true, TerminalReceiptReconcilePolicy.canSchedule(
            1, FileTaskHistory.State.CANCELLED, FileTaskHistory.State.CANCELLED
        ))
        assertEquals(true, TerminalReceiptReconcilePolicy.canSchedule(
            1, FileTaskHistory.State.RUNNING, FileTaskHistory.State.FINISHED
        ))
    }

}
