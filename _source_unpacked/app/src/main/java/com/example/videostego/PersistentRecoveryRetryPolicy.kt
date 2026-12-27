package com.example.videostego

/** Bounded retry policy for the recovery coordinator (not for the task's own checkpoint workers). */
internal object PersistentRecoveryRetryPolicy {
    const val MAX_RETRIES = 5

    enum class Decision { RETRY, STOP }

    /** WorkManager runAttemptCount starts at zero; five retries means at most six executions. */
    fun decide(runAttemptCount: Int, retryable: Boolean): Decision =
        if (retryable && runAttemptCount in 0 until MAX_RETRIES) Decision.RETRY else Decision.STOP
}
