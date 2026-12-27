package com.example.videostego

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.Locale
import java.util.concurrent.CancellationException



/** WorkManager adapter for ordinary file operations and legacy archive requests. New archive create/extract batches are dispatched to ArchiveTaskForegroundService. */
class PersistentFileTaskWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // WorkManager persists progress in its database. Throttle high-frequency archive callbacks
    // so large files do not cause thousands of database writes/foreground-notification updates.
    // 心跳间隔 2.5 秒配合后台抓取：8秒内一次警告，避免每一轮都触发 indeterminate progress
    private var lastProgressPublishAtMs = 0L
    private val taskStartedAtWallClockMs = System.currentTimeMillis()
    @Volatile private var lastForegroundAtMs = 0L
    @Volatile private var lastForegroundDetail: String? = null
    @Volatile private var activeForegroundTitle: String = "文件操作"
    private var lastProgressPercent = -1
    private var lastProgressWasIndeterminate = false
    private var lastIndeterminateDetail: String? = null
    private val callbackProgressLock = Any()
    // Deleting/copying node-by-node must never wait for WorkManager's progress write or the
    // foreground notification: on some OEM ROMs those calls block until the timeout, which
    // turns one publish per node into roughly one second per deleted file. At most one update
    // stays in flight and newer ones are dropped.
    private val progressScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )
    private val progressInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastCallbackProgressAtMs = 0L
    @Volatile private var lastCallbackIndeterminate: Boolean? = null
    @Volatile private var lastCallbackEventAtMs = 0L
    @Volatile private var lastCallbackDetail: String? = null
    @Volatile private var callbackPublishError: String? = null
    private val directExecutor = Executor { command -> command.run() }
    @Volatile internal var failurePhase: String = "任务启动"
        set(value) {
            field = value
            DiagnosticCenter.taskStage(
                applicationContext,
                id.toString(),
                inputData.getString(KEY_OPERATION) ?: "文件操作",
                value
            )
        }

    override suspend fun doWork(): Result {
        val operation = inputData.getString(KEY_OPERATION) ?: "未知操作"
        val startedAt = android.os.SystemClock.elapsedRealtime()
        DiagnosticCenter.taskStart(applicationContext, id.toString(), operation, "attempt=$runAttemptCount")
        return try {
            val result = doWorkInternal()
            val state = result.outputData.getString(KEY_TASK_STATE)
            val terminal = when {
                state == TASK_FAILED -> "失败"
                result is Result.Success -> "成功"
                result is Result.Retry -> "等待重试"
                result is Result.Failure -> "失败"
                else -> "未完成"
            }
            DiagnosticCenter.taskFinish(applicationContext, id.toString(), operation, terminal, startedAt)
            result
        } catch (cancelled: CancellationException) {
            DiagnosticCenter.taskFinish(applicationContext, id.toString(), operation, "取消", startedAt, cancelled)
            throw cancelled
        } catch (error: Throwable) {
            DiagnosticCenter.taskFinish(applicationContext, id.toString(), operation, "异常", startedAt, error)
            throw error
        } finally {
            // Also clears cancellations for Workers that stop before foreground promotion.
            // The inner dispatch `finally` cannot cover those early exits.
            clearFastCancel(id)
            progressScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private suspend fun doWorkInternal(): Result {
        val operation = inputData.getString(KEY_OPERATION) ?: return taskFailure("缺少文件任务类型")
        val sourcePath = inputData.getString(KEY_SOURCE)
        val targetPath = inputData.getString(KEY_TARGET)
        if (isStopped || isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("文件任务已取消")
        }
        failurePhase = "任务启动"
        PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 已进入 doWork", "operation=$operation; sourcePresent=${!sourcePath.isNullOrBlank()}; targetPresent=${!targetPath.isNullOrBlank()}")
        // Keep WorkManager's suspend foreground promotion on the CoroutineWorker
        // execution context. Switch to Dispatchers.IO only after the foreground
        // handshake succeeds; blocking file/archive I/O remains on IO.
        // Promote first and expose the real phase immediately. Do not run marker
        // garbage-collection before this worker starts its operation: expired move
        // markers may point at multi-GB trees, and deleting those synchronously here
        // left archive tasks stuck at the generic startup notification.
        val operationTitle = operationTitle(operation)
        activeForegroundTitle = operationTitle
        val startupDetail = "$operationTitle：正在初始化前台任务"
        failurePhase = "前台服务提升"
        val promotionStartedAt = android.os.SystemClock.elapsedRealtime()
        val workerJob = currentCoroutineContext()[Job]
        val jobSnapshot = "job=${workerJob}; jobActive=${workerJob?.isActive}; jobCancelled=${workerJob?.isCancelled}; " +
            "jobCompleted=${workerJob?.isCompleted}; isStopped=$isStopped; attempt=$runAttemptCount; " +
            "thread=${Thread.currentThread().name}; pid=${android.os.Process.myPid()}"
        PersistentTaskDiagnosticJournal.record(applicationContext, id, "开始提升前台服务", "$startupDetail; $jobSnapshot")
        // Record the actual coroutine completion cause independently of the catch block.
        // This helps distinguish an external WorkManager stop from cancellation of a child scope.
        workerJob?.invokeOnCompletion { completionCause ->
            if (completionCause != null) {
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id, if (completionCause is CancellationException) "Worker协程取消" else "Worker协程异常结束",
                    completionCause.javaClass.name
                )
            }
        }
        val fgInfo = createForegroundInfo(operationTitle, 0, startupDetail, indeterminate = true)
        val fgPromoted = if (isForegroundPromotionDegraded()) {
            PersistentTaskDiagnosticJournal.record(
                applicationContext, id, "前台服务提升已降级，跳过等待",
                "windowMs=$FOREGROUND_DEGRADATION_WINDOW_MS; phase=$failurePhase"
            )
            false
        } else try {
            // Avoid hanging for 40+ seconds on OEM ROMs (e.g. vivo OriginOS / Android 14+) when
            // WorkManager's foreground promotion stalls. If still active (!isStopped), proceed with
            // the file task immediately instead of failing a millisecond move operation.
            // OEM ROMs can stall foreground promotion past any usable budget (measured 2.5 s
            // per file task on vivo). A healthy promotion completes in well under a second, so a
            // shorter budget keeps ordinary deletes fast while still preferring the foreground
            // service when the platform allows it.
            val result = withTimeoutOrNull(1200L) {
                setForeground(fgInfo)
                true
            }
            if (result == null) {
                val elapsed = android.os.SystemClock.elapsedRealtime() - promotionStartedAt
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id, "前台服务提升超时，降级继续执行",
                    "elapsedMs=$elapsed; $jobSnapshot; isStopped=$isStopped"
                )
                markForegroundPromotionDegraded()
            }
            result == true
        } catch (cancelled: CancellationException) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - promotionStartedAt
            PersistentTaskDiagnosticJournal.record(
                applicationContext, id, "前台服务提升期间被取消",
                "elapsedMs=$elapsed; $jobSnapshot; afterJobActive=${workerJob?.isActive}; " +
                    "afterJobCancelled=${workerJob?.isCancelled}; ${cancelled.javaClass.name}: ${cancelled.message}\n" +
                    cancelled.stackTraceToString()
            )
            if (isStopped || workerJob?.isCancelled == true) {
                throw cancelled
            }
            false
        } catch (error: Throwable) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - promotionStartedAt
            PersistentTaskDiagnosticJournal.record(
                applicationContext, id, "前台服务提升失败，降级继续执行",
                "elapsedMs=$elapsed; $jobSnapshot; ${error.javaClass.name}: ${error.message}\n" +
                    error.stackTraceToString()
            )
            markForegroundPromotionDegraded()
            false
        }
        foregroundAvailable = fgPromoted
        if (fgPromoted) {
            clearForegroundPromotionDegraded()
            PersistentTaskDiagnosticJournal.record(applicationContext, id, "前台服务提升调用成功", "$startupDetail; isStopped=$isStopped")
        } else {
            postNotificationFallback(fgInfo)
        }
        failurePhase = "前台服务已启动，准备执行任务"
        lastForegroundAtMs = android.os.SystemClock.elapsedRealtime()
        lastForegroundDetail = startupDetail

        return withContext(Dispatchers.IO) {
            try {
                if (isStopped || isFastCancelled(id) || Thread.currentThread().isInterrupted) {
                    throw CancellationException("文件任务已取消")
                }
                publishIndeterminateProgress("$operationTitle：准备执行")
                // Keep legacy transaction-marker cleanup for ordinary copy/move tasks, but
                // never put archive creation/extraction behind an unbounded tree deletion.
                val isArchiveOperation = operation.startsWith("archive_")
                if (!isArchiveOperation) {
                    failurePhase = "清理过期文件事务标记"
                    cleanupExpiredMoveMarkers()
                    cleanupExpiredCopyMarkers()
                }
                if (FileOperationExecutor.supports(operation)) {
                    FileOperationExecutor.execute(this@PersistentFileTaskWorker, operation, sourcePath, targetPath)
                } else when (operation) {
                    OP_ARCHIVE_CREATE_ZIP -> executeArchiveCreateZipTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_ZIP -> executeArchiveExtractZipTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_GZIP -> executeArchiveExtractLegacyTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_BZIP2 -> executeArchiveExtractLegacyTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_XZ -> executeArchiveExtractLegacyTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EDIT_ZIP, OP_ARCHIVE_EDIT_7Z -> executeArchiveEditTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_CREATE_7Z -> executeArchiveCreate7ZTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_7Z -> executeArchiveExtract7ZTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_RAR -> executeArchiveExtractLegacyTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_CREATE_TAR -> executeArchiveCreateTarTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_EXTRACT_TAR -> executeArchiveExtractTarTask(operation, sourcePath, targetPath)
                    OP_ARCHIVE_TEST -> executeArchiveTestTask(operation, sourcePath, targetPath)
                    OP_SIZE -> executeSizeTask(sourcePath)
                    OP_SHA256 -> executeSha256Task(sourcePath)
                    else -> taskFailure("未知的文件任务类型")
                }
            } catch (e: CancellationException) {
                val reason = if (isStopped) "WorkManager 已停止/取消该任务" else (e.message ?: "协程任务取消")
                PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 取消并向 WorkManager 传播", "phase=$failurePhase; isStopped=$isStopped; attempt=$runAttemptCount; reason=$reason; ${e.javaClass.name}: ${e.message}")
                // Cancellation is control flow, not a business failure. Rethrowing preserves
                // WorkManager's CANCELLED semantics and prevents a cancelled job becoming FAILED.
                throw e
            } catch (e: InterruptedException) {
                PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 捕获中断异常", "phase=$failurePhase; isStopped=$isStopped; attempt=$runAttemptCount; ${e.javaClass.name}: ${e.message}")
                if (isStopped) {
                    throw CancellationException("WorkManager 已停止任务：${e.message ?: "线程中断"}").also { it.initCause(e) }
                }
                val reason = e.message ?: "文件处理线程被中断"
                taskFailureDiagnostic(failurePhase, e, reason)
            } catch (e: SecurityException) {
                PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 捕获权限异常", "${e.javaClass.name}: ${e.message}; phase=$failurePhase")
                taskFailureDiagnostic(failurePhase, e, "文件访问权限不足：${e.message ?: "系统拒绝访问"}")
            } catch (e: Exception) {
                PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 捕获异常", "${e.javaClass.name}: ${e.message}; phase=$failurePhase")
                if (runAttemptCount < MAX_RETRIES && TaskFailurePolicy.isRetryable(e)) Result.retry()
                else taskFailureDiagnostic(failurePhase, e, e.message ?: e.javaClass.simpleName)
            } catch (e: Throwable) {
                PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 捕获底层异常", "${e.javaClass.name}: ${e.message}; phase=$failurePhase")
                // Preserve OOM/linkage/runtime failure identity rather than returning an empty FAILED record.
                taskFailureDiagnostic(failurePhase, e, e.message ?: "未捕获的底层错误")
            }
        }
    }

    internal fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return String.format(Locale.ROOT, "%.2f %s", value, units[unit])
    }

    /** Business failures are recorded with phase and environment diagnostics so the task
     * center never receives a bare FAILED state without a reason. */
    internal fun taskFailure(message: String): Result {
        val diagnostic = buildString {
            append("失败阶段：").append(failurePhase).append('\n')
            append("原因：").append(message.take(500)).append('\n')
            append(runtimePermissionSnapshot()).append('\n')
            inputData.getString(KEY_SOURCE)?.let { append("源路径：").append(it.take(260)).append('\n') }
            inputData.getString(KEY_TARGET)?.let { append("目标路径：").append(it.take(260)).append('\n') }
            inputData.getStringArray(KEY_SOURCES)?.take(8)?.forEachIndexed { index, path ->
                append("源[").append(index + 1).append("]：").append(path.take(180)).append('\n')
            }
        }.take(1800)
        PersistentTaskDiagnosticJournal.record(applicationContext, id, "任务业务失败", diagnostic)
        return Result.success(workDataOf(
            KEY_TASK_STATE to TASK_FAILED,
            KEY_ERROR to diagnostic,
            KEY_FAILURE_PHASE to failurePhase.take(160),
            KEY_FAILURE_CLASS to "TaskValidationFailure",
            KEY_FAILURE_TIME to System.currentTimeMillis()
        ))
    }

    private fun runtimePermissionSnapshot(): String {
        val context = applicationContext
        val notifications = if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true
        val allFiles = Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()
        val requested = runCatching {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val fgsBase = android.Manifest.permission.FOREGROUND_SERVICE in requested
        val fgsDataSync = Build.VERSION.SDK_INT < 34 || "android.permission.FOREGROUND_SERVICE_DATA_SYNC" in requested
        val serviceTypes = runCatching {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SERVICES)
                .services.orEmpty().filter { it.name.endsWith("FileTaskForegroundService") || it.name.endsWith("SystemForegroundService") }
                .joinToString(",") { service -> "${service.name.substringAfterLast('.')}:type=${service.foregroundServiceType}" }
        }.getOrDefault("serviceType=unavailable")
        return "权限快照：POST_NOTIFICATIONS=$notifications（拒绝通知不等于禁止启动前台服务）；" +
            "MANAGE_EXTERNAL_STORAGE=$allFiles；FOREGROUND_SERVICE=$fgsBase；" +
            "FOREGROUND_SERVICE_DATA_SYNC=$fgsDataSync；服务声明：$serviceTypes"
    }

    internal fun verifyReadableSource(source: File) {
        if (!source.exists()) throw IOException("源文件不存在：${source.name}")
        if (!source.canRead()) throw SecurityException("源文件不可读：${source.absolutePath}")
        if (source.isDirectory) {
            // Do not call File.list(): it materializes every child name in one array and
            // can spike memory for directories containing tens of thousands of entries.
            // Opening and probing a DirectoryStream verifies enumeration permission while
            // keeping the preflight allocation bounded.
            try {
                java.nio.file.Files.newDirectoryStream(source.toPath()).use { entries ->
                    entries.iterator().hasNext()
                }
            } catch (error: java.nio.file.DirectoryIteratorException) {
                throw IOException("源目录无法列举：${source.absolutePath}", error)
            } catch (error: IOException) {
                throw IOException("源目录无法列举：${source.absolutePath}", error)
            }
        } else {
            java.io.FileInputStream(source).use { input ->
                if (source.length() > 0L && input.read() < 0) throw IOException("源文件无法读取数据：${source.name}")
            }
        }
    }

    internal fun verifyWritableTargetParent(parent: File) {
        if (!parent.exists() || !parent.isDirectory) throw IOException("目标目录不存在：${parent.absolutePath}")
        if (!parent.canWrite()) throw SecurityException("目标目录不可写：${parent.absolutePath}")
        val probe = File(parent, ".filetask_write_probe_${id}.tmp")
        try {
            java.io.FileOutputStream(probe, false).use { output ->
                output.write(byteArrayOf(0x46, 0x4D, 0x54))
                output.flush()
                output.fd.sync()
            }
        } catch (error: Exception) {
            throw IOException("目标目录写入测试失败：${parent.absolutePath}；${error.message ?: error.javaClass.simpleName}", error)
        } finally {
            if (probe.exists() && !probe.delete()) probe.deleteOnExit()
        }
    }

    private fun taskFailureDiagnostic(phase: String, error: Throwable, reason: String): Result {
        val causeChain = generateSequence(error as Throwable?) { it.cause }
            .take(6)
            .joinToString(" <- ") { cause ->
                "${cause.javaClass.simpleName}: ${cause.message ?: "无消息"}"
            }
        val stack = error.stackTrace.take(10).joinToString("\n") { "  at $it" }
        val progressError = callbackPublishError?.takeIf { it.isNotBlank() }?.let { "\n进度发布异常：$it" }.orEmpty()
        val diagnostic = "失败阶段：$phase\n原因：$reason\n异常链：$causeChain$progressError\n堆栈：\n$stack"
        PersistentTaskDiagnosticJournal.record(applicationContext, id, "Worker 已生成失败诊断", diagnostic)
        return Result.success(workDataOf(
            KEY_TASK_STATE to TASK_FAILED,
            KEY_ERROR to diagnostic.take(1800),
            KEY_FAILURE_PHASE to phase.take(160),
            KEY_FAILURE_CLASS to error.javaClass.name.take(200),
            KEY_FAILURE_TIME to System.currentTimeMillis()
        ))
    }

    private fun createForegroundInfo(
        title: String,
        progress: Int,
        detail: String = "前台文件任务正在执行",
        indeterminate: Boolean = false
    ): ForegroundInfo = PersistentFileTaskNotificationFactory.create(
        applicationContext, id, title, progress, detail, indeterminate
    )

    private var foregroundAvailable: Boolean = true

    internal suspend fun safeSetProgress(data: androidx.work.Data) {
        try {
            withTimeoutOrNull(1200L) { setProgress(data) }
        } catch (cancelled: CancellationException) {
            if (isStopped) throw cancelled
        } catch (_: Throwable) {
            // Best-effort progress update; never abort the underlying file task.
        }
    }

    private fun postNotificationFallback(info: ForegroundInfo) {
        runCatching {
            PersistentFileTaskNotificationFactory.postFallback(applicationContext, info)
        }
    }

    private suspend fun safeSetForeground(info: ForegroundInfo) {
        if (!foregroundAvailable) {
            postNotificationFallback(info)
            return
        }
        try {
            val ok = withTimeoutOrNull(1500L) {
                setForeground(info)
                true
            }
            if (ok == null) {
                foregroundAvailable = false
                postNotificationFallback(info)
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id, "前台通知更新超时，切换普通通知保活",
                    "phase=$failurePhase; isStopped=$isStopped"
                )
            }
        } catch (cancelled: CancellationException) {
            if (isStopped) throw cancelled
            foregroundAvailable = false
            postNotificationFallback(info)
        } catch (_: Throwable) {
            foregroundAvailable = false
            postNotificationFallback(info)
        }
    }

    internal suspend fun publishProgress(done: Long, total: Long, detail: String) {
        val percent = if (total <= 0L) 100 else
            ((done.coerceAtMost(total).toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        val now = android.os.SystemClock.elapsedRealtime()
        val phaseChanged = detail != lastForegroundDetail
        val leavingIndeterminate = lastProgressWasIndeterminate
        if (!leavingIndeterminate && !phaseChanged && percent == lastProgressPercent &&
            now - lastProgressPublishAtMs < 400L && done < total) return
        lastProgressPercent = percent
        lastProgressPublishAtMs = now
        lastProgressWasIndeterminate = false
        lastIndeterminateDetail = null
        safeSetProgress(workDataOf(
            KEY_PROGRESS to done,
            KEY_TOTAL to total,
            KEY_PERCENT to percent,
            KEY_DETAIL to detail,
            KEY_INDETERMINATE to false,
            KEY_PROGRESS_IS_BYTES to (total != 100L),
            KEY_PROGRESS_UPDATED_AT to System.currentTimeMillis(),
            KEY_STARTED_AT to taskStartedAtWallClockMs
        ))
        if (phaseChanged || percent >= 100 || now - lastForegroundAtMs >= 900L) {
            lastForegroundAtMs = now
            lastForegroundDetail = detail
            safeSetForeground(createForegroundInfo(activeForegroundTitle, percent, detail, indeterminate = false))
        }
    }

    /**
     * Fire-and-forget progress for per-item loops (delete/copy/move). A slow WorkManager
     * progress write or notification update must not throttle the loop itself; while one
     * publish is in flight, newer requests are dropped.
     */
    internal fun publishIndeterminateProgressAsync(detail: String) {
        if (!progressInFlight.compareAndSet(false, true)) return
        progressScope.launch {
            try {
                publishIndeterminateProgress(detail)
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Worker stopped; nothing to report.
            } catch (_: Throwable) {
                // Progress is best-effort and never aborts the file operation.
            } finally {
                progressInFlight.set(false)
            }
        }
    }

    internal suspend fun publishIndeterminateProgress(detail: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (detail == lastIndeterminateDetail && now - lastProgressPublishAtMs < 400L) return
        lastProgressPublishAtMs = now
        lastIndeterminateDetail = detail
        lastProgressPercent = 0
        lastProgressWasIndeterminate = true
        safeSetProgress(workDataOf(
            KEY_PROGRESS to 0L,
            KEY_TOTAL to 100L,
            KEY_DETAIL to detail,
            KEY_PERCENT to 0,
            KEY_INDETERMINATE to true,
            KEY_PROGRESS_IS_BYTES to false,
            KEY_PROGRESS_UPDATED_AT to System.currentTimeMillis(),
            KEY_STARTED_AT to taskStartedAtWallClockMs
        ))
        if (detail != lastForegroundDetail || now - lastForegroundAtMs >= 900L) {
            lastForegroundAtMs = now
            lastForegroundDetail = detail
            safeSetForeground(createForegroundInfo(activeForegroundTitle, 0, detail, indeterminate = true))
        }
    }

    /**
     * Archive callbacks can run on the blocking IO thread. Publish through WorkManager's
     * thread-safe async APIs directly; do not depend on a coroutine pump that could fail
     * silently while the archive engine continues writing.
     */
    internal fun offerCallbackProgress(
        percent: Int,
        detail: String,
        indeterminate: Boolean,
        completedBytes: Long? = null,
        totalBytes: Long? = null
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        val safePercent = percent.coerceIn(0, 100)
        lastCallbackEventAtMs = now
        lastCallbackDetail = detail
        val phaseChanged: Boolean
        val publishProgressNow: Boolean
        val publishForegroundNow: Boolean
        synchronized(callbackProgressLock) {
            phaseChanged = lastCallbackIndeterminate == null || lastCallbackIndeterminate != indeterminate
            lastCallbackIndeterminate = indeterminate
            publishProgressNow = phaseChanged || now - lastCallbackProgressAtMs >= 250L || safePercent >= 100
            if (publishProgressNow) lastCallbackProgressAtMs = now
            publishForegroundNow = phaseChanged || now - lastForegroundAtMs >= 900L || safePercent >= 100
            if (publishForegroundNow) {
                lastForegroundAtMs = now
                lastForegroundDetail = detail
            }
        }
        if (!publishProgressNow && !publishForegroundNow) return
        val hasByteMetrics = !indeterminate && completedBytes != null && totalBytes != null && totalBytes > 0L
        val safeTotalBytes = totalBytes?.coerceAtLeast(0L) ?: 0L
        val safeCompletedBytes = completedBytes?.coerceIn(0L, safeTotalBytes) ?: 0L
        // Calculate the visible percentage from the byte counters themselves. Creator
        // callbacks clamp tiny non-zero values to 1% for compatibility; using that
        // value directly would visibly overstate progress at the start of multi-GB jobs.
        val visiblePercent = when {
            indeterminate -> 0
            hasByteMetrics && safePercent >= 100 && safeCompletedBytes >= safeTotalBytes -> 100
            hasByteMetrics -> ((safeCompletedBytes.toDouble() / safeTotalBytes.toDouble()) * 100.0)
                .toInt().coerceIn(0, 99)
            else -> safePercent
        }
        val data = workDataOf(
            KEY_PROGRESS to if (hasByteMetrics) safeCompletedBytes else if (indeterminate) 0L else safePercent.toLong(),
            KEY_TOTAL to if (hasByteMetrics) safeTotalBytes else 100L,
            KEY_PERCENT to visiblePercent,
            KEY_DETAIL to detail,
            KEY_INDETERMINATE to indeterminate,
            KEY_PROGRESS_IS_BYTES to hasByteMetrics,
            KEY_PROGRESS_UPDATED_AT to System.currentTimeMillis(),
            KEY_STARTED_AT to taskStartedAtWallClockMs
        )
        if (publishProgressNow) {
            try {
                val future = setProgressAsync(data)
                future.addListener({
                    try {
                        future.get()
                    } catch (error: Throwable) {
                        callbackPublishError = "WorkManager 进度写入失败：${error.message ?: error.javaClass.simpleName}"
                        DiagnosticLog.e(TAG, "Unable to publish archive progress", error)
                    }
                }, directExecutor)
            } catch (error: Throwable) {
                callbackPublishError = "WorkManager 进度提交失败：${error.message ?: error.javaClass.simpleName}"
                DiagnosticLog.e(TAG, "Unable to submit archive progress", error)
            }
        }
        if (publishForegroundNow) {
            try {
                val foregroundFuture = setForegroundAsync(
                    createForegroundInfo(activeForegroundTitle, visiblePercent, detail, indeterminate)
                )
                foregroundFuture.addListener({
                    try {
                        foregroundFuture.get()
                    } catch (error: Throwable) {
                        callbackPublishError = "前台通知刷新失败：${error.message ?: error.javaClass.simpleName}"
                        DiagnosticLog.e(TAG, "Unable to update archive foreground notification", error)
                    }
                }, directExecutor)
            } catch (error: Throwable) {
                callbackPublishError = "前台通知提交失败：${error.message ?: error.javaClass.simpleName}"
                DiagnosticLog.e(TAG, "Unable to submit archive foreground notification", error)
            }
        }
    }

    internal suspend fun <T> runWithCallbackProgress(
        monitorNoProgress: Boolean = false,
        block: () -> T
    ): T {
        if (!monitorNoProgress) return withContext(Dispatchers.IO) { block() }
        return coroutineScope {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val monitor = launch(Dispatchers.Default) {
                var lastWarningAt = 0L
                while (isActive) {
                    delay(2_500L)
                    val now = android.os.SystemClock.elapsedRealtime()
                    val lastEvent = lastCallbackEventAtMs.takeIf { it > 0L } ?: startedAt
                    if (!isStopped && now - lastEvent >= 8_000L && now - lastWarningAt >= 8_000L) {
                        lastWarningAt = now
                        val lastStage = lastCallbackDetail ?: "等待压缩引擎开始读取"
                        try {
                            publishIndeterminateProgress("ZIP：等待文件 I/O 响应；最后阶段：$lastStage")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            callbackPublishError = "进度心跳更新失败：${error.message ?: error.javaClass.simpleName}"
                            DiagnosticLog.e(TAG, "ZIP progress heartbeat failed", error)
                        }
                    }
                }
            }
            try {
                withContext(Dispatchers.IO) { block() }
            } finally {
                monitor.cancelAndJoin()
            }
        }
    }

    private fun operationTitle(operation: String): String = when (operation) {
        OP_ARCHIVE_CREATE_ZIP -> "创建 ZIP"
        OP_ARCHIVE_EXTRACT_ZIP -> "解压 ZIP"
        OP_ARCHIVE_CREATE_7Z -> "创建 7Z"
        OP_ARCHIVE_EXTRACT_7Z -> "解压 7Z"
        OP_ARCHIVE_CREATE_RAR5 -> "已停用的 RAR 创建任务"
        OP_ARCHIVE_EXTRACT_RAR -> "解压 RAR"
        OP_ARCHIVE_CREATE_TAR -> "创建 TAR"
        OP_ARCHIVE_EXTRACT_TAR -> "解压 TAR"
        OP_ARCHIVE_EDIT_ZIP, OP_ARCHIVE_EDIT_7Z -> "编辑压缩包"
        OP_ARCHIVE_TEST -> "校验压缩包"
        OP_COPY -> "复制文件"
        OP_MOVE -> "移动文件"
        OP_DELETE -> "删除文件"
        OP_DELETE_EMPTY_DIR -> "清理空文件夹"
        OP_RENAME, OP_RENAME_BATCH -> "重命名"
        else -> "文件操作"
    }

    internal class CopyCounter(
        var nodes: Int = 0,
        val totalBytes: Long = 0L,
        var bytes: Long = 0L,
        var lastPublishedBytes: Long = 0L,
        var lastSpeedSampleBytes: Long = 0L,
        var lastSpeedSampleAtMs: Long = 0L,
        var smoothedBytesPerSecond: Double = 0.0
    )

    companion object {
        const val OP_COPY = "copy"
        const val OP_MOVE = "move"
        const val OP_DELETE = "delete"
        const val OP_DELETE_EMPTY_DIR = "delete_empty_dir"
        const val OP_SHA256 = "sha256"
        const val OP_RENAME = "rename"
        const val OP_RENAME_BATCH = "rename_batch"
        const val OP_SIZE = "size"
        const val OP_ARCHIVE_TEST = "archive_test"
        const val OP_ARCHIVE_CREATE_ZIP = "archive_create_zip"
        const val OP_ARCHIVE_EXTRACT_ZIP = "archive_extract_zip"
        const val OP_ARCHIVE_EXTRACT_TAR = "archive_extract_tar"
        const val OP_ARCHIVE_CREATE_RAR5 = "archive_create_rar5"
        const val OP_ARCHIVE_CREATE_TAR = "archive_create_tar"
        const val OP_ARCHIVE_EXTRACT_RAR = "archive_extract_rar"
        const val OP_ARCHIVE_EXTRACT_7Z = "archive_extract_7z"
        const val OP_ARCHIVE_CREATE_7Z = "archive_create_7z"
        const val OP_ARCHIVE_EDIT_ZIP = "archive_edit_zip"
        const val OP_ARCHIVE_EDIT_7Z = "archive_edit_7z"
        const val OP_ARCHIVE_EXTRACT_GZIP = "archive_extract_gzip"
        const val OP_ARCHIVE_EXTRACT_BZIP2 = "archive_extract_bzip2"
        const val OP_ARCHIVE_EXTRACT_XZ = "archive_extract_xz"
        const val FORMAT_ZIP = "zip"
        const val FORMAT_RAR = "rar"
        const val FORMAT_7Z = "7z"
        const val FORMAT_TAR = "tar"
        const val FORMAT_TAR_GZIP = "tar.gz"
        const val FORMAT_TAR_BZIP2 = "tar.bz2"
        const val FORMAT_TAR_XZ = "tar.xz"
        const val KEY_RESULT = "result"
        const val KEY_ERROR = "error"
        const val KEY_FAILURE_PHASE = "failure_phase"
        const val KEY_FAILURE_CLASS = "failure_class"
        const val KEY_FAILURE_TIME = "failure_time"
        const val KEY_PROGRESS = "progress"
        const val KEY_TOTAL = "total"
        const val KEY_PERCENT = "percent"
        const val KEY_DETAIL = "detail"
        const val KEY_INDETERMINATE = "progress_indeterminate"
        const val KEY_PROGRESS_IS_BYTES = "progress_is_bytes"
        const val KEY_PROGRESS_UPDATED_AT = "progress_updated_at"
        const val KEY_STARTED_AT = "task_started_at_wall_clock_ms"
        internal const val PROGRESS_INTERVAL_BYTES = 4L * 1024L * 1024L
        const val KEY_OPERATION = "operation"
        const val KEY_SOURCE = "source"
        const val KEY_TARGET = "target"
        const val KEY_SOURCE_IS_DIRECTORY = "source_is_directory"
        const val KEY_OVERWRITE = "overwrite_target"
        const val KEY_TASK_STATE = "task_state"
        const val KEY_SIZE = "size_bytes"
        const val KEY_FORMAT = "archive_format"
        const val KEY_SECRET = "encrypted_task_secret"
        const val KEY_SOURCES = "source_paths"
        const val KEY_SOURCES_MANIFEST = "source_manifest_path"
        const val KEY_PUBLISH_TO_PARENT = "archive_publish_to_parent"
        const val KEY_COMPRESSION_LEVEL = "compression_level"
        const val KEY_SPLIT_SIZE = "split_size_bytes"
        const val KEY_VOLUME_COUNT = "volume_count"
        const val KEY_ENCRYPTED = "encrypted"
        const val KEY_SELECTED_NAMES = "selected_entry_names"
        const val KEY_BEST_EFFORT_RECOVERY = "best_effort_zip_recovery"
        const val KEY_ZIP_CHARSET = "zip_filename_charset"
        const val KEY_ZIP_ENCRYPTION_MODE = "zip_encryption_mode"
        const val KEY_REMOVE_NAMES = "remove_entry_names"
        const val KEY_RENAME_OLD = "rename_old_name"
        const val KEY_RENAME_NEW = "rename_new_name"
        const val KEY_RENAME_DIRECTORY = "rename_is_directory"
        const val KEY_ADD_FILES = "archive_add_files"
        const val KEY_KEPT_ENTRIES = "kept_entries"
        const val KEY_REMOVED_ENTRIES = "removed_entries"
        const val KEY_RENAMED_ENTRIES = "renamed_entries"
        const val KEY_ADDED_ENTRIES = "added_entries"
        const val KEY_BYTES_COPIED = "bytes_copied"
        const val KEY_ENTRY_COUNT = "entry_count"
        const val KEY_BYTES_READ = "bytes_read"
        const val KEY_FAILED_ENTRIES = "failed_archive_entries"
        const val KEY_FAILED_ENTRY_COUNT = "failed_archive_entry_count"
        const val KEY_CRC_CHECKS = "crc_checks"
        const val TASK_FAILED = "failed"
        private const val TAG = "PersistentFileTaskWorker"
        private const val MAX_RETRIES = 2
        // Some OEM ROMs reject or stall foreground promotion for every request. Waiting the
        // full promotion timeout once per queued file makes multi-item batches crawl, so a
        // failed promotion parks later tasks on the plain-notification path for a bounded
        // window instead of retrying the same stall. A later success clears it immediately.
        private const val FOREGROUND_DEGRADATION_WINDOW_MS = 5L * 60L * 1000L
        @Volatile private var foregroundDegradedUntilMs = 0L

        internal fun isForegroundPromotionDegraded(): Boolean =
            android.os.SystemClock.elapsedRealtime() < foregroundDegradedUntilMs

        private fun markForegroundPromotionDegraded() {
            foregroundDegradedUntilMs =
                android.os.SystemClock.elapsedRealtime() + FOREGROUND_DEGRADATION_WINDOW_MS
        }

        private fun clearForegroundPromotionDegraded() {
            foregroundDegradedUntilMs = 0L
        }
        internal const val MAX_DEPTH = 128
        internal const val MAX_NODES = 100_000

        fun enqueue(context: Context, operation: String, source: File, target: File? = null): UUID =
            enqueueBatch(context, listOf(PersistentFileTaskSpec(operation, source, target))).single()

        fun enqueueBatchRename(context: Context, plans: List<Pair<File, File>>): List<UUID> {
            val manifest = PersistentBatchRenameStore.write(context, plans)
            return try {
                enqueueBatch(context, listOf(PersistentFileTaskSpec(OP_RENAME_BATCH, File(manifest))))
            } catch (error: Throwable) {
                PersistentBatchRenameStore.delete(context, manifest)
                throw error
            }
        }

        /** Archive-only create/extract batches use the direct foreground queue; other batches remain ordered WorkManager chains. */
        fun enqueueBatch(
            context: Context,
            tasks: List<PersistentFileTaskSpec>,
            deleteSourceBatchSources: List<File>? = null
        ): List<UUID> {
            require(tasks.isNotEmpty())
            val directArchiveOperations = setOf(
                OP_ARCHIVE_CREATE_ZIP, OP_ARCHIVE_EXTRACT_ZIP,
                OP_ARCHIVE_CREATE_7Z, OP_ARCHIVE_EXTRACT_7Z,
                OP_ARCHIVE_EXTRACT_RAR,
                OP_ARCHIVE_CREATE_TAR, OP_ARCHIVE_EXTRACT_TAR,
                OP_ARCHIVE_EXTRACT_GZIP, OP_ARCHIVE_EXTRACT_BZIP2, OP_ARCHIVE_EXTRACT_XZ
            )
            val directArchiveBatch = tasks.all { it.operation in directArchiveOperations }
            val directInputs = ArrayList<Data>(tasks.size)
            val directIds = if (directArchiveBatch) tasks.map { UUID.randomUUID() } else emptyList()
            val batchCommitId = if (deleteSourceBatchSources != null) UUID.randomUUID().toString() else null
            require(deleteSourceBatchSources == null || directArchiveBatch) { "源文件批量删除只支持直接归档队列" }
            val registeredMetadataIds = ArrayList<UUID>(tasks.size)
            val requests = try { tasks.map { task ->
                try {
                require(task.operation in setOf(OP_COPY, OP_MOVE, OP_DELETE, OP_DELETE_EMPTY_DIR, OP_SHA256, OP_RENAME, OP_RENAME_BATCH, OP_SIZE, OP_ARCHIVE_TEST, OP_ARCHIVE_CREATE_ZIP, OP_ARCHIVE_EXTRACT_ZIP, OP_ARCHIVE_EXTRACT_TAR, OP_ARCHIVE_CREATE_TAR, OP_ARCHIVE_EXTRACT_7Z, OP_ARCHIVE_CREATE_7Z, OP_ARCHIVE_EDIT_ZIP, OP_ARCHIVE_EDIT_7Z, OP_ARCHIVE_EXTRACT_RAR, OP_ARCHIVE_EXTRACT_GZIP, OP_ARCHIVE_EXTRACT_BZIP2, OP_ARCHIVE_EXTRACT_XZ))
                require(!task.overwriteTarget || task.operation == OP_COPY || task.operation == OP_MOVE)
                require(task.source.isAbsolute)
                if (task.operation == OP_COPY || task.operation == OP_MOVE || task.operation == OP_RENAME) {
                    require(task.target != null && task.target.isAbsolute)
                }
                if (task.operation == OP_ARCHIVE_TEST) require(task.format in setOf(FORMAT_ZIP, FORMAT_RAR, FORMAT_7Z, FORMAT_TAR))
                if (task.operation == OP_ARCHIVE_EDIT_ZIP || task.operation == OP_ARCHIVE_EDIT_7Z) {
                    require(task.removeNames.isNotEmpty() || task.renameOldName != null || task.addFiles.isNotEmpty())
                    require((task.renameOldName == null) == (task.renameNewName == null))
                    require(!(task.removeNames.isNotEmpty() && task.renameOldName != null))
                    require(!(task.addFiles.isNotEmpty() && (task.removeNames.isNotEmpty() || task.renameOldName != null)))
                }
                if (task.operation == OP_ARCHIVE_CREATE_7Z) {
                    require(task.target != null && task.target.isAbsolute && task.sources.isNotEmpty())
                    require(task.splitSizeBytes == null || task.splitSizeBytes >= 64L * 1024L)
                }
                if (task.operation == OP_ARCHIVE_EXTRACT_7Z) {
                    require(task.target != null && task.target.isAbsolute)
                    require(task.selectedNames == null || task.selectedNames.isNotEmpty())
                }
                if (task.operation == OP_ARCHIVE_EXTRACT_RAR) {
                    require(task.target != null && task.target.isAbsolute)
                    require(task.selectedNames == null || task.selectedNames.isNotEmpty())
                }
                if (task.operation == OP_ARCHIVE_CREATE_TAR) {
                    require(task.target != null && task.target.isAbsolute && task.sources.isNotEmpty())
                }
                if (task.operation == OP_ARCHIVE_CREATE_TAR) {
                    require(task.format in setOf(FORMAT_TAR, FORMAT_TAR_GZIP, FORMAT_TAR_BZIP2, FORMAT_TAR_XZ))
                }
                if (task.operation == OP_ARCHIVE_EXTRACT_TAR) {
                    require(task.target != null && task.target.isAbsolute)
                    require(task.selectedNames == null || task.selectedNames.isNotEmpty())
                }
                if (task.operation == OP_ARCHIVE_EXTRACT_ZIP) {
                    require(task.target != null && task.target.isAbsolute)
                    require(task.selectedNames == null || task.selectedNames.isNotEmpty())
                }
                if (task.operation == OP_ARCHIVE_CREATE_ZIP) {
                    require(task.target != null && task.target.isAbsolute && task.sources.isNotEmpty())
                    require(task.compressionLevel in 0..2)
                    require(task.splitSizeBytes == null || task.splitSizeBytes >= 64L * 1024L)
                }
                val data = Data.Builder().putString(KEY_OPERATION, task.operation)
                    .putString(KEY_SOURCE, task.source.absolutePath)
                    .putString(KEY_TARGET, task.target?.absolutePath)
                    // Capture before enqueue: MOVE/DELETE may detach the source before observers run.
                    .putBoolean(KEY_SOURCE_IS_DIRECTORY, task.source.isDirectory)
                    .putBoolean(KEY_OVERWRITE, task.overwriteTarget)
                    .putString(KEY_FORMAT, task.format)
                    .putString(KEY_RENAME_OLD, task.renameOldName)
                    .putString(KEY_RENAME_NEW, task.renameNewName)
                    .putBoolean(KEY_RENAME_DIRECTORY, task.renameDirectory)
                    .putInt(KEY_COMPRESSION_LEVEL, task.compressionLevel)
                    .putLong(KEY_SPLIT_SIZE, task.splitSizeBytes ?: -1L)
                    .putBoolean(KEY_BEST_EFFORT_RECOVERY, task.bestEffortRecovery)
                    .putString(KEY_ZIP_CHARSET, task.zipCharsetName)
                    .putInt(KEY_ZIP_ENCRYPTION_MODE, task.zipEncryptionMode.coerceIn(1, 4))
                // WorkManager's putStringArray requires a non-null array object.
                // Omit optional keys when their values do not apply to this operation.
                if (task.operation == OP_ARCHIVE_CREATE_ZIP || task.operation == OP_ARCHIVE_CREATE_7Z || task.operation == OP_ARCHIVE_CREATE_TAR) {
                    if (directArchiveBatch) {
                        // Large multi-selection paths can exceed WorkManager Data's 10 KiB cap.
                        // The foreground service reads this durable manifest instead.
                        data.putString(KEY_SOURCES_MANIFEST, ArchiveSourceManifestStore.write(context, task.sources))
                    } else {
                        data.putStringArray(KEY_SOURCES, task.sources.map { it.absolutePath as String? }.toTypedArray())
                    }
                }
                task.selectedNames?.let { names ->
                    data.putStringArray(KEY_SELECTED_NAMES, names.map { it as String? }.toTypedArray())
                }
                if (task.operation == OP_ARCHIVE_EDIT_ZIP || task.operation == OP_ARCHIVE_EDIT_7Z) {
                    data.putStringArray(KEY_REMOVE_NAMES, task.removeNames.map { it as String? }.toTypedArray())
                    data.putStringArray(KEY_ADD_FILES, task.addFiles.map { it.absolutePath as String? }.toTypedArray())
                }
                task.secret?.let { password ->
                    try {
                        PersistentTaskSecret.putEncrypted(data, password)
                    } finally {
                        password.fill('\u0000')
                    }
                } ?: task.encryptedSecret?.let { encrypted ->
                    PersistentTaskSecret.putEncryptedBytes(data, encrypted)
                }
                batchCommitId?.let { data.putString(ArchiveBatchCommitStore.key(), it) }
                val input = data.build()
                if (directArchiveBatch) {
                    directInputs.add(input)
                    null
                } else {
                    OneTimeWorkRequestBuilder<PersistentFileTaskWorker>().setInputData(input).build().also { request ->
                        PersistentTaskMetadataStore.put(context.applicationContext, request.id, input)
                        registeredMetadataIds.add(request.id)
                        PersistentTaskDiagnosticJournal.record(context.applicationContext, request.id, "任务已登记，等待加入队列", "operation=${task.operation}; source=${task.source.absolutePath}; target=${task.target?.absolutePath.orEmpty()}")
                    }
                }
                } finally {
                    // Task specs own these sensitive buffers. Wipe them even when
                    // validation, manifest creation, or WorkManager serialization fails.
                    task.secret?.fill('\u0000')
                    task.encryptedSecret?.fill(0)
                }
            } } catch (buildError: Throwable) {
                // If mapping stops at an invalid task, later specs were never entered by
                // the map lambda. Wipe every remaining caller-owned secret as well.
                tasks.forEach { task ->
                    task.secret?.fill('\u0000')
                    task.encryptedSecret?.fill(0)
                }
                registeredMetadataIds.forEach { id ->
                    runCatching { PersistentTaskMetadataStore.remove(context.applicationContext, id) }
                }
                throw buildError
            }
            if (directArchiveBatch) {
                try {
                    if (batchCommitId != null) {
                        val normalizedDeleteSources = FileManagerSelectionOperations.topLevelSelectedFiles(
                            deleteSourceBatchSources ?: emptyList()
                        )
                        ArchiveBatchCommitStore.prepare(
                            context.applicationContext, batchCommitId, directIds, normalizedDeleteSources
                        )
                    }
                    directIds.forEachIndexed { index, id ->
                        ArchiveTaskForegroundService.enqueue(
                            context.applicationContext, id, directInputs[index],
                            startService = batchCommitId == null && index == directIds.lastIndex
                        )
                    }
                    if (batchCommitId != null) {
                        ArchiveBatchCommitStore.activate(context.applicationContext, batchCommitId)
                        ArchiveTaskForegroundService.start(context.applicationContext)
                    }
                } catch (error: Throwable) {
                    batchCommitId?.let { ArchiveBatchCommitStore.abort(context.applicationContext, it, error.message ?: "队列提交失败") }
                    directIds.forEach { id ->
                        runCatching { ArchiveTaskForegroundService.discard(context.applicationContext, id, error.message ?: "服务启动失败") }
                    }
                    directInputs.forEachIndexed { index, input ->
                        val taskId = directIds.getOrNull(index)?.toString()
                        val queueItem = taskId?.let {
                            ArchiveDirectQueueStore.findByTaskId(context.applicationContext, it)
                        }
                        // A durable FAILED row retains its manifest for the task-center
                        // retry action. Delete only when no queue row remains and no
                        // executor still owns the task.
                        if (queueItem == null && (taskId == null || !ArchiveTaskExecutionGuard.isActive(taskId))) {
                            ArchiveSourceManifestStore.deleteIfUnreferenced(
                                context.applicationContext,
                                input.getString(KEY_SOURCES_MANIFEST)
                            )
                        }
                    }
                    throw error
                }
                return directIds
            }
            val workRequests = requests.filterNotNull()
            var continuation = WorkManager.getInstance(context.applicationContext)
                .beginUniqueWork(UNIQUE_QUEUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, workRequests.first())
            if (workRequests.size > 1) continuation = continuation.then(workRequests.drop(1))
            try {
                continuation.enqueue()
            } catch (enqueueError: Throwable) {
                // Metadata is written before enqueue so a fast Worker can never race ahead
                // of its retry record. If WorkManager rejects the chain, roll those records
                // back instead of leaving unreachable task inputs behind.
                workRequests.forEach { request ->
                    runCatching { PersistentTaskMetadataStore.remove(context.applicationContext, request.id) }
                }
                throw enqueueError
            }
            return workRequests.map { it.id }
        }

        fun cancelAll(context: Context) {
            val app = context.applicationContext
            // The archive-only queue is independent from WorkManager; cancel both paths.
            ArchiveTaskForegroundService.cancelAll(app)
            WorkManager.getInstance(app).cancelUniqueWork(UNIQUE_QUEUE_NAME)
        }

        // Fast-cancel IDs let blocking file loops react before WorkManager's stop
        // signal reaches the Worker. Queued tasks may never enter doWork(), so retain
        // requests with a bounded lifetime instead of leaking UUIDs forever.
        private val fastCancelRequests = java.util.concurrent.ConcurrentHashMap<UUID, Long>()
        private val lastFastCancelPruneAtMs = java.util.concurrent.atomic.AtomicLong(0L)
        private const val FAST_CANCEL_TTL_MS = 60L * 60L * 1000L
        private const val FAST_CANCEL_PRUNE_INTERVAL_MS = 60L * 1000L

        private fun pruneExpiredFastCancels(now: Long) {
            val last = lastFastCancelPruneAtMs.get()
            if (now - last < FAST_CANCEL_PRUNE_INTERVAL_MS ||
                !lastFastCancelPruneAtMs.compareAndSet(last, now)) return
            val cutoff = now - FAST_CANCEL_TTL_MS
            fastCancelRequests.entries.removeIf { it.value < cutoff }
        }

        fun requestFastCancel(id: UUID) {
            val now = android.os.SystemClock.elapsedRealtime()
            pruneExpiredFastCancels(now)
            fastCancelRequests[id] = now
        }

        internal fun isFastCancelled(id: UUID): Boolean {
            val now = android.os.SystemClock.elapsedRealtime()
            pruneExpiredFastCancels(now)
            val requestedAt = fastCancelRequests[id] ?: return false
            if (now - requestedAt > FAST_CANCEL_TTL_MS) {
                fastCancelRequests.remove(id, requestedAt)
                return false
            }
            return true
        }

        private fun clearFastCancel(id: UUID) {
            fastCancelRequests.remove(id)
        }

        fun cancel(context: Context, id: UUID) {
            val app = context.applicationContext
            requestFastCancel(id)
            // UUIDs from direct archive enqueue() are not WorkManager IDs.
            ArchiveTaskForegroundService.cancelTask(app, id)
            WorkManager.getInstance(app).cancelWorkById(id)
        }
        fun observe(context: Context) = WorkManager.getInstance(context.applicationContext).getWorkInfosForUniqueWorkLiveData(UNIQUE_QUEUE_NAME)
        private const val UNIQUE_QUEUE_NAME = "persistent-file-task-serial-queue"
    }
}
