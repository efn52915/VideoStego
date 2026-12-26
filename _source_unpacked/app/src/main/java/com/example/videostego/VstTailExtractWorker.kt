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
import com.example.videostego.core.StegoCrypto
import com.example.videostego.core.DevicePerformanceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.GCMParameterSpec

/** Persistent worker for the legacy video-tail VST format (14-byte and chunked 16-byte footer). */
class VstTailExtractWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val taskId = inputData.getString(KEY_TASK_ID)
            ?: return@withContext Result.failure(errorData("VST 后台提取任务编号缺失"))
        var workDir: File? = null
        val pending = mutableListOf<Uri>()
        val pendingSources = mutableMapOf<Uri, File>()
        val published = mutableListOf<Uri>()
        val publishedSources = mutableMapOf<Uri, File>()
        var preserveForRetry = false
        var password = CharArray(0)
        var recoveredReceipts = SafOutputRecoveryJournal.RecoveryResult(0, 0, emptyList())
        try {
            ensureForeground("正在启动 VST 后台提取")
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
                ?: throw IOException("VST 后台提取任务记录不存在或已损坏")
            if (request.operation != PersistentStegoTaskRequestStore.Operation.EXTRACT) throw IOException("后台任务类型不匹配")
            val tree = request.outputTreeUri ?: throw IOException("没有保存 VST 提取目录授权")
            if (tree.scheme != "content") throw IOException("VST 提取目录 URI 无效")
            password = request.password

            request = PersistentTaskInputStager.stage(
                context = applicationContext, taskId = taskId, request = request,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { percent, detail -> reportProgress(percent.coerceAtMost(10), detail) }
            )
            val carrier = request.inputFiles.singleOrNull() ?: throw IOException("VST 提取载体缺失")
            workDir = File(applicationContext.cacheDir, "vst_tail_extract_${UUID.randomUUID()}")
            if (!workDir!!.mkdirs()) throw IOException("无法创建 VST 提取工作目录")
            val extracted = VstTailPayloadExtractor.withDecryptedStream(
                carrier, request.tag, password, request.hashIterations,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { percent, detail -> reportProgress(percent, detail) }
            ) { decryptedStream ->
                reportProgress(65, "正在解析已认证的隐藏数据")
                extractZip(decryptedStream, workDir!!)
            }
            if (extracted.isEmpty()) throw IOException("隐藏数据中没有可提取的文件")
            if (recoveredReceipts.completed.any { it.index !in extracted.indices }) {
                preserveForRetry = true
                throw SafOutputRecoveryPendingException("已发布文件恢复序号与当前提取清单不一致；已保留恢复回执")
            }
            checkCancelled()

            val reserved = loadExistingNames(tree)
            val outputUris = mutableListOf<String>()
            val recoveredByIndex = recoveredReceipts.completed.associateBy { it.index }
            val totalBytes = TaskByteMath.total(extracted.map { it.length() })
            var completedBytes = 0L
            extracted.forEachIndexed { index, file ->
                checkCancelled()
                val recovered = recoveredByIndex[index]
                if (recovered != null) {
                    outputUris += recovered.uri
                    completedBytes = TaskByteMath.add(completedBytes, file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                    reportProgress(99, "恢复已发布文件（${index + 1}/${extracted.size}）")
                    return@forEachIndexed
                }
                val displayName = ArchiveSafetyPolicy.reserveUniqueName(file.name, reserved)
                val finalUri = SafOutputPublisher.publish(
                    context = applicationContext,
                    treeUri = tree,
                    sourceFile = file,
                    displayName = displayName,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { copied, fileTotal ->
                        val overall = TaskByteMath.add(completedBytes, copied).coerceIn(0L, totalBytes)
                        val percent = (94L + TaskByteMath.scaled(overall, totalBytes, 5)).toInt().coerceIn(94, 99)
                        reportProgress(percent, "正在保存提取文件：${file.name}（${copied / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(fileTotal)} MB）")
                    },
                    pendingDocumentName = ".videostego-$taskId-$index.pending",
                    onDocumentCreated = { created -> if (created !in pending) pending += created; pendingSources[created] = file; SafOutputRecoveryJournal.record(applicationContext, taskId, created, file, index, displayName) },
                    onDocumentPublished = { published -> SafOutputRecoveryJournal.markPublished(applicationContext, taskId, published, file, index, displayName) }
                )
                published += finalUri
                publishedSources[finalUri] = file
                outputUris += finalUri.toString()
                completedBytes = TaskByteMath.add(completedBytes, file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                reportProgress(99, "已保存文件（${index + 1}/${extracted.size}）")
            }
            SafOutputRecoveryJournal.clear(applicationContext, taskId)
            reportProgress(100, "VST 提取完成")
            Result.success(Data.Builder()
                .putString(KEY_TASK_ID, taskId)
                .putStringArray(ZipCarrierExtractWorker.KEY_OUTPUT_URIS, outputUris.toTypedArray())
                .putString(ZipCarrierExtractWorker.KEY_FORMAT, "VST 视频尾部格式")
                .build())
        } catch (cancelled: java.util.concurrent.CancellationException) {
            var cleanupVerified = true
            pending.filterNot { it in published }.forEach { uri ->
                val source = pendingSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            published.forEach { uri ->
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
            pending.filterNot { it in published }.forEach { uri ->
                val source = pendingSources[uri]
                if (source == null || !runCatching { SafOutputPublisher.deleteIfOwned(applicationContext, uri, source) }.getOrDefault(false)) {
                    cleanupVerified = false
                }
            }
            published.forEach { uri ->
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
                Result.failure(Data.Builder().putString(KEY_TASK_ID, taskId)
                    .putString(ZipCarrierExtractWorker.KEY_FORMAT, "VST 视频尾部格式")
                    .putString(KEY_ERROR, (error.message ?: "VST 提取失败").take(500)).build())
            }
        } finally {
            password.fill('\u0000')
            if (!runCatching { SafOutputRecoveryJournal.hasReceipts(applicationContext, taskId) }.getOrDefault(true)) {
                workDir?.deleteRecursively()
            }
            if (!preserveForRetry) StegoVstWorkScheduler.cleanupTask(applicationContext, taskId)
        }
    }

    private fun extractZip(decryptedInput: InputStream, workDir: File): List<File> {
        val outputFiles = mutableListOf<File>()
        val reserved = mutableSetOf<String>()
        var entries = 0
        var totalBytes = 0L
        val ioBufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_4M)
        val buffer = ByteArray(ioBufferSize)
        val authenticatedInput = decryptedInput.buffered(ioBufferSize)
        try {
            ZipInputStream(NonClosingInputStream(authenticatedInput)).use { zip ->
                while (true) {
                    checkCancelled()
                    val entry = zip.nextEntry ?: break
                    ArchiveSafetyPolicy.validateEntryCount(++entries, "隐藏数据")
                    if (!entry.isDirectory) {
                        ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "单个隐藏文件")
                        val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        val name = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entries" }, reserved)
                        val target = File(workDir, name)
                        var fileBytes = 0L
                        BufferedOutputStream(FileOutputStream(target), ioBufferSize).use { out ->
                            while (true) {
                                checkCancelled()
                                val count = zip.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                ArchiveSafetyPolicy.validateIncomingBytes(fileBytes, totalBytes, count)
                                out.write(buffer, 0, count)
                                fileBytes += count.toLong()
                                totalBytes += count.toLong()
                                val percent = (65L + (totalBytes / (1024L * 1024L)).coerceAtMost(28L)).toInt()
                                reportProgress(percent.coerceIn(65, 93), "正在解压隐藏文件：$name（${fileBytes / (1024 * 1024)} MB）")
                            }
                        }
                        outputFiles += target
                    }
                    zip.closeEntry()
                }
            }
            // ZipInputStream stops at the central-directory signature rather than consuming
            // the encrypted stream's trailer. Drain the same buffered stream to EOF so the
            // legacy AES-GCM authentication tag is always verified before any output is published.
            while (true) {
                checkCancelled()
                val count = authenticatedInput.read(buffer)
                if (count < 0) break
                if (count == 0) continue
            }
            return outputFiles
        } finally {
            buffer.fill(0)
        }
    }

    private class NonClosingInputStream(private val source: InputStream) : InputStream() {
        override fun read(): Int = source.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)
        override fun close() = Unit
    }

    private fun loadExistingNames(tree: Uri): MutableSet<String> {
        val names = mutableSetOf<String>()
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
        applicationContext.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) while (cursor.moveToNext()) cursor.getString(column)?.let { names.add(it.lowercase(java.util.Locale.ROOT)) }
        }
        return names
    }

    private fun isRetryableTaskFailure(error: Exception): Boolean = TaskFailurePolicy.isRetryable(error)

    private fun checkCancelled() {
        if (isStopped || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("提取任务已取消")
    }

    private fun reportProgress(percent: Int, detail: String) {
        val safe = percent.coerceIn(0, 100)
        setProgressAsync(Data.Builder().putInt(KEY_PROGRESS, safe).putString(KEY_DETAIL, detail.take(250)).build())
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家 · 正在提取 VST")
            .setContentText("${detail.take(180)}（$safe%）")
            .setProgress(100, safe, false).setOngoing(true).setOnlyAlertOnce(true).build()
        val info = if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(NOTIFICATION_ID, notification)
        setForegroundAsync(info)
    }

    private suspend fun ensureForeground(detail: String) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "隐写后台任务", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("隐匿文件管家")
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
            .setContentText("正在执行 VST 后台提取").setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(NOTIFICATION_ID, notification)
    }


    companion object {
        private const val MAX_TRANSIENT_RETRIES = 2
        const val KEY_TASK_ID = "vst_tail_extract_task_id"
        const val KEY_ERROR = "stego_error"
        const val KEY_PROGRESS = "stego_progress"
        const val KEY_DETAIL = "stego_detail"
        private const val CHANNEL_ID = "stego_work_channel"
        private const val NOTIFICATION_ID = 47262
    }
}

