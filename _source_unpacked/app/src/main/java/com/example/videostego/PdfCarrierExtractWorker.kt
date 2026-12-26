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
import com.example.videostego.archive.PdfCarrierEngine
import com.example.videostego.core.StegoCrypto
import com.example.videostego.core.DevicePerformanceProfile
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.GCMParameterSpec

/** Persistent PDF EmbeddedFiles extraction worker. The encrypted payload format stays byte-compatible with MainActivity. */
class PdfCarrierExtractWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val taskId = inputData.getString(KEY_TASK_ID)
            ?: return@withContext Result.failure(errorData("PDF 后台提取任务编号缺失"))
        var outputDir: File? = null
        var carrierHandle: SeekableStorageFile? = null
        var payload: File? = null
        var decryptedZip: File? = null
        val pending = mutableListOf<Uri>()
        val pendingSources = mutableMapOf<Uri, File>()
        val published = mutableListOf<Uri>()
        val publishedSources = mutableMapOf<Uri, File>()
        var preserveForRetry = false
        var password = CharArray(0)
        var recoveredReceipts = SafOutputRecoveryJournal.RecoveryResult(0, 0, emptyList())
        try {
            ensureForeground("正在准备 PDF 提取")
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
                ?: throw IOException("PDF 后台提取任务记录不存在或已损坏")
            if (request.operation != PersistentStegoTaskRequestStore.Operation.EXTRACT) throw IOException("后台任务类型不匹配")
            request = PersistentTaskInputStager.stage(
                context = applicationContext, taskId = taskId, request = request,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { percent, detail -> reportProgress(percent.coerceAtMost(10), detail) }
            )
            val sourcePdf = request.inputFiles.singleOrNull() ?: throw IOException("PDF 提取任务输入数量无效")
            carrierHandle = UnifiedStorage(applicationContext).materializeSeekable(
                StorageRef.Path(sourcePdf), applicationContext.cacheDir,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted }
            )
            val pdf = carrierHandle!!.file
            val tree = request.outputTreeUri ?: throw IOException("没有保存 PDF 提取目录授权")
            if (tree.scheme != "content") throw IOException("PDF 提取目录 URI 无效")
            password = request.password
            PDFBoxResourceLoader.init(applicationContext)
            outputDir = File(applicationContext.cacheDir, "pdf_extract_${UUID.randomUUID()}")
            if (!outputDir!!.mkdirs()) throw IOException("无法创建 PDF 提取工作目录")
            payload = File.createTempFile("pdf_payload_", ".tmp", outputDir)
            val found = PdfCarrierEngine.extractPayload(
                pdf = pdf,
                outputPayload = payload!!,
                attachmentName = ATTACHMENT_NAME,
                bufferSize = 1024 * 1024,
                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                onProgress = { p -> reportProgress(p.percent, p.message) }
            )
            val extracted = if (found) {
                decryptedZip = File(outputDir, "decrypted_payload.zip")
                decryptPayload(payload!!, decryptedZip!!, password, request.tag, request.hashIterations)
                extractZip(decryptedZip!!, outputDir!!)
            } else {
                // Legacy VST footer: decrypt and unpack in one pass without a full-size
                // intermediate plaintext ZIP file.
                reportProgress(8, "未发现原生 Pdf 隐藏负载，正在检查兼容 VST 尾标记")
                VstTailPayloadExtractor.withDecryptedStream(
                    carrier = pdf, tag = request.tag, password = password,
                    iterations = request.hashIterations,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { percent, detail -> reportProgress(percent, detail) }
                ) { decrypted -> extractZip(decrypted, outputDir!!) }
            }
            if (recoveredReceipts.completed.any { it.index !in extracted.indices }) {
                preserveForRetry = true
                throw SafOutputRecoveryPendingException("已发布文件恢复序号与当前 PDF 提取清单不一致；已保留恢复回执")
            }
            if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
            val resolver = applicationContext.contentResolver
            val treeId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
            val reserved = loadExistingNames(tree)
            val outputUris = mutableListOf<String>()
            val recoveredByIndex = recoveredReceipts.completed.associateBy { it.index }
            val totalBytes = TaskByteMath.total(extracted.map { it.file.length() })
            var completedBefore = 0L
            extracted.forEachIndexed { index, file ->
                if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
                val recovered = recoveredByIndex[index]
                if (recovered != null) {
                    outputUris += recovered.uri
                    completedBefore = TaskByteMath.add(completedBefore, file.file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                    reportProgress(99, "恢复已发布 PDF 文件（${index + 1}/${extracted.size}）")
                    return@forEachIndexed
                }
                val displayName = ArchiveSafetyPolicy.reserveUniqueName(file.displayName, reserved)
                val finalUri = SafOutputPublisher.publish(
                    context = applicationContext,
                    treeUri = tree,
                    sourceFile = file.file,
                    displayName = displayName,
                    isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                    onProgress = { copied, fileTotal ->
                        val overall = TaskByteMath.add(completedBefore, copied).coerceIn(0L, totalBytes)
                        val percent = (94L + TaskByteMath.scaled(overall, totalBytes, 5)).toInt().coerceIn(94, 99)
                        reportProgress(percent, "正在输出 PDF 提取文件：${copied / (1024 * 1024)}/${TaskByteMath.mebibytesCeil(fileTotal)} MB")
                    },
                    pendingDocumentName = ".videostego-$taskId-$index.pending",
                    onDocumentCreated = { created -> if (created !in pending) pending += created; pendingSources[created] = file.file; SafOutputRecoveryJournal.record(applicationContext, taskId, created, file.file, index, displayName) },
                    onDocumentPublished = { published -> SafOutputRecoveryJournal.markPublished(applicationContext, taskId, published, file.file, index, displayName) }
                )
                published += finalUri
                publishedSources[finalUri] = file.file
                outputUris += finalUri.toString()
                completedBefore = TaskByteMath.add(completedBefore, file.file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                reportProgress(99, "已发布 PDF 提取文件（${index + 1}/${extracted.size}）")
            }
            SafOutputRecoveryJournal.clear(applicationContext, taskId)
            reportProgress(100, "PDF 提取完成")
            Result.success(Data.Builder().putString(KEY_TASK_ID, taskId).putStringArray(KEY_OUTPUT_URIS, outputUris.toTypedArray()).putString(KEY_FORMAT, "PDF").build())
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
                Result.failure(Data.Builder().putString(KEY_TASK_ID, taskId).putString(KEY_FORMAT, "PDF").putString(KEY_ERROR, (error.message ?: "PDF 提取失败").take(500)).build())
            }
        } finally {
            password.fill('\u0000')
            runCatching { carrierHandle?.close() }
            payload?.delete()
            decryptedZip?.delete()
            if (!runCatching { SafOutputRecoveryJournal.hasReceipts(applicationContext, taskId) }.getOrDefault(true)) {
                outputDir?.deleteRecursively()
            }
            if (!preserveForRetry) StegoVstWorkScheduler.cleanupTask(applicationContext, taskId)
        }
    }

    private fun decryptPayload(payload: File, outputZip: File, password: CharArray, tag: String, iterations: Int) {
        if (payload.length() < 42L) throw IOException("PDF 隐藏负载长度异常")
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        if (tagBytes.size != 6) throw IOException("暗号格式无效")
        RandomAccessFile(payload, "r").use { raf ->
            val len = raf.length()
            val tail16 = ByteArray(16)
            raf.seek(len - 16)
            raf.readFully(tail16)
            val chunked = tail16.copyOfRange(0, 6).contentEquals(tagBytes) && tail16[6] == 0x43.toByte() && tail16[7] == 0x47.toByte()
            val footerSize: Int
            val encryptedLength: Long
            if (chunked) {
                footerSize = 16
                encryptedLength = ByteBuffer.wrap(tail16, 8, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                val tail14 = ByteArray(14)
                raf.seek(len - 14)
                raf.readFully(tail14)
                if (!tail14.copyOfRange(0, 6).contentEquals(tagBytes)) throw IOException("PDF 暗号不匹配或附件已损坏")
                footerSize = 14
                encryptedLength = ByteBuffer.wrap(tail14, 6, 8).order(ByteOrder.BIG_ENDIAN).long
            }
            if (encryptedLength <= 0L || encryptedLength > len - footerSize - 28L) throw IOException("PDF 加密负载长度异常")
            val dataStart = len - footerSize - encryptedLength
            if (dataStart != 28L) throw IOException("PDF 加密负载头部位置异常")
            raf.seek(0)
            val salt = ByteArray(16).also { raf.readFully(it) }
            val iv = ByteArray(12).also { raf.readFully(it) }
            val key: javax.crypto.spec.SecretKeySpec
            val marker = ByteArray(8)
            raf.readFully(marker)
            val hasChunkMarker = marker.contentEquals(CHUNK_MAGIC) || marker.contentEquals(LEGACY_CHUNK_MAGIC)
            val useArgon2id = marker.contentEquals(CHUNK_MAGIC)
            key = StegoCrypto.deriveKey(password, salt, iterations, useArgon2id)
            salt.fill(0)
            try {
                val encryptedOffset: Long
                val encryptedBytes: Long
                if (hasChunkMarker) {
                    encryptedOffset = 36L
                    encryptedBytes = encryptedLength - 8L
                    if (encryptedBytes <= 0L) throw IOException("PDF 分块加密数据为空")
                } else {
                    // Legacy non-chunked payload: bytes after salt+IV are the original AES-GCM stream.
                    encryptedOffset = 28L
                    encryptedBytes = encryptedLength
                }
                raf.seek(encryptedOffset)
                val bounded = BoundedInputStream(RandomAccessFileInputStream(raf), encryptedBytes)
                FileOutputStream(outputZip).use { out ->
                    val decrypted: InputStream = if (hasChunkMarker) {
                        StegoCrypto.ChunkedGcmInputStream(bounded, key, iv)
                    } else {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                        CipherInputStream(bounded, cipher)
                    }
                    decrypted.use { input -> copyCancellable(input, out, encryptedBytes) }
                }
            } finally { iv.fill(0) }
        }
    }

    private data class ExtractedFile(val file: File, val displayName: String)

    private fun extractZip(zipFile: File, workDir: File): List<ExtractedFile> {
        val result = mutableListOf<ExtractedFile>()
        val reserved = mutableSetOf<String>()
        var entries = 0
        var total = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 256 * 1024)).use { zip ->
            while (true) {
                if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
                val entry = zip.nextEntry ?: break
                ArchiveSafetyPolicy.validateEntryCount(++entries, "PDF 隐藏数据")
                if (!entry.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "PDF 隐藏文件")
                    val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entries" }, reserved)
                    val output = File(workDir, "entry_${entries}_$safeName")
                    FileOutputStream(output).use { out ->
                        val buffer = ByteArray(1024 * 1024)
                        var current = 0L
                        try {
                            while (true) {
                                if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
                                val n = zip.read(buffer)
                                if (n < 0) break
                                if (n > 0) {
                                    ArchiveSafetyPolicy.validateIncomingBytes(current, total, n)
                                    out.write(buffer, 0, n)
                                    current += n
                                    total += n
                                    // Monotonic coarse progress: never wraps back to 65% on large files.
                                    val extractPercent = (65L + total / (16L * 1024L * 1024L)).toInt().coerceIn(65, 90)
                                    val extractedMb = total / (1024L * 1024L)
                                    reportProgress(extractPercent, "正在解压 PDF 隐藏文件：已处理 ${extractedMb} MB")
                                }
                            }
                        } finally { buffer.fill(0) }
                    }
                    // Preserve the original leaf name for SAF publication.
                    val named = File(workDir, "out_${result.size}_$safeName")
                    if (!output.renameTo(named)) throw IOException("无法提交 PDF 提取暂存文件")
                    result += ExtractedFile(named, safeName)
                }
                zip.closeEntry()
            }
        }
        if (result.isEmpty()) throw IOException("PDF 隐藏附件中没有可提取文件")
        return result
    }

    private fun extractZip(input: InputStream, workDir: File): List<ExtractedFile> {
        val result = mutableListOf<ExtractedFile>()
        val reserved = mutableSetOf<String>()
        var entries = 0
        var total = 0L
        val bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_4M)
        val buffer = ByteArray(bufferSize)
        val authenticatedInput = BufferedInputStream(input, bufferSize)
        try {
            ZipInputStream(NonClosingInputStream(authenticatedInput)).use { zip ->
                while (true) {
                    if (isStopped || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("任务已取消")
                    val entry = zip.nextEntry ?: break
                    ArchiveSafetyPolicy.validateEntryCount(++entries, "Pdf 隐藏数据")
                    if (!entry.isDirectory) {
                        if (entry.size > 0L) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "Pdf 隐藏文件")
                        val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entries" }, reserved)
                        val output = File(workDir, "entry_${entries}_$safeName")
                        var current = 0L
                        java.io.BufferedOutputStream(FileOutputStream(output), bufferSize).use { out ->
                            while (true) {
                                if (isStopped || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("任务已取消")
                                val n = zip.read(buffer)
                                if (n < 0) break
                                if (n == 0) continue
                                ArchiveSafetyPolicy.validateIncomingBytes(current, total, n)
                                out.write(buffer, 0, n)
                                current += n.toLong()
                                total = TaskByteMath.add(total, n.toLong())
                                val percent = (65L + total / (16L * 1024L * 1024L)).toInt().coerceIn(65, 90)
                                reportProgress(percent, "正在一步解密并提取 Pdf 文件：$safeName（${current / (1024 * 1024)} MB）")
                            }
                        }
                        if (entry.size >= 0L && current != entry.size) throw IOException("隐藏文件长度校验失败：${entry.name}")
                        val named = File(workDir, "out_${result.size}_$safeName")
                        if (!output.renameTo(named)) throw IOException("无法提交 Pdf 提取暂存文件")
                        result += ExtractedFile(named, safeName)
                    }
                    zip.closeEntry()
                }
            }
            while (true) {
                if (isStopped || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("任务已取消")
                val n = authenticatedInput.read(buffer)
                if (n < 0) break
            }
            if (result.isEmpty()) throw IOException("Pdf 隐藏附件中没有可提取文件")
            return result
        } finally { buffer.fill(0) }
    }

    private class NonClosingInputStream(private val source: InputStream) : InputStream() {
        override fun read(): Int = source.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)
        override fun close() = Unit
    }

    private fun copyCancellable(input: InputStream, output: OutputStream, totalBytes: Long) {
        val buffer = ByteArray(1024 * 1024)
        var copied = 0L
        try {
            while (true) {
                if (isStopped) throw java.util.concurrent.CancellationException("任务已取消")
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    output.write(buffer, 0, n)
                    copied = TaskByteMath.add(copied, n.toLong())
                    reportProgress((20 + TaskByteMath.scaled(copied, totalBytes.coerceAtLeast(1L), 45)).toInt().coerceIn(20, 65), "正在认证解密 PDF 隐藏数据")
                }
            }
            output.flush()
        } finally { buffer.fill(0) }
    }

    private fun loadExistingNames(tree: Uri): MutableSet<String> {
        val names = mutableSetOf<String>()
        val resolver = applicationContext.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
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
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家").setContentText(detail).setOngoing(true).setOnlyAlertOnce(true).build()
        setForeground(if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(NOTIFICATION_ID, notification))
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "隐写后台任务", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家").setContentText("正在执行 PDF 提取").setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(NOTIFICATION_ID, n)
    }


    private var lastForegroundPercent = -1

    private fun isRetryableTaskFailure(error: Exception): Boolean = TaskFailurePolicy.isRetryable(error)

    private fun reportProgress(percent: Int, detail: String) {
        val safePercent = percent.coerceIn(0, 100)
        val safeDetail = detail.take(250)
        setProgressAsync(progress(safePercent, safeDetail))
        if (safePercent == lastForegroundPercent) return
        lastForegroundPercent = safePercent
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("隐匿文件管家 · 正在提取 PDF")
            .setContentText("$safeDetail（$safePercent%）")
            .setProgress(100, safePercent, false)
            .setOngoing(true).setOnlyAlertOnce(true).build()
        val info = if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
        runCatching { setForegroundAsync(info) }
    }

    private fun progress(percent: Int, detail: String) = Data.Builder().putInt(KEY_PROGRESS, percent.coerceIn(0, 100)).putString(KEY_DETAIL, detail.take(250)).build()
    private fun errorData(message: String) = Data.Builder().putString(KEY_ERROR, message).build()

    private class RandomAccessFileInputStream(private val file: RandomAccessFile) : InputStream() {
        override fun read(): Int = try { file.read() } catch (e: IOException) { throw e }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = file.read(bytes, offset, length)
        override fun close() { /* RandomAccessFile is owned by the caller. */ }
    }

    private class BoundedInputStream(private val source: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val value = source.read()
            if (value < 0) throw EOFException("PDF 加密数据意外结束")
            remaining--
            return value
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0) return -1
            val n = source.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("PDF 加密数据意外结束")
            remaining -= n
            return n
        }
    }

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 2
        const val KEY_TASK_ID = ZipCarrierExtractWorker.KEY_TASK_ID
        const val KEY_PROGRESS = ZipCarrierExtractWorker.KEY_PROGRESS
        const val KEY_DETAIL = ZipCarrierExtractWorker.KEY_DETAIL
        const val KEY_OUTPUT_URIS = ZipCarrierExtractWorker.KEY_OUTPUT_URIS
        const val KEY_FORMAT = ZipCarrierExtractWorker.KEY_FORMAT
        const val KEY_ERROR = ZipCarrierExtractWorker.KEY_ERROR
        const val ATTACHMENT_NAME = "videostego-hidden-payload.vdsteg"
        private val CHUNK_MAGIC = "SGCM0002".toByteArray(Charsets.US_ASCII)
        private val LEGACY_CHUNK_MAGIC = "SGCM0001".toByteArray(Charsets.US_ASCII)
        private const val CHANNEL_ID = "stego_work_channel"
        private const val NOTIFICATION_ID = 47263
    }
}
