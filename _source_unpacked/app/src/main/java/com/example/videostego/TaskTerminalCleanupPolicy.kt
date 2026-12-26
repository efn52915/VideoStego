package com.example.videostego

/** Cleanup is permitted only after a durable terminal history commit is confirmed. */
internal object TaskTerminalCleanupPolicy {
    fun mayCleanup(state: FileTaskHistory.State, historyCommitted: Boolean): Boolean =
        historyCommitted && (state == FileTaskHistory.State.FINISHED || state == FileTaskHistory.State.CANCELLED)

    /** Recovery anchors may be released only after every required durable step is confirmed. */
    fun mayReleaseRecoveryAnchor(
        historyCommitted: Boolean,
        artifactsCleaned: Boolean,
        receiptRequired: Boolean,
        receiptCleared: Boolean
    ): Boolean = historyCommitted && artifactsCleaned && (!receiptRequired || receiptCleared)
}
