package com.example.videostego

import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.lifecycle.Observer
import java.io.File
import java.io.IOException
import java.util.UUID

internal fun MainActivity.friendlyErrorMessage(error: Throwable): String {
        val raw = (error.message ?: error.javaClass.simpleName).trim()
        val lower = raw.lowercase(java.util.Locale.ROOT)
        return when {
            lower.contains("用户取消") -> "已取消"
            lower.contains("认证失败") || lower.contains("tag mismatch") || lower.contains("mac check") ->
                "密码错误，或文件已损坏/被修改（数据块认证失败）"
            lower.contains("bad password") || (lower.contains("密码") && lower.contains("错误")) ->
                "密码错误，或不是本工具生成的有效隐写文件"
            lower.contains("没有找到") && lower.contains("隐藏") ->
                "未检测到本工具写入的隐藏数据（可能不是隐写文件，或格式不匹配）"
            lower.contains("permission") || lower.contains("eacces") || lower.contains("权限") ->
                "没有文件读写权限，请检查系统授权后重试"
            lower.contains("nospace") || lower.contains("enospc") || lower.contains("space") ->
                "存储空间不足，请清理后重试"
            lower.contains("无法创建输出") || lower.contains("无法打开") ->
                "无法访问所选系统文件夹/文件：$raw"
            lower.contains("完整性校验失败") -> raw
            raw.length > 160 -> raw.take(157) + "..."
            else -> raw
        }
    }

    /** 统一收尾：复位任务标志、按钮、通知；隐藏失败/取消时停止队列。 */
internal fun MainActivity.finishTaskUi(
        isExtract: Boolean,
        cancelled: Boolean,
        success: Boolean,
        finishRuntime: Boolean = true,
        finishHistory: Boolean = true
    ) {
        if (finishRuntime) StegoTaskRuntime.finish(success, cancelled)
        stopStegoForegroundService()
        val historyId = activeHistoryTaskId
        if (finishHistory && historyId > 0L) {
            val historyState = when {
                success -> FileTaskHistory.State.FINISHED
                cancelled -> FileTaskHistory.State.CANCELLED
                else -> FileTaskHistory.State.FAILED
            }
            val detail = when (historyState) {
                FileTaskHistory.State.FINISHED -> if (isExtract) "提取完成" else "隐写文件生成完成"
                FileTaskHistory.State.CANCELLED -> if (isExtract) "用户取消提取" else "用户取消隐藏"
                FileTaskHistory.State.PAUSED -> "任务已暂停，检查点已保留"
                else -> if (isExtract) "提取失败，未完成输出已清理" else "隐藏失败，未完成输出已清理"
            }
            taskHistory.finishExternal(historyId, historyState, detail)
        }
        activeHistoryTaskId = 0L
        activeForegroundTaskId = null
        isTaskRunning = false
        if (isExtract) {
            activeTaskIsExtract = false
        } else {
            if (!success) activeEmbedOutputUri = null
        }
        uiThread {
            progress.visibility = View.GONE
            cancelEmbedButton?.visibility = View.GONE
            cancelEmbedButton?.isEnabled = true
            cancelEmbedButton?.text = "取消当前任务"
            refreshQueueButtonLabels()
        }
        cancelNotification()
        if (!success && !isExtract && (queueAwaitingEmbedFinish || queueRunning)) {
            // Keep the failing carrier and all later carriers. The user can retry the queue
            // after correcting the password, storage grant, or source-file problem.
            onEmbedQueueTaskFailed(cancelled)
        }
    }

    /** ZIP/APK 写入后完整性检查：专用隐藏条目必须存在；原条目应全部保留。 */
internal fun MainActivity.stopStegoForegroundService() {
        runCatching { stopService(Intent(this, FileTaskForegroundService::class.java)) }
    }

    /** Reconnect the UI to a WorkManager job after Activity/process recreation. */
