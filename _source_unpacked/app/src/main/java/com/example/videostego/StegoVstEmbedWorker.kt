package com.example.videostego

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.workDataOf
import com.example.videostego.core.StegoVstEngine
import com.example.videostego.archive.ZipCarrierEmbedEngine
import com.example.videostego.archive.PdfCarrierEngine
import com.example.videostego.archive.CarrierFormatDetector
import com.example.videostego.archive.Mp4CarrierEngine
import com.example.videostego.core.AsyncArgon2KeyDerivation
import com.example.videostego.core.Sgcm4Engine
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * Persistent WorkManager embed worker for generic VST, ZIP/APK, PDF EmbeddedFiles and MP4 carriers.
 */
class StegoVstEmbedWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val taskId = inputData.getString(KEY_TASK_ID)
            ?: run {
                DiagnosticCenter.record(applicationContext, "任务", "隐写 Worker 缺少任务编号", "worker=${javaClass.simpleName}", severity = "ERROR")
                return@withContext Result.failure(workDataOf(KEY_ERROR to "缺少隐写任务编号"))
            }
        val taskUuid = runCatching { UUID.fromString(taskId) }.getOrNull()
        fun journal(event: String, detail: String = "", error: Throwable? = null) {
            val fullDetail = buildString {
                if (detail.isNotBlank()) append(detail)
                if (error != null) {
                    if (isNotEmpty()) append('\n')
                    append(error.javaClass.name).append(": ").append(error.message.orEmpty())
                    append('\n').append(error.stackTraceToString().take(12_000))
                }
            }
            if (taskUuid != null) {
                PersistentTaskDiagnosticJournal.record(applicationContext, taskUuid, event, fullDetail)
            } else {
                DiagnosticCenter.record(applicationContext, "任务", event, "taskId=$taskId\n$fullDetail", error, if (error == null) "INFO" else "ERROR")
            }
        }
        val taskStartedAt = android.os.SystemClock.elapsedRealtime()
        journal("隐写 Worker 开始", "operation=EMBED; attempt=$runAttemptCount")
        // Promote the worker before manifest loading or any large-file I/O. Once the
        // user taps Start, execution is owned by WorkManager rather than an Activity.
        ensureForeground("正在启动前台隐藏任务", 1)
        journal("隐写 Worker 前台提升完成", "isStopped=$isStopped")
        reportProgress(1, "正在读取后台任务记录")
        journal("读取隐写任务清单", "开始读取任务请求与密钥材料")
        var request = PersistentStegoTaskRequestStore.load(applicationContext, taskId) { stage ->
            // Publish the exact synchronous manifest/Keystore stage to both WorkInfo and
            // the foreground notification. This makes a stalled load diagnosable.
            reportProgressAsync(1, stage)
        } ?: run {
            journal("隐写任务清单读取失败", "任务记录不存在、校验失败或密码解密失败")
            DiagnosticCenter.taskFinish(applicationContext, taskId, "隐藏", "失败：任务清单读取失败", taskStartedAt)
            return@withContext Result.failure(workDataOf(KEY_ERROR to "隐写任务记录不存在、校验失败或密码解密失败；请查看通知中的具体阶段"))
        }
        journal("隐写任务清单读取成功", "输入文件数=${request.inputFiles.size}; 原始来源数=${request.sourceFiles.size}")
        val passwordChars = request.password
        var tempOutput: File? = null
        var carrierHandle: SeekableStorageFile? = null
        var preserveTaskForRetry = false
        try {
            val completedTemp = File.createTempFile("vst_worker_", ".pending", applicationContext.cacheDir)
            tempOutput = completedTemp
            if (request.operation != PersistentStegoTaskRequestStore.Operation.EMBED) {
                journal("隐写任务参数失败", "不支持的操作类型=${request.operation}")
                return@withContext Result.failure(workDataOf(KEY_ERROR to "本 Worker 当前只支持隐藏任务"))
            }
            if (request.sourceFiles.isEmpty() && request.inputFiles.size < 2) {
                journal("隐写任务参数失败", "隐藏任务至少需要载体和一个隐藏文件；inputFiles=${request.inputFiles.size}")
                return@withContext Result.failure(workDataOf(KEY_ERROR to "隐藏任务至少需要载体和一个隐藏文件"))
            }
            val tree = request.outputTreeUri ?: run {
                journal("隐写任务参数失败", "缺少输出目录 URI")
                return@withContext Result.failure(workDataOf(KEY_ERROR to "缺少输出目录"))
            }
            reportProgress(2, "前台任务已启动，正在准备隐藏任务")
            journal("隐写输入准备开始", "sourceFiles=${request.sourceFiles.size}; inputFiles=${request.inputFiles.size}")
            if (request.sourceFiles.isNotEmpty()) {
                request = PersistentTaskInputStager.stage(
                    context = applicationContext,
                    taskId = taskId,
                    request = request,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { percent, detail ->
                        reportProgressAsync(percent.coerceAtMost(10), detail.take(250))
                    }
                )
            }
            reportProgress(10, "输入准备完成，正在检查文件")
            journal("隐写输入准备完成", "inputFiles=${request.inputFiles.size}")
            request.inputFiles.forEach { file ->
                if (!file.isFile || file.length() <= 0L) {
                    return@withContext Result.failure(workDataOf(KEY_ERROR to "输入文件不存在或为空：${file.name}"))
                }
            }

            carrierHandle = UnifiedStorage(applicationContext).materializeSeekable(
                StorageRef.Path(request.inputFiles.first()), applicationContext.cacheDir,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { copied, total -> reportProgressAsync(10, "正在准备随机访问载体：${copied / (1024 * 1024)} / ${((total ?: copied) + 1024 * 1024 - 1) / (1024 * 1024)} MB") }
            )
            val carrier = carrierHandle!!.file
            val hiddenFiles = request.inputFiles.drop(1)
            journal("隐写载体准备完成", "carrierBytes=${carrier.length()}; hiddenFiles=${hiddenFiles.size}")
            val isZip = CarrierFormatDetector.isZip(carrier)
            val isPdf = CarrierFormatDetector.isPdf(carrier)
            val isMp4 = CarrierFormatDetector.isIsoBmff(carrier)
            var lastPublishedPercent = -1
            if (isMp4) {
                Mp4CarrierEngine.embed(
                        carrier = carrier,
                        hiddenFiles = hiddenFiles,
                        output = completedTemp,
                        password = passwordChars,
                        tag = request.tag,
                        hashIterations = request.hashIterations,
                        isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                        onProgress = { p ->
                            if (p.percent != lastPublishedPercent) {
                                lastPublishedPercent = p.percent
                                reportProgressAsync(p.percent, p.detail.take(250))
                            }
                        }
                )
            } else if (isPdf) {
                PDFBoxResourceLoader.init(applicationContext)
                embedPdfCarrier(
                    carrier = carrier,
                    hiddenFiles = hiddenFiles,
                    output = completedTemp,
                    password = passwordChars,
                    tag = request.tag,
                    hashIterations = request.hashIterations,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { p ->
                        if (p.percent != lastPublishedPercent) {
                            lastPublishedPercent = p.percent
                            reportProgressAsync(p.percent, p.message.take(250))
                        }
                    }
                )
            } else if (isZip) {
                ZipCarrierEmbedEngine.embed(
                    carrier = carrier,
                    hiddenFiles = hiddenFiles,
                    output = completedTemp,
                    password = passwordChars,
                    tag = request.tag,
                    hashIterations = request.hashIterations,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { progress ->
                        if (progress.percent != lastPublishedPercent) {
                            lastPublishedPercent = progress.percent
                            reportProgressAsync(progress.percent, progress.detail.take(250))
                        }
                    }
                )
            } else {
                val tagBytes = request.tag.toByteArray(Charsets.UTF_8)
                try {
                    StegoVstEngine.embed(
                        carrier = carrier,
                        hiddenFiles = hiddenFiles,
                        outFile = completedTemp,
                        password = passwordChars,
                        tagBytes = tagBytes,
                        cacheDir = applicationContext.cacheDir,
                        hashIterations = request.hashIterations,
                        isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                        onProgress = { progress ->
                            if (progress.percent != lastPublishedPercent) {
                                lastPublishedPercent = progress.percent
                                reportProgressAsync(progress.percent, progress.message.take(250))
                            }
                        }
                    )
                } finally { tagBytes.fill(0) }
            }

            if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
            reportProgress(97, "正在发布到所选目录")
            journal("隐写引擎执行完成", "format=${if (isMp4) "MP4" else if (isPdf) "PDF" else if (isZip) "ZIP" else "VST"}; outputBytes=${completedTemp.length()}")
            val totalOutputBytes = completedTemp.length().coerceAtLeast(1L)
            val finalUri = SafOutputPublisher.publish(
                context = applicationContext,
                treeUri = tree,
                sourceFile = completedTemp,
                displayName = request.outputName,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { copiedOutputBytes, total ->
                    val outputPercent = (97L + copiedOutputBytes * 2L / total.coerceAtLeast(1L))
                        .toInt().coerceIn(97, 99)
                    val doneMb = copiedOutputBytes / (1024L * 1024L)
                    val totalMb = (totalOutputBytes + 1024L * 1024L - 1L) / (1024L * 1024L)
                    reportProgressAsync(outputPercent, "正在后台输出：${doneMb}/${totalMb} MB")
                }
            )
            reportProgress(99, "输出已校验，正在完成任务")
            val outputFormat = when { isMp4 -> "MP4"; isPdf -> "PDF"; isZip -> "ZIP"; else -> "VST" }
            reportProgress(100, "$outputFormat 隐藏任务完成")
            journal("隐写 Worker 执行成功", "format=$outputFormat; outputBytes=${completedTemp.length()}; elapsedMs=${(android.os.SystemClock.elapsedRealtime() - taskStartedAt).coerceAtLeast(0L)}")
            DiagnosticCenter.taskFinish(applicationContext, taskId, "隐藏", "成功：$outputFormat", taskStartedAt)
            Result.success(workDataOf(KEY_OUTPUT_URI to finalUri.toString(), KEY_TASK_ID to taskId, KEY_FORMAT to outputFormat))
        } catch (cancelled: java.util.concurrent.CancellationException) {
            // WorkManager may stop a worker for system scheduling reasons and retry it.
            // Keep the durable request and staged inputs so a restarted worker can resume.
            preserveTaskForRetry = true
            journal("隐写 Worker 被取消", "isStopped=$isStopped; attempt=$runAttemptCount; checkpoint=preserved", cancelled)
            DiagnosticCenter.taskFinish(applicationContext, taskId, "隐藏", "取消/中断", taskStartedAt, cancelled)
            throw cancelled
        } catch (error: Exception) {
            if (isRetryableTaskFailure(error) && runAttemptCount < MAX_TRANSIENT_RETRIES) {
                preserveTaskForRetry = true
                journal("隐写 Worker 临时失败并准备重试", "attempt=$runAttemptCount; maxRetries=$MAX_TRANSIENT_RETRIES; checkpoint=preserved", error)
                reportProgressAsync(1, "遇到临时错误，保留输入检查点并准备重试（${runAttemptCount + 1}/$MAX_TRANSIENT_RETRIES）")
                Result.retry()
            } else {
                journal("隐写 Worker 终止失败", "attempt=$runAttemptCount; retryable=${isRetryableTaskFailure(error)}; checkpoint=will_cleanup", error)
                DiagnosticCenter.taskFinish(applicationContext, taskId, "隐藏", "失败", taskStartedAt, error)
                Result.failure(workDataOf(KEY_ERROR to (error.message ?: "后台隐藏失败").take(500), KEY_TASK_ID to taskId))
            }
        } finally {
            passwordChars.fill('\u0000')

            // Cleanup is best-effort and must never replace the worker's original result.
            // Record failures without persisting source paths, output names, or secrets.
            carrierHandle?.let { handle ->
                runCatching { handle.close() }.onFailure { error ->
                    runCatching {
                        journal("隐藏任务载体句柄关闭失败", "cleanup=carrier_handle", error)
                    }
                }
            }

            tempOutput?.let { output ->
                runCatching {
                    if (output.exists() && !output.delete() && output.exists()) {
                        journal("隐藏任务临时输出清理失败", "cleanup=temp_output; exists=true")
                    }
                }.onFailure { error ->
                    runCatching {
                        journal("隐藏任务临时输出清理异常", "cleanup=temp_output", error)
                    }
                }
            }

            if (!preserveTaskForRetry) {
                // Keep the manifest if any staged input cannot be deleted. A later
                // terminal-state observer can retry cleanup instead of losing the only
                // durable record of an orphaned file.
                runCatching { StegoVstWorkScheduler.cleanupTask(applicationContext, taskId) }
                    .onSuccess { cleaned ->
                        runCatching {
                            if (cleaned) {
                                journal("隐藏任务输入清理完成", "cleanup=task_inputs; result=success")
                            } else {
                                journal("隐藏任务输入清理未完成", "cleanup=task_inputs; result=incomplete")
                            }
                        }
                    }
                    .onFailure { error ->
                        runCatching {
                            journal("隐藏任务输入清理异常", "cleanup=task_inputs", error)
                        }
                    }
            } else {
                runCatching {
                    journal("隐藏任务检查点保留", "cleanup=deferred_for_retry")
                }
            }
        }
    }

    private data class PdfProgress(val message: String, val percent: Int)

    private fun embedPdfCarrier(
        carrier: File,
        hiddenFiles: List<File>,
        output: File,
        password: CharArray,
        tag: String,
        hashIterations: Int,
        isCancelled: () -> Boolean,
        onProgress: (PdfProgress) -> Unit
    ) {
        require(tag.toByteArray(Charsets.UTF_8).size == 6) { "暗号必须是6字节" }
        require(hiddenFiles.isNotEmpty()) { "请选择隐藏文件" }
        val payload = File.createTempFile("pdf_worker_payload_", ".tmp", applicationContext.cacheDir)
        val salt = ByteArray(16).also(java.security.SecureRandom()::nextBytes)
        val iv = ByteArray(12).also(java.security.SecureRandom()::nextBytes)
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        val derivation = AsyncArgon2KeyDerivation(password, salt, hashIterations)
        try {
            // Start Argon2id before payload streaming. PDFBox still needs one readable
            // attachment file, but there is no SGCM0002 ZIP bundle or SGCM0003 archive.
            val config = Sgcm4Engine.autoConfig()
            val expectedLength = Sgcm4Engine.encodedLength(hiddenFiles, config)
            val key = derivation.await(isCancelled)
            FileOutputStream(payload).use { raw ->
                BufferedOutputStream(raw, minOf(4 * 1024 * 1024, config.chunkSize)).use { out ->
                    out.write(salt)
                    out.write(iv)
                    val actualLength = Sgcm4Engine.encryptAndPack(
                        hiddenFiles = hiddenFiles,
                        target = out,
                        key = key,
                        baseIv = iv,
                        config = config,
                        isCancelled = isCancelled,
                        onProgress = { done, bytesTotal, name ->
                            val percent = (5 + done * 75 / bytesTotal.coerceAtLeast(1L)).toInt().coerceIn(5, 80)
                            onProgress(PdfProgress("SGCM0004 正在加密 PDF 隐藏文件 $name", percent))
                        }
                    )
                    if (actualLength != expectedLength) {
                        throw IOException("PDF SGCM0004 输出长度与预计算不一致")
                    }
                    out.write(tagBytes)
                    out.write(byteArrayOf(0x43, 0x47))
                    out.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(actualLength).array())
                    out.flush()
                    raw.fd.sync()
                }
            }
            if (isCancelled()) throw java.util.concurrent.CancellationException("用户取消 PDF 隐藏任务")
            if (!payload.isFile || payload.length() <= 0L) throw IOException("PDF SGCM0004 附件负载为空")
            PdfCarrierEngine.embedPayload(
                carrier = carrier,
                payload = payload,
                output = output,
                attachmentName = "videostego-hidden-payload.vdsteg",
                bufferSize = 4 * 1024 * 1024,
                isCancelled = isCancelled,
                onProgress = { p -> onProgress(PdfProgress(p.message, p.percent)) }
            )
        } finally {
            derivation.close()
            salt.fill(0)
            iv.fill(0)
            tagBytes.fill(0)
            payload.delete()
        }
    }

    private fun foregroundInfo(detail: String, percent: Int?): ForegroundInfo {
        createNotificationChannel()
        val info = if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification(detail, percent), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification(detail, percent))
        }
        return info
    }

    private suspend fun ensureForeground(detail: String, percent: Int = 0) {
        setForeground(foregroundInfo(detail, percent))
    }

    /** Keep WorkManager's durable progress and the foreground notification in sync. */
    private suspend fun reportProgress(percent: Int, detail: String) {
        val safePercent = percent.coerceIn(0, 100)
        val safeDetail = detail.take(250)
        setProgress(workDataOf(KEY_PROGRESS to safePercent, KEY_DETAIL to safeDetail))
        setForeground(foregroundInfo(safeDetail, safePercent))
    }

    /** Engine callbacks are synchronous; publish both channels without blocking them. */
    private fun reportProgressAsync(percent: Int, detail: String) {
        val safePercent = percent.coerceIn(0, 100)
        val safeDetail = detail.take(250)
        setProgressAsync(workDataOf(KEY_PROGRESS to safePercent, KEY_DETAIL to safeDetail))
        runCatching { setForegroundAsync(foregroundInfo(safeDetail, safePercent)) }
    }


    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "隐写后台任务", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(detail: String, percent: Int? = null) =
        NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("隐匿文件管家 · 正在隐藏")
            .setContentText(if (percent == null) detail else "$detail（${percent.coerceIn(0, 100)}%）")
            .setProgress(100, percent?.coerceIn(0, 100) ?: 0, percent == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createNotificationChannel()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification("前台任务正在启动", null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification("前台任务正在启动", null))
        }
    }

    private fun isRetryableTaskFailure(error: Exception): Boolean = TaskFailurePolicy.isRetryable(error)

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 2
        const val KEY_TASK_ID = "stego_task_id"
        const val KEY_PROGRESS = "stego_progress"
        const val KEY_DETAIL = "stego_detail"
        const val KEY_OUTPUT_URI = "stego_output_uri"
        const val KEY_FORMAT = "stego_format"
        const val KEY_ERROR = "stego_error"
        private const val CHANNEL_ID = "stego_work_channel"
        private const val NOTIFICATION_ID = 47261
    }
}

