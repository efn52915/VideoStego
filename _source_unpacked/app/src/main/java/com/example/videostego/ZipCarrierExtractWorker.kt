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
import androidx.work.WorkerParameters
import com.example.videostego.archive.ZipCarrierExtractEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** Persistent ZIP/APK extraction worker. Outputs are staged privately before SAF publication. */
class ZipCarrierExtractWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return@withContext Result.failure(workDataOfError("后台提取任务编号缺失"))
        var pending = mutableListOf<Uri>()
        val pendingSources = mutableMapOf<Uri, File>()
        var publishedUris = mutableListOf<Uri>()
        val publishedSources = mutableMapOf<Uri, File>()
        var outputWorkDir: File? = null
        var carrierHandle: SeekableStorageFile? = null
        var preserveForRetry = false
        var password = CharArray(0)
        var recoveredReceipts = SafOutputRecoveryJournal.RecoveryResult(0, 0, emptyList())
        try {
            ensureForeground("正在准备 ZIP 提取")
            recoveredReceipts = try {
                SafOutputRecoveryJournal.recover(applicationContext, taskId)
            } catch (recoveryError: Exception) {
                preserveForRetry = true
                throw SafOutputRecoveryPendingException("旧 SAF 输出恢复回执读取失败；已保留恢复数据，暂停重复发布", recoveryError)
            }
            if (recoveredReceipts.unresolved > 0) {
                preserveForRetry = true
                throw SafOutputRecoveryPendingException("发现 ${recoveredReceipts.unresolved} 个旧 SAF 输出无法确认归属；已保留文件和恢复回执，暂停重复发布")
            }
            var request = PersistentStegoTaskRequestStore.load(applicationContext, taskId)
                ?: throw IOException("后台提取任务记录不存在或已损坏")
            if (request.operation != PersistentStegoTaskRequestStore.Operation.EXTRACT) throw IOException("后台任务类型不匹配")
            request = PersistentTaskInputStager.stage(
                context = applicationContext, taskId = taskId, request = request,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { percent, detail -> reportProgress(percent.coerceAtMost(10), detail) }
            )
            val sourceCarrier = request.inputFiles.singleOrNull() ?: throw IOException("ZIP 提取任务输入数量无效")
            carrierHandle = UnifiedStorage(applicationContext).materializeSeekable(
                StorageRef.Path(sourceCarrier), applicationContext.cacheDir,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted }
            )
            val carrier = carrierHandle!!.file
            val tree = request.outputTreeUri ?: throw IOException("没有保存提取目录授权")
            password = request.password
            outputWorkDir = File(applicationContext.cacheDir, "zip_extract_worker_${UUID.randomUUID()}")
            if (!outputWorkDir!!.mkdirs()) throw IOException("无法创建提取工作目录")
            val outputFormat = if (com.example.videostego.core.StegoVstEngine.isVstContainer(carrier)) "VST" else "ZIP"
            val files = ZipCarrierExtractEngine.extract(
                carrier = carrier,
                outputDirectory = outputWorkDir!!,
                password = password,
                tag = request.tag,
                hashIterations = request.hashIterations,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { p -> reportProgress(p.percent, p.detail) }
            )
            if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
            if (recoveredReceipts.completed.any { it.index !in files.indices }) {
                preserveForRetry = true
                throw SafOutputRecoveryPendingException("已发布文件恢复序号与当前 ZIP 提取清单不一致；已保留恢复回执")
            }
            val resolver = applicationContext.contentResolver
            val treeId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
            val reserved = loadExistingNames(tree)
            val published = mutableListOf<String>()
            val recoveredByIndex = recoveredReceipts.completed.associateBy { it.index }
            val totalBytes = TaskByteMath.total(files.map { it.file.length() })
            var completedBefore = 0L
            files.forEachIndexed { index, extracted ->
                if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
                val recovered = recoveredByIndex[index]
                if (recovered != null) {
                    published += recovered.uri
                    completedBefore = TaskByteMath.add(completedBefore, extracted.file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                    reportProgress(99, "恢复已发布文件（${index + 1}/${files.size}）")
                    return@forEachIndexed
                }
                val displayName = ArchiveSafetyPolicy.reserveUniqueName(extracted.file.name, reserved)
                val finalUri = SafOutputPublisher.publish(
                    context = applicationContext,
                    treeUri = tree,
                    sourceFile = extracted.file,
                    displayName = displayName,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { copied, fileTotal ->
                        val overall = TaskByteMath.add(completedBefore, copied).coerceIn(0L, totalBytes)
                        val percent = (94L + TaskByteMath.scaled(overall, totalBytes, 5)).toInt().coerceIn(94, 99)
                        reportProgress(percent, "正在输出提取文件：${copied / (1024 * 1024)}/${TaskByteMath.mebibytesCeil(fileTotal)} MB")
                    },
                    pendingDocumentName = ".videostego-$taskId-$index.pending",
                    onDocumentCreated = { created -> if (created !in pending) pending += created; pendingSources[created] = extracted.file; SafOutputRecoveryJournal.record(applicationContext, taskId, created, extracted.file, index, displayName) },
                    onDocumentPublished = { published -> SafOutputRecoveryJournal.markPublished(applicationContext, taskId, published, extracted.file, index, displayName) }
                )
                publishedUris += finalUri
                publishedSources[finalUri] = extracted.file
                published += finalUri.toString()
                completedBefore = TaskByteMath.add(completedBefore, extracted.file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                reportProgress(99, "已发布文件（${index + 1}/${files.size}）")
            }
            SafOutputRecoveryJournal.clear(applicationContext, taskId)
            reportProgress(100, "$outputFormat 提取完成")
            Result.success(Data.Builder().putString(KEY_TASK_ID, taskId).putStringArray(KEY_OUTPUT_URIS, published.toTypedArray()).putString(KEY_FORMAT, outputFormat).build())
        } catch (cancelled: java.util.concurrent.CancellationException) {
            var cleanupVerified = true
            pending.filterNot { it in publishedUris }.forEach { uri ->
                val source = pendingSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            publishedUris.forEach { uri ->
                val source = publishedSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source, requireCompleteDocument = true) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            if (cleanupVerified && recoveredReceipts.completed.isEmpty()) {
                runCatching { SafOutputRecoveryJournal.clear(applicationContext, taskId) }
                    .onFailure { cleanupVerified = false }
            }
            preserveForRetry = true
            throw cancelled
        } catch (error: Exception) {
            var cleanupVerified = true
            pending.filterNot { it in publishedUris }.forEach { uri ->
                val source = pendingSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            publishedUris.forEach { uri ->
                val source = publishedSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source, requireCompleteDocument = true) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            if (error is SafOutputRecoveryPendingException) preserveForRetry = true
            if (cleanupVerified && error !is SafOutputRecoveryPendingException && recoveredReceipts.completed.isEmpty()) {
                runCatching { SafOutputRecoveryJournal.clear(applicationContext, taskId) }
                    .onFailure { cleanupVerified = false }
            }
            if (recoveredReceipts.completed.isNotEmpty()) preserveForRetry = true
            if (!cleanupVerified) preserveForRetry = true
            if (isRetryableTaskFailure(error) && runAttemptCount < MAX_TRANSIENT_RETRIES) {
                preserveForRetry = true
                reportProgress(1, "遇到临时错误，保留输入检查点并准备重试（${runAttemptCount + 1}/$MAX_TRANSIENT_RETRIES）")
                Result.retry()
            } else {
                Result.failure(Data.Builder().putString(KEY_TASK_ID, taskId).putString(KEY_ERROR, (error.message ?: "ZIP 提取失败").take(500)).build())
            }
        } finally {
            password.fill('\u0000')
            runCatching { carrierHandle?.close() }
            if (!runCatching { SafOutputRecoveryJournal.hasReceipts(applicationContext, taskId) }.getOrDefault(true)) {
                outputWorkDir?.deleteRecursively()
            }
            if (!preserveForRetry) StegoVstWorkScheduler.cleanupTask(applicationContext, taskId)
        }
    }


    private var lastForegroundPercent = -1

    private fun isRetryableTaskFailure(error: Exception): Boolean = TaskFailurePolicy.isRetryable(error)

    private fun reportProgress(percent: Int, detail: String) {
        val safePercent = percent.coerceIn(0, 100)
        val safeDetail = detail.take(250)
        setProgressAsync(Data.Builder().putInt(KEY_PROGRESS, safePercent).putString(KEY_DETAIL, safeDetail).build())
        if (safePercent == lastForegroundPercent) return
        lastForegroundPercent = safePercent
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家 · 正在提取 ZIP")
            .setContentText("$safeDetail（$safePercent%）")
            .setProgress(100, safePercent, false)
            .setOngoing(true).setOnlyAlertOnce(true).build()
        val info = if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
        runCatching { setForegroundAsync(info) }
    }

    private fun loadExistingNames(tree: Uri): MutableSet<String> {
        val names = mutableSetOf<String>()
        val resolver = applicationContext.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
        resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) while (cursor.moveToNext()) cursor.getString(column)?.let { names.add(it.lowercase(java.util.Locale.ROOT)) }
        }
        return names
    }

    private suspend fun ensureForeground(detail: String) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "隐写后台任务", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家")
            .setContentText(detail).setOngoing(true).setOnlyAlertOnce(true).build()
        val info = if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(NOTIFICATION_ID, notification)
        setForeground(info)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "隐写后台任务", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("隐匿文件管家")
            .setContentText("正在执行 ZIP 提取").setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 2
        const val KEY_TASK_ID = "zip_extract_task_id"
        const val KEY_PROGRESS = "stego_progress"
        const val KEY_DETAIL = "stego_detail"
        const val KEY_OUTPUT_URIS = "zip_extract_output_uris"
        const val KEY_FORMAT = "stego_format"
        const val KEY_ERROR = "stego_error"
        private const val CHANNEL_ID = "stego_work_channel"
        private const val NOTIFICATION_ID = 47262
    }
}

private fun workDataOfError(message: String) = Data.Builder().putString(ZipCarrierExtractWorker.KEY_ERROR, message).build()
