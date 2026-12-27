package com.example.videostego

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay

/**
 * WorkManager 归档队列恢复兜底 Worker：
 * 当 ArchiveTaskForegroundService 因系统低内存或 Android 12+ 后台限制无法自动通过 START_STICKY 拉起时，
 * 对账 ArchiveDirectQueueStore 与任务历史中的排队、运行中及终态记录；必要时重新唤醒前台队列。
 */
internal class PersistentArchiveTaskRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        delay(2_500L)
        val allItems = ArchiveDirectQueueStore.all(applicationContext)
        val history = FileTaskHistory(applicationContext)
        val historyRecords = history.records()
        val pending = allItems.filter { item ->
            when (item.status) {
                "queued" -> !ArchiveTaskCancellationGuard.isBlocked(applicationContext, item.id)
                "running" -> !ArchiveTaskExecutionGuard.isActive(item.id) &&
                    historyRecords.count { it.id == item.historyId } <= 1
                else -> {
                    val matches = historyRecords.filter { it.id == item.historyId }
                    ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
                        item.status, matches.size, matches.singleOrNull()?.state
                    )
                }
            }
        }
        if (pending.isEmpty()) return Result.success()

        runCatching {
            setForeground(createForegroundInfo("正在恢复归档队列（${pending.size} 项）"))
        }

        val startedService = runCatching {
            val intent = Intent(applicationContext, ArchiveTaskForegroundService::class.java).apply {
                action = ArchiveTaskForegroundService.ACTION_ENQUEUE
            }
            ContextCompat.startForegroundService(applicationContext, intent)
            true
        }.getOrDefault(false)

        if (startedService) return Result.success()

        for (item in pending) {
            if (isStopped) return Result.retry()
            if (item.status == "running") {
                if (ArchiveTaskExecutionGuard.isActive(item.id)) continue
                val matches = history.records().filter { it.id == item.historyId }
                if (matches.size > 1) {
                    DiagnosticCenter.record(
                        applicationContext, "归档恢复", "运行中归档任务存在重复历史编号，已保留待诊断",
                        "taskId=${item.id}; historyId=${item.historyId}; rows=${matches.size}", severity = "ERROR"
                    )
                    continue
                }
                val existing = matches.singleOrNull()
                if (existing?.state?.isTerminal() == true) {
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
                    if (queueSaved && (terminalStatus == "finished" || terminalStatus == "cancelled")) {
                        ArchiveSourceManifestStore.delete(
                            applicationContext, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                        )
                    }
                } else {
                    val detail = "恢复时发现归档执行记录仍为运行中；为避免重复覆盖输出，已标记中断。可在任务中心重试。"
                    val queueSaved = runCatching {
                        ArchiveDirectQueueStore.saveResult(applicationContext, item.id, "interrupted", error = detail)
                    }.getOrDefault(false)
                    val historySaved = history.finishExternal(
                        item.historyId, FileTaskHistory.State.INTERRUPTED, detail, durable = true
                    )
                    if (!queueSaved || !historySaved) {
                        DiagnosticCenter.record(
                            applicationContext, "归档恢复", "运行中任务中断状态待对账",
                            "taskId=${item.id}; historyId=${item.historyId}; queueSaved=$queueSaved; historySaved=$historySaved",
                            severity = "WARN"
                        )
                    }
                }
                continue
            }
            if (item.status in setOf("finished", "failed", "cancelled", "interrupted")) {
                val state = ArchiveQueueHistoryReconcilePolicy.terminalState(item.status) ?: continue
                val detail = when (item.status) {
                    "finished" -> "归档任务已完成；${item.entryCount} 项；${android.text.format.Formatter.formatShortFileSize(applicationContext, item.bytes)}"
                    else -> item.error.ifBlank { "归档任务${item.status}，历史状态已恢复" }
                }
                val historySaved = history.finishExternal(item.historyId, state, detail, durable = true)
                if (historySaved && (state == FileTaskHistory.State.FINISHED || state == FileTaskHistory.State.CANCELLED)) {
                    ArchiveSourceManifestStore.delete(
                        applicationContext, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                    )
                }
                continue
            }
            // A queue row without one unique history row is ambiguous; preserve its
            // inputs and never execute it against an arbitrary duplicate history ID.
            val historyMatches = history.records().filter { it.id == item.historyId }
            if (historyMatches.size != 1) {
                ArchiveTaskCancellationGuard.block(applicationContext, item.id)
                DiagnosticCenter.record(
                    applicationContext, "归档恢复", "任务历史编号缺失或重复，已暂停自动执行",
                    "taskId=${item.id}; historyId=${item.historyId}; rows=${historyMatches.size}; inputPreserved=true",
                    severity = "ERROR"
                )
                continue
            }
            // The same in-process lease is used by the foreground Service. Claiming
            // the durable queue row before touching inputs prevents duplicate execution.
            if (!ArchiveTaskExecutionGuard.tryAcquire(item.id)) continue
            val queueStarted = runCatching {
                ArchiveDirectQueueStore.claimQueued(applicationContext, item.id)
            }.getOrElse {
                ArchiveTaskExecutionGuard.release(item.id)
                return Result.retry()
            }
            if (!queueStarted) {
                ArchiveTaskExecutionGuard.release(item.id)
                continue
            }
            if (!history.activateExternal(item.historyId)) {
                val current = history.records().filter { it.id == item.historyId }.singleOrNull()
                val state = current?.state
                val status = when (state) {
                    FileTaskHistory.State.FINISHED -> "finished"
                    FileTaskHistory.State.CANCELLED -> "cancelled"
                    FileTaskHistory.State.FAILED -> "failed"
                    else -> "interrupted"
                }
                runCatching {
                    ArchiveDirectQueueStore.saveResult(
                        applicationContext, item.id, status,
                        error = current?.detail ?: "任务历史状态无法激活，未执行归档操作"
                    )
                }
                ArchiveTaskExecutionGuard.release(item.id)
                continue
            }
            try {
                val result = ArchiveTaskExecutor.executeCancellable(
                    applicationContext,
                    item.input,
                    isCancelled = { isStopped },
                    onProgress = { percent, detail, done, total ->
                        if (item.historyId > 0L) history.updateExternal(item.historyId, done, total, detail)
                    }
                )
                val historySaved = item.historyId <= 0L || history.finishExternal(
                    item.historyId, FileTaskHistory.State.FINISHED, "归档任务已完成", durable = true
                )
                val queueSaved = runCatching {
                    ArchiveDirectQueueStore.saveResult(
                        applicationContext, item.id, "finished",
                        entryCount = result.entryCount, bytes = result.bytes
                    )
                }.getOrDefault(false)
                if (!historySaved || !queueSaved) {
                    DiagnosticCenter.record(
                        applicationContext, "归档恢复", "归档结果已生成，但终态记录仍待对账",
                        "taskId=${item.id}; historyId=${item.historyId}; historySaved=$historySaved; queueSaved=$queueSaved",
                        severity = "WARN"
                    )
                }
            } catch (t: Throwable) {
                val state = if (isStopped) FileTaskHistory.State.INTERRUPTED else FileTaskHistory.State.FAILED
                val msg = t.message ?: t.javaClass.simpleName
                val queueSaved = runCatching {
                    ArchiveDirectQueueStore.saveResult(applicationContext, item.id, if (isStopped) "interrupted" else "failed", error = msg)
                }.getOrDefault(false)
                val historySaved = item.historyId <= 0L || history.finishExternal(item.historyId, state, msg, durable = true)
                if (!queueSaved || !historySaved) {
                    DiagnosticCenter.record(
                        applicationContext, "归档恢复", "归档失败结果记录待对账",
                        "taskId=${item.id}; historyId=${item.historyId}; queueSaved=$queueSaved; historySaved=$historySaved",
                        severity = "WARN"
                    )
                }
            } finally {
                ArchiveTaskExecutionGuard.release(item.id)
            }
        }
        return if (hasPendingWork(applicationContext)) Result.retry() else Result.success()
    }

    private fun createForegroundInfo(detail: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "后台归档队列恢复", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家 · 归档恢复")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, 0, true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "archive_direct_queue_recovery"
        private const val CHANNEL_ID = "archive_recovery_worker"
        private const val NOTIFICATION_ID = 4110

        fun hasPendingWork(context: Context): Boolean = runCatching {
            val app = context.applicationContext
            val historyRows = FileTaskHistory(app).records()
            ArchiveDirectQueueStore.all(app).any { item ->
                when (item.status) {
                    "queued" -> !ArchiveTaskCancellationGuard.isBlocked(app, item.id)
                    "running" -> !ArchiveTaskExecutionGuard.isActive(item.id) &&
                        historyRows.count { it.id == item.historyId } <= 1
                    else -> {
                        val matches = historyRows.filter { it.id == item.historyId }
                        ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
                            item.status, matches.size, matches.singleOrNull()?.state
                        )
                    }
                }
            }
        }.getOrDefault(false)

        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<PersistentArchiveTaskRecoveryWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
