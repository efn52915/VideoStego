package com.example.videostego

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager 后台隐写恢复兜底 Worker：
 * 当 FileTaskForegroundService 因系统低内存或 Android 12+ 后台限制无法通过 START_STICKY 立即拉起时，
 * 由 WorkManager 接管并在 ForegroundInfo(dataSync) 保护下恢复未完成的隐写/提取任务。
 */
internal class PersistentStegoTaskRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID).orEmpty()
        if (taskId.isBlank()) {
            DiagnosticCenter.record(applicationContext, "任务恢复", "恢复 Worker 缺少任务编号", "worker=${javaClass.simpleName}", severity = "WARN")
            return Result.success()
        }
        fun journal(event: String, detail: String = "", error: Throwable? = null) {
            val uuid = runCatching { java.util.UUID.fromString(taskId) }.getOrNull()
            val payload = buildString {
                append("recoveryAttempt=$runAttemptCount")
                if (detail.isNotBlank()) append("\n").append(detail)
                if (error != null) append("\n").append(error.javaClass.name).append(": ").append(error.message.orEmpty())
                    .append("\n").append(error.stackTraceToString().take(12_000))
            }
            if (uuid != null) PersistentTaskDiagnosticJournal.record(applicationContext, uuid, event, payload)
            else DiagnosticCenter.record(applicationContext, "任务恢复", event, "taskId=$taskId\n$payload", error, if (error == null) "WARN" else "ERROR")
        }
        journal("隐写恢复 Worker 开始")

        fun retryOrStop(event: String, detail: String, error: Throwable? = null): Result {
            val retryable = error == null || TaskFailurePolicy.isRetryable(error)
            return when (PersistentRecoveryRetryStateStore.decide(applicationContext, taskId, runAttemptCount, retryable)) {
                PersistentRecoveryRetryPolicy.Decision.RETRY -> {
                    journal(event, "attempt=$runAttemptCount; retryable=true; $detail", error)
                    Result.retry()
                }
                PersistentRecoveryRetryPolicy.Decision.STOP -> {
                    val active = ForegroundTaskRegistry.active(applicationContext)?.takeIf { it.taskId == taskId }
                    if (active != null) {
                        ForegroundTaskRegistry.markPaused(applicationContext, taskId)
                        val hasPendingReceipt = PersistentTaskTerminalReceiptStore.load(applicationContext, taskId) != null
                        val state = FileTaskHistory(applicationContext).records()
                            .firstOrNull { it.id == active.historyId }?.state
                        if (!hasPendingReceipt && active.historyId > 0L && (state == FileTaskHistory.State.RUNNING || state == FileTaskHistory.State.QUEUED)) {
                            val terminal = if (retryable) FileTaskHistory.State.INTERRUPTED else FileTaskHistory.State.FAILED
                            FileTaskHistory(applicationContext).finishExternal(
                                active.historyId, terminal,
                                if (retryable) "自动恢复重试次数已达上限，任务数据已保留，可在任务中心检查后重试"
                                else "自动恢复遇到不可重试错误，任务数据已保留：${error?.message.orEmpty()}",
                                durable = true
                            )
                        }
                    }
                    journal("隐写恢复停止自动重试", "attempt=$runAttemptCount; retryable=$retryable; dataPreserved=true; $detail", error)
                    DiagnosticCenter.record(
                        applicationContext, "任务恢复", "自动恢复已停止，任务数据已保留",
                        "taskId=$taskId; attempt=$runAttemptCount; retryable=$retryable\n$detail",
                        error, "ERROR"
                    )
                    Result.failure()
                }
            }
        }

        // 给主进程内的 FileTaskForegroundService 一个短暂窗口优先接管，避免双实例并发竞争。
        delay(2_500L)

        // A durable terminal receipt is authoritative even if the registry pointer was
        // cleared by an older app version or lost during a partial terminal commit.
        val pendingReceipt = PersistentTaskTerminalReceiptStore.load(applicationContext, taskId)
        if (pendingReceipt != null) {
            val receipt = PersistentTaskTerminalReceiptStore.reconcile(applicationContext, taskId)
                ?: return retryOrStop(
                    "隐写恢复终态回执对账失败",
                    "historyId=${pendingReceipt.historyId}; state=${pendingReceipt.state}; receiptRetained=true"
                )
            if (!TaskTerminalCleanup.cleanup(applicationContext, taskId)) {
                return retryOrStop(
                    "隐写恢复终态资源清理待重试",
                    "historyId=${receipt.historyId}; state=${receipt.state}; receiptReconciled=true; artifactsPreserved=true"
                )
            }
            if (!PersistentTaskTerminalReceiptStore.clear(applicationContext, taskId)) {
                return retryOrStop("隐写恢复终态回执清理失败", "historyId=${receipt.historyId}; state=${receipt.state}; receiptRetained=true")
            }
            PersistentRecoveryRetryStateStore.clear(applicationContext, taskId)
            ForegroundTaskRegistry.clear(applicationContext, taskId)
            journal("隐写恢复终态回执已对账", "historyId=${receipt.historyId}; state=${receipt.state}; cleanup=complete")
            return Result.success()
        }

        // A receipt-backed cleanup is task-scoped and safe to finish even while an
        // unrelated foreground task is running. Only active-task replay is deferred.
        if (StegoTaskRuntime.isRunning()) {
            journal("隐写恢复 Worker 退出", "主进程任务运行时已接管；无待处理终态回执")
            return Result.success()
        }

        val saved = ForegroundTaskRegistry.active(applicationContext) ?: run {
            journal("隐写恢复 Worker 退出", "没有活动任务注册记录，也没有待对账终态回执")
            return Result.success()
        }
        val taskHistory = FileTaskHistory(applicationContext)
        val historyState = if (saved.historyId > 0L) {
            taskHistory.records().firstOrNull { it.id == saved.historyId }?.state
        } else null
        val hasTaskRecord = PersistentStegoTaskRequestStore.hasStructurallyValidTaskRecord(applicationContext, taskId)
        when (PersistentRecoveryDecision.decide(
            requestedTaskId = taskId,
            registeredTaskId = saved.taskId,
            registryPaused = saved.paused,
            historyState = historyState?.name,
            hasTaskRecord = hasTaskRecord
        )) {
            PersistentRecoveryDecision.Action.EXIT_MISMATCH -> {
                journal("隐写恢复 Worker 退出", "registryTaskMatches=false; 保留其他任务注册记录")
                return Result.success()
            }
            PersistentRecoveryDecision.Action.KEEP_PAUSED -> {
                journal("隐写恢复 Worker 保留暂停任务", "historyState=$historyState; registryPaused=${saved.paused}")
                return Result.success()
            }
            PersistentRecoveryDecision.Action.CLEAR_TERMINAL -> {
                // A terminal history record must never leave a stale active-task pointer behind.
                // Successful/cancelled tasks no longer need their staged request artifacts;
                // failed/interrupted tasks retain them because the task center may retry them.
                val needsCleanup = PersistentRecoveryDecision.shouldCleanupArtifacts(historyState?.name)
                if (needsCleanup && !TaskTerminalCleanup.cleanup(applicationContext, taskId)) {
                    return retryOrStop("隐写恢复 Worker 终态资源清理失败", "historyState=$historyState; registryRetained=true; artifactsPreserved=true")
                }
                PersistentRecoveryRetryStateStore.clear(applicationContext, taskId)
                ForegroundTaskRegistry.clear(applicationContext, taskId)
                journal("隐写恢复 Worker 清理终态注册", "historyState=$historyState; terminalArtifactsCleaned=$needsCleanup")
                return Result.success()
            }
            PersistentRecoveryDecision.Action.INTERRUPT_MISSING_REQUEST -> {
                // Without the durable request manifest the task cannot be resumed safely.
                // Close the visible history record and remove only this task's matching pointer.
                if (saved.historyId > 0L) {
                    taskHistory.finishExternal(
                        saved.historyId,
                        FileTaskHistory.State.INTERRUPTED,
                        "恢复失败：持久化任务清单缺失或结构损坏，无法安全继续",
                        durable = true
                    )
                }
                PersistentRecoveryRetryStateStore.clear(applicationContext, taskId)
                ForegroundTaskRegistry.clear(applicationContext, taskId)
                journal("隐写恢复 Worker 标记任务中断", "historyId=${saved.historyId}; 持久化任务清单缺失或结构损坏")
                return Result.success()
            }
            PersistentRecoveryDecision.Action.CONTINUE -> Unit
        }

        runCatching {
            setForeground(createForegroundInfo(saved.title, 0, "正在从后台检查点恢复任务…"))
        }.onFailure { journal("隐写恢复前台提升失败", "将继续尝试服务接管/Worker 恢复", it) }

        return try {
            // 若能正常拉起前台服务则交由其统一管理进度与通知；若受后台限制则直接在 Worker 内执行。
            val serviceStart = runCatching {
                FileTaskForegroundService.start(applicationContext, saved)
                true
            }
            val startedService = serviceStart.getOrDefault(false)
            if (!startedService) serviceStart.exceptionOrNull()?.let {
                journal("隐写恢复服务接管失败", "改由 WorkManager Worker 直接执行", it)
            }
            if (startedService) {
                // startForegroundService() only confirms that Android accepted the start
                // request; onStartCommand() may still reject it (for example, because
                // another task won the single-runtime race). Do not report Work success
                // until this exact task is visible in the process runtime.
                var handoffConfirmed = false
                for (attempt in 0 until SERVICE_HANDOFF_CONFIRM_ATTEMPTS) {
                    val snapshot = StegoTaskRuntime.currentSnapshot()
                    when (RecoveryServiceHandoffDecision.decide(taskId, snapshot.running, snapshot.taskId)) {
                        RecoveryServiceHandoffDecision.Action.CONFIRMED -> {
                            handoffConfirmed = true
                            break
                        }
                        RecoveryServiceHandoffDecision.Action.BUSY_WITH_OTHER_TASK -> {
                            journal(
                                "隐写恢复服务接管未确认",
                                "runtimeBusyWithOtherTask=true; runtimeTaskId=${snapshot.taskId}; historyId=${saved.historyId}"
                            )
                            return retryOrStop("隐写恢复服务接管暂不可用", "runtimeBusyWithOtherTask=true; runtimeTaskId=${snapshot.taskId}; historyId=${saved.historyId}")
                        }
                        RecoveryServiceHandoffDecision.Action.WAIT -> delay(SERVICE_HANDOFF_CONFIRM_INTERVAL_MS)
                    }
                }
                if (handoffConfirmed) {
                    journal("隐写恢复已交给前台服务", "handoffConfirmed=true; historyId=${saved.historyId}")
                    Result.success()
                } else {
                    // Keep the durable registry/history intact. A retry re-evaluates
                    // terminal/pause state before attempting another service handoff.
                    journal(
                        "隐写恢复服务接管未确认并请求重试",
                        "serviceStartAccepted=true; runtimeTaskId=${StegoTaskRuntime.currentSnapshot().taskId}; historyId=${saved.historyId}"
                    )
                    retryOrStop("隐写恢复服务接管未确认", "serviceStartAccepted=true; runtimeTaskId=${StegoTaskRuntime.currentSnapshot().taskId}; historyId=${saved.historyId}")
                }
            } else {
                journal("隐写恢复 Worker 开始直接执行", "historyId=${saved.historyId}; isExtract=${saved.isExtract}")
                StegoTaskRuntime.begin(applicationContext, saved.title, saved.isExtract, taskId)
                try {
                    val summary = ForegroundStegoTaskProcessor.execute(
                        context = applicationContext,
                        taskId = taskId,
                        suppliedRequest = null,
                        onProgress = { percent, detail ->
                            StegoTaskRuntime.publishProgress(detail, percent)
                            if (saved.historyId > 0L) {
                                FileTaskHistory(applicationContext).updateExternal(saved.historyId, percent.toLong(), 100L, detail)
                            }
                        },
                        isCancelled = { isStopped || StegoTaskRuntime.isCancellationRequested() },
                        onByteProgress = { percent, detail, completed, total ->
                            StegoTaskRuntime.publishByteProgress(detail, percent, completed, total)
                        },
                        onCheckpointCapability = { supported -> StegoTaskRuntime.setPauseSupported(supported) },
                        isPauseRequested = { StegoTaskRuntime.isPauseRequested() }
                    )
                    val historySaved = if (saved.historyId > 0L) {
                        PersistentTaskTerminalReceiptStore.commit(
                            applicationContext,
                            PersistentTaskTerminalReceiptStore.Receipt(
                                taskId, saved.historyId, FileTaskHistory.State.FINISHED,
                                summary.detail, summary.outputUris.map { it.toString() }
                            )
                        )
                    } else true
                    if (historySaved) {
                        if (TaskTerminalCleanup.cleanup(applicationContext, taskId)) {
                            if (!PersistentTaskTerminalReceiptStore.clear(applicationContext, taskId)) {
                                StegoTaskRuntime.finish(true, false, summary.detail, summary.outputUris.firstOrNull()?.toString())
                                journal("隐写恢复终态回执清理失败并请求重试", "historyId=${saved.historyId}; receiptRetained=true")
                                return retryOrStop("隐写恢复终态回执清理失败", "historyId=${saved.historyId}; receiptRetained=true")
                            }
                            PersistentRecoveryRetryStateStore.clear(applicationContext, taskId)
                            ForegroundTaskRegistry.clear(applicationContext, taskId)
                        } else {
                            journal("隐写恢复 Worker 终态资源清理失败并请求重试", "historyId=${saved.historyId}; registryRetained=true")
                            StegoTaskRuntime.finish(true, false, summary.detail, summary.outputUris.firstOrNull()?.toString())
                            return retryOrStop("隐写恢复终态资源清理失败", "historyId=${saved.historyId}; registryRetained=true")
                        }
                    } else {
                        ForegroundTaskRegistry.markPaused(applicationContext, taskId)
                        journal("隐写恢复 Worker 终态提交待对账", "historyId=${saved.historyId}; 已保留回执和任务数据")
                        StegoTaskRuntime.finish(true, false, summary.detail, summary.outputUris.firstOrNull()?.toString())
                        return retryOrStop("隐写恢复终态提交待对账", "historyId=${saved.historyId}; receiptAndTaskDataRetained=true")
                    }
                    StegoTaskRuntime.finish(true, false, summary.detail, summary.outputUris.firstOrNull()?.toString())
                    journal("隐写恢复 Worker 执行成功", "historySaved=$historySaved; ${summary.detail}")
                    Result.success()
                } catch (cancelled: CancellationException) {
                    // Cancellation is control flow: let WorkManager observe it instead of
                    // converting a stopped worker into an ordinary retry result.
                    throw cancelled
                } catch (t: Throwable) {
                    StegoTaskRuntime.finish(false, isStopped, t.message ?: "后台恢复失败")
                    retryOrStop("隐写恢复 Worker 执行异常", "isStopped=$isStopped; historyId=${saved.historyId}", t)
                }
            }
        } catch (cancelled: CancellationException) {
            journal("隐写恢复 Worker 已取消或被系统中断", "isStopped=$isStopped; attempt=$runAttemptCount", cancelled)
            throw cancelled
        } catch (t: Throwable) {
            retryOrStop("隐写恢复 Worker 外层异常", "isStopped=$isStopped", t)
        }
    }

    private fun createForegroundInfo(title: String, percent: Int, detail: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "后台隐写任务恢复", NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.ifBlank { "隐写任务恢复中" })
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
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
        private const val KEY_TASK_ID = "stego_task_id"
        private const val CHANNEL_ID = "stego_recovery_worker"
        private const val NOTIFICATION_ID = 4109
        private const val SERVICE_HANDOFF_CONFIRM_ATTEMPTS = 15
        private const val SERVICE_HANDOFF_CONFIRM_INTERVAL_MS = 100L

        private fun uniqueWorkName(taskId: String): String = "stego_recovery_$taskId"

        fun schedule(context: Context, taskId: String) = enqueueOne(context.applicationContext, taskId)

        /** Explicit task-center action: reset only this validated receipt's retry budget, then retry cleanup. */
        fun retryTerminalCleanup(context: Context, taskId: String, expectedHistoryId: Long): Boolean {
            val app = context.applicationContext
            val receipt = PersistentTaskTerminalReceiptStore.load(app, taskId) ?: return false
            if (receipt.taskId != taskId || receipt.historyId != expectedHistoryId || expectedHistoryId <= 0L) return false
            if (PersistentTaskTerminalReceiptStore.hasHistoryIdConflict(app, expectedHistoryId)) return false
            val matchingHistory = FileTaskHistory(app).records().filter { it.id == expectedHistoryId }
            val historyState = matchingHistory.singleOrNull()?.state
            if (!TerminalReceiptReconcilePolicy.canSchedule(
                    matchingHistoryCount = matchingHistory.size,
                    historyState = historyState,
                    receiptState = receipt.state
                ) || historyState != receipt.state || historyState?.isTerminal() != true) return false
            if (!PersistentRecoveryRetryStateStore.reset(app, taskId)) return false
            return runCatching { enqueueOne(app, taskId) }.isSuccess
        }

        /** Re-enqueue valid orphan terminal receipts after process restart. */
        fun schedulePendingReceipts(context: Context) {
            val app = context.applicationContext
            PersistentTaskTerminalReceiptStore.pendingTaskIds(app)
                .filterNot { PersistentRecoveryRetryStateStore.isExhausted(app, it) }
                .forEach { taskId ->
                    runCatching { enqueueOne(app, taskId) }
                        .onFailure { error ->
                            DiagnosticCenter.record(
                                app, "任务恢复", "终态回执恢复任务调度失败",
                                "taskId=$taskId; receiptRetained=true", error, "WARN"
                            )
                        }
                }
        }

        private fun enqueueOne(context: Context, taskId: String) {
            if (taskId.isBlank()) return
            val request = OneTimeWorkRequestBuilder<PersistentStegoTaskRecoveryWorker>()
                .setInputData(Data.Builder().putString(KEY_TASK_ID, taskId).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(uniqueWorkName(taskId), ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context, taskId: String) {
            if (taskId.isBlank()) return
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(uniqueWorkName(taskId))
        }
    }
}