/** Enqueues a validated VST or ZIP/APK embed job. Inputs are copied into durable app-private storage. */
internal object StegoVstWorkScheduler {
    private fun ensureWriteTreePermission(app: Context, treeUri: Uri, label: String) {
        try { SafTreePermission.ensureReadWrite(app, treeUri) }
        catch (error: Exception) { throw IllegalArgumentException("${label}目录缺少持久化读写授权，请重新选择目录", error) }
    }
    /** Enqueues ZIP/APK extraction; the durable Worker stages the selected carrier after enqueue. */
    fun enqueueZipExtract(context: Context, carrier: File, outputTreeUri: Uri, tag: String, hashIterations: Int, password: CharArray): UUID {
        val app = context.applicationContext
        var taskId: String? = null
        try {
            require(carrier.isFile && carrier.length() > 0L) { "ZIP 载体无效" }
            require(outputTreeUri.scheme == "content") { "提取目录 URI 无效" }
            ensureWriteTreePermission(app, outputTreeUri, "提取")
            taskId = PersistentStegoTaskRequestStore.createPreparation(
                context = app, sourceFiles = listOf(carrier), outputTreeUri = outputTreeUri,
                outputName = "zip-extracted", tag = tag, hashIterations = hashIterations,
                password = password, operation = PersistentStegoTaskRequestStore.Operation.EXTRACT
            )
            val request = OneTimeWorkRequestBuilder<ZipCarrierExtractWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putString(ZipCarrierExtractWorker.KEY_TASK_ID, taskId).build())
                .addTag("stego_extract").addTag("stego_work").addTag("stego_task_$taskId")
                .addTag("stego_created_${System.currentTimeMillis()}").build()
            WorkManager.getInstance(app).enqueueUniqueWork("stego_task_$taskId", ExistingWorkPolicy.KEEP, request)
            rememberCurrent(app, request.id, isExtract = true)
            return request.id
        } catch (error: Exception) {
            taskId?.let { PersistentStegoTaskRequestStore.delete(app, it) }
            throw error
        } finally { password.fill('\u0000') }
    }
    /** Enqueues PDF extraction; input staging and parsing both run in the durable Worker. */
    fun enqueuePdfExtract(context: Context, carrier: File, outputTreeUri: Uri, tag: String, hashIterations: Int, password: CharArray): UUID {
        val app = context.applicationContext
        var taskId: String? = null
        try {
            require(carrier.isFile && carrier.length() > 0L) { "PDF 载体无效" }
            require(outputTreeUri.scheme == "content") { "PDF 提取目录 URI 无效" }
            ensureWriteTreePermission(app, outputTreeUri, "PDF 提取")
            taskId = PersistentStegoTaskRequestStore.createPreparation(
                context = app, sourceFiles = listOf(carrier), outputTreeUri = outputTreeUri,
                outputName = "pdf-extracted", tag = tag, hashIterations = hashIterations,
                password = password, operation = PersistentStegoTaskRequestStore.Operation.EXTRACT
            )
            val request = OneTimeWorkRequestBuilder<PdfCarrierExtractWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putString(PdfCarrierExtractWorker.KEY_TASK_ID, taskId).build())
                .addTag("stego_extract").addTag("stego_work").addTag("stego_task_$taskId")
                .addTag("stego_created_${System.currentTimeMillis()}").build()
            WorkManager.getInstance(app).enqueueUniqueWork("stego_task_$taskId", ExistingWorkPolicy.KEEP, request)
            rememberCurrent(app, request.id, isExtract = true)
            return request.id
        } catch (error: Exception) {
            taskId?.let { PersistentStegoTaskRequestStore.delete(app, it) }
            throw error
        } finally { password.fill('\u0000') }
    }
    /** Enqueues MP4 extraction; input staging and parsing both run in the durable Worker. */
    fun enqueueMp4Extract(context: Context, carrier: File, outputTreeUri: Uri, tag: String, hashIterations: Int, password: CharArray): UUID {
        val app = context.applicationContext
        var taskId: String? = null
        try {
            require(carrier.isFile && carrier.length() > 0L) { "MP4 载体无效" }
            require(outputTreeUri.scheme == "content") { "MP4 提取目录 URI 无效" }
            ensureWriteTreePermission(app, outputTreeUri, "MP4 提取")
            taskId = PersistentStegoTaskRequestStore.createPreparation(
                context = app, sourceFiles = listOf(carrier), outputTreeUri = outputTreeUri,
                outputName = "mp4-extracted", tag = tag, hashIterations = hashIterations,
                password = password, operation = PersistentStegoTaskRequestStore.Operation.EXTRACT
            )
            val request = OneTimeWorkRequestBuilder<Mp4CarrierExtractWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putString(Mp4CarrierExtractWorker.KEY_TASK_ID, taskId).build())
                .addTag("stego_extract").addTag("stego_work").addTag("stego_task_$taskId")
                .addTag("stego_created_${System.currentTimeMillis()}").build()
            WorkManager.getInstance(app).enqueueUniqueWork("stego_task_$taskId", ExistingWorkPolicy.KEEP, request)
            rememberCurrent(app, request.id, isExtract = true)
            return request.id
        } catch (error: Exception) {
            taskId?.let { PersistentStegoTaskRequestStore.delete(app, it) }
            throw error
        } finally { password.fill('\u0000') }
    }
    /** Enqueues legacy video-tail VST extraction; the selected carrier is copied by the Worker. */
    fun enqueueVstTailExtract(
        context: Context,
        carrier: File,
        outputTreeUri: Uri,
        tag: String,
        hashIterations: Int,
        password: CharArray
    ): UUID {
        val app = context.applicationContext
        var taskId: String? = null
        try {
            require(carrier.isFile && carrier.length() > 0L) { "VST 提取载体无效" }
            require(outputTreeUri.scheme == "content") { "VST 提取目录 URI 无效" }
            ensureWriteTreePermission(app, outputTreeUri, "VST 提取")
            taskId = PersistentStegoTaskRequestStore.createPreparation(
                context = app,
                sourceFiles = listOf(carrier),
                outputTreeUri = outputTreeUri,
                outputName = "vst-tail-extracted",
                tag = tag,
                hashIterations = hashIterations,
                password = password,
                operation = PersistentStegoTaskRequestStore.Operation.EXTRACT
            )
            val request = OneTimeWorkRequestBuilder<VstTailExtractWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putString(VstTailExtractWorker.KEY_TASK_ID, taskId).build())
                .addTag("stego_extract").addTag("stego_work").addTag("stego_task_$taskId")
                .addTag("stego_created_${System.currentTimeMillis()}").build()
            WorkManager.getInstance(app).enqueueUniqueWork("stego_task_$taskId", ExistingWorkPolicy.KEEP, request)
            rememberCurrent(app, request.id, isExtract = true)
            return request.id
        } catch (error: Exception) {
            taskId?.let { PersistentStegoTaskRequestStore.delete(app, it) }
            throw error
        } finally { password.fill('\u0000') }
    }

    fun enqueueEmbed(
        context: Context,
        carrier: File,
        hiddenFiles: List<File>,
        outputTreeUri: Uri,
        outputName: String,
        tag: String,
        hashIterations: Int,
        password: CharArray,
        onPreparationProgress: ((fileName: String, copiedBytes: Long, totalBytes: Long) -> Unit)? = null,
        shouldCancel: (() -> Boolean)? = null
    ): UUID {
        val app = context.applicationContext
        var taskId: String? = null
        try {
            require(carrier.isFile && carrier.length() > 0L) { "载体文件无效" }
            require(hiddenFiles.isNotEmpty()) { "请选择隐藏文件" }
            require(outputTreeUri.scheme == "content") { "输出目录 URI 无效" }
            ensureWriteTreePermission(app, outputTreeUri, "输出")
            if (shouldCancel?.invoke() == true) throw java.io.InterruptedIOException("文件准备已取消")
            taskId = PersistentStegoTaskRequestStore.createPreparation(
                context = app, sourceFiles = listOf(carrier) + hiddenFiles,
                outputTreeUri = outputTreeUri, outputName = outputName, tag = tag,
                hashIterations = hashIterations, password = password
            )
            if (shouldCancel?.invoke() == true) throw java.io.InterruptedIOException("文件准备已取消")
            val request = OneTimeWorkRequestBuilder<StegoVstEmbedWorker>()
                // Prefer immediate foreground execution; if the app has exhausted
                // expedited quota, safely fall back to the durable regular request.
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(Data.Builder().putString(StegoVstEmbedWorker.KEY_TASK_ID, taskId).build())
                .addTag("stego_embed").addTag("stego_work")
                .addTag("stego_task_$taskId")
                .addTag("stego_created_${System.currentTimeMillis()}")
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork("stego_task_$taskId", ExistingWorkPolicy.KEEP, request)
            rememberCurrent(app, request.id)
            return request.id
        } catch (error: Exception) {
            taskId?.let { PersistentStegoTaskRequestStore.delete(app, it) }
            throw error
        } finally { password.fill('\u0000') }
    }
    fun cancel(context: Context, workId: UUID) {
        WorkManager.getInstance(context.applicationContext).cancelWorkById(workId)
    }

    fun observe(context: Context, workId: UUID) =
        WorkManager.getInstance(context.applicationContext).getWorkInfoByIdLiveData(workId)

    /** Returns all persistent embed jobs so a recreated Activity can reconnect to unfinished work. */
    fun observeAll(context: Context) =
        WorkManager.getInstance(context.applicationContext).getWorkInfosByTagLiveData("stego_work")

    /**
     * Persist every submitted WorkManager ID, not just the most recent one.
     * The list is ordered newest-first so the Activity can reconnect to the latest
     * task first and then advance to older unfinished tasks as each one terminates.
     */
    @Synchronized
    fun rememberCurrent(context: Context, workId: UUID, isExtract: Boolean = false) {
        val prefs = registryPrefs(context)
        val id = workId.toString()
        val ids = readRememberedIds(prefs).filterNot { it == id }.toMutableList()
        ids.add(0, id)
        prefs.edit()
            .putString(REGISTRY_IDS, ids.joinToString(","))
            .putBoolean(REGISTRY_EXTRACT_PREFIX + id, isExtract)
            // Remove the v1 single-task keys after migrating their value into the list.
            .remove(REGISTRY_CURRENT_ID)
            .remove(REGISTRY_IS_EXTRACT)
            .apply()
    }

    fun rememberedIsExtract(context: Context): Boolean = rememberedWorkId(context)
        ?.let { rememberedIsExtract(context, it) } ?: false

    fun rememberedIsExtract(context: Context, workId: UUID): Boolean = registryPrefs(context)
        .getBoolean(REGISTRY_EXTRACT_PREFIX + workId.toString(), false)

    @Synchronized
    fun rememberedWorkId(context: Context): UUID? {
        val prefs = registryPrefs(context)
        return readRememberedIds(prefs).firstNotNullOfOrNull { raw ->
            runCatching { UUID.fromString(raw) }.getOrNull()
        }
    }

    @Synchronized
    fun rememberedWorkIds(context: Context): List<UUID> {
        val prefs = registryPrefs(context)
        return readRememberedIds(prefs).mapNotNull { raw ->
            runCatching { UUID.fromString(raw) }.getOrNull()
        }
    }

    @Synchronized
    fun clearRemembered(context: Context, workId: UUID) {
        val prefs = registryPrefs(context)
        val id = workId.toString()
        val remaining = readRememberedIds(prefs).filterNot { it == id }
        prefs.edit()
            .putString(REGISTRY_IDS, remaining.joinToString(","))
            .remove(REGISTRY_EXTRACT_PREFIX + id)
            .apply()
    }

    private fun registryPrefs(context: Context) = context.applicationContext
        .getSharedPreferences(REGISTRY_PREFS, Context.MODE_PRIVATE)

    private fun readRememberedIds(prefs: android.content.SharedPreferences): List<String> {
        val stored = prefs.getString(REGISTRY_IDS, null)
        if (!stored.isNullOrBlank()) return stored.split(',').filter { it.isNotBlank() }.distinct()
        // One-time migration from the old single-ID registry.
        val legacyId = prefs.getString(REGISTRY_CURRENT_ID, null) ?: return emptyList()
        val validId = runCatching { UUID.fromString(legacyId).toString() }.getOrNull() ?: return emptyList()
        prefs.edit()
            .putString(REGISTRY_IDS, validId)
            .putBoolean(REGISTRY_EXTRACT_PREFIX + validId, prefs.getBoolean(REGISTRY_IS_EXTRACT, false))
            .remove(REGISTRY_CURRENT_ID)
            .remove(REGISTRY_IS_EXTRACT)
            .apply()
        return listOf(validId)
    }

    private const val REGISTRY_PREFS = "stego_work_registry_v1"
    private const val REGISTRY_IDS = "work_ids_newest_first"
    private const val REGISTRY_EXTRACT_PREFIX = "work_is_extract_"
    // Legacy v1 keys are read only during migration.
    private const val REGISTRY_CURRENT_ID = "current_work_id"
    private const val REGISTRY_IS_EXTRACT = "current_work_is_extract"

    fun cleanupTask(context: Context, taskId: String): Boolean {
        val request = PersistentStegoTaskRequestStore.load(context, taskId)
        val inputsDeleted = try {
            request?.inputFiles.orEmpty().all { file ->
                !file.exists() || runCatching { file.delete() }.getOrDefault(false)
            }
        } finally {
            request?.password?.fill('\u0000')
        }
        val root = File(context.applicationContext.noBackupFilesDir, "persistent_task_inputs")
        val leftoversDeleted = runCatching {
            if (!root.exists()) true else java.nio.file.Files.newDirectoryStream(root.toPath()).use { entries ->
                var deleted = true
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name.startsWith("${taskId}_") || name.startsWith(".${taskId}_")) {
                        if (java.nio.file.Files.isSymbolicLink(entry) ||
                            java.nio.file.Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            deleted = false
                        } else if (!runCatching { java.nio.file.Files.deleteIfExists(entry) }.getOrDefault(false) &&
                            java.nio.file.Files.exists(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            deleted = false
                        }
                    }
                }
                deleted
            }
        }.getOrDefault(false)
        // Retain the manifest until every task-owned staged input is gone so cleanup is retryable.
        return inputsDeleted && leftoversDeleted && PersistentStegoTaskRequestStore.delete(context, taskId)
    }
}

