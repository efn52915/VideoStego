package com.example.videostego

import android.content.Context
import java.util.UUID

/** Small durable pointer to the one foreground task currently owned by the service. */
internal object ForegroundTaskRegistry {
    data class ActiveTask(
        val taskId: String,
        val historyId: Long,
        val isExtract: Boolean,
        val title: String,
        val paused: Boolean = false
    )

    private const val PREFS = "foreground_stego_task_registry_v1"
    private const val KEY_TASK = "task_id"
    private const val KEY_HISTORY = "history_id"
    private const val KEY_EXTRACT = "is_extract"
    private const val KEY_TITLE = "title"
    private const val KEY_PAUSED = "paused"

    /**
     * Persist the complete task pointer before any worker is allowed to run.
     * SharedPreferences.commit() is intentional here: callers must not report a
     * task as safely resumable until the write has reached disk.
     */
    @Synchronized
    fun save(context: Context, task: ActiveTask): Boolean {
        if (!isValidTaskId(task.taskId) || task.historyId <= 0L ||
            task.title.isBlank() || task.title.length > 180) return false
        // A deliberate user start/resume is the only operation that resets a capped
        // recovery budget; background retries never call save().
        if (!PersistentRecoveryRetryStateStore.reset(context, task.taskId)) return false
        val p = prefs(context)
        val committed = p.edit()
            .putString(KEY_TASK, task.taskId)
            .putLong(KEY_HISTORY, task.historyId)
            .putBoolean(KEY_EXTRACT, task.isExtract)
            .putString(KEY_TITLE, task.title)
            .putBoolean(KEY_PAUSED, false)
            .commit()
        if (committed && task.historyId > 0L) {
            // Correlation is diagnostic metadata only. A failure must never block
            // the already-durable task registry or change execution/recovery.
            runCatching { DiagnosticTaskCorrelationStore.link(context, task.taskId, task.historyId) }
        }
        return committed && p.getString(KEY_TASK, null) == task.taskId &&
            p.getLong(KEY_HISTORY, 0L) == task.historyId
    }

    @Synchronized
    fun active(context: Context): ActiveTask? {
        val p = prefs(context)
        val rawId = p.getString(KEY_TASK, null) ?: return null
        if (!isValidTaskId(rawId)) {
            p.edit().clear().commit()
            return null
        }
        val historyId = p.getLong(KEY_HISTORY, 0L)
        val title = p.getString(KEY_TITLE, "文件任务")?.take(180).orEmpty()
        if (historyId <= 0L || title.isBlank()) {
            p.edit().clear().commit()
            return null
        }
        return ActiveTask(
            rawId, historyId, p.getBoolean(KEY_EXTRACT, false), title,
            p.getBoolean(KEY_PAUSED, false)
        )
    }

    /** Persist the user's explicit pause decision before the service shuts down. */
    @Synchronized
    fun markPaused(context: Context, taskId: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_TASK, null) != taskId) return false
        return p.edit().putBoolean(KEY_PAUSED, true).commit() && p.getBoolean(KEY_PAUSED, false)
    }

    @Synchronized
    fun clear(context: Context, taskId: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_TASK, null) != taskId) return true
        return p.edit().clear().commit() && p.getString(KEY_TASK, null) != taskId
    }

    private fun isValidTaskId(taskId: String): Boolean =
        runCatching { UUID.fromString(taskId).toString() == taskId }.getOrDefault(false)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
