package com.example.videostego

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.concurrent.CancellationException
import java.io.IOException

/** Foreground service that owns the actual hide/extract execution for newly started tasks. */
class FileTaskForegroundService : Service() {
    private var taskListener: AutoCloseable? = null
    private var latestTitle: String = "文件操作"
    @Volatile private var activeTaskId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        taskListener = StegoTaskRuntime.addListener { snapshot ->
            latestTitle = snapshot.title.ifBlank { latestTitle }
            if (snapshot.running || snapshot.terminal) {
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildNotification(snapshot))
            }
        }
    }

    override fun onDestroy() {
        taskListener?.close()
        taskListener = null
        // Do not cancel the task here. The durable manifest and registry are the recovery source.
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                if (!StegoTaskRuntime.requestCancel()) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (!StegoTaskRuntime.requestPause()) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "文件操作" }
                val historyId = intent.getLongExtra(EXTRA_HISTORY_ID, 0L)
                val isExtract = intent.getBooleanExtra(EXTRA_IS_EXTRACT, false)
                startForeground(NOTIFICATION_ID, buildInitialNotification(title))
                if (taskId.isBlank()) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                val registered = ForegroundTaskRegistry.active(applicationContext)
                if (!StegoTaskRuntime.isRunning() && (registered?.taskId != taskId || registered.paused)) {
                    // ACTION_START is also used by Activity recreation. It must not
                    // override an explicit pause latch; a deliberate resume first
                    // commits a fresh registry entry with paused=false.
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                launchTask(taskId, title, historyId, isExtract)
                return START_STICKY
            }
            null -> {
                val saved = ForegroundTaskRegistry.active(applicationContext)
                if (saved == null) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                val historyState = if (saved.historyId > 0L) {
                    FileTaskHistory(applicationContext).records().firstOrNull { it.id == saved.historyId }?.state
                } else null
                val historyBlocksRestart = historyState == FileTaskHistory.State.PAUSED ||
                    historyState == FileTaskHistory.State.FINISHED ||
                    historyState == FileTaskHistory.State.CANCELLED ||
                    historyState == FileTaskHistory.State.FAILED ||
                    historyState == FileTaskHistory.State.INTERRUPTED
                if (!shouldAutoResumeAfterStickyRestart(true, saved.paused) || historyBlocksRestart) {
                    // START_STICKY may redeliver a null intent after process death.
                    // Consult both durable latches and terminal history so a stale
                    // registry pointer cannot restart a paused or already-ended task.
                    if (historyState == FileTaskHistory.State.FINISHED || historyState == FileTaskHistory.State.CANCELLED) {
                        runCatching { PersistentTaskArtifactStore.clear(applicationContext.noBackupFilesDir, saved.taskId) }
                        runCatching { PersistentTaskExtractionStore.clear(applicationContext.noBackupFilesDir, saved.taskId) }
                        runCatching { PersistentStegoTaskRequestStore.cleanupTaskFiles(applicationContext, saved.taskId) }
                        ForegroundTaskRegistry.clear(applicationContext, saved.taskId)
                    }
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, buildInitialNotification(saved.title))
                launchTask(saved.taskId, saved.title, saved.historyId, saved.isExtract)
                return START_STICKY
            }
            else -> {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
    }

    private fun launchTask(taskId: String, title: String, historyId: Long, isExtract: Boolean) {
        if (activeTaskId == taskId && StegoTaskRuntime.isRunning()) return
        if (StegoTaskRuntime.isRunning()) {
            // Never run two large-file operations concurrently in the single task runtime.
            StegoTaskRuntime.publishProgress("已有文件任务正在执行，当前请求等待稍后重试", StegoTaskRuntime.currentSnapshot().percent)
            return
        }
        val registered = ForegroundTaskRegistry.save(
            applicationContext,
            ForegroundTaskRegistry.ActiveTask(taskId, historyId, isExtract, title)
        )
        if (!registered) {
            activeTaskId = null
            if (historyId > 0L) FileTaskHistory(applicationContext).finishExternal(
                historyId,
                FileTaskHistory.State.INTERRUPTED,
                "无法持久化任务恢复记录，已阻止启动以避免产生不可恢复任务",
                durable = true
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        activeTaskId = taskId
        latestTitle = title
        val diagnosticStartedAt = android.os.SystemClock.elapsedRealtime()
        val diagnosticOperation = if (isExtract) "提取" else "隐藏"
        var diagnosticLastStage = "服务接管"
        DiagnosticCenter.taskStart(applicationContext, taskId, diagnosticOperation, "historyId=$historyId; sourceCount=${runCatching { (PersistentStegoTaskRequestStore.load(applicationContext, taskId)?.sourceFiles?.size ?: 0) }.getOrDefault(0)}; execution=stego-foreground-service")
        DiagnosticCenter.taskStage(applicationContext, taskId, diagnosticOperation, diagnosticLastStage)
        runCatching { PersistentStegoTaskRecoveryWorker.schedule(applicationContext, taskId) }
        StegoTaskRuntime.begin(applicationContext, title, isExtract, taskId)
        StegoTaskRuntime.submit {
            var terminalCleanupPending = false
            var success = false
            var cancelled = false
            var paused = false
            var finalDetail = "任务失败"
            var resultUri: String? = null
            var resultUris: List<String> = emptyList()
            var preserveForRetry = false
            var terminalError: Throwable? = null
            var lastProgressPercent = -1
            var lastProgressAt = 0L
            var lastHistoryPersistAt = 0L
            var lastProgressDetail = ""
            var lastDiagnosticStageAt = 0L
            try {
                StegoTaskRuntime.publishProgress("正在取得任务参数", 1)
                val supplied = StegoTaskRuntime.takePendingRequest(taskId)
                var attempt = 0
                var summary: ForegroundStegoTaskProcessor.ResultSummary? = null
                while (summary == null) {
                    try {
                        summary = ForegroundStegoTaskProcessor.execute(
                            context = applicationContext,
                            taskId = taskId,
                            // The first pass may consume the in-memory request. On retry, reload
                            // the committed manifest so newly staged input paths are used.
                            suppliedRequest = if (attempt == 0) supplied else null,
                            onProgress = { percent, detail ->
                                val now = System.currentTimeMillis()
                                val percentChanged = percent != lastProgressPercent
                                val startupStageChanged = percent <= 10 && detail != lastProgressDetail
                                if (percentChanged || startupStageChanged || now - lastProgressAt >= 120L) {
                                    lastProgressPercent = percent
                                    lastProgressDetail = detail
                                    lastProgressAt = now
                                    StegoTaskRuntime.publishProgress(detail, percent)
                                }
                                // Record meaningful stage transitions, not every percentage tick.
                                if (detail.isNotBlank() && detail != diagnosticLastStage &&
                                    (now - lastDiagnosticStageAt >= 500L || percent >= 100)) {
                                    diagnosticLastStage = detail.take(120)
                                    lastDiagnosticStageAt = now
                                    DiagnosticCenter.taskStage(applicationContext, taskId, diagnosticOperation, diagnosticLastStage, "percent=$percent")
                                }
                                if (historyId > 0L && (percent >= 100 || now - lastHistoryPersistAt >= 1000L)) {
                                    lastHistoryPersistAt = now
                                    FileTaskHistory(applicationContext).updateExternal(historyId, percent.toLong(), 100L, detail)
                                }
                            },
                            isCancelled = { StegoTaskRuntime.isCancellationRequested() || Thread.currentThread().isInterrupted },
                            onByteProgress = { percent, detail, completed, total ->
                                val now = System.currentTimeMillis()
                                lastProgressPercent = maxOf(lastProgressPercent, percent)
                                lastProgressDetail = detail
                                lastProgressAt = now
                                StegoTaskRuntime.publishByteProgress(detail, percent, completed, total)
                                if (historyId > 0L && (percent >= 100 || now - lastHistoryPersistAt >= 1000L)) {
                                    lastHistoryPersistAt = now
                                    FileTaskHistory(applicationContext).updateExternal(historyId, percent.toLong(), 100L, detail)
                                }
                            },
                            onCheckpointCapability = { supported -> StegoTaskRuntime.setPauseSupported(supported) },
                            isPauseRequested = { StegoTaskRuntime.isPauseRequested() }
                        )
                    } catch (error: Throwable) {
                        if (attempt < MAX_AUTOMATIC_RETRIES && isRetryableForegroundFailure(error) &&
                            !StegoTaskRuntime.isCancellationRequested()) {
                            attempt++
                            lastProgressPercent = -1
                            lastProgressDetail = ""
                            StegoTaskRuntime.publishProgress(
                                "检测到临时 I/O 错误，正在重新执行任务（${attempt}/$MAX_AUTOMATIC_RETRIES）；已保留输入检查点",
                                1
                            )
                            continue
                        }
                        throw error
                    }
                }
                val completedSummary = summary ?: throw IOException("任务处理未返回结果")
                success = true
                finalDetail = completedSummary.detail
                resultUris = completedSummary.outputUris.map { it.toString() }
                resultUri = resultUris.firstOrNull()
            } catch (error: Throwable) {
                terminalError = error
                paused = error is CancellationException && StegoTaskRuntime.isPauseRequested() && !StegoTaskRuntime.isCancelRequested()
                preserveForRetry = error is TaskRequestUnavailableException || error is TaskOutputCleanupException
                cancelled = !paused && !preserveForRetry && (error is CancellationException || StegoTaskRuntime.isCancellationRequested())
                finalDetail = when {
                    paused -> "任务已暂停，安全检查点已保存；可在任务中心继续"
                    error is TaskOutputCleanupException -> "任务已停止，但部分输出无法确认清理；任务恢复记录已保留，请在任务中心重试处理"
                    preserveForRetry -> "任务记录暂时无法读取，已保留任务数据；重新打开应用可尝试恢复"
                    cancelled -> "任务已取消，未完成输出已清理"
                    error is OutOfMemoryError -> "任务失败：内存不足。请降低处理速度档位或释放内存后重试"
                    else -> "任务失败：${(error.message ?: error.javaClass.simpleName).take(220)}"
                }
            } finally {
                if (paused) {
                    // Commit the registry latch and task-history state before service teardown.
                    // The history commit is a second durable guard for sticky redelivery.
                    val registryPauseSaved = ForegroundTaskRegistry.markPaused(applicationContext, taskId)
                    if (!registryPauseSaved) {
                        finalDetail = "$finalDetail（注册表暂停标记写入失败，已尝试使用任务历史保护）"
                    }
                }
                if (paused && historyId > 0L) {
                    val historyPauseSaved = FileTaskHistory(applicationContext).finishExternal(
                        historyId, FileTaskHistory.State.PAUSED, finalDetail, durable = true
                    )
                    if (!historyPauseSaved) {
                        finalDetail = "$finalDetail（任务历史暂停状态未能确认写入）"
                    }
                }
                if (preserveForRetry && historyId > 0L) {
                    FileTaskHistory(applicationContext).finishExternal(
                        historyId, FileTaskHistory.State.INTERRUPTED, finalDetail, durable = true
                    )
                }
                if (!preserveForRetry && !paused) {
                    val state = when {
                        success -> FileTaskHistory.State.FINISHED
                        cancelled -> FileTaskHistory.State.CANCELLED
                        else -> FileTaskHistory.State.FAILED
                    }
                    val terminalHistorySaved = if (historyId > 0L) {
                        if (success || cancelled) {
                            PersistentTaskTerminalReceiptStore.commit(
                                applicationContext,
                                PersistentTaskTerminalReceiptStore.Receipt(
                                    taskId, historyId, state, finalDetail,
                                    if (success) resultUris else emptyList()
                                )
                            )
                        } else {
                            FileTaskHistory(applicationContext).finishExternal(
                                historyId, state, finalDetail, emptyList(), durable = true
                            )
                        }
                    } else true
                    if (!terminalHistorySaved) {
                        // Keep the receipt and task artifacts. A later recovery pass can
                        // reconcile history without rerunning an already-published output.
                        ForegroundTaskRegistry.markPaused(applicationContext, taskId)
                        terminalCleanupPending = success || cancelled
                        finalDetail = "$finalDetail（终态提交待恢复；已保留输出与任务回执，阻止自动重放）"
                    }
                    if (TaskTerminalCleanupPolicy.mayCleanup(state, terminalHistorySaved)) {
                        terminalCleanupPending = !TaskTerminalCleanup.cleanup(applicationContext, taskId)
                        if (!terminalCleanupPending) {
                            val receiptCleared = !(success || cancelled) ||
                                PersistentTaskTerminalReceiptStore.clear(applicationContext, taskId)
                            if (TaskTerminalCleanupPolicy.mayReleaseRecoveryAnchor(
                                    historyCommitted = terminalHistorySaved,
                                    artifactsCleaned = true,
                                    receiptRequired = success || cancelled,
                                    receiptCleared = receiptCleared
                                )) {
                                PersistentRecoveryRetryStateStore.clear(applicationContext, taskId)
                                ForegroundTaskRegistry.clear(applicationContext, taskId)
                                runCatching { TempCacheCleaner.cleanStaleOrphaned(applicationContext, setOf(taskId), includeThumbnails = false) }
                            } else {
                                terminalCleanupPending = true
                                DiagnosticCenter.record(
                                    applicationContext, "任务清理", "终态回执删除未确认，保留恢复锚点",
                                    "taskId=$taskId; historyId=$historyId; receiptRetained=true", severity = "WARN"
                                )
                            }
                        }
                        if (terminalCleanupPending) {
                            DiagnosticCenter.record(
                                applicationContext, "任务清理", "终态任务资源清理未完成",
                                "taskId=$taskId; historyId=$historyId; registryRetained=true", severity = "WARN"
                            )
                        }
                    } else {
                        // Failed/interrupted work keeps its encrypted request and staged inputs
                        // for an explicit task-center retry. This is not byte-level resume.
                    }
                }
                activeTaskId = null
                if (terminalCleanupPending) {
                    runCatching { PersistentStegoTaskRecoveryWorker.schedule(applicationContext, taskId) }
                } else {
                    runCatching { PersistentStegoTaskRecoveryWorker.cancel(applicationContext, taskId) }
                }
                val terminalResult = when {
                    paused -> "暂停"
                    success -> "成功"
                    cancelled -> "取消"
                    preserveForRetry -> "保留待恢复"
                    else -> "失败"
                }
                DiagnosticCenter.taskFinish(
                    applicationContext, taskId, diagnosticOperation, terminalResult,
                    diagnosticStartedAt, terminalError
                )
                StegoTaskRuntime.publishProgress(finalDetail, if (success) 100 else StegoTaskRuntime.currentSnapshot().percent)
                StegoTaskRuntime.finish(success, cancelled, finalDetail, resultUri, paused)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun isRetryableForegroundFailure(error: Throwable): Boolean {
        if (error is java.util.zip.ZipException || error.cause is java.util.zip.ZipException) return false
        return TaskFailurePolicy.isRetryable(error)
    }

    /** Every hide/extract notification returns to the file manager task center. */
    private fun fileManagerContentPendingIntent(): PendingIntent {
        val openIntent = Intent(this, FileManagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("browse_mode", true)
            putExtra("picker_mode", false)
            putExtra("return_selection_target", 0)
            putExtra("open_task_center", true)
        }
        return PendingIntent.getActivity(this, NOTIFICATION_ID, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun buildInitialNotification(title: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_filemanager)
            .setContentTitle("隐匿文件管家 · $title")
            .setContentText("正在启动前台文件任务")
            .setContentIntent(fileManagerContentPendingIntent())
            .setProgress(100, 0, true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun buildNotification(snapshot: StegoTaskRuntime.Snapshot): Notification {
        val openPending = fileManagerContentPendingIntent()
        val cancelIntent = Intent(this, FileTaskForegroundService::class.java).setAction(ACTION_CANCEL)
        val cancelPending = PendingIntent.getService(this, 1, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val percent = snapshot.percent.coerceIn(0, 100)
        val title = snapshot.title.ifBlank { latestTitle }
        val detail = snapshot.detail.ifBlank { "正在启动" }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_filemanager)
            .setContentTitle("隐匿文件管家 · $title")
            .setContentText(buildString {
                append(detail).append("（").append(percent).append("%）")
                if (snapshot.byteTotal > 0L) {
                    append(" · ").append(snapshot.byteProgress / (1024 * 1024)).append("/")
                    append((snapshot.byteTotal + 1048575L) / 1048576L).append(" MB")
                    if (snapshot.bytesPerSecond > 0L) append(" · ").append(formatRate(snapshot.bytesPerSecond))
                }
            })
            .setProgress(100, percent, snapshot.running && percent == 0)
            .setContentIntent(openPending)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(snapshot.running)
            .setOnlyAlertOnce(true)
            .apply {
                if (snapshot.running && snapshot.pauseSupported) {
                    val pauseIntent = Intent(this@FileTaskForegroundService, FileTaskForegroundService::class.java).setAction(ACTION_PAUSE)
                    val pausePending = PendingIntent.getService(this@FileTaskForegroundService, 2, pauseIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(0, "安全暂停", pausePending)
                }
                if (snapshot.running) addAction(0, "取消任务", cancelPending)
            }
            .build()
    }

    private fun formatRate(bytesPerSecond: Long): String {
        val value = bytesPerSecond.toDouble()
        return when {
            value >= 1024.0 * 1024.0 -> String.format(java.util.Locale.ROOT, "%.1f MB/s", value / (1024.0 * 1024.0))
            value >= 1024.0 -> String.format(java.util.Locale.ROOT, "%.0f KB/s", value / 1024.0)
            else -> "${bytesPerSecond} B/s"
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "后台文件任务", NotificationManager.IMPORTANCE_LOW).apply {
            description = "文件隐藏和提取任务进度"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val MAX_AUTOMATIC_RETRIES = 2
        const val ACTION_START = "com.example.videostego.action.FILE_TASK_START"
        const val ACTION_CANCEL = "com.example.videostego.action.FILE_TASK_CANCEL"
        const val ACTION_PAUSE = "com.example.videostego.action.FILE_TASK_PAUSE"
        const val EXTRA_TITLE = "task_title"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_HISTORY_ID = "history_id"
        const val EXTRA_IS_EXTRACT = "is_extract"
        private const val CHANNEL_ID = "file_tasks_foreground"
        private const val NOTIFICATION_ID = 73106

        internal fun start(context: Context, task: ForegroundTaskRegistry.ActiveTask) {
            val intent = Intent(context, FileTaskForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_ID, task.taskId)
                putExtra(EXTRA_TITLE, task.title)
                putExtra(EXTRA_HISTORY_ID, task.historyId)
                putExtra(EXTRA_IS_EXTRACT, task.isExtract)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun requestCancel(context: Context) {
            val intent = Intent(context, FileTaskForegroundService::class.java).setAction(ACTION_CANCEL)
            runCatching { context.startService(intent) }.onFailure { StegoTaskRuntime.requestCancel() }
        }
    }
}