internal fun MainActivity.restoreActiveVstWork() {
        val foregroundTask = ForegroundTaskRegistry.active(applicationContext)
        if (foregroundTask != null) {
            val savedState = taskHistory.records().firstOrNull { it.id == foregroundTask.historyId }?.state
            if (!shouldResumeRegisteredTaskAfterActivityRestore(savedState, foregroundTask.paused)) {
                // Paused/failed/interrupted tasks wait for an explicit user action.
                // A terminal record can be left behind if the process dies between
                // writing history and deleting temporary manifests; never replay it.
                activeHistoryTaskId = foregroundTask.historyId
                activeForegroundTaskId = foregroundTask.taskId
                activeTaskIsExtract = foregroundTask.isExtract
                isTaskRunning = false
                if (savedState == FileTaskHistory.State.FINISHED || savedState == FileTaskHistory.State.CANCELLED) {
                    runCatching { PersistentTaskArtifactStore.clear(applicationContext.noBackupFilesDir, foregroundTask.taskId) }
                    runCatching { PersistentTaskExtractionStore.clear(applicationContext.noBackupFilesDir, foregroundTask.taskId) }
                    runCatching { PersistentStegoTaskRequestStore.cleanupTaskFiles(applicationContext, foregroundTask.taskId) }
                    ForegroundTaskRegistry.clear(applicationContext, foregroundTask.taskId)
                }
                return
            }
            if (!StegoTaskRuntime.isRunning() && !PersistentStegoTaskRequestStore.hasTaskRecord(applicationContext, foregroundTask.taskId)) {
                if (foregroundTask.historyId > 0L) {
                    taskHistory.finishExternal(foregroundTask.historyId, FileTaskHistory.State.INTERRUPTED, "后台任务记录不存在，无法自动恢复")
                }
                ForegroundTaskRegistry.clear(applicationContext, foregroundTask.taskId)
            } else {
                activeHistoryTaskId = foregroundTask.historyId
                activeForegroundTaskId = foregroundTask.taskId
                activeTaskIsExtract = foregroundTask.isExtract
                isTaskRunning = true
                if (!StegoTaskRuntime.isRunning()) {
                    runCatching { FileTaskForegroundService.start(applicationContext, foregroundTask) }
                        .onFailure { recordDiagnostic("恢复前台文件任务失败", it) }
                }
                return
            }
        }
        // Backward compatibility: reconcile WorkManager jobs created by earlier app versions.
        // A non-empty registry does not prove it contains every request: the process
        // may have died after enqueue() but before rememberCurrent() persisted a new ID.
        val allWork = StegoVstWorkScheduler.observeAll(applicationContext)
        lateinit var recoveryObserver: Observer<List<WorkInfo>>
        recoveryObserver = Observer { workInfos ->
            if (activeStegoWorkId != null || isFinishing || isDestroyed) {
                allWork.removeObserver(recoveryObserver)
                activeStegoRecoveryObserver = null
                return@Observer
            }
            val activeWorks = workInfos
                .filter { !it.state.isFinished && it.tags.contains("stego_work") }
            if (activeWorks.isEmpty()) return@Observer
            allWork.removeObserver(recoveryObserver)
            activeStegoRecoveryObserver = null

            // A process can die after WorkManager commits a request but before its ID
            // is written to our registry. Rebuild the registry from every unfinished
            // tagged request, not just one. The creation-time tag is stable metadata
            // supplied by our own scheduler; retry count is not task chronology.
            fun createdAt(info: WorkInfo): Long = info.tags.firstNotNullOfOrNull { tag ->
                tag.takeIf { it.startsWith("stego_created_") }
                    ?.removePrefix("stego_created_")?.toLongOrNull()
            } ?: 0L
            activeWorks.sortedWith(compareBy<WorkInfo> { createdAt(it) }.thenBy { it.id.toString() }).forEach { pending ->
                val pendingIsExtract = pending.tags.contains("stego_extract")
                StegoVstWorkScheduler.rememberCurrent(applicationContext, pending.id, pendingIsExtract)
            }
            // Reconnect to the newest request first, using the same deterministic
            // timestamp/UUID ordering used while rebuilding the registry.
            val active = activeWorks.maxWithOrNull(
                compareBy<WorkInfo> { createdAt(it) }.thenBy { it.id.toString() }
            ) ?: return@Observer
            val workId = active.id
            activeStegoWorkId = workId
            activeTaskIsExtract = active.tags.contains("stego_extract")
            isTaskRunning = true
            activeHistoryTaskId = taskHistory.beginExternal(if (activeTaskIsExtract) "恢复：WorkManager 后台提取" else "恢复：WorkManager 后台隐藏")
            progress.visibility = View.VISIBLE
            progress.progress = active.progress.getInt(StegoVstEmbedWorker.KEY_PROGRESS, 0).coerceIn(0, 100)
            cancelEmbedButton?.apply {
                visibility = View.VISIBLE
                isEnabled = true
                text = if (activeTaskIsExtract) "取消后台提取任务" else "取消后台隐藏任务"
            }
            updateProgress(if (activeTaskIsExtract) "已恢复后台提取任务状态" else "已恢复后台隐藏任务状态", progress.progress, force = true)
            observeVstWork(workId, null)
        }
        activeStegoRecoveryObserver = recoveryObserver
        allWork.observeForever(recoveryObserver)
    }

    /** Shared observer for newly enqueued and restored VST jobs. */
