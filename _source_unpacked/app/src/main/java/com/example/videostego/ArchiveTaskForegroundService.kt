package com.example.videostego

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.work.Data
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Owns durable archive queue execution in a service-scoped IO coroutine. */
class ArchiveTaskForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val draining = AtomicBoolean(false)
    @Volatile private var activeHistoryId: Long = 0L
    @Volatile private var activeThread: Thread? = null
    @Volatile private var cancelRequested = false
    @Volatile private var latestTitle = "压缩 / 解压"
    @Volatile private var latestPercent = 0
    @Volatile private var latestDetail = "等待归档任务"
    @Volatile private var latestStartId = 0
    @Volatile private var lastProgressPersistAt = 0L
    @Volatile private var lastProgressPersistPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                // Cancellation can arrive after the service was stopped or its process was
                // reclaimed. Promote immediately so Android accepts this command on API 26+.
                startForeground(NOTIFICATION_ID, notification("正在处理取消请求", latestPercent, true))
                val historyId = intent.getLongExtra(EXTRA_HISTORY_ID, 0L)
                serviceScope.launch { cancel(historyId) }
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ALL -> {
                startForeground(NOTIFICATION_ID, notification("正在取消归档队列", latestPercent, true))
                serviceScope.launch { cancelAll() }
                return START_NOT_STICKY
            }
            ACTION_CANCEL_BATCH -> {
                startForeground(NOTIFICATION_ID, notification("正在取消所选归档任务", latestPercent, true))
                val ids = intent.getLongArrayExtra(EXTRA_HISTORY_IDS)?.toSet().orEmpty()
                serviceScope.launch { cancelBatch(ids) }
                return START_NOT_STICKY
            }
            ACTION_ENQUEUE, null -> {
                startForeground(NOTIFICATION_ID, notification("正在启动归档任务", 0, true))
                drainQueue(startId)
                return START_STICKY
            }
            else -> {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun drainQueue(startId: Int) {
        if (!draining.compareAndSet(false, true)) return
        runCatching { PersistentArchiveTaskRecoveryWorker.schedule(applicationContext) }
        serviceScope.launch {
            try {
                // Reconcile every time the queue is re-entered. The in-process execution
                // guard excludes live tasks, while stale/terminal rows are repaired.
                ArchiveBatchCommitStore.reconcile(applicationContext)
                recoverInterruptedRecords()
                while (true) {
                    val item = ArchiveDirectQueueStore.all(applicationContext).firstOrNull {
                        it.status == "queued" && !ArchiveTaskCancellationGuard.isBlocked(applicationContext, it.id)
                    } ?: break
                    // Publish the active ID before transitioning history so a cancel arriving
                    // in this narrow window cannot mistake the task for an idle queued item.
                    cancelRequested = false
                    activeThread = Thread.currentThread()
                    activeHistoryId = item.historyId
                    val historyMatches = taskHistory().records().filter { it.id == item.historyId }
                    if (historyMatches.size != 1) {
                        ArchiveTaskCancellationGuard.block(applicationContext, item.id)
                        DiagnosticCenter.record(
                            applicationContext, "归档队列", "任务历史编号缺失或重复，已禁止自动执行",
                            "taskId=${item.id}; historyId=${item.historyId}; rows=${historyMatches.size}; inputPreserved=true",
                            severity = "ERROR"
                        )
                        activeHistoryId = 0L
                        activeThread = null
                        continue
                    }
                    if (!ArchiveTaskExecutionGuard.tryAcquire(item.id)) {
                        activeHistoryId = 0L
                        activeThread = null
                        continue
                    }
                    val claimed = runCatching {
                        ArchiveDirectQueueStore.claimQueued(applicationContext, item.id)
                    }.getOrElse { error ->
                        DiagnosticCenter.record(
                            applicationContext, "归档队列", "无法安全领取排队任务，已停止本轮队列执行",
                            "taskId=${item.id}; historyId=${item.historyId}; error=${error.message}", error, "ERROR"
                        )
                        false
                    }
                    if (!claimed) {
                        ArchiveTaskExecutionGuard.release(item.id)
                        val currentStatus = ArchiveDirectQueueStore.findByTaskId(applicationContext, item.id)?.status
                        activeHistoryId = 0L
                        activeThread = null
                        Thread.interrupted()
                        if (currentStatus == "queued") break
                        continue
                    }
                    if (!taskHistory().activateExternal(item.historyId)) {
                        val matchingHistory = taskHistory().records().filter { it.id == item.historyId }
                        val historyRecord = matchingHistory.singleOrNull()
                        if (matchingHistory.size == 1 && historyRecord?.state?.isTerminal() == true) {
                            val queueStatus = when (historyRecord.state) {
                                FileTaskHistory.State.FINISHED -> "finished"
                                FileTaskHistory.State.CANCELLED -> "cancelled"
                                FileTaskHistory.State.FAILED -> "failed"
                                else -> "interrupted"
                            }
                            val queueSaved = runCatching {
                                ArchiveDirectQueueStore.saveResult(
                                    applicationContext, item.id, queueStatus, error = historyRecord.detail
                                )
                            }.getOrDefault(false)
                            if (queueSaved && (queueStatus == "finished" || queueStatus == "cancelled")) {
                                ArchiveSourceManifestStore.delete(
                                    applicationContext,
                                    item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                                )
                            }
                        } else {
                            if (historyRecord?.state == FileTaskHistory.State.RUNNING) {
                                taskHistory().finishExternal(
                                    item.historyId, FileTaskHistory.State.INTERRUPTED,
                                    "任务历史状态无法安全激活，已阻止重复执行。可在任务中心检查后重试。",
                                    durable = true
                                )
                            }
                            runCatching {
                                ArchiveDirectQueueStore.saveResult(
                                    applicationContext, item.id, "interrupted",
                                    error = "任务历史状态无法安全激活，已阻止重复执行"
                                )
                            }
                        }
                        ArchiveTaskExecutionGuard.release(item.id)
                        activeHistoryId = 0L
                        activeThread = null
                        Thread.interrupted()
                        continue
                    }
                    latestTitle = item.input.getString(PersistentFileTaskWorker.KEY_OPERATION)?.let(::operationTitle) ?: "压缩 / 解压"
                    val diagnosticTaskId = item.id
                    val diagnosticOperation = item.input.getString(PersistentFileTaskWorker.KEY_OPERATION) ?: "归档操作"
                    val diagnosticStartedAt = android.os.SystemClock.elapsedRealtime()
                    DiagnosticCenter.taskStart(
                        applicationContext, diagnosticTaskId, diagnosticOperation,
                        "historyId=${item.historyId}; execution=archive-foreground-service"
                    )
                    DiagnosticCenter.taskStage(
                        applicationContext, diagnosticTaskId, diagnosticOperation,
                        "服务接管", "正在初始化归档引擎"
                    )
                    latestPercent = 0
                    latestDetail = "正在初始化归档引擎"
                    ArchiveTaskRuntime.begin(latestTitle, latestDetail, item.historyId)
                    lastProgressPersistAt = 0L
                    lastProgressPersistPercent = -1
                    getSystemService(NotificationManager::class.java).notify(
                        NOTIFICATION_ID, notification("$latestTitle · 正在准备", 0, true)
                    )
                    PersistentTaskDiagnosticJournal.record(applicationContext, java.util.UUID.fromString(item.id), "直接归档服务开始执行", "historyId=${item.historyId}; operation=${item.input.getString(PersistentFileTaskWorker.KEY_OPERATION)}")
                    try {
                        val publishParent = item.input.getString(PersistentFileTaskWorker.KEY_PUBLISH_TO_PARENT)
                        if (!publishParent.isNullOrBlank()) {
                            val recovered = ArchiveExtractionPublisher.recover(java.io.File(publishParent))
                            if (recovered > 0) DiagnosticCenter.record(
                                applicationContext, "解压恢复", "已回滚上次中断的解压发布",
                                "taskId=${item.id}; target=$publishParent; removed=$recovered", severity = "WARN"
                            )
                        }
                        val executed = executeWithRetries(item)
                        val outcome = if (!publishParent.isNullOrBlank()) {
                            val published = ArchiveExtractionPublisher.publish(java.io.File(executed.outputPath), java.io.File(publishParent))
                            executed.copy(outputPath = publishParent, detail = "${executed.detail}；已发布 $published 项到目标目录")
                        } else executed
                        val resultUri = runCatching {
                            androidx.core.content.FileProvider.getUriForFile(
                                applicationContext, "${packageName}.fileprovider", java.io.File(outcome.outputPath)
                            ).toString()
                        }.getOrNull()
                        val terminalDetail = "${outcome.detail}；${outcome.entryCount} 项；${formatSize(outcome.bytes)}；输出：${outcome.outputPath}"
                        val historyCommitted = item.historyId <= 0L || taskHistory().finishExternal(
                            item.historyId, FileTaskHistory.State.FINISHED,
                            terminalDetail, resultUris = listOfNotNull(resultUri), durable = true
                        )
                        val queueCommitted = runCatching {
                            ArchiveDirectQueueStore.saveResult(
                                applicationContext, item.id, "finished", outcome.entryCount, outcome.bytes,
                                failedEntries = outcome.failedEntries
                            )
                        }.getOrDefault(false)
                        if (historyCommitted && queueCommitted) {
                            val batchId = item.input.getString(ArchiveBatchCommitStore.key())
                            if (!batchId.isNullOrBlank()) {
                                if (outcome.failedEntries.isEmpty()) {
                                    ArchiveBatchCommitStore.commitIfAllFinished(applicationContext, batchId)
                                } else {
                                    ArchiveBatchCommitStore.abort(applicationContext, batchId, "归档存在失败条目")
                                }
                            }
                            ArchiveSourceManifestStore.delete(
                                applicationContext,
                                item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                            )
                        } else {
                            DiagnosticCenter.record(
                                applicationContext, "归档任务", "输出已生成，终态记录待恢复对账",
                                "taskId=${item.id}; historyId=${item.historyId}; historyCommitted=$historyCommitted; queueCommitted=$queueCommitted; sourceManifestPreserved=true",
                                severity = "WARN"
                            )
                        }
                        PersistentTaskDiagnosticJournal.record(applicationContext, java.util.UUID.fromString(item.id), "直接归档服务执行成功", outcome.detail)
                        DiagnosticCenter.taskStage(
                            applicationContext, diagnosticTaskId, diagnosticOperation,
                            "结果提交", "entries=${outcome.entryCount}; bytes=${outcome.bytes}"
                        )
                        DiagnosticCenter.taskPerformance(
                            applicationContext, diagnosticTaskId, diagnosticOperation,
                            android.os.SystemClock.elapsedRealtime() - diagnosticStartedAt,
                            outcome.bytes, outcome.entryCount
                        )
                        DiagnosticCenter.taskFinish(
                            applicationContext, diagnosticTaskId, diagnosticOperation,
                            if (outcome.failedEntries.isNotEmpty()) "部分失败" else "成功", diagnosticStartedAt
                        )
                        ArchiveTaskRuntime.finish(latestTitle, terminalDetail, success = true, cancelled = false)
                    } catch (error: Throwable) {
                        item.input.getString(ArchiveBatchCommitStore.key())?.let {
                            ArchiveBatchCommitStore.abort(applicationContext, it, error.message ?: "归档任务失败")
                        }
                        val cancelled = cancelRequested || Thread.currentThread().isInterrupted ||
                            ArchiveTaskCancellationPolicy.isCancellation(error)
                        val state = if (cancelled) FileTaskHistory.State.CANCELLED else FileTaskHistory.State.FAILED
                        val message = if (cancelled) "任务已取消" else "任务失败：${(error.message ?: error.javaClass.simpleName).take(240)}"
                        val historyCommitted = item.historyId <= 0L ||
                            taskHistory().finishExternal(item.historyId, state, message, durable = true)
                        val queueCommitted = runCatching {
                            ArchiveDirectQueueStore.saveResult(
                                applicationContext, item.id, if (cancelled) "cancelled" else "failed",
                                error = message
                            )
                        }.getOrDefault(false)
                        if (cancelled && historyCommitted && queueCommitted) {
                            ArchiveSourceManifestStore.delete(
                                applicationContext,
                                item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                            )
                        }
                        // Failed jobs keep the source manifest for an explicit task-center retry.
                        PersistentTaskDiagnosticJournal.record(
                            applicationContext, java.util.UUID.fromString(item.id),
                            if (cancelled) "直接归档服务执行取消" else "直接归档服务执行失败",
                            "${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}"
                        )
                        DiagnosticCenter.taskFinish(
                            applicationContext, diagnosticTaskId, diagnosticOperation,
                            if (cancelled) "取消" else "失败", diagnosticStartedAt, error
                        )
                        ArchiveTaskRuntime.finish(latestTitle, message, success = false, cancelled = cancelled)
                    } finally {
                        ArchiveTaskExecutionGuard.release(item.id)
                        activeHistoryId = 0L
                        activeThread = null
                        cancelRequested = false
                        // Clear the interrupt bit before the next queued operation starts.
                        Thread.interrupted()
                    }
                }
            } finally {
                draining.set(false)
                val stillQueued = ArchiveDirectQueueStore.all(applicationContext).any {
                    it.status == "queued" && !ArchiveTaskCancellationGuard.isBlocked(applicationContext, it.id)
                }
                if (stillQueued) drainQueue(startId)
                else {
                    if (PersistentArchiveTaskRecoveryWorker.hasPendingWork(applicationContext)) {
                        runCatching { PersistentArchiveTaskRecoveryWorker.schedule(applicationContext) }
                    } else {
                        runCatching { PersistentArchiveTaskRecoveryWorker.cancel(applicationContext) }
                    }
                    if (stopSelfResult(latestStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        }
    }

    private suspend fun executeWithRetries(item: ArchiveDirectQueueStore.Item): ArchiveTaskExecutor.Outcome {
        var attempt = 0
        while (true) {
            try {
                return ArchiveTaskExecutor.executeCancellable(
                    applicationContext,
                    item.input,
                    isCancelled = { cancelRequested || Thread.currentThread().isInterrupted },
                    onProgress = { percent, detail, done, total ->
                        // 单调非降：若新进度更高或已达终态，则前进；否则保持旧值，防止阶段切换时进度回退。
                        val effective = if (percent >= 100 || percent > latestPercent) percent else latestPercent
                        latestPercent = effective
                        latestDetail = detail
                        ArchiveTaskRuntime.update(latestTitle, detail, effective, done, total)
                        val now = android.os.SystemClock.elapsedRealtime()
                        val shouldPublish = effective >= 100 ||
                            effective != lastProgressPersistPercent ||
                            now - lastProgressPersistAt >= PROGRESS_PUBLISH_INTERVAL_MS
                        if (shouldPublish) {
                            lastProgressPersistAt = now
                            lastProgressPersistPercent = effective
                            if (item.historyId > 0L) {
                                taskHistory().updateExternal(item.historyId, done, total, detail)
                            }
                            getSystemService(NotificationManager::class.java).notify(
                                NOTIFICATION_ID, notification("$latestTitle · $effective%", effective, false)
                            )
                        }
                    }
                )
            } catch (error: Throwable) {
                if (attempt >= MAX_AUTOMATIC_RETRIES || !TaskFailurePolicy.isRetryable(error) || cancelRequested) throw error
                attempt++
                val detail = "检测到临时 I/O 错误，正在重试（$attempt/$MAX_AUTOMATIC_RETRIES）：${error.message ?: error.javaClass.simpleName}"
                latestDetail = detail
                latestPercent = 0
                val previous = taskHistory().records().firstOrNull { it.id == item.historyId }
                if (previous != null) taskHistory().updateExternal(item.historyId, 0L, previous.total, detail)
                getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID, notification(detail, 0, true)
                )
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, java.util.UUID.fromString(item.id), "归档任务临时错误重试",
                    "attempt=$attempt/$MAX_AUTOMATIC_RETRIES; ${error.javaClass.name}: ${error.message}"
                )
                DiagnosticCenter.taskStage(
                    applicationContext, item.id,
                    item.input.getString(PersistentFileTaskWorker.KEY_OPERATION) ?: "归档操作",
                    "自动重试", "attempt=$attempt/$MAX_AUTOMATIC_RETRIES; ${error.javaClass.simpleName}"
                )
                try {
                    delay(250L * attempt)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                }
            }
        }
    }

    /**
     * Reconcile the durable queue journal with the shared task history.
     * They are written independently, so a process death between the two writes
     * must not turn an already-finished task into a false interruption or leave
     * a terminal queue item displayed as RUNNING forever.
     */
    private fun recoverInterruptedRecords() {
        ArchiveDirectQueueStore.all(applicationContext).forEach { item ->
            val history = taskHistory()
            when (item.status) {
                "running" -> {
                    if (ArchiveTaskExecutionGuard.isActive(item.id)) return@forEach
                    val matchingHistory = history.records().filter { it.id == item.historyId }
                    val existing = matchingHistory.singleOrNull()
                    if (matchingHistory.size > 1) {
                        PersistentTaskDiagnosticJournal.record(
                            applicationContext, java.util.UUID.fromString(item.id),
                            "直接归档队列历史编号冲突", "historyId=${item.historyId}; rows=${matchingHistory.size}; queueRecordPreserved=true"
                        )
                    } else if (existing?.state?.isTerminal() == true) {
                        // The history terminal commit may have reached disk just before
                        // the queue journal update failed. Trust that durable outcome;
                        // never downgrade a completed task to INTERRUPTED.
                        val terminalStatus = when (existing.state) {
                            FileTaskHistory.State.FINISHED -> "finished"
                            FileTaskHistory.State.CANCELLED -> "cancelled"
                            FileTaskHistory.State.FAILED -> "failed"
                            else -> "interrupted"
                        }
                        val queueSaved = runCatching {
                            ArchiveDirectQueueStore.saveResult(
                                applicationContext, item.id, terminalStatus,
                                item.entryCount, item.bytes, existing.detail, item.failedEntries
                            )
                        }.getOrDefault(false)
                        if (queueSaved && (existing.state == FileTaskHistory.State.FINISHED || existing.state == FileTaskHistory.State.CANCELLED)) {
                            ArchiveSourceManifestStore.delete(
                                applicationContext,
                                item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                            )
                        }
                        PersistentTaskDiagnosticJournal.record(
                            applicationContext, java.util.UUID.fromString(item.id),
                            "直接归档队列与历史终态对账",
                            "historyId=${item.historyId}; historyState=${existing.state}; queueStatus=$terminalStatus; queueSaved=$queueSaved"
                        )
                    } else {
                        val reason = "应用进程在归档任务执行期间结束；为避免重复覆盖输出，未自动重放。可在任务中心重试。"
                        val queueSaved = runCatching {
                            ArchiveDirectQueueStore.saveResult(applicationContext, item.id, "interrupted", error = reason)
                        }.getOrDefault(false)
                        val historySaved = history.finishExternal(
                            item.historyId, FileTaskHistory.State.INTERRUPTED,
                            reason + if (queueSaved) "" else "（队列状态写回失败，已保留任务数据）",
                            durable = true
                        )
                        PersistentTaskDiagnosticJournal.record(
                            applicationContext, java.util.UUID.fromString(item.id),
                            "直接归档任务进程中断",
                            "任务未自动重放，保留输入以供重试；queueSaved=$queueSaved; historySaved=$historySaved"
                        )
                    }
                }
                "finished", "failed", "cancelled", "interrupted" -> {
                    val state = when (item.status) {
                        "finished" -> FileTaskHistory.State.FINISHED
                        "failed" -> FileTaskHistory.State.FAILED
                        "cancelled" -> FileTaskHistory.State.CANCELLED
                        else -> FileTaskHistory.State.INTERRUPTED
                    }
                    val detail = when (item.status) {
                        "finished" -> "归档任务已完成；${item.entryCount} 项；${formatSize(item.bytes)}"
                        "cancelled" -> item.error.ifBlank { "任务已取消" }
                        "interrupted" -> item.error.ifBlank { "任务中断，未自动重放；可手动重试" }
                        else -> item.error.ifBlank { "归档任务失败，但详细错误记录缺失" }
                    }
                    // Reconcile the two durable journals without overwriting a conflicting
                    // terminal result or choosing arbitrarily among duplicate history IDs.
                    val matchingHistory = history.records().filter { it.id == item.historyId }
                    val existingHistory = matchingHistory.singleOrNull()
                    val historyCommitted = item.historyId <= 0L || when {
                        matchingHistory.size != 1 -> false
                        existingHistory?.state == state -> true
                        existingHistory?.state == FileTaskHistory.State.QUEUED ||
                            existingHistory?.state == FileTaskHistory.State.RUNNING ->
                            history.finishExternal(item.historyId, state, detail, durable = true)
                        else -> false
                    }
                    if (historyCommitted && (item.status == "finished" || item.status == "cancelled")) {
                        ArchiveSourceManifestStore.delete(
                            applicationContext,
                            item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                        )
                    }
                }
            }
        }
    }

    private fun cancel(historyId: Long) {
        if (historyId <= 0L || activeHistoryId == historyId) {
            if (activeHistoryId > 0L) {
                cancelRequested = true
                activeThread?.interrupt()
            }
            if (historyId <= 0L) cancelQueuedTasks()
            resumeOrStopIfIdle()
            return
        }
        val item = ArchiveDirectQueueStore.findByHistoryId(applicationContext, historyId) ?: run {
            resumeOrStopIfIdle()
            return
        }
        if (item.status == "queued") {
            val queueCommitted = runCatching {
                ArchiveDirectQueueStore.saveResult(applicationContext, item.id, "cancelled", error = "排队任务已取消")
            }.getOrDefault(false)
            val historyCommitted = taskHistory().finishExternal(
                historyId, FileTaskHistory.State.CANCELLED, "排队任务已取消", durable = true
            )
            if (!queueCommitted) ArchiveTaskCancellationGuard.block(applicationContext, item.id)
            else ArchiveTaskCancellationGuard.clear(applicationContext, item.id)
            if (queueCommitted && historyCommitted) {
                ArchiveSourceManifestStore.delete(
                    applicationContext, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                )
            }
        }
        resumeOrStopIfIdle()
    }

    private fun cancelAll() {
        if (activeHistoryId > 0L) {
            cancelRequested = true
            activeThread?.interrupt()
        }
        cancelQueuedTasks()
        resumeOrStopIfIdle()
    }

    private fun cancelBatch(historyIds: Set<Long>) {
        if (historyIds.isEmpty()) {
            resumeOrStopIfIdle()
            return
        }
        if (activeHistoryId in historyIds) {
            cancelRequested = true
            activeThread?.interrupt()
        }
        ArchiveDirectQueueStore.all(applicationContext)
            .filter { it.historyId in historyIds && it.status == "queued" }
            .forEach { item ->
                val queueCommitted = runCatching {
                    ArchiveDirectQueueStore.saveResult(applicationContext, item.id, "cancelled", error = "批量任务已取消")
                }.getOrDefault(false)
                val historyCommitted = taskHistory().finishExternal(
                    item.historyId, FileTaskHistory.State.CANCELLED, "批量任务已取消", durable = true
                )
                if (!queueCommitted) ArchiveTaskCancellationGuard.block(applicationContext, item.id)
                else ArchiveTaskCancellationGuard.clear(applicationContext, item.id)
                if (queueCommitted && historyCommitted) {
                    ArchiveSourceManifestStore.delete(
                        applicationContext, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                    )
                }
            }
        resumeOrStopIfIdle()
    }

    private fun resumeOrStopIfIdle() {
        if (activeHistoryId > 0L || draining.get()) return
        val hasQueued = runCatching {
            ArchiveDirectQueueStore.all(applicationContext).any {
                it.status == "queued" && !ArchiveTaskCancellationGuard.isBlocked(applicationContext, it.id)
            }
        }.getOrDefault(false)
        if (hasQueued) {
            startForeground(NOTIFICATION_ID, notification("正在继续归档队列", 0, true))
            drainQueue(latestStartId)
        } else {
            if (PersistentArchiveTaskRecoveryWorker.hasPendingWork(applicationContext)) {
                runCatching { PersistentArchiveTaskRecoveryWorker.schedule(applicationContext) }
            } else {
                runCatching { PersistentArchiveTaskRecoveryWorker.cancel(applicationContext) }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
        }
    }

    private fun cancelQueuedTasks() {
        ArchiveDirectQueueStore.all(applicationContext).filter { it.status == "queued" }.forEach { item ->
            val queueCommitted = runCatching {
                ArchiveDirectQueueStore.saveResult(applicationContext, item.id, "cancelled", error = "排队任务已取消")
            }.getOrDefault(false)
            val historyCommitted = taskHistory().finishExternal(
                item.historyId, FileTaskHistory.State.CANCELLED, "排队任务已取消", durable = true
            )
            if (!queueCommitted) ArchiveTaskCancellationGuard.block(applicationContext, item.id)
            else ArchiveTaskCancellationGuard.clear(applicationContext, item.id)
            if (queueCommitted && historyCommitted) {
                ArchiveSourceManifestStore.delete(
                    applicationContext, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                )
            }
        }
    }

    private fun taskHistory() = FileTaskHistory(applicationContext)

    private fun operationTitle(operation: String): String = when (operation) {
        PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> "创建 ZIP"
        PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> "创建 7Z"
        PersistentFileTaskWorker.OP_ARCHIVE_CREATE_RAR5 -> "已停用的 RAR 创建任务"
        PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> "创建 TAR"
        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP -> "解压 ZIP"
        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z -> "解压 7Z"
        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR -> "解压 RAR"
        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR -> "解压 TAR"
        else -> "压缩 / 解压"
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "直接压缩与解压", NotificationManager.IMPORTANCE_LOW).apply {
                description = "显示压缩、解压进度和取消操作"
            })
        }
    }

    private fun notification(text: String, progress: Int, indeterminate: Boolean): Notification {
        val cancel = Intent(this, ArchiveTaskForegroundService::class.java).setAction(ACTION_CANCEL)
            .putExtra(EXTRA_HISTORY_ID, activeHistoryId)
        val cancelPending = PendingIntent.getService(
            this, 73119, cancel, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_filemanager)
            .setContentTitle("隐匿文件管家 · $latestTitle")
            .setContentText(text)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "取消", cancelPending)
            .build()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    override fun onDestroy() {
        if (activeHistoryId > 0L) {
            cancelRequested = true
            activeThread?.interrupt()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "archive_direct_tasks"
        private const val NOTIFICATION_ID = 73118
        private const val PROGRESS_PUBLISH_INTERVAL_MS = 100L
        internal const val ACTION_ENQUEUE = "com.example.videostego.action.ARCHIVE_DIRECT_ENQUEUE"
        private const val ACTION_CANCEL = "com.example.videostego.action.ARCHIVE_DIRECT_CANCEL"
        private const val ACTION_CANCEL_ALL = "com.example.videostego.action.ARCHIVE_DIRECT_CANCEL_ALL"
        private const val ACTION_CANCEL_BATCH = "com.example.videostego.action.ARCHIVE_DIRECT_CANCEL_BATCH"
        private const val EXTRA_HISTORY_ID = "archive_history_id"
        private const val EXTRA_HISTORY_IDS = "archive_history_ids"
        private const val MAX_AUTOMATIC_RETRIES = 2

        fun start(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, ArchiveTaskForegroundService::class.java).setAction(ACTION_ENQUEUE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent) else app.startService(intent)
        }

        fun enqueue(context: Context, id: java.util.UUID, input: Data, startService: Boolean = true): Long {
            val app = context.applicationContext
            val operation = input.getString(PersistentFileTaskWorker.KEY_OPERATION).orEmpty()
            val title = when (operation) {
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> "创建 ZIP"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> "创建 7Z"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_RAR5 -> "已停用的 RAR 创建任务"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> "创建 TAR"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP -> "解压 ZIP"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z -> "解压 7Z"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR -> "解压 RAR"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR -> "解压 TAR"
                else -> "压缩 / 解压"
            }
            val historyId = FileTaskHistory(app).queuedExternal(title)
            try {
                ArchiveDirectQueueStore.enqueue(app, id, historyId, input)
                // Persist the UUID <-> Task Center ID link before dispatch. This lets
                // diagnostics resolve history IDs even after the main log has rotated.
                runCatching { DiagnosticTaskCorrelationStore.link(app, id.toString(), historyId) }
                PersistentTaskDiagnosticJournal.record(
                    app, id, "任务已加入直接归档队列",
                    "operation=$operation; historyId=$historyId; source=${input.getString(PersistentFileTaskWorker.KEY_SOURCE).orEmpty()}; target=${input.getString(PersistentFileTaskWorker.KEY_TARGET).orEmpty()}"
                )
                if (startService) {
                    val intent = Intent(app, ArchiveTaskForegroundService::class.java).setAction(ACTION_ENQUEUE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent) else app.startService(intent)
                }
                return historyId
            } catch (error: Throwable) {
                val detail = "直接归档队列提交失败：${error.message ?: "未知错误"}"
                val existing = ArchiveDirectQueueStore.findByTaskId(app, id.toString())
                if (existing?.historyId == historyId) {
                    runCatching { discard(app, id, error.message ?: "队列提交失败") }
                } else {
                    FileTaskHistory(app).finishExternal(historyId, FileTaskHistory.State.FAILED, detail, durable = true)
                    ArchiveSourceManifestStore.deleteIfUnreferenced(
                        app, input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                    )
                }
                throw error
            }
        }

        /** Retry a terminal archive task with an independent source manifest. */
        internal fun retry(context: Context, originalHistoryId: Long): Long {
            val app = context.applicationContext
            val current = ArchiveDirectQueueStore.findByHistoryId(app, originalHistoryId)
                ?: throw IllegalStateException("原归档任务记录不存在或编号冲突")
            require(current.status == "failed" || current.status == "interrupted") {
                "当前归档任务状态不允许重新执行"
            }
            val retryInput = ArchiveSourceManifestStore.copyForRetry(app, current.input)
            val retryId = java.util.UUID.randomUUID()
            val retryHistoryId = try {
                enqueue(app, retryId, retryInput)
            } catch (error: Throwable) {
                if (ArchiveDirectQueueStore.findByTaskId(app, retryId.toString()) == null) {
                    ArchiveSourceManifestStore.deleteIfUnreferenced(
                        app, retryInput.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                    )
                }
                throw error
            }
            if (ArchiveDirectQueueStore.remove(app, current.id)) {
                ArchiveSourceManifestStore.deleteIfUnreferenced(
                    app, current.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                )
            }
            return retryHistoryId
        }

        fun discard(context: Context, id: java.util.UUID, reason: String) {
            val app = context.applicationContext
            val item = ArchiveDirectQueueStore.findByTaskId(app, id.toString()) ?: return
            if (ArchiveTaskExecutionGuard.isActive(id.toString())) {
                DiagnosticCenter.record(
                    app, "归档队列", "任务已被执行器领取，跳过提交回滚",
                    "taskId=$id; historyId=${item.historyId}; reason=${reason.take(180)}", severity = "WARN"
                )
                return
            }
            val detail = "直接归档队列提交失败，任务未执行：${reason.take(220)}"
            // Prefer a durable terminal queue marker. If that write is impossible,
            // remove the queued row as a last resort so a partial submission cannot run.
            val queueTerminal = runCatching {
                ArchiveDirectQueueStore.saveResult(app, id.toString(), "failed", error = detail)
            }.getOrDefault(false)
            val queueRemoved = if (queueTerminal) true else runCatching {
                ArchiveDirectQueueStore.remove(app, id.toString())
            }.getOrDefault(false)
            val historySaved = FileTaskHistory(app).finishExternal(
                item.historyId, FileTaskHistory.State.FAILED, detail, durable = true
            )
            if (queueRemoved) {
                ArchiveSourceManifestStore.deleteIfUnreferenced(
                    app, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                )
            }
            if (!queueTerminal && !queueRemoved) {
                ArchiveTaskCancellationGuard.block(app, id.toString())
                DiagnosticCenter.record(
                    app, "归档队列", "提交失败的队列记录无法终止或移除",
                    "taskId=$id; historyId=${item.historyId}; historySaved=$historySaved; possibleQueueReplay=true",
                    severity = "ERROR"
                )
            }
        }

        fun resumeQueued(context: Context) {
            val app = context.applicationContext
            if (!PersistentArchiveTaskRecoveryWorker.hasPendingWork(app)) return
            val intent = Intent(app, ArchiveTaskForegroundService::class.java).setAction(ACTION_ENQUEUE)
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(intent) else app.startService(intent)
                true
            }.getOrDefault(false)
            if (!started) runCatching { PersistentArchiveTaskRecoveryWorker.schedule(app) }
        }

        private fun dispatchCommand(context: Context, intent: Intent) {
            val app = context.applicationContext
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    androidx.core.content.ContextCompat.startForegroundService(app, intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        fun cancel(context: Context, historyId: Long) {
            val app = context.applicationContext
            val intent = Intent(app, ArchiveTaskForegroundService::class.java)
                .setAction(ACTION_CANCEL).putExtra(EXTRA_HISTORY_ID, historyId)
            dispatchCommand(app, intent)
        }

        /** Cancels a direct-queue task by the UUID returned from PersistentFileTaskWorker.enqueue(). */
        fun cancelTask(context: Context, taskId: java.util.UUID) {
            val app = context.applicationContext
            // A UUID not present in the direct queue belongs to WorkManager (or is stale).
            val item = runCatching { ArchiveDirectQueueStore.findByTaskId(app, taskId.toString()) }.getOrNull()
                ?: return
            cancel(app, item.historyId)
        }

        fun cancelBatch(context: Context, historyIds: List<Long>) {
            val intent = Intent(context, ArchiveTaskForegroundService::class.java)
                .setAction(ACTION_CANCEL_BATCH).putExtra(EXTRA_HISTORY_IDS, historyIds.toLongArray())
            dispatchCommand(context, intent)
        }

        fun cancelAll(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, ArchiveTaskForegroundService::class.java).setAction(ACTION_CANCEL_ALL)
            dispatchCommand(app, intent)
        }
    }
}
