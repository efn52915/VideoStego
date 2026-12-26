package com.example.videostego

import android.content.Context
import java.util.UUID

/** Persists the recovery coordinator's retry budget across WorkManager chains and app restarts. */
internal object PersistentRecoveryRetryStateStore {
    private const val PREFS = "persistent_recovery_retry_state_v1"
    private const val KEY_TASKS = "tracked_task_ids"
    private const val PREFIX_COUNT = "count_"
    private const val PREFIX_EXHAUSTED = "exhausted_"
    private const val MAX_TRACKED_TASKS = 2000

    @Synchronized
    fun decide(context: Context, taskId: String, runAttemptCount: Int, retryable: Boolean): PersistentRecoveryRetryPolicy.Decision {
        if (runCatching { UUID.fromString(taskId) }.isFailure) return PersistentRecoveryRetryPolicy.Decision.STOP
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TASKS, emptySet()).orEmpty().toMutableSet()
        if (!retryable) {
            // Exhausted IDs remain individually marked, but no longer occupy one of the
            // bounded slots reserved for tasks that are still consuming retry attempts.
            tracked.remove(taskId)
            prefs.edit()
                .putStringSet(KEY_TASKS, tracked)
                .remove(PREFIX_COUNT + taskId)
                .putBoolean(PREFIX_EXHAUSTED + taskId, true)
                .commit()
            return PersistentRecoveryRetryPolicy.Decision.STOP
        }
        if (!tracked.contains(taskId) && tracked.size >= MAX_TRACKED_TASKS) {
            return PersistentRecoveryRetryPolicy.Decision.STOP
        }

        val persistedCount = prefs.getInt(PREFIX_COUNT + taskId, 0).coerceAtLeast(0)
        val effectiveCount = maxOf(persistedCount, runAttemptCount.coerceAtLeast(0))
        if (effectiveCount >= PersistentRecoveryRetryPolicy.MAX_RETRIES) {
            tracked.remove(taskId)
            prefs.edit()
                .putStringSet(KEY_TASKS, tracked)
                .remove(PREFIX_COUNT + taskId)
                .putBoolean(PREFIX_EXHAUSTED + taskId, true)
                .commit()
            return PersistentRecoveryRetryPolicy.Decision.STOP
        }

        tracked.add(taskId)
        val committed = prefs.edit()
            .putStringSet(KEY_TASKS, tracked)
            .putInt(PREFIX_COUNT + taskId, effectiveCount + 1)
            .putBoolean(PREFIX_EXHAUSTED + taskId, false)
            .commit()
        return if (committed) PersistentRecoveryRetryPolicy.Decision.RETRY
        else PersistentRecoveryRetryPolicy.Decision.STOP
    }

    @Synchronized
    fun isExhausted(context: Context, taskId: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TASKS, emptySet()).orEmpty()
        return prefs.getBoolean(PREFIX_EXHAUSTED + taskId, false) ||
            (taskId !in tracked && tracked.size >= MAX_TRACKED_TASKS)
    }

    /** A deliberate user start/resume receives a fresh retry budget for this exact task ID. */
    @Synchronized
    fun reset(context: Context, taskId: String): Boolean {
        if (runCatching { UUID.fromString(taskId) }.isFailure) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_TASKS, emptySet()).orEmpty()
        // Do not claim that a manual retry was reset when the bounded index has no slot
        // for this task; otherwise the next Worker would immediately stop again.
        if (taskId !in current && current.size >= MAX_TRACKED_TASKS) return false
        val tracked = current.toMutableSet().apply { remove(taskId) }
        return prefs.edit()
            .putStringSet(KEY_TASKS, tracked)
            .remove(PREFIX_COUNT + taskId)
            .remove(PREFIX_EXHAUSTED + taskId)
            .commit()
    }

    @Synchronized
    fun clear(context: Context, taskId: String) {
        if (runCatching { UUID.fromString(taskId) }.isFailure) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tracked = prefs.getStringSet(KEY_TASKS, emptySet()).orEmpty().toMutableSet().apply { remove(taskId) }
        prefs.edit()
            .putStringSet(KEY_TASKS, tracked)
            .remove(PREFIX_COUNT + taskId)
            .remove(PREFIX_EXHAUSTED + taskId)
            .commit()
    }
}