internal fun MainActivity.observeVstWork(workId: UUID, knownOutputPath: String?) {
        activeStegoWorkObserver?.let { previous ->
            activeStegoWorkId?.let { oldId ->
                StegoVstWorkScheduler.observe(applicationContext, oldId).removeObserver(previous)
            }
        }
        val observer = Observer<WorkInfo?> { info ->
            if (activeStegoWorkId != workId) return@Observer
            if (info == null) {
                activeStegoWorkObserver?.let { current ->
                    StegoVstWorkScheduler.observe(applicationContext, workId).removeObserver(current)
                }
                activeStegoWorkObserver = null
                activeStegoWorkId = null
                StegoVstWorkScheduler.clearRemembered(applicationContext, workId)
                restoreActiveVstWork()
                return@Observer
            }
            val percent = info.progress.getInt(StegoVstEmbedWorker.KEY_PROGRESS, 0).coerceIn(0, 100)
            val detail = info.progress.getString(StegoVstEmbedWorker.KEY_DETAIL)
                ?: when (info.state) {
                    WorkInfo.State.ENQUEUED -> "后台任务排队中"
                    WorkInfo.State.RUNNING -> if (activeTaskIsExtract) "后台提取处理中" else "后台隐藏处理中"
                    WorkInfo.State.BLOCKED -> if (activeTaskIsExtract) "后台提取等待执行条件" else "后台隐藏等待执行条件"
                    else -> "后台任务状态：${info.state}"
                }
            if (!info.state.isFinished) {
                updateProgress(detail, percent)
                return@Observer
            }
            activeStegoWorkObserver?.let { current ->
                StegoVstWorkScheduler.observe(applicationContext, workId).removeObserver(current)
            }
            activeStegoWorkObserver = null
            activeStegoWorkId = null
            StegoVstWorkScheduler.clearRemembered(applicationContext, workId)
            val succeeded = info.state == WorkInfo.State.SUCCEEDED
            val cancelled = info.state == WorkInfo.State.CANCELLED
            // WorkInfo exposes outputData, not inputData. The task ID is also stored
            // in a stable WorkManager tag, which remains available for cancelled work.
            val taskId = info.tags.firstOrNull { it.startsWith("stego_task_") }
                ?.removePrefix("stego_task_")
                ?.takeIf { it.isNotBlank() }
                ?: info.outputData.getString(StegoVstEmbedWorker.KEY_TASK_ID)
                ?: info.outputData.getString(ZipCarrierExtractWorker.KEY_TASK_ID)
            // Retry durable-input cleanup for every terminal state. The Worker normally
            // performs this in finally; this observer covers interrupted cleanup.
            taskId?.let { StegoVstWorkScheduler.cleanupTask(applicationContext, it) }
            if (cancelled) {
                updateProgress(if (activeTaskIsExtract) "已取消后台提取任务" else "已取消后台隐藏任务", 100, force = true)
            } else if (succeeded) {
                info.outputData.getString(StegoVstEmbedWorker.KEY_OUTPUT_URI)?.let {
                    activeEmbedOutputUri = Uri.parse(it)
                }
                if (activeTaskIsExtract) {
                    val outputs = info.outputData.getStringArray(ZipCarrierExtractWorker.KEY_OUTPUT_URIS).orEmpty()
                    val format = info.outputData.getString(ZipCarrierExtractWorker.KEY_FORMAT) ?: "ZIP"
                    val paths = outputs.map { Uri.parse(it).lastPathSegment ?: it }
                    updateProgress("✅ $format 后台提取完成，共 ${outputs.size} 个文件\n保存位置：\n${paths.joinToString("\n")}", 100, force = true)
                } else {
                    val savedPath = knownOutputPath ?: info.outputData.getString(StegoVstEmbedWorker.KEY_OUTPUT_URI)
                        ?: "所选目录"
                    val format = info.outputData.getString(StegoVstEmbedWorker.KEY_FORMAT) ?: "VST"
                    updateProgress("✅ $format 后台隐藏完成\n保存位置：\n$savedPath", 100, force = true)
                }
            } else {
                val message = info.outputData.getString(StegoVstEmbedWorker.KEY_ERROR) ?: "后台任务失败"
                val failureFormat = info.outputData.getString(ZipCarrierExtractWorker.KEY_FORMAT) ?: "后台"
                updateProgress("❌ ${if (activeTaskIsExtract) "$failureFormat 提取失败" else "后台隐藏失败"}：${friendlyErrorMessage(IOException(message))}", 100, force = true)
            }
            val finishedWasExtract = activeTaskIsExtract
            val continueExtractQueue = finishedWasExtract && completeExtractQueueItem(succeeded)
            finishTaskUi(isExtract = finishedWasExtract, cancelled = cancelled, success = succeeded)
            if (continueExtractQueue) {
                tvStatus.postDelayed({
                    if (!isTaskRunning && !isFinishing && stegoFile != null) doExtract()
                }, 500)
            }
            // Reconnect to the next remembered unfinished task instead of leaving
            // the single-task progress panel idle while other jobs are still active.
            restoreActiveVstWork()
        }
        activeStegoWorkObserver = observer
        StegoVstWorkScheduler.observe(applicationContext, workId).observeForever(observer)
    }

