package com.example.videostego

/** Pure rules for reconciling the archive queue journal with its shared task-history row. */
internal object ArchiveQueueHistoryReconcilePolicy {
    fun terminalState(queueStatus: String): FileTaskHistory.State? = when (queueStatus) {
        "finished" -> FileTaskHistory.State.FINISHED
        "failed" -> FileTaskHistory.State.FAILED
        "cancelled" -> FileTaskHistory.State.CANCELLED
        "interrupted" -> FileTaskHistory.State.INTERRUPTED
        else -> null
    }

    fun needsTerminalHistoryCommit(
        queueStatus: String,
        matchingHistoryCount: Int,
        historyState: FileTaskHistory.State?
    ): Boolean {
        if (terminalState(queueStatus) == null || matchingHistoryCount != 1) return false
        return historyState == FileTaskHistory.State.QUEUED || historyState == FileTaskHistory.State.RUNNING
    }
}