internal object VstTailPayloadExtractor {
    fun <T> withDecryptedStream(
        carrier: File, tag: String, password: CharArray, iterations: Int,
        isCancelled: () -> Boolean, onProgress: (Int, String) -> Unit,
        consume: (InputStream) -> T
    ): T {
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        if (tagBytes.size != 6) throw IOException("暗号格式无效")
        RandomAccessFile(carrier, "r").use { raf ->
            val length = raf.length()
            if (length < 42L) throw IOException("无隐藏数据或文件不完整")
            val tail16 = ByteArray(16)
            raf.seek(length - 16L); raf.readFully(tail16)
            val chunked = tail16.copyOfRange(0, 6).contentEquals(tagBytes) &&
                tail16[6] == 0x43.toByte() && tail16[7] == 0x47.toByte()
            val footerSize: Int
            val payloadSize: Long
            if (chunked) {
                footerSize = 16
                payloadSize = ByteBuffer.wrap(tail16, 8, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                val tail14 = ByteArray(14)
                raf.seek(length - 14L); raf.readFully(tail14)
                if (!tail14.copyOfRange(0, 6).contentEquals(tagBytes)) throw IOException("不是有效的隐写视频（暗号不匹配）")
                footerSize = 14
                payloadSize = ByteBuffer.wrap(tail14, 6, 8).order(ByteOrder.BIG_ENDIAN).long
            }
            if (payloadSize <= 0L || payloadSize > length - footerSize - 28L) throw IOException("隐藏数据长度异常或文件已损坏")
            val payloadStart = length - footerSize - payloadSize - 28L
            if (payloadStart < 0L) throw IOException("隐藏数据位置异常")
            raf.seek(payloadStart)
            val salt = ByteArray(16).also { raf.readFully(it) }
            val iv = ByteArray(12).also { raf.readFully(it) }
            var useArgon2id = false
            if (chunked) {
                val marker = ByteArray(8).also { raf.readFully(it) }
                val current = "SGCM0002".toByteArray(Charsets.US_ASCII)
                val legacy = "SGCM0001".toByteArray(Charsets.US_ASCII)
                useArgon2id = when {
                    marker.contentEquals(current) -> true
                    marker.contentEquals(legacy) -> false
                    else -> throw IOException("分块加密格式标记损坏或版本不受支持")
                }
                if (payloadSize <= marker.size) throw IOException("隐藏数据为空")
            }
            if (isCancelled()) throw java.util.concurrent.CancellationException("提取任务已取消")
            val key = StegoCrypto.deriveKey(password, salt, iterations, useArgon2id)
            salt.fill(0)
            val encryptedOffset = payloadStart + 28L + if (chunked) 8L else 0L
            val encryptedLength = payloadSize - if (chunked) 8L else 0L
            if (encryptedLength <= 0L) throw IOException("加密数据为空")
            raf.seek(encryptedOffset)
            val bounded = BoundedRandomAccessInputStream(raf, encryptedLength)
            val input: InputStream = if (chunked) {
                StegoCrypto.ChunkedGcmInputStream(bounded, key, iv)
            } else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                CipherInputStream(bounded, cipher)
            }
            try {
                return input.use { decryptStream ->
                    consume(ProgressInputStream(decryptStream, encryptedLength, isCancelled, onProgress))
                }
            } finally {
                iv.fill(0)
                key.encoded?.fill(0)
            }
        }
    }