internal fun MainActivity.startVstEmbedWithForegroundService(
        treeUri: Uri,
        requestedOutputName: String,
        password: String,
        carrier: File,
        hiddenFiles: List<File>
    ): Boolean {
        val isZipCarrier = hasZipSignature(carrier)
        val isPdfCarrier = hasPdfSignature(carrier)
        val isMp4Carrier = isIsoBmffCarrier(carrier)
        val outputName = if (isZipCarrier || isPdfCarrier || isMp4Carrier) requestedOutputName
            else requestedOutputName.substringBeforeLast('.', requestedOutputName) + ".vst"
        val formatLabel = when { isZipCarrier -> "ZIP"; isPdfCarrier -> "PDF"; isMp4Carrier -> "MP4"; else -> "VST" }
        return startForegroundStegoTask(
            operation = PersistentStegoTaskRequestStore.Operation.EMBED,
            sourceFiles = listOf(carrier) + hiddenFiles,
            treeUri = treeUri,
            outputName = outputName,
            password = password,
            title = "$formatLabel 隐藏任务",
            isExtract = false,
            onAccepted = if (queueAwaitingEmbedFinish && activeQueueItem != null) {
                // This callback is part of the ownership transfer, not best-effort UI
                // persistence. Let an IOException abort startup so the queue keeps the
                // carrier instead of leaving both the queue and recovery registry owning it.
                { saveEmbedQueueSnapshot(null, embedQueue) }
            } else null
        )
    }

