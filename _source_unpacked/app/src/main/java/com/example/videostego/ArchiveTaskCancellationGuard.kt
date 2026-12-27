package com.example.videostego

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Prevents an unpersisted queued cancellation (or an ambiguous queue row) from being
 * executed again after process death. The in-memory set is a fast cache; the synchronous
 * SharedPreferences commit is the durable barrier used by recovery and service startup.
 */
internal object ArchiveTaskCancellationGuard {
    private const val PREFS_NAME = "archive_task_cancellation_guard"
    private const val KEY_BLOCKED_IDS = "blocked_ids"
    private const val MAX_BLOCKED_IDS = 10_000
    private val blockedIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    private fun isValidTaskId(taskId: String): Boolean = runCatching {
        java.util.UUID.fromString(taskId).toString() == taskId
    }.getOrDefault(false)

    @Synchronized
    private fun ensureLoaded(context: Context): Boolean {
        if (loaded) return true
        val persisted = try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_BLOCKED_IDS, emptySet()).orEmpty()
        } catch (error: Throwable) {
            DiagnosticLog.wThrottled(
                "ArchiveTaskGuard", "prefs-read", message = "持久化取消保护读取失败，已暂停队列自动执行",
                error = error
            )
            return false
        }
        persisted.filterTo(blockedIds, ::isValidTaskId)
        loaded = true
        return true
    }

    private fun persist(context: Context): Boolean {
        val committed = runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_BLOCKED_IDS, blockedIds.toSet()).commit()
        }.getOrDefault(false)
        if (!committed) {
            DiagnosticLog.wThrottled(
                "ArchiveTaskGuard", "prefs-write", message = "持久化取消保护写入失败；当前进程仍保留内存保护"
            )
        }
        return committed
    }

    @Synchronized
    fun block(context: Context, taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        if (!ensureLoaded(context)) return false
        if (!ArchiveTaskCancellationGuardPolicy.canAdd(blockedIds, taskId, MAX_BLOCKED_IDS)) {
            DiagnosticLog.wThrottled(
                "ArchiveTaskGuard", "capacity", message = "取消保护标记达到安全容量上限；拒绝继续扩大标记集合"
            )
            return false
        }
        if (!blockedIds.add(taskId)) return true
        return persist(context)
    }

    /** Remove tombstones for queue records that no longer exist before accepting new work. */
    @Synchronized
    fun retainOnlyLiveTasks(context: Context, liveTaskIds: Collection<String>): Boolean {
        if (!ensureLoaded(context)) return false
        val live = liveTaskIds.filterTo(HashSet(), ::isValidTaskId)
        val retained = ArchiveTaskCancellationGuardPolicy.retainLive(blockedIds, live)
        if (retained.size == blockedIds.size) return true
        blockedIds.retainAll(retained)
        return persist(context)
    }

    fun isBlocked(context: Context, taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        // Fail closed: if the durable guard cannot be read, do not execute a queued
        // archive item whose cancellation/ambiguity state cannot be established.
        if (!ensureLoaded(context)) return true
        return taskId in blockedIds
    }

    @Synchronized
    fun clear(context: Context, taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        if (!ensureLoaded(context)) return false
        if (!blockedIds.remove(taskId)) return true
        return persist(context)
    }

    /** In-memory single-argument overloads used by unit tests without a Context. */
    @Synchronized
    fun block(taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        if (!ArchiveTaskCancellationGuardPolicy.canAdd(blockedIds, taskId, MAX_BLOCKED_IDS)) return false
        blockedIds.add(taskId)
        return true
    }

    fun isBlocked(taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        return taskId in blockedIds
    }

    @Synchronized
    fun clear(taskId: String): Boolean {
        if (!isValidTaskId(taskId)) return false
        blockedIds.remove(taskId)
        return true
    }
}
