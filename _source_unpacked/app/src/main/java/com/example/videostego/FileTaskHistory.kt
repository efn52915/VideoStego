package com.example.videostego

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Persistent, bounded history for process-scoped steganography operations and legacy task records. */
internal class FileTaskHistory(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    // Every instance addresses the same SharedPreferences record set; serialize across instances.
    private val lock = HISTORY_LOCK
    private val cancellationRequests = ConcurrentHashMap.newKeySet<Long>()
    // Thread IDs are runtime-only and may be reused after a process restart. Persist a
    // separate monotonically increasing task ID and keep only the live thread mapping here.
    private val taskIdsByThread = ConcurrentHashMap<Long, Long>()
    private val explicitOutcomeTaskIds = EXPLICIT_OUTCOME_TASK_IDS

    data class Record(
        val id: Long,
        val title: String,
        val threadName: String,
        val startedAt: Long,
        val finishedAt: Long,
        val state: State,
        val progress: Long = 0L,
        val total: Long = 0L,
        val detail: String = "",
        val sessionId: String = PROCESS_SESSION_ID,
        val resultUris: List<String> = emptyList()
    ) {
        val kind: TaskCenterKind
            get() = TaskCenterKind.from(title, threadName)
        val retryable: Boolean
            get() = state == State.PAUSED || state == State.FAILED || state == State.INTERRUPTED
        val metrics: TaskCenterMetrics
            get() = TaskCenterMetrics.calculate(progress, total, startedAt, finishedAt)
        val percent: Int
            get() = metrics.percent
        val ratePerSecond: Long
            get() = metrics.ratePerSecond
        val remainingSeconds: Long?
            get() = metrics.remainingSeconds
    }

    enum class State { QUEUED, RUNNING, PAUSED, FINISHED, FAILED, CANCELLED, INTERRUPTED }

    /** Persist a direct-service archive task in the shared task center before it starts. */
    fun queuedExternal(title: String, threadName: String = "archive_direct_service"): Long = synchronized(lock) {
        val id = nextTaskIdLocked()
        val now = System.currentTimeMillis()
        val records = readLocked().toMutableList()
        records.add(Record(
            id = id, title = title.take(120), threadName = threadName,
            startedAt = now, finishedAt = 0L, state = State.QUEUED,
            detail = "等待归档服务执行"
        ))
        check(writeLockedDurably(records)) { "无法持久化归档任务历史记录" }
        id
    }

    /** Atomically move a persisted service-queue record into RUNNING. */
    fun activateExternal(id: Long): Boolean = synchronized(lock) {
        val records = readLocked().toMutableList()
        val index = records.indexOfLast { it.id == id && it.state == State.QUEUED }
        if (index < 0) return@synchronized false
        records[index] = records[index].copy(
            startedAt = System.currentTimeMillis(), state = State.RUNNING, detail = "正在启动归档引擎"
        )
        writeLockedDurably(records)
    }

    /** Register an Activity-owned long task (for example, video hide/extract) in the same task center. */
    fun beginExternal(title: String): Long = synchronized(lock) {
        val id = nextTaskIdLocked()
        val now = System.currentTimeMillis()
        val records = readLocked().toMutableList()
        records.add(
            Record(
                id = id,
                title = title.take(120),
                threadName = "main_activity",
                startedAt = now,
                finishedAt = 0L,
                state = State.RUNNING,
                detail = "正在启动"
            )
        )
        check(writeLockedDurably(records)) { "无法持久化前台任务历史记录" }
        id
    }

    fun updateExternal(id: Long, progress: Long, total: Long, detail: String = "") = synchronized(lock) {
        if (id <= 0L) return@synchronized
        val records = readLocked().toMutableList()
        val index = records.indexOfLast { it.id == id && it.state == State.RUNNING }
        if (index >= 0) {
            records[index] = records[index].copy(
                progress = progress.coerceAtLeast(0L),
                total = total.coerceAtLeast(0L),
                detail = detail.take(MAX_DETAIL_LENGTH)
            )
            writeLocked(records)
        }
    }

    fun finishExternal(
        id: Long,
        state: State,
        detail: String = "",
        resultUris: List<String> = emptyList(),
        durable: Boolean = true
    ): Boolean = synchronized(lock) {
        if (id <= 0L) return@synchronized false
        val records = readLocked().toMutableList()
        val index = records.indexOfLast { it.id == id && (it.state == State.RUNNING || it.state == State.QUEUED) }
        if (index < 0) return@synchronized false
        val previous = records[index]
        records[index] = previous.copy(
            finishedAt = System.currentTimeMillis(),
            state = if (state == State.RUNNING || state == State.QUEUED) State.FAILED else state,
            progress = if (state == State.FINISHED && previous.total > 0L) previous.total else previous.progress,
            detail = detail.take(MAX_DETAIL_LENGTH),
            resultUris = resultUris.asSequence()
                .filter { it.isNotBlank() && it.length <= FileTaskHistoryStorageCodec.MAX_RESULT_URI_LENGTH }
                .distinct().take(FileTaskHistoryStorageCodec.MAX_RESULT_URIS).toList()
        )
        if (durable) writeLockedDurably(records) else {
            writeLocked(records)
            true
        }
    }

    /** Persist a queue entry before it is started, so queued work is visible in task history. */
    fun queued(thread: Thread) = synchronized(lock) {
        val taskId = nextTaskIdLocked()
        val current = readLocked().toMutableList()
        current.add(
            Record(
                id = taskId,
                title = FileTaskLabels.displayName(thread.name),
                threadName = thread.name,
                startedAt = System.currentTimeMillis(),
                finishedAt = 0L,
                state = State.QUEUED,
                progress = 0L,
                total = 0L,
                detail = "等待前序任务完成"
            )
        )
        check(writeLockedDurably(current)) { "无法持久化排队任务历史记录" }
        taskIdsByThread[thread.id] = taskId
    }

    /** Transition a queued item to active immediately before Thread.start(). */
    fun activate(thread: Thread) = synchronized(lock) {
        val id = taskIdFor(thread)
        val current = readLocked().toMutableList()
        val index = current.indexOfLast { it.id == id && it.state == State.QUEUED }
        if (index >= 0) {
            current[index] = current[index].copy(
                startedAt = System.currentTimeMillis(),
                state = State.RUNNING,
                detail = ""
            )
            check(writeLockedDurably(current)) { "无法持久化任务启动状态" }
        }
    }

    fun cancelQueued(thread: Thread, reason: String = "任务在开始前被取消") = synchronized(lock) {
        val id = taskIdFor(thread)
        val current = readLocked().toMutableList()
        val index = current.indexOfLast { it.id == id && it.state == State.QUEUED }
        if (index >= 0) {
            current[index] = current[index].copy(
                finishedAt = System.currentTimeMillis(),
                state = State.CANCELLED,
                detail = reason.take(MAX_DETAIL_LENGTH)
            )
            check(writeLockedDurably(current)) { "无法持久化排队任务取消状态" }
        }
        cancellationRequests.remove(id)
    }

    fun requestCancellation(thread: Thread) {
        cancellationRequests.add(taskIdFor(thread))
    }

    fun recordFor(thread: Thread): Record? = synchronized(lock) {
        val id = taskIdsByThread[thread.id] ?: return@synchronized null
        readLocked().lastOrNull { it.id == id }
    }

    private fun taskIdFor(thread: Thread): Long = taskIdsByThread[thread.id] ?: thread.id

    private fun nextTaskIdLocked(): Long {
        val previous = maxOf(
            preferences.getLong(KEY_LAST_TASK_ID, 0L),
            readLocked().maxOfOrNull { it.id } ?: 0L
        )
        val next = maxOf(System.currentTimeMillis(), previous + 1L)
        check(preferences.edit().putLong(KEY_LAST_TASK_ID, next).commit()) { "无法持久化任务编号" }
        return next
    }

    /** Persist a coarse-grained progress snapshot for long-running operations. */
    fun updateProgress(thread: Thread, progress: Long, total: Long, detail: String = "") = synchronized(lock) {
        updateRunningLocked(taskIdFor(thread)) { it.copy(
            progress = progress.coerceAtLeast(0L),
            total = total.coerceAtLeast(0L),
            detail = detail.take(MAX_DETAIL_LENGTH)
        ) }
    }

    /** Explicit failure outcome for workers whose exceptions are handled by their own catch blocks. */
    fun failed(thread: Thread, reason: String) = synchronized(lock) {
        val id = taskIdFor(thread)
        explicitOutcomeTaskIds.add(id)
        updateRunningLocked(id, durable = true) { it.copy(
            finishedAt = System.currentTimeMillis(),
            state = State.FAILED,
            detail = reason.take(MAX_DETAIL_LENGTH)
        ) }
        cancellationRequests.remove(taskIdFor(thread))
    }

    /** Explicit success outcome; ordinary thread completion remains FINISHED when outcome is unknown. */
    fun succeeded(thread: Thread, detail: String = "") = synchronized(lock) {
        val id = taskIdFor(thread)
        explicitOutcomeTaskIds.add(id)
        updateRunningLocked(id, durable = true) { it.copy(
            finishedAt = System.currentTimeMillis(),
            state = State.FINISHED,
            progress = if (it.total > 0L) it.total else it.progress,
            detail = detail.take(MAX_DETAIL_LENGTH)
        ) }
        cancellationRequests.remove(taskIdFor(thread))
    }

    private fun updateRunningLocked(
        id: Long,
        durable: Boolean = false,
        transform: (Record) -> Record
    ): Boolean {
        val records = readLocked().toMutableList()
        val index = records.indexOfLast { it.id == id && it.state == State.RUNNING }
        if (index < 0) return false
        records[index] = transform(records[index])
        return if (durable) writeLockedDurably(records) else {
            writeLocked(records)
            true
        }
    }

    fun finished(thread: Thread) = synchronized(lock) {
        val current = readLocked().toMutableList()
        val taskId = taskIdFor(thread)
        if (explicitOutcomeTaskIds.remove(taskId)) {
            cancellationRequests.remove(taskId)
            return@synchronized
        }
        val index = current.indexOfLast { it.id == taskId && it.state == State.RUNNING }
        if (index >= 0) {
            val previous = current[index]
            val cancellationWasRequested = cancellationRequests.remove(taskId)
            val cancelled = thread.isInterrupted || cancellationWasRequested
            current[index] = previous.copy(
                finishedAt = System.currentTimeMillis(),
                state = if (cancelled) State.CANCELLED else State.FINISHED
            )
            check(writeLockedDurably(current)) { "无法持久化任务最终状态" }
        } else {
            // Do not overwrite an explicit FAILED/SUCCEEDED result when the managed
            // worker wrapper reports completion after the task body has returned.
            cancellationRequests.remove(taskId)
        }
    }

    fun forgetThread(thread: Thread) {
        taskIdsByThread.remove(thread.id)?.let { explicitOutcomeTaskIds.remove(it) }
    }

    /** Called when the file manager is opened again; a previously running thread cannot survive process death. */
    fun recoverOrphanedTasks(protectedTaskIds: Set<Long> = emptySet()) = synchronized(lock) {
        val previous = readLocked()
        val current = previous.map { record ->
            if ((record.state == State.RUNNING || record.state == State.QUEUED) &&
                record.sessionId != PROCESS_SESSION_ID && record.id !in protectedTaskIds) record.copy(
                finishedAt = System.currentTimeMillis(),
                state = State.INTERRUPTED,
                detail = if (record.state == State.QUEUED) "应用退出时任务仍在排队" else record.detail
            ) else record
        }
        if (current != previous) check(writeLockedDurably(current)) { "无法持久化孤立任务恢复结果" }
    }

    fun records(): List<Record> = synchronized(lock) { readLocked().sortedByDescending { it.startedAt } }

    fun clearFinished(protectedTaskIds: Set<Long> = emptySet()) = synchronized(lock) {
        check(writeLockedDurably(readLocked().filter {
            it.state == State.RUNNING || it.state == State.QUEUED || it.id in protectedTaskIds
        })) { "无法持久化任务历史清理结果" }
    }

    /** Confirm a matching terminal row and recover receipt metadata lost after a partial commit. */
    fun confirmTerminalFromReceipt(
        id: Long,
        state: State,
        detail: String,
        resultUris: List<String>
    ): Boolean = synchronized(lock) {
        if (id <= 0L || (state != State.FINISHED && state != State.CANCELLED)) return@synchronized false
        val records = readLocked().toMutableList()
        val matches = records.withIndex().filter { it.value.id == id }
        val match = matches.singleOrNull() ?: return@synchronized false
        val previous = match.value
        if (previous.state != state) return@synchronized false
        val mergedUris = (previous.resultUris.asSequence() + resultUris.asSequence())
            .filter { it.isNotBlank() && it.length <= FileTaskHistoryStorageCodec.MAX_RESULT_URI_LENGTH }
            .distinct().take(FileTaskHistoryStorageCodec.MAX_RESULT_URIS).toList()
        val recoveredDetail = previous.detail.ifBlank { detail.take(MAX_DETAIL_LENGTH) }
        if (mergedUris == previous.resultUris && recoveredDetail == previous.detail) return@synchronized true
        records[match.index] = previous.copy(detail = recoveredDetail, resultUris = mergedUris)
        writeLockedDurably(records)
    }

    /** Restore a minimal terminal history row when its durable receipt outlived bounded history. */
    fun restoreTerminalFromReceipt(
        id: Long,
        state: State,
        detail: String,
        resultUris: List<String>
    ): Boolean = synchronized(lock) {
        if (id <= 0L || (state != State.FINISHED && state != State.CANCELLED)) return@synchronized false
        val records = readLocked().toMutableList()
        if (records.any { it.id == id }) return@synchronized false
        val now = System.currentTimeMillis()
        records.add(Record(
            id = id,
            title = if (state == State.FINISHED) "已恢复的完成任务" else "已恢复的取消任务",
            threadName = "terminal_receipt_recovered",
            startedAt = now,
            finishedAt = now,
            state = state,
            detail = ("任务历史记录曾缺失，已根据终态回执恢复；原始时间不可用，当前时间为恢复时间。 " + detail).take(MAX_DETAIL_LENGTH),
            resultUris = resultUris.asSequence()
                .filter { it.isNotBlank() && it.length <= FileTaskHistoryStorageCodec.MAX_RESULT_URI_LENGTH }
                .distinct().take(FileTaskHistoryStorageCodec.MAX_RESULT_URIS).toList()
        ))
        val committed = writeLockedDurably(records)
        if (committed) preferences.edit().putLong(KEY_LAST_TASK_ID, maxOf(preferences.getLong(KEY_LAST_TASK_ID, 0L), id)).commit()
        committed
    }

    /** Remove selected terminal records only; receipt-linked tasks remain until cleanup is resolved. */
    fun removeTerminal(ids: Set<Long>, protectedTaskIds: Set<Long> = emptySet()): Int = synchronized(lock) {
        if (ids.isEmpty()) return@synchronized 0
        val current = readLocked()
        val retained = current.filterNot { it.id in ids && it.state.isTerminal() && it.id !in protectedTaskIds }
        val removed = current.size - retained.size
        if (removed > 0 && !writeLockedDurably(retained)) return@synchronized 0
        removed
    }

    private fun readLocked(): List<Record> {
        val raw = preferences.getString(KEY_RECORDS, null) ?: return emptyList()
        val decoded = FileTaskHistoryStorageCodec.decode(raw)
        if (decoded == null) {
            if (!preferences.contains(KEY_CORRUPT_BACKUP)) {
                preferences.edit().putString(KEY_CORRUPT_BACKUP, raw).commit()
            }
            preferences.edit().putString(KEY_RECORDS, "[]")
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).commit()
            return emptyList()
        }
        if (preferences.getInt(KEY_SCHEMA_VERSION, 0) < CURRENT_SCHEMA_VERSION) {
            preferences.edit()
                .putString(KEY_RECORDS, FileTaskHistoryStorageCodec.encode(decoded))
                .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).commit()
        }
        return decoded
    }

    private fun writeLocked(records: List<Record>) {
        preferences.edit()
            .putString(KEY_RECORDS, FileTaskHistoryStorageCodec.encode(records))
            .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
    }

    /** Synchronous terminal-state commit used only for explicit safe-pause recovery. */
    private fun writeLockedDurably(records: List<Record>): Boolean =
        preferences.edit().putString(KEY_RECORDS, FileTaskHistoryStorageCodec.encode(records)).putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).commit()

    companion object {
        private val HISTORY_LOCK = Any()
        private val EXPLICIT_OUTCOME_TASK_IDS = ConcurrentHashMap.newKeySet<Long>()
        private const val PREFS_NAME = "file_task_history"
        private const val KEY_RECORDS = "records"
        private const val KEY_LAST_TASK_ID = "last_task_id"
        private const val KEY_SCHEMA_VERSION = "records_schema_version"
        private const val KEY_CORRUPT_BACKUP = "records_corrupt_backup"
        private const val CURRENT_SCHEMA_VERSION = 1
        private const val MAX_DETAIL_LENGTH = 240
        private val PROCESS_SESSION_ID: String = UUID.randomUUID().toString()
    }
}