internal fun MainActivity.startForegroundStegoTask(
        operation: PersistentStegoTaskRequestStore.Operation,
        sourceFiles: List<File>,
        treeUri: Uri,
        outputName: String,
        password: String,
        title: String,
        isExtract: Boolean,
        onAccepted: (() -> Unit)? = null
    ): Boolean {
        if (isTaskRunning || StegoTaskRuntime.isRunning()) {
            toast("已有文件任务正在执行")
            return false
        }
        isTaskRunning = true
        activeTaskIsExtract = isExtract
        suppressStegoProgressDialog = false
        stegoProgressCancelPending = false
        updateStegoProgressDialog(
            StegoTaskRuntime.Snapshot(
                running = true,
                isExtract = isExtract,
                title = title,
                detail = "正在启动文件任务",
                percent = 0
            )
        )
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        progress.progress = 0
        cancelEmbedButton?.apply {
            visibility = View.VISIBLE
            isEnabled = true
            text = if (isExtract) "取消当前提取任务" else "取消当前隐藏任务"
        }
        val formatTitle = if (isExtract) "前台服务：提取" else "前台服务：隐藏"
        val passwordChars = password.toCharArray()
        var retainedPassword = passwordChars.copyOf()
        var taskId: String? = null
        try {
            activeHistoryTaskId = taskHistory.beginExternal("$formatTitle $title")
            updateProgress("正在启动前台任务服务", 0, force = true)
            SafTreePermission.ensureReadWrite(this, treeUri)
            val createdTaskId = PersistentStegoTaskRequestStore.createPreparation(
                context = applicationContext,
                sourceFiles = sourceFiles,
                outputTreeUri = treeUri,
                outputName = outputName,
                tag = magicTag,
                hashIterations = hashIterations,
                password = passwordChars,
                operation = operation
            )
            taskId = createdTaskId
            val request = PersistentStegoTaskRequestStore.Request(
                id = createdTaskId,
                operation = operation,
                inputFiles = emptyList(),
                sourceFiles = sourceFiles.map { it.canonicalFile },
                outputTreeUri = treeUri,
                outputName = outputName,
                tag = magicTag,
                hashIterations = hashIterations,
                createdAtMs = System.currentTimeMillis(),
                password = retainedPassword,
                sourceDocumentUris = PersistentTaskInputStore.sourceDocumentUrisForFiles(applicationContext, sourceFiles)
            )
            // Transfer ownership only after registration succeeds. If registration
            // throws, the catch path still owns and wipes retainedPassword.
            StegoTaskRuntime.registerPendingRequest(request)
            retainedPassword = CharArray(0)
            val active = ForegroundTaskRegistry.ActiveTask(createdTaskId, activeHistoryTaskId, isExtract, title)
            activeForegroundTaskId = createdTaskId
            if (!ForegroundTaskRegistry.save(applicationContext, active)) {
                throw IOException("无法保存任务恢复记录，请检查设备存储空间后重试")
            }
            // Commit the queue hand-off after the durable task manifest and foreground
            // recovery registry exist, but before starting the service. If the process
            // dies here, service recovery owns this carrier and the queue won't replay it.
            onAccepted?.invoke()
            FileTaskForegroundService.start(applicationContext, active)
            updateProgress("前台服务已接管任务，正在准备输入文件", 0, force = true)
            return true
        } catch (error: Exception) {
            retainedPassword.fill('\u0000')
            taskId?.let { id ->
                StegoTaskRuntime.takePendingRequest(id)?.password?.fill('\u0000')
                runCatching { PersistentStegoTaskRequestStore.cleanupTaskFiles(applicationContext, id) }
                ForegroundTaskRegistry.clear(applicationContext, id)
            }
            val historyId = activeHistoryTaskId
            val failureDetail = "前台任务启动失败：${friendlyErrorMessage(error)}"
            updateProgress(failureDetail, 100, force = true)
            updateStegoProgressDialog(
                StegoTaskRuntime.Snapshot(
                    running = false,
                    isExtract = isExtract,
                    title = title,
                    detail = failureDetail,
                    percent = 0,
                    terminal = true,
                    success = false
                )
            )
            if (historyId > 0L) taskHistory.finishExternal(historyId, FileTaskHistory.State.FAILED, error.message ?: "前台任务启动失败")
            activeHistoryTaskId = 0L
            activeForegroundTaskId = null
            isTaskRunning = false
            activeTaskIsExtract = false
            if (isExtract) activeExtractQueueFile = null
            progress.visibility = View.GONE
            cancelEmbedButton?.visibility = View.GONE
            return false
        } finally {
            passwordChars.fill('\u0000')
        }
    }

internal fun MainActivity.doEmbed(treeUri: Uri, outputName: String, outputPath: String): Boolean {
        val password = etPwd.text.toString()
        val carrier = videoFile ?: throw IOException("请先选择载体文件")
        return startVstEmbedWithForegroundService(treeUri, outputName, password, carrier, fileList.toList())
    }

    /** New extraction requests execute directly in the foreground service; old WorkManager jobs remain recoverable. */
internal fun MainActivity.doExtract() {
        DiagnosticCenter.record(this, "提取", "用户启动提取任务", "载体数量=${extractFileList.size.coerceAtLeast(if (stegoFile != null) 1 else 0)}")
        val password = etPwdExtract.text.toString()
        val carrier = stegoFile
        val outputTree = outDirUri
        if (carrier == null) {
            toast("请先选择隐写文件")
            return
        }
        if (outputTree == null || outputTree.scheme != "content") {
            toast("请先选择有效的提取保存目录")
            return
        }
        activeExtractQueueFile = carrier
        val format = when {
            hasZipSignature(carrier) -> "ZIP/VST"
            hasPdfSignature(carrier) -> "PDF"
            isIsoBmffCarrier(carrier) -> "MP4"
            else -> "VST 视频尾部"
        }
        startForegroundStegoTask(
            operation = PersistentStegoTaskRequestStore.Operation.EXTRACT,
            sourceFiles = listOf(carrier),
            treeUri = outputTree,
            outputName = "extract-${System.currentTimeMillis()}",
            password = password,
            title = "$format 提取任务",
            isExtract = true
        )
    }

    /** 清理提取中断/失败产生的半成品，并核实删除结果，不能把 delete() 调用过当成删除成功。 */
