package com.example.videostego

/** Pure decision policy for reconciling a durable terminal receipt with bounded task history. */
internal object TerminalReceiptReconcilePolicy {
    enum class Action {
        MATCHED,
        RESTORE_MISSING_HISTORY,
        FINISH_ACTIVE_HISTORY,
        CONFLICT_DUPLICATE_HISTORY_ID,
        CONFLICT_TERMINAL_STATE
    }

    fun decide(
        matchingHistoryCount: Int,
        historyState: FileTaskHistory.State?,
        receiptState: FileTaskHistory.State
    ): Action {
        if (receiptState != FileTaskHistory.State.FINISHED && receiptState != FileTaskHistory.State.CANCELLED) {
            return Action.CONFLICT_TERMINAL_STATE
        }
        if (matchingHistoryCount > 1) return Action.CONFLICT_DUPLICATE_HISTORY_ID
        if (matchingHistoryCount == 0 || historyState == null) return Action.RESTORE_MISSING_HISTORY
        return when (historyState) {
            receiptState -> Action.MATCHED
            FileTaskHistory.State.RUNNING, FileTaskHistory.State.QUEUED -> Action.FINISH_ACTIVE_HISTORY
            FileTaskHistory.State.PAUSED,
            FileTaskHistory.State.FAILED,
            FileTaskHistory.State.INTERRUPTED,
            FileTaskHistory.State.FINISHED,
            FileTaskHistory.State.CANCELLED -> Action.CONFLICT_TERMINAL_STATE
        }
    }

    /** Only these states are unambiguous enough for automatic or manual cleanup scheduling. */
    fun canSchedule(
        matchingHistoryCount: Int,
        historyState: FileTaskHistory.State?,
        receiptState: FileTaskHistory.State
    ): Boolean = when (decide(matchingHistoryCount, historyState, receiptState)) {
        Action.MATCHED, Action.RESTORE_MISSING_HISTORY, Action.FINISH_ACTIVE_HISTORY -> true
        Action.CONFLICT_DUPLICATE_HISTORY_ID, Action.CONFLICT_TERMINAL_STATE -> false
    }
}