internal object FileTaskLabels {
    fun displayName(threadName: String): String {
        val name = threadName.lowercase(Locale.ROOT)
        return when {
            "sha256" in name -> "计算 SHA-256"
            "rar5" in name -> "已停用的 RAR 创建任务"
            "rar-integrity" in name -> "RAR 完整性测试"
            "rar" in name -> "RAR 解压/浏览"
            "7z-integrity" in name -> "7Z 完整性测试"
            "7z-create" in name -> "创建 7Z 压缩包"
            "7z-selective" in name -> "7Z 选择性解压"
            "7z" in name -> "7Z 解压/浏览"
            "zip-integrity" in name -> "ZIP 完整性测试"
            "zip-edit" in name -> "编辑 ZIP 条目"
            "zip-selective" in name -> "ZIP 选择性解压"
            "zip" in name || "unzip" in name -> "ZIP 压缩/解压"
            "tar-integrity" in name -> "TAR 完整性测试"
            "tar" in name -> "TAR 解压/浏览"
            "copy" in name -> "复制文件"
            "move" in name -> "移动文件"
            "delete" in name -> "删除文件"
            "rename" in name || "batch-rename" in name -> "重命名文件"
            "hide" in name -> "隐藏/取消隐藏文件"
            "properties" in name -> "计算文件属性"
            else -> "文件操作"
        }
    }
}


/** App-internal control actions shared by the stego workspace and the task center. */
internal object AppTaskControl {
    const val ACTION_CANCEL_STEGO_TASK = "com.example.videostego.action.CANCEL_STEGO_TASK"
    const val ACTION_PAUSE_STEGO_TASK = "com.example.videostego.action.PAUSE_STEGO_TASK"
}
