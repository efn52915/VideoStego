package com.example.videostego

/** Pure decision for confirming that the foreground service owns this exact recovery task. */
internal object RecoveryServiceHandoffDecision {
    enum class Action { CONFIRMED, WAIT, BUSY_WITH_OTHER_TASK }

    fun decide(requestedTaskId: String, runtimeRunning: Boolean, runtimeTaskId: String): Action {
        if (!runtimeRunning) return Action.WAIT
        return if (requestedTaskId.isNotBlank() && requestedTaskId == runtimeTaskId) {
            Action.CONFIRMED
        } else {
            Action.BUSY_WITH_OTHER_TASK
        }
    }
}
