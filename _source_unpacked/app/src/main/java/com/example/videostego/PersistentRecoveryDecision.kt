package com.example.videostego

/** Pure recovery gate so stale, paused and recoverable task states stay deterministic. */
internal object PersistentRecoveryDecision {
    enum class Action { CONTINUE, KEEP_PAUSED, EXIT_MISMATCH, CLEAR_TERMINAL, INTERRUPT_MISSING_REQUEST }

    private val terminalStates = setOf("FINISHED", "CANCELLED", "FAILED", "INTERRUPTED")

    /** Only completed/cancelled tasks may discard staged retry inputs during stale-pointer cleanup. */
    fun shouldCleanupArtifacts(historyState: String?): Boolean =
        historyState == "FINISHED" || historyState == "CANCELLED"

    fun decide(
        requestedTaskId: String,
        registeredTaskId: String,
        registryPaused: Boolean,
        historyState: String?,
        hasTaskRecord: Boolean
    ): Action {
        if (requestedTaskId.isBlank() || requestedTaskId != registeredTaskId) return Action.EXIT_MISMATCH
        // A terminal history state wins over a stale pause latch; otherwise the pointer
        // could remain forever even though the task has already completed or failed.
        if (historyState in terminalStates) return Action.CLEAR_TERMINAL
        if (registryPaused || historyState == "PAUSED") return Action.KEEP_PAUSED
        if (!hasTaskRecord) return Action.INTERRUPT_MISSING_REQUEST
        return Action.CONTINUE
    }
}