    private class ProgressInputStream(
        private val source: InputStream, private val total: Long,
        private val isCancelled: () -> Boolean, private val onProgress: (Int, String) -> Unit
    ) : InputStream() {
        private var copied = 0L
        private var lastPercent = -1
        override fun read(): Int {
            if (isCancelled()) throw java.util.concurrent.CancellationException("提取任务已取消")
            val value = source.read()
            if (value >= 0) update(1)
            return value
        }
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (isCancelled()) throw java.util.concurrent.CancellationException("提取任务已取消")
            val count = source.read(target, offset, length)
            if (count > 0) update(count)
            return count
        }
        private fun update(count: Int) {
            copied = TaskByteMath.add(copied, count.toLong())
            val percent = (8L + TaskByteMath.scaled(copied, total.coerceAtLeast(1L), 56)).toInt().coerceIn(8, 64)
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(percent, "正在认证并解密隐藏数据：${copied / (1024 * 1024)} MB")
            }
        }
        override fun close() { source.close() }
    }

    private class BoundedRandomAccessInputStream(private val file: RandomAccessFile, private var remaining: Long) : InputStream() {
        override fun read(): Int { if (remaining <= 0L) return -1; val value = file.read(); if (value >= 0) remaining--; return value }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0L) return -1
            val count = file.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count > 0) remaining -= count.toLong()
            return count
        }
    }
}

private fun errorData(message: String) = Data.Builder().putString(VstTailExtractWorker.KEY_ERROR, message).build()
