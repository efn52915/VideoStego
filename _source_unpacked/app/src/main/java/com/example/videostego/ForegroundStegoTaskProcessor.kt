package com.example.videostego

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import com.example.videostego.archive.CarrierFormatDetector
import com.example.videostego.archive.Mp4CarrierEngine
import com.example.videostego.archive.PdfCarrierEngine
import com.example.videostego.archive.ZipCarrierEmbedEngine
import com.example.videostego.archive.ZipCarrierExtractEngine
import com.example.videostego.core.StegoCrypto
import com.example.videostego.core.DevicePerformanceProfile
import com.example.videostego.core.ResumableAeadBundle
import com.example.videostego.core.AsyncArgon2KeyDerivation
import com.example.videostego.core.Sgcm4Engine
import com.example.videostego.core.StegoVstEngine
import com.example.videostego.core.StegoProEngine
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipEntry
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.GCMParameterSpec

/**
 * The single foreground-service execution path for all steganography operations.
 * WorkManager workers remain available for jobs created by older app versions and
 * for recovery fallback, but new user-started tasks execute here directly.
 */
internal class TaskRequestUnavailableException(message: String) : IOException(message)

internal object ForegroundStegoTaskProcessor {
    data class ResultSummary(
        val isExtract: Boolean,
        val format: String,
        val outputUris: List<Uri>,
        val detail: String
    )

    private data class ExtractedFile(val file: File, val displayName: String)
    private data class InputFingerprint(val file: File, val length: Long, val modifiedAt: Long)

    private fun safeAdd(a: Long, b: Long): Long =
        if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else (a + b).coerceAtLeast(0L)

    private fun safeMultiply(value: Long, factor: Long): Long =
        if (value > 0L && factor > Long.MAX_VALUE / value) Long.MAX_VALUE else (value * factor).coerceAtLeast(0L)

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024.0
        var index = 0
        while (value >= 1024.0 && index < units.lastIndex) { value /= 1024.0; index++ }
        return String.format(java.util.Locale.ROOT, "%.2f %s", value, units[index])
    }

    /** Capture cheap filesystem identity only; never scan multi-GB inputs just to fingerprint them. */
    private fun captureInputFingerprints(
        files: List<File>,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }
    ): List<InputFingerprint> {
        var completedBytes = 0L
        return files.map { file ->
            checkCancelled(isCancelled)
            val canonical = file.canonicalFile
            if (!canonical.isFile || !canonical.canRead()) throw IOException("输入文件不可读取：${file.name}")
            val length = canonical.length()
            if (length <= 0L) throw IOException("输入文件为空：${file.name}")
            val modified = canonical.lastModified()
            completedBytes = safeAdd(completedBytes, length)
            onProgress(completedBytes, 0L, file.name)
            InputFingerprint(canonical, length, modified)
        }
    }

    /** Metadata guard detects ordinary replacement/modification without another full-file read. */
    private fun verifyInputFingerprints(snapshots: List<InputFingerprint>, isCancelled: () -> Boolean) {
        snapshots.forEach { snapshot ->
            checkCancelled(isCancelled)
            val file = snapshot.file
            if (!file.isFile || !file.canRead() || file.length() != snapshot.length || file.lastModified() != snapshot.modifiedAt) {
                throw IOException("处理期间输入文件发生变化，已拒绝发布结果：${file.name}")
            }
        }
    }

    /** Stable, non-secret identity for the exact ordered input set used by a task. */
    private fun buildInputSignature(snapshots: List<InputFingerprint>): String {
        val canonical = snapshots.joinToString("\n") { snapshot ->
            "${snapshot.file.canonicalPath}|${snapshot.length}|${snapshot.modifiedAt}"
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun execute(
        context: Context,
        taskId: String,
        suppliedRequest: PersistentStegoTaskRequestStore.Request?,
        onProgress: (Int, String) -> Unit,
        isCancelled: () -> Boolean,
        onByteProgress: (Int, String, Long, Long) -> Unit = { _, _, _, _ -> },
        onCheckpointCapability: (Boolean) -> Unit = {},
        isPauseRequested: () -> Boolean = { false }
    ): ResultSummary {
        val app = context.applicationContext
        var lastPercent = 0
        fun progress(percent: Int, detail: String) {
            checkCancelled(isCancelled)
            lastPercent = maxOf(lastPercent, percent.coerceIn(0, 100))
            onProgress(lastPercent, detail.take(250))
        }
        // Three visible phases only: process, publish, complete. Metadata capture and
        // durable request bookkeeping are deliberately not exposed as separate user stages.
        // Engine progress owns 1..94%; SAF publication owns 96..99%; completion is 100%.
        fun engineProgress(percent: Int, detail: String) {
            val mapped = StegoProgressMapping.processing(percent)
            progress(mapped, detail)
        }
        fun engineByteProgress(percent: Int, detail: String, completed: Long, total: Long) {
            checkCancelled(isCancelled)
            val mapped = StegoProgressMapping.processing(percent)
            lastPercent = maxOf(lastPercent, mapped.coerceIn(0, 100))
            if (total > 0L) {
                onByteProgress(lastPercent, detail.take(250), completed, total)
            } else {
                onProgress(lastPercent, detail.take(250))
            }
        }
        // Embedding's carrier writer starts after SGCM encryption/packaging has reached 80%.
        // Its local 0..100% domain must map to 82..94%; mapping it to 1..94% caused the
        // monotonic global progress guard to hold the UI at 80% until the writer was ~85% done.
        fun carrierWriteProgress(percent: Int, detail: String) {
            val mapped = StegoProgressMapping.carrierWrite(percent)
            progress(mapped, detail)
        }

        var request = suppliedRequest ?: PersistentStegoTaskRequestStore.load(app, taskId) { _ ->
            // Task-manifest bookkeeping is not a user-visible processing phase.
        } ?: throw TaskRequestUnavailableException("任务记录暂时无法读取；任务数据已保留，重新打开应用可尝试恢复")
        var workDir: File? = null
        var preserveWorkDirForRetry = false
        val published = mutableListOf<Uri>()
        val pendingSourceFiles = mutableMapOf<String, File>()
        val publishedSourceFiles = mutableMapOf<Uri, File>()
        // A durable receipt proves this task created a URI, but it does not prove the
        // document is still unchanged. Keep the expected content identity in memory so
        // rollback never deletes a file the user or another app modified after publish.
        val publishedFingerprints = mutableMapOf<Uri, Pair<Long, String>>()
        val publishedReceiptClearers = mutableListOf<() -> Unit>()
        try {
            if (request.id != taskId) throw IOException("任务编号与持久化记录不匹配")
            request = PersistentTaskInputStager.stage(
                context = app,
                taskId = taskId,
                request = request,
                isCancelled = isCancelled,
                // Direct file paths are only validated and committed to the task record here;
                // SAF documents were durably staged when selected. Do not expose this bookkeeping
                // as a separate preparation phase or scan/copy the data again.
                onProgress = { _, _ -> }
            )
            checkCancelled(isCancelled)
            if (request.inputFiles.isEmpty()) throw IOException("任务没有可用输入文件")
            // Capture/validate each input once; the same metadata snapshot also supplies
            // the capacity estimate below, avoiding repeated length()/readability probes.
            val inputFingerprints = captureInputFingerprints(request.inputFiles, isCancelled)
            progress(1, if (request.operation == PersistentStegoTaskRequestStore.Operation.EMBED)
                "正在读取并加密输入" else "正在读取载体并提取")
            val tree = request.outputTreeUri ?: throw IOException("没有保存输出目录授权")
            if (tree.scheme != "content") throw IOException("输出目录 URI 无效")

            return when (request.operation) {
                PersistentStegoTaskRequestStore.Operation.EMBED -> {
                    if (request.inputFiles.size < 2) throw IOException("隐藏任务至少需要一个载体和一个隐藏文件")
                    val carrier = request.inputFiles.first()
                    val hiddenFiles = request.inputFiles.drop(1)
                    // VST is itself a ZIP container. Detect its format marker first,
                    // otherwise a VST carrier is misrouted through the generic ZIP writer.
                    val format = when {
                        CarrierFormatDetector.isVst(carrier) -> "VST"
                        CarrierFormatDetector.isZip(carrier) -> "ZIP"
                        CarrierFormatDetector.isPdf(carrier) -> "PDF"
                        CarrierFormatDetector.isIsoBmff(carrier) -> "MP4"
                        else -> "VST"
                    }
                    progress(1, "正在加密并写入载体")
                    val artifactRoot = app.noBackupFilesDir
                    val inputSignature = buildInputSignature(inputFingerprints)
                    PersistentTaskArtifactStore.discardIncomplete(artifactRoot, taskId)
                    val recovered = PersistentTaskArtifactStore.findCompletedArtifact(
                        artifactRoot, taskId, inputSignature
                    ) { file -> FastIntegrityDigest.computeFileDigestHex(file, isCancelled = isCancelled) }
                    val outputArtifact = if (recovered != null) {
                        progress(92, "已恢复完整的核心处理结果，跳过重复加密/封装")
                        recovered
                    } else {
                        val building = PersistentTaskArtifactStore.buildingFile(artifactRoot, taskId)
                        if (building.exists() && !building.delete()) throw IOException("无法清理上次未完成的核心处理文件")
                        var hiddenTotalBytes = 0L
                        inputFingerprints.drop(1).forEach { snapshot ->
                            ArchiveSafetyPolicy.validateDeclaredSize(snapshot.length, "隐藏文件 ${snapshot.file.name}")
                            if (snapshot.length > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - hiddenTotalBytes) {
                                throw IOException("隐藏文件总量超过安全处理上限")
                            }
                            hiddenTotalBytes += snapshot.length
                        }
                        // ZIP/MP4/VST stream the encrypted payload straight into the staged carrier.
                        // PDF also uses SGCM0004, but PDFBox requires one separate readable
                        // attachment file before composing the output PDF, so reserve 2x payload.
                        // Keep a bounded safety margin rather than demanding a fixed extra 512 MiB.
                        val directEmbed = format != "PDF"
                        val carrierBytes = inputFingerprints.first().length.coerceAtLeast(0L)
                        val payloadCopies = if (directEmbed) hiddenTotalBytes else safeMultiply(hiddenTotalBytes, 2L)
                        val coreFootprint = safeAdd(carrierBytes, payloadCopies)
                        val safetyMargin = maxOf(16L * 1024L * 1024L, minOf(128L * 1024L * 1024L, coreFootprint / 100L))
                        val workingEstimate = safeAdd(coreFootprint, safetyMargin)
                        val availableWorkBytes = runCatching {
                            StatFs(app.noBackupFilesDir.absolutePath).availableBytes
                        }.getOrDefault(0L)
                        if (availableWorkBytes > 0L && availableWorkBytes < workingEstimate) {
                            throw IOException(
                                "可用工作空间不足：当前约 ${formatBytes(availableWorkBytes)}，" +
                                    "保守预计至少需要 ${formatBytes(workingEstimate)}。" +
                                    "请先清理空间或选择更小的载荷/载体；任务尚未开始写入。"
                            )
                        }
                        if (directEmbed) {
                            // 一步直通模式：跳过 SGCM0003 的 archive/ 与 carrier_payload.sg3 中间转手，
                            // 直接流式加密并写入目标载体，大幅减少大文件重复读写耗时与空间占用。
                            onCheckpointCapability(false)
                            progress(1, "正在一步加密并写入 $format 载体")
                            val carrierPassword = request.password.copyOf()
                            try {
                                when (format) {
                                    "ZIP" -> ZipCarrierEmbedEngine.embed(
                                        carrier, hiddenFiles, building, carrierPassword, request.tag,
                                        request.hashIterations, isCancelled = isCancelled,
                                        onProgress = {
                                            val mapped = (2 + it.percent * 90 / 100).coerceIn(2, 92)
                                            checkCancelled(isCancelled)
                                            lastPercent = maxOf(lastPercent, mapped)
                                            if (it.totalBytes > 0L) onByteProgress(lastPercent, it.detail.take(250), it.completedBytes, it.totalBytes)
                                            else onProgress(lastPercent, it.detail.take(250))
                                        },
                                        preEncryptedPayload = null
                                    )
                                    "MP4" -> Mp4CarrierEngine.embed(
                                        carrier, hiddenFiles, building, carrierPassword, request.tag,
                                        request.hashIterations, isCancelled = isCancelled,
                                        onProgress = {
                                            val mapped = (2 + it.percent * 90 / 100).coerceIn(2, 92)
                                            checkCancelled(isCancelled)
                                            lastPercent = maxOf(lastPercent, mapped)
                                            if (it.totalBytes > 0L) onByteProgress(lastPercent, it.detail.take(250), it.completedBytes, it.totalBytes)
                                            else onProgress(lastPercent, it.detail.take(250))
                                        },
                                        preEncryptedPayload = null
                                    )
                                    else -> {
                                        val tagBytes = request.tag.toByteArray(Charsets.UTF_8)
                                        try {
                                            StegoVstEngine.embed(
                                                carrier = carrier,
                                                hiddenFiles = hiddenFiles,
                                                outFile = building,
                                                password = carrierPassword,
                                                tagBytes = tagBytes,
                                                cacheDir = app.cacheDir,
                                                hashIterations = request.hashIterations,
                                                isCancelled = isCancelled,
                                                onProgress = {
                                                    val mapped = (2 + it.percent * 90 / 100).coerceIn(2, 92)
                                                    checkCancelled(isCancelled)
                                                    lastPercent = maxOf(lastPercent, mapped)
                                                    if (it.totalBytes > 0L) onByteProgress(lastPercent, it.message.take(250), it.completedBytes, it.totalBytes)
                                                    else onProgress(lastPercent, it.message.take(250))
                                                },
                                                preEncryptedPayload = null
                                            )
                                        } finally { tagBytes.fill(0) }
                                    }
                                }
                            } finally { carrierPassword.fill('\u0000') }
                        } else {
                            // PDFBox 的嵌入 API 需要一个可重读的附件源，因此保留单个附件暂存文件；
                            // 但新任务统一使用 SGCM0004，不再创建 ZIP/SGCM0003 中间包。
                            // Argon2id 与独立文件 I/O 并行启动，随后一次性流式写入 SGCM0004 负载。
                            onCheckpointCapability(false)
                            progress(1, "正在初始化 SGCM0004 并写入 PDF 附件")
                            val pdfWorkDir = File(artifactRoot, "sgcm4_pdf_tasks/$taskId").apply {
                                if (!exists() && !mkdirs()) throw IOException("无法创建 PDF 隐藏暂存目录")
                            }
                            val pdfPayload = File(pdfWorkDir, "pdf_sgcm4_payload.bin")
                            val random = java.security.SecureRandom()
                            val salt = ByteArray(16).also(random::nextBytes)
                            val iv = ByteArray(12).also(random::nextBytes)
                            val tagBytes = request.tag.toByteArray(Charsets.UTF_8)
                            val pdfPassword = request.password.copyOf()
                            val keyDerivation = AsyncArgon2KeyDerivation(pdfPassword, salt, request.hashIterations)
                            pdfPassword.fill('\u0000')
                            try {
                                val config = Sgcm4Engine.autoConfig()
                                val expectedEncodedLength = Sgcm4Engine.encodedLength(hiddenFiles, config)
                                val totalHidden = hiddenTotalBytes.coerceAtLeast(1L)
                                val key = keyDerivation.await(isCancelled)
                                java.io.FileOutputStream(pdfPayload).use { raw ->
                                    java.io.BufferedOutputStream(
                                        raw,
                                        minOf(4 * 1024 * 1024, config.chunkSize)
                                    ).use { out ->
                                        out.write(salt)
                                        out.write(iv)
                                        val actualEncodedLength = Sgcm4Engine.encryptAndPack(
                                            hiddenFiles = hiddenFiles,
                                            target = out,
                                            key = key,
                                            baseIv = iv,
                                            config = config,
                                            isCancelled = isCancelled,
                                            onProgress = { done, total, name ->
                                                val percent = (2 + TaskByteMath.scaled(done, total.coerceAtLeast(1L), 76)).toInt().coerceIn(2, 78)
                                                val detail = "SGCM0004 正在加密 PDF 文件 $name（${done / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(totalHidden)} MB）"
                                                progress(percent, detail)
                                                onByteProgress(percent, detail, done, total)
                                            }
                                        )
                                        if (actualEncodedLength != expectedEncodedLength) {
                                            throw IOException("PDF SGCM0004 输出长度与预计算不一致")
                                        }
                                        out.write(tagBytes)
                                        out.write(byteArrayOf(0x43, 0x47))
                                        out.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(actualEncodedLength).array())
                                        out.flush()
                                        raw.fd.sync()
                                    }
                                }
                                if (pdfPayload.length() <= 0L || pdfPayload.length() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) {
                                    throw IOException("PDF 载体负载长度超出安全处理范围")
                                }
                                PDFBoxResourceLoader.init(app)
                                PdfCarrierEngine.embedPayload(
                                    carrier = carrier,
                                    payload = pdfPayload,
                                    output = building,
                                    attachmentName = PdfCarrierExtractWorker.ATTACHMENT_NAME,
                                    bufferSize = 4 * 1024 * 1024,
                                    isCancelled = isCancelled,
                                    onProgress = {
                                        val mapped = (80 + it.percent * 12 / 100).coerceIn(80, 92)
                                        progress(mapped, it.message)
                                        onByteProgress(mapped, it.message, it.completedBytes, it.totalBytes)
                                    }
                                )
                            } finally {
                                keyDerivation.close()
                                salt.fill(0)
                                iv.fill(0)
                                tagBytes.fill(0)
                                request.password.fill('\u0000')
                                pdfPayload.delete()
                                pdfWorkDir.deleteRecursively()
                            }
                        }
                        checkCancelled(isCancelled)
                        verifyInputFingerprints(inputFingerprints, isCancelled)
                        if (!building.isFile || building.length() <= 0L) throw IOException("隐写引擎没有生成有效输出文件")
                        progress(92, "核心处理完成，正在写入可恢复检查点")
                        PersistentTaskArtifactStore.commitWithDigest(
                            artifactRoot, taskId, building, inputSignature
                        ) { file -> FastIntegrityDigest.computeFileDigestHex(file, isCancelled = isCancelled) }
                    }
                    val output = outputArtifact.file
                    // Once the carrier output has been committed (or a verified completed
                    // artifact was recovered), SGCM bundle/checkpoint files are dead weight.
                    // Remove them before SAF publication, which itself streams another full
                    // output copy to the user's selected document tree.
                    File(artifactRoot, "sgcm3_tasks/$taskId").let { bundleWork ->
                        if (bundleWork.exists()) bundleWork.deleteRecursively()
                    }
                    checkCancelled(isCancelled)
                    verifyInputFingerprints(inputFingerprints, isCancelled)
                    if (!output.isFile || output.length() <= 0L) throw IOException("已保存的核心处理结果无效")
                    progress(96, "核心处理完成，正在保存到所选目录")
                    // Reuse the digest produced by commit/findCompleted. Re-scanning this
                    // multi-GB artifact here would calculate exactly the same SHA-256 again.
                    val outputDigest = outputArtifact.sha256
                    val pendingUris = PersistentTaskArtifactStore.pendingUris(artifactRoot, taskId)
                    pendingUris.forEach { pendingSourceFiles[it] = output }
                    val savedUriText = PersistentTaskArtifactStore.publishedUri(artifactRoot, taskId)
                    var uri = savedUriText?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    if (uri != null) {
                        val matches = try {
                            matchesPublishedFile(app, uri, output.length(), outputDigest, isCancelled)
                        } catch (cancelled: java.util.concurrent.CancellationException) {
                            throw TaskOutputCleanupException("隐藏输出校验期间任务中止；已保留发布记录以避免误删用户文件", cancelled)
                        }
                        if (!matches) {
                            PersistentTaskArtifactStore.clearPublishedUri(artifactRoot, taskId)
                            uri = null
                        } else {
                            published += uri
                            publishedSourceFiles[uri] = output
                            publishedFingerprints[uri] = output.length() to outputDigest
                            publishedReceiptClearers += { PersistentTaskArtifactStore.clearPublishedUri(artifactRoot, taskId) }
                        }
                    }
                    if (uri == null && pendingUris.isNotEmpty()) {
                        uri = try {
                            findPublishedFileByName(app, tree, request.outputName, output.length(), outputDigest, isCancelled)
                        } catch (cancelled: java.util.concurrent.CancellationException) {
                            throw TaskOutputCleanupException("隐藏输出恢复校验被中断；已保留 SAF 所有权记录", cancelled)
                        }
                        if (uri != null) {
                            PersistentTaskArtifactStore.markPublishedUri(artifactRoot, taskId, uri.toString())
                            published += uri
                            publishedSourceFiles[uri] = output
                            publishedFingerprints[uri] = output.length() to outputDigest
                            publishedReceiptClearers += { PersistentTaskArtifactStore.clearPublishedUri(artifactRoot, taskId) }
                        }
                    }
                    if (uri == null && pendingUris.isNotEmpty()) {
                        // A previously published URI that no longer matches may have been
                        // edited by the user. Preserve that document; clean only other task
                        // staging aliases before dropping its stale ownership marker.
                        pendingUris.filter { it != savedUriText }.forEach { pendingText ->
                            if (!deleteTaskOwnedPendingDocument(app, pendingText, pendingSourceFiles[pendingText] ?: output)) {
                                throw IOException("无法清理上次中断的隐藏输出暂存文件；已保留任务恢复记录")
                            }
                        }
                        PersistentTaskArtifactStore.clearPendingUris(artifactRoot, taskId)
                    }
                    if (uri == null) {
                        uri = SafOutputPublisher.publish(
                            context = app,
                            treeUri = tree,
                            sourceFile = output,
                            displayName = request.outputName,
                            isCancelled = isCancelled,
                            onProgress = { copied, total ->
                                val p = (96L + TaskByteMath.scaled(copied, total.coerceAtLeast(1L), 3)).toInt().coerceIn(96, 99)
                                progress(p, "正在保存隐藏文件：${copied / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(total)} MB")
                            },
                            pendingDocumentName = ".videostego-$taskId-embed.pending",
                            expectedSourceSha256 = StegoProEngine.parseSha256Hex(outputDigest)
                                ?: throw IOException("隐藏结果 SHA-256 断点无效"),
                            onDocumentCreated = { created ->
                                pendingSourceFiles[created.toString()] = output
                                PersistentTaskArtifactStore.markPendingUri(artifactRoot, taskId, created.toString())
                            }
                        )
                        PersistentTaskArtifactStore.markPublishedUri(artifactRoot, taskId, uri.toString())
                        published += uri
                        publishedSourceFiles[uri] = output
                        publishedFingerprints[uri] = output.length() to outputDigest
                        publishedReceiptClearers += { PersistentTaskArtifactStore.clearPublishedUri(artifactRoot, taskId) }
                        PersistentTaskArtifactStore.clearPendingUris(artifactRoot, taskId)
                    } else if (pendingUris.isNotEmpty()) {
                        // A verified final document is authoritative; stale task-owned staging aliases can be removed.
                        pendingUris.filter { it != uri.toString() }.forEach { pendingText ->
                            if (!deleteTaskOwnedPendingDocument(app, pendingText, pendingSourceFiles[pendingText] ?: output)) {
                                throw IOException("无法清理隐藏输出遗留暂存文件；已保留任务恢复记录")
                            }
                        }
                        PersistentTaskArtifactStore.clearPendingUris(artifactRoot, taskId)
                    }
                    // Every route above already verifies the document exactly once:
                    // recovered URI -> matchesPublishedFile; name recovery -> findPublishedFileByName;
                    // new URI -> SafOutputPublisher verifies provider length and digest before return.
                    // Repeating matchesPublishedFile here reread the entire large SAF output.
                    val finalUri = uri ?: throw IOException("隐藏输出发布未返回有效 URI")
                    if (finalUri !in published) {
                        published += finalUri
                        publishedFingerprints[finalUri] = output.length() to outputDigest
                        publishedReceiptClearers += { PersistentTaskArtifactStore.clearPublishedUri(artifactRoot, taskId) }
                    }
                    progress(100, "$format 隐藏完成：${request.outputName}")
                    PersistentTaskArtifactStore.clear(artifactRoot, taskId)
                    File(artifactRoot, "sgcm3_tasks/$taskId").deleteRecursively()
                    ResultSummary(false, format, listOf(finalUri), "$format 隐藏完成，已保存：${request.outputName}")
                }
                PersistentStegoTaskRequestStore.Operation.EXTRACT -> {
                    if (request.inputFiles.size != 1) throw IOException("提取任务只能有一个载体文件")
                    val carrier = request.inputFiles.single()
                    val format = when {
                        CarrierFormatDetector.isZip(carrier) -> "ZIP/VST"
                        CarrierFormatDetector.isPdf(carrier) -> "PDF"
                        CarrierFormatDetector.isIsoBmff(carrier) -> "MP4"
                        else -> "VST 视频尾部"
                    }
                    val artifactRoot = app.noBackupFilesDir
                    val inputSignature = buildInputSignature(inputFingerprints)
                    var extracted = PersistentTaskExtractionStore.load(
                        artifactRoot, taskId, inputSignature
                    ) { file -> FastIntegrityDigest.computeFileDigestHex(file, isCancelled = isCancelled) }
                    if (extracted != null) {
                        progress(92, "已恢复完整的提取结果，跳过重复解密与解包")
                    } else {
                        val extractWorkDir = PersistentTaskExtractionStore.prepareWorkingDirectory(artifactRoot, taskId, inputSignature)
                        workDir = extractWorkDir
                        progress(1, "正在读取 $format 载体并提取隐藏文件")
                        val fresh = when (format) {
                            "ZIP/VST" -> {
                                val sgcm3 = extractSgcm3ZipBundle(carrier, extractWorkDir, taskId, request, isCancelled, ::engineProgress, onByteProgress, onCheckpointCapability)
                                sgcm3 ?: ZipCarrierExtractEngine.extract(
                                    carrier = carrier,
                                    outputDirectory = File(extractWorkDir, "zip_vst"),
                                    password = request.password,
                                    tag = request.tag,
                                    hashIterations = request.hashIterations,
                                    isCancelled = isCancelled,
                                    onProgress = { engineByteProgress(it.percent, it.detail, it.completedBytes, it.totalBytes) }
                                ).map { ExtractedFile(it.file, it.file.name) }
                            }
                            "PDF" -> extractPdf(app, carrier, extractWorkDir, taskId, request, isCancelled, ::engineProgress, ::engineByteProgress, onCheckpointCapability)
                            "MP4" -> extractMp4(app, carrier, extractWorkDir, taskId, request, isCancelled, ::engineProgress, ::engineByteProgress, onCheckpointCapability)
                            else -> extractVstTail(carrier, extractWorkDir, request, isCancelled, ::engineProgress)
                        }
                        if (fresh.isEmpty()) throw IOException("隐藏数据中没有可提取的文件")
                        checkCancelled(isCancelled)
                        verifyInputFingerprints(inputFingerprints, isCancelled)
                        extracted = PersistentTaskExtractionStore.commit(
                            artifactRoot, taskId, inputSignature,
                            fresh.map { it.file to it.displayName }, isCancelled
                        ) { file -> FastIntegrityDigest.computeFileDigestHex(file, isCancelled = isCancelled) }
                        extractWorkDir.deleteRecursively()
                        workDir = null
                    }
                    val durableExtracted = extracted ?: throw IOException("提取结果断点无法提交")
                    val extractedFiles = durableExtracted.map { ExtractedFile(it.file, it.displayName) }
                    if (extractedFiles.isEmpty()) throw IOException("隐藏数据中没有可提取的文件")
                    checkCancelled(isCancelled)
                    verifyInputFingerprints(inputFingerprints, isCancelled)
                    extractedFiles.forEach { item ->
                        if (!item.file.isFile || item.file.length() < 0L) throw IOException("提取结果文件无效：${item.displayName}")
                    }
                    val reserved = loadExistingNames(app, tree)
                    val totalBytes = TaskByteMath.total(extractedFiles.map { it.file.length() })
                    var completedBytes = 0L
                    extractedFiles.forEachIndexed { index, item ->
                        checkCancelled(isCancelled)
                        val artifact = durableExtracted[index]
                        val extractedFingerprint = Triple(item.file.canonicalFile, item.file.length(), item.file.lastModified())
                        val savedUriText = PersistentTaskExtractionStore.publishedUri(artifactRoot, taskId, index)
                        val pendingUriTexts = PersistentTaskExtractionStore.pendingUris(artifactRoot, taskId, index)
                        pendingUriTexts.forEach { pendingSourceFiles[it] = item.file }
                        val previouslyPlannedName = PersistentTaskExtractionStore.outputName(artifactRoot, taskId, index)
                        var uri = savedUriText?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        if (uri != null) {
                            val matches = try {
                                matchesPublishedFile(app, uri, artifact.length, artifact.sha256, isCancelled)
                            } catch (cancelled: java.util.concurrent.CancellationException) {
                                throw TaskOutputCleanupException("提取输出校验期间任务中止；已保留发布记录以避免误删用户文件", cancelled)
                            }
                            if (!matches) {
                                PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index)
                                uri = null
                            } else {
                                published += uri
                                publishedSourceFiles[uri] = item.file
                                publishedFingerprints[uri] = artifact.length to artifact.sha256
                                publishedReceiptClearers += { PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index) }
                            }
                        }
                        // A provider may complete renameDocument() and the process may die
                        // before the returned URI is committed. Recover by exact planned name
                        // plus length/SHA-256 before trying to delete any pending URI aliases.
                        if (uri == null && previouslyPlannedName != null && pendingUriTexts.isNotEmpty()) {
                            uri = try {
                                findPublishedFileByName(app, tree, previouslyPlannedName, artifact.length, artifact.sha256, isCancelled)
                            } catch (cancelled: java.util.concurrent.CancellationException) {
                                throw TaskOutputCleanupException("提取输出恢复校验被中断；已保留 SAF 所有权记录", cancelled)
                            }
                            if (uri != null) {
                                PersistentTaskExtractionStore.markPublished(artifactRoot, taskId, index, uri.toString(), previouslyPlannedName)
                                published += uri
                                publishedSourceFiles[uri] = item.file
                                publishedFingerprints[uri] = artifact.length to artifact.sha256
                                publishedReceiptClearers += { PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index) }
                            }
                        }
                        if (uri != null) {
                            if (uri !in published) {
                                published += uri
                                publishedSourceFiles[uri] = item.file
                                publishedFingerprints[uri] = artifact.length to artifact.sha256
                                publishedReceiptClearers += { PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index) }
                            }
                            if (pendingUriTexts.isNotEmpty()) {
                                pendingUriTexts.filter { it != uri.toString() }.forEach { pendingText ->
                                    if (!deleteTaskOwnedPendingDocument(app, pendingText, pendingSourceFiles[pendingText] ?: item.file)) {
                                        throw IOException("无法清理已发布文件的遗留暂存 URI；已保留任务恢复记录")
                                    }
                                }
                                PersistentTaskExtractionStore.clearPendingUri(artifactRoot, taskId, index)
                            }
                        } else if (savedUriText == null && pendingUriTexts.isNotEmpty()) {
                            // Providers without rename support can leave both a staging URI
                            // and a final-name URI. Clean every exact URI created by this task.
                            pendingUriTexts.forEach { pendingText ->
                                if (!deleteTaskOwnedPendingDocument(app, pendingText, pendingSourceFiles[pendingText] ?: item.file)) {
                                    throw IOException("无法清理上次中断的输出暂存文件；已保留任务恢复记录")
                                }
                            }
                            PersistentTaskExtractionStore.clearPendingUri(artifactRoot, taskId, index)
                        } else if (pendingUriTexts.isNotEmpty()) {
                            // Do not delete a possibly user-modified published document.
                            pendingUriTexts.filter { it != savedUriText }.forEach { pendingText ->
                                if (!deleteTaskOwnedPendingDocument(app, pendingText, pendingSourceFiles[pendingText] ?: item.file)) {
                                    throw IOException("无法清理遗留输出暂存文件；已保留任务恢复记录")
                                }
                            }
                            PersistentTaskExtractionStore.clearPendingUri(artifactRoot, taskId, index)
                        }
                        var displayName = previouslyPlannedName
                            ?: ArchiveSafetyPolicy.reserveUniqueName(item.displayName, reserved).also {
                                PersistentTaskExtractionStore.setOutputName(artifactRoot, taskId, index, it)
                            }
                        if (uri == null) {
                            if (previouslyPlannedName != null && reserved.contains(displayName.lowercase(java.util.Locale.ROOT))) {
                                displayName = ArchiveSafetyPolicy.reserveUniqueName(displayName, reserved)
                                PersistentTaskExtractionStore.setOutputName(artifactRoot, taskId, index, displayName)
                            }
                            uri = SafOutputPublisher.publish(
                                context = app,
                                treeUri = tree,
                                sourceFile = item.file,
                                displayName = displayName,
                                isCancelled = isCancelled,
                                onProgress = { copied, total ->
                                    val overall = TaskByteMath.add(completedBytes, copied).coerceIn(0L, totalBytes)
                                    val p = (96L + TaskByteMath.scaled(overall, totalBytes, 3)).toInt().coerceIn(96, 99)
                                    progress(p, "正在保存提取文件：${item.displayName}（${copied / (1024 * 1024)} MB）")
                                },
                                pendingDocumentName = ".videostego-$taskId-$index.pending",
                                expectedSourceSha256 = StegoProEngine.parseSha256Hex(artifact.sha256)
                                    ?: throw IOException("提取结果 SHA-256 断点无效：${item.displayName}"),
                                onDocumentCreated = { created ->
                                    pendingSourceFiles[created.toString()] = item.file
                                    PersistentTaskExtractionStore.markPendingUri(artifactRoot, taskId, index, created.toString())
                                }
                            )
                            PersistentTaskExtractionStore.markPublished(artifactRoot, taskId, index, uri.toString(), displayName)
                            published += uri
                            publishedSourceFiles[uri] = item.file
                            publishedFingerprints[uri] = artifact.length to artifact.sha256
                            publishedReceiptClearers += { PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index) }
                            PersistentTaskExtractionStore.clearPendingUri(artifactRoot, taskId, index)
                            reserved += displayName.lowercase(java.util.Locale.ROOT)
                        }
                        if (!item.file.isFile || item.file.length() != extractedFingerprint.second || item.file.lastModified() != extractedFingerprint.third) {
                            val outputStillMatches = matchesPublishedFile(app, uri, artifact.length, artifact.sha256) { false }
                            if (!outputStillMatches || !deleteTaskOwnedPendingDocument(app, uri.toString(), item.file, requireCompleteDocument = true)) {
                                throw TaskOutputCleanupException("提取源文件变化后，输出已被修改或无法确认清理状态；为保护用户文件而保留：${item.displayName}")
                            }
                            PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index)
                            PersistentTaskExtractionStore.clearPendingUri(artifactRoot, taskId, index)
                            throw IOException("提取文件在保存期间发生变化，已删除对应输出：${item.displayName}")
                        }
                        if (uri !in published) {
                            published += uri
                            publishedSourceFiles[uri] = item.file
                            publishedFingerprints[uri] = artifact.length to artifact.sha256
                            publishedReceiptClearers += { PersistentTaskExtractionStore.clearPublished(artifactRoot, taskId, index) }
                        }
                        completedBytes = TaskByteMath.add(completedBytes, item.file.length().coerceAtLeast(0L)).coerceAtMost(totalBytes)
                        progress(99, "已保存提取文件（${index + 1}/${extractedFiles.size}）")
                    }
                    progress(100, "$format 提取完成，共 ${published.size} 个文件")
                    PersistentTaskExtractionStore.clear(artifactRoot, taskId)
                    ResultSummary(true, format, published.toList(), "$format 提取完成，共 ${published.size} 个文件")
                }
            }
        } catch (error: Throwable) {
            val cleanupFailures = mutableListOf<String>()
            published.forEachIndexed { index, uri ->
                val expected = publishedFingerprints[uri]
                // Re-read and hash the provider document before rollback. A URI recorded
                // by this task may have been edited/replaced by the user since publication.
                val unchanged = expected != null && runCatching {
                    matchesPublishedFile(app, uri, expected.first, expected.second) { false }
                }.getOrDefault(false)
                val sourceFile = publishedSourceFiles[uri]
                if (unchanged && sourceFile != null && deleteTaskOwnedPendingDocument(app, uri.toString(), sourceFile, requireCompleteDocument = true)) {
                    runCatching { publishedReceiptClearers.getOrNull(index)?.invoke() }
                        .onFailure { cleanupFailures += uri.toString() }
                } else {
                    // Keep the durable receipt whenever content identity cannot be proven.
                    cleanupFailures += uri.toString()
                }
            }
            // SafOutputPublisher performs best-effort cleanup internally. Retry every
            // exact URI recorded by its ownership callback before the task store is cleared.
            // If ownership verification itself was interrupted, do not delete those URIs:
            // they may now be user-modified documents. Preserve all receipts for a later retry.
            if (error !is TaskOutputCleanupException) {
                val artifactPending = runCatching { PersistentTaskArtifactStore.pendingUris(app.noBackupFilesDir, taskId) }
                    .getOrDefault(emptyList())
                var artifactPendingClean = true
                artifactPending.forEach { pendingText ->
                    val sourceFile = pendingSourceFiles[pendingText]
                    if (sourceFile == null || !deleteTaskOwnedPendingDocument(app, pendingText, sourceFile)) {
                        cleanupFailures += pendingText
                        artifactPendingClean = false
                    }
                }
                if (artifactPendingClean && artifactPending.isNotEmpty()) {
                    runCatching { PersistentTaskArtifactStore.clearPendingUris(app.noBackupFilesDir, taskId) }
                        .onFailure { cleanupFailures += "隐藏输出暂存记录" }
                }
                val extractionPending = runCatching {
                    PersistentTaskExtractionStore.pendingUrisForTask(app.noBackupFilesDir, taskId)
                }.getOrDefault(emptyMap())
                extractionPending.forEach { (index, uris) ->
                    var itemClean = true
                    uris.forEach { pendingText ->
                        val sourceFile = pendingSourceFiles[pendingText]
                        if (sourceFile == null || !deleteTaskOwnedPendingDocument(app, pendingText, sourceFile)) {
                            cleanupFailures += pendingText
                            itemClean = false
                        }
                    }
                    if (itemClean) {
                        runCatching { PersistentTaskExtractionStore.clearPendingUri(app.noBackupFilesDir, taskId, index) }
                            .onFailure { cleanupFailures += "提取输出暂存记录 $index" }
                    }
                }
            }
            if (cleanupFailures.isNotEmpty()) {
                throw TaskOutputCleanupException(
                    "任务中止后有 ${cleanupFailures.size} 个 SAF 输出无法确认清理；已保留任务恢复记录",
                    error
                )
            }
            // Retain authenticated SGCM0003 extraction checkpoints only for bounded
            // transient I/O retries. Cancellation and permanent/authentication errors
            // still remove private plaintext staging in finally.
            preserveWorkDirForRetry = workDir != null && (isPauseRequested() || TaskFailurePolicy.isRetryable(error))
            throw error
        } finally {
            request.password.fill('\u0000')
            if (!preserveWorkDirForRetry) {
                workDir?.let { if (it.isDirectory) it.deleteRecursively() else it.delete() }
            }
        }
    }

    /** Deletes only when the current SAF bytes still match a non-empty prefix of the task artifact. */
    private fun deleteTaskOwnedPendingDocument(
        context: Context,
        uriText: String,
        sourceFile: File,
        requireCompleteDocument: Boolean = false
    ): Boolean {
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return false
        return SafOutputPublisher.deleteIfOwned(context, uri, sourceFile, requireCompleteDocument)
    }

    private fun matchesPublishedFile(context: Context, uri: Uri, expectedLength: Long, expectedSha256: String,
                                     isCancelled: () -> Boolean): Boolean =
        FastIntegrityDigest.matchesUriDigest(context, uri, expectedLength, expectedSha256, isCancelled)

    private fun findPublishedFileByName(context: Context, treeUri: Uri, displayName: String, expectedLength: Long,
                                        expectedSha256: String, isCancelled: () -> Boolean): Uri? {
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
            val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE)
            context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idColumn < 0 || nameColumn < 0) return null
                while (cursor.moveToNext()) {
                    checkCancelled(isCancelled)
                    if (cursor.getString(nameColumn) != displayName) continue
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn) && cursor.getLong(sizeColumn) != expectedLength) continue
                    val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idColumn))
                    if (matchesPublishedFile(context, document, expectedLength, expectedSha256, isCancelled)) return document
                }
            }
            null
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
    }

    private fun extractSgcm3ZipBundle(
        carrier: File,
        workDir: File,
        taskId: String,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit,
        onByteProgress: (Int, String, Long, Long) -> Unit,
        onCheckpointCapability: (Boolean) -> Unit
    ): List<ExtractedFile>? {
        val payload = File(workDir, "zip_sgcm3_payload.bin")
        var found = false
        val expectedMarker = "SG3BND01".toByteArray(Charsets.US_ASCII)
        ZipFile(carrier).use { zip ->
            // Resolve VST vs generic ZIP using indexed entry lookup in this same open
            // archive. Most modern payloads are SGCM0004, so avoid a full entry walk
            // unless the legacy SGCM0003 magic actually matches.
            val markerEntry = zip.getEntry(StegoVstEngine.MARKER_ENTRY)
            val vstPayloadEntry = zip.getEntry(StegoVstEngine.PAYLOAD_ENTRY)
            val isVst = if (markerEntry != null && vstPayloadEntry != null &&
                !markerEntry.isDirectory && markerEntry.size == "VIDEOSTEGO-VST-1".length.toLong() &&
                !vstPayloadEntry.isDirectory && vstPayloadEntry.size > 0L) {
                zip.getInputStream(markerEntry).use { input ->
                    val bytes = ByteArray("VIDEOSTEGO-VST-1".length)
                    var offset = 0
                    while (offset < bytes.size) {
                        val n = input.read(bytes, offset, bytes.size - offset)
                        if (n < 0) break
                        if (n > 0) offset += n
                    }
                    offset == bytes.size && bytes.contentEquals("VIDEOSTEGO-VST-1".toByteArray(Charsets.US_ASCII))
                }
            } else false
            val entryName = if (isVst) StegoVstEngine.PAYLOAD_ENTRY else ZipCarrierEmbedEngine.PAYLOAD_ENTRY
            val candidate = zip.getEntry(entryName) ?: return null
            if (candidate.isDirectory || candidate.size <= 0L) return null
            if (candidate.size > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) {
                throw IOException("SGCM3 隐藏负载超过安全大小限制")
            }
            val hasLegacyMagic = zip.getInputStream(candidate).use { input ->
                val marker = ByteArray(expectedMarker.size)
                var offset = 0
                while (offset < marker.size) {
                    checkCancelled(isCancelled)
                    val count = input.read(marker, offset, marker.size - offset)
                    if (count < 0) break
                    if (count > 0) offset += count
                }
                offset == marker.size && marker.contentEquals(expectedMarker)
            }
            if (!hasLegacyMagic) return null

            // Legacy SGCM3 requires strict duplicate checks. Since the magic matched,
            // pay for one central-directory walk and copy the payload in that same open
            // ZipFile session.
            val entries = zip.entries()
            var count = 0
            var matches = 0
            var markerMatches = 0
            var target: ZipEntry? = null
            while (entries.hasMoreElements()) {
                checkCancelled(isCancelled)
                val entry = entries.nextElement()
                ArchiveSafetyPolicy.validateEntryCount(++count, "ZIP/VST 容器")
                if (entry.name == entryName) { matches++; target = entry }
                if (isVst && entry.name == StegoVstEngine.MARKER_ENTRY) markerMatches++
            }
            if (isVst && markerMatches != 1) throw IOException("VST 容器存在重复或无效格式标记")
            if (matches == 0) return null
            if (matches != 1) throw IOException("容器存在重复隐藏负载")
            val entry = target ?: throw IOException("隐藏负载条目不存在")
            if (entry.isDirectory || entry.size <= 0L) throw IOException("隐藏负载为空")
            if (entry.size > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) throw IOException("SGCM3 隐藏负载超过安全大小限制")
            zip.getInputStream(entry).use { input ->
                val marker = ByteArray(expectedMarker.size)
                var markerOffset = 0
                while (markerOffset < marker.size) {
                    checkCancelled(isCancelled)
                    val n = input.read(marker, markerOffset, marker.size - markerOffset)
                    if (n < 0) break
                    if (n > 0) markerOffset += n
                }
                if (markerOffset != marker.size || !marker.contentEquals(expectedMarker)) {
                    payload.delete()
                    return null
                }
                FileOutputStream(payload).use { output ->
                    val buffer = ByteArray(DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M))
                    var copied = markerOffset.toLong()
                    try {
                        output.write(marker)
                        while (true) {
                            checkCancelled(isCancelled)
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            output.write(buffer, 0, n)
                            copied = TaskByteMath.add(copied, n.toLong())
                            if (copied > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) throw IOException("SGCM3 负载超过安全大小限制")
                            progress((4L + TaskByteMath.scaled(copied, entry.size.coerceAtLeast(1L), 12)).toInt().coerceIn(4, 16), "正在读取 SGCM0003 隐藏负载")
                        }
                        output.fd.sync()
                    } finally {
                        buffer.fill(0)
                        marker.fill(0)
                    }
                    if (entry.size >= 0L && copied != entry.size) throw IOException("SGCM3 隐藏负载长度不完整")
                }
            }
            found = true
        }
        if (!found || !ResumableAeadBundle.isBundle(payload)) {
            payload.delete()
            return null
        }
        return decryptSgcm3Bundle(payload, workDir, "zip_vst_sgcm3_files", taskId, request, isCancelled, progress, onByteProgress, onCheckpointCapability)
    }

    private fun decryptSgcm3Bundle(
        payload: File,
        workDir: File,
        outputName: String,
        taskId: String,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit,
        onByteProgress: (Int, String, Long, Long) -> Unit,
        onCheckpointCapability: (Boolean) -> Unit
    ): List<ExtractedFile> {
        onCheckpointCapability(true)
        val output = File(workDir, outputName)
        ResumableAeadBundle.decrypt(
            bundle = payload,
            destinationDirectory = output,
            workDirectory = File(workDir, "${outputName}_work"),
            taskId = (taskId + "_extract").take(128),
            password = request.password.copyOf(),
            tag = request.tag,
            iterations = request.hashIterations,
            cancelled = isCancelled,
            onProgress = { p ->
                val percent = if (p.totalBytes <= 0L) 90 else (16L + TaskByteMath.scaled(p.completedBytes, p.totalBytes, 74)).toInt().coerceIn(16, 90)
                val detail = "SGCM0003 正在认证并提取 ${p.currentPath}"
                progress(percent, detail)
                onByteProgress(percent, detail, p.completedBytes, p.totalBytes)
            },
            preserveOnFailure = { TaskFailurePolicy.isRetryable(it) }
        )
        return output.walkTopDown().filter { it.isFile }.map { file ->
            ExtractedFile(file, file.name)
        }.toList()
    }

    private fun extractPdf(
        context: Context,
        carrier: File,
        workDir: File,
        taskId: String,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit,
        byteProgress: (Int, String, Long, Long) -> Unit,
        onCheckpointCapability: (Boolean) -> Unit
    ): List<ExtractedFile> {
        PDFBoxResourceLoader.init(context)
        val payload = File(workDir, "pdf_payload.bin")
        val found = PdfCarrierEngine.extractPayload(
            pdf = carrier,
            outputPayload = payload,
            attachmentName = PdfCarrierExtractWorker.ATTACHMENT_NAME,
            bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
            isCancelled = isCancelled,
            onProgress = { byteProgress(it.percent, it.message, it.completedBytes, it.totalBytes) }
        )
        if (found && ResumableAeadBundle.isBundle(payload)) {
            return decryptSgcm3Bundle(payload, workDir, "pdf_sgcm3_files", taskId, request, isCancelled, progress, byteProgress, onCheckpointCapability)
        }
        if (found) {
            return decryptAndUnpackCarrierPayload(payload, File(workDir, "pdf_files"), "PDF", request.password, request.tag, request.hashIterations, isCancelled, progress)
        }
        progress(8, "未发现原生 PDF 隐藏附件，正在检查兼容尾标记")
        return VstTailPayloadExtractor.withDecryptedStream(
            carrier, request.tag, request.password, request.hashIterations, isCancelled, progress
        ) { decrypted -> unpackEncryptedZipStream(decrypted, File(workDir, "pdf_files"), "PDF", isCancelled, progress) }
    }

    private fun extractMp4(
        context: Context,
        carrier: File,
        workDir: File,
        taskId: String,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit,
        byteProgress: (Int, String, Long, Long) -> Unit,
        onCheckpointCapability: (Boolean) -> Unit
    ): List<ExtractedFile> {
        val payload = File(workDir, "mp4_payload.bin")
        val found = Mp4CarrierEngine.extractPayload(
            carrier = carrier,
            outputPayload = payload,
            bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
            isCancelled = isCancelled,
            onProgress = { byteProgress(it.percent, it.detail, it.completedBytes, it.totalBytes) }
        )
        if (found && ResumableAeadBundle.isBundle(payload)) {
            return decryptSgcm3Bundle(payload, workDir, "mp4_sgcm3_files", taskId, request, isCancelled, progress, byteProgress, onCheckpointCapability)
        }
        if (found) {
            return decryptAndUnpackCarrierPayload(payload, File(workDir, "mp4_files"), "MP4", request.password, request.tag, request.hashIterations, isCancelled, progress)
        }
        progress(8, "未发现 MP4 隐藏 Box，正在检查兼容尾标记")
        return VstTailPayloadExtractor.withDecryptedStream(
            carrier, request.tag, request.password, request.hashIterations, isCancelled, progress
        ) { decrypted -> unpackEncryptedZipStream(decrypted, File(workDir, "mp4_files"), "MP4", isCancelled, progress) }
    }

    private fun extractVstTail(
        carrier: File,
        workDir: File,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ): List<ExtractedFile> {
        return VstTailPayloadExtractor.withDecryptedStream(
            carrier, request.tag, request.password, request.hashIterations, isCancelled, progress
        ) { decrypted -> unpackEncryptedZipStream(decrypted, File(workDir, "vst_tail_files"), "VST", isCancelled, progress) }
    }

    private fun decryptAndUnpackCarrierPayload(
        payload: File,
        outputDir: File,
        format: String,
        password: CharArray,
        tag: String,
        iterations: Int,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ): List<ExtractedFile> {
        if (payload.length() < 42L) throw IOException("载体隐藏负载长度异常")
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        if (tagBytes.size != 6) throw IOException("暗号格式无效")
        if (!outputDir.exists() && !outputDir.mkdirs()) throw IOException("无法创建 $format 提取目录")
        val bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M)
        val result = mutableListOf<ExtractedFile>()
        val reserved = mutableSetOf<String>()
        var totalBytes = 0L
        var entryCount = 0
        RandomAccessFile(payload, "r").use { raf ->
            val length = raf.length()
            val tail16 = ByteArray(16)
            raf.seek(length - 16L)
            raf.readFully(tail16)
            val chunkedFooter = tail16.copyOfRange(0, 6).contentEquals(tagBytes) &&
                tail16[6] == 0x43.toByte() && tail16[7] == 0x47.toByte()
            val footerSize: Int
            val encryptedLength: Long
            if (chunkedFooter) {
                footerSize = 16
                encryptedLength = ByteBuffer.wrap(tail16, 8, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                val tail14 = ByteArray(14)
                raf.seek(length - 14L)
                raf.readFully(tail14)
                if (!tail14.copyOfRange(0, 6).contentEquals(tagBytes)) throw IOException("载体暗号不匹配或附件已损坏")
                footerSize = 14
                encryptedLength = ByteBuffer.wrap(tail14, 6, 8).order(ByteOrder.BIG_ENDIAN).long
            }
            if (encryptedLength <= 0L || encryptedLength > length - footerSize - 28L) throw IOException("载体加密负载长度异常")
            if (length - footerSize - encryptedLength != 28L) throw IOException("载体加密负载头部位置异常")
            raf.seek(0L)
            val salt = ByteArray(16).also { raf.readFully(it) }
            val iv = ByteArray(12).also { raf.readFully(it) }
            val marker = ByteArray(8).also { raf.readFully(it) }
            val markerV4 = "SGCM0004".toByteArray(Charsets.US_ASCII)
            val markerV2 = "SGCM0002".toByteArray(Charsets.US_ASCII)
            val markerV1 = "SGCM0001".toByteArray(Charsets.US_ASCII)
            val isV4 = marker.contentEquals(markerV4)
            val hasChunkMarker = isV4 || marker.contentEquals(markerV2) || marker.contentEquals(markerV1)
            val useArgon2id = isV4 || marker.contentEquals(markerV2)
            if (chunkedFooter && !hasChunkMarker) throw IOException("分块加密标记损坏")
            val key = StegoCrypto.deriveKey(password, salt, iterations, useArgon2id)
            salt.fill(0)
            try {
                val offset = if (hasChunkMarker) 36L else 28L
                val encryptedBytes = if (hasChunkMarker) encryptedLength - 8L else encryptedLength
                if (encryptedBytes <= 0L) throw IOException("载体加密数据为空")
                raf.seek(offset)
                val bounded = BoundedRandomAccessInputStream(raf, encryptedBytes)
                if (isV4) {
                    val unpacked = Sgcm4Engine.decryptAndUnpack(
                        input = java.io.BufferedInputStream(bounded, bufferSize),
                        expectedBodyBytes = encryptedBytes,
                        outputDir = outputDir,
                        key = key,
                        baseIv = iv,
                        formatLabel = format,
                        isCancelled = isCancelled,
                        onProgress = { done, total, name ->
                            val p = (12L + TaskByteMath.scaled(done, total.coerceAtLeast(1L), 80)).toInt().coerceIn(12, 92)
                            progress(p, "SGCM0004 并行解密提取 $format 文件：$name（${done / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(total)} MB）")
                        }
                    )
                    return unpacked.map { (f, n) -> ExtractedFile(f, n) }
                }
                val decrypted: InputStream = if (hasChunkMarker) {
                    StegoCrypto.ChunkedGcmInputStream(bounded, key, iv)
                } else {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                    CipherInputStream(bounded, cipher)
                }
                ZipInputStream(java.io.BufferedInputStream(decrypted, bufferSize)).use { zis ->
                    val buffer = ByteArray(bufferSize)
                    try {
                        while (true) {
                            checkCancelled(isCancelled)
                            val entry = zis.nextEntry ?: break
                            ArchiveSafetyPolicy.validateEntryCount(++entryCount, "$format 隐藏数据")
                            if (entry.isDirectory) { zis.closeEntry(); continue }
                            if (entry.size > 0L) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "$format 隐藏文件")
                            val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entryCount" }, reserved)
                            val target = File(outputDir, "entry_${entryCount}_$safeName")
                            var fileBytes = 0L
                            java.io.BufferedOutputStream(FileOutputStream(target), bufferSize).use { output ->
                                while (true) {
                                    checkCancelled(isCancelled)
                                    val count = zis.read(buffer)
                                    if (count < 0) break
                                    if (count == 0) continue
                                    ArchiveSafetyPolicy.validateIncomingBytes(fileBytes, totalBytes, count)
                                    output.write(buffer, 0, count)
                                    fileBytes += count.toLong()
                                    totalBytes = TaskByteMath.add(totalBytes, count.toLong())
                                    val p = (12L + TaskByteMath.scaled(totalBytes, encryptedBytes.coerceAtLeast(1L), 80)).toInt().coerceIn(12, 92)
                                    progress(p, "正在一步解密并提取 $format 文件：$safeName（${totalBytes / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(encryptedBytes)} MB）")
                                }
                            }
                            zis.closeEntry()
                            if (entry.size >= 0L && fileBytes != entry.size) throw IOException("隐藏文件长度校验失败：${entry.name}")
                            result += ExtractedFile(target, safeName)
                        }
                    } finally { buffer.fill(0) }
                }
            } finally { iv.fill(0) }
        }
        if (result.isEmpty()) throw IOException("$format 隐藏数据中没有可提取文件")
        return result
    }

    private fun decryptCarrierPayload(
        payload: File,
        outputZip: File,
        password: CharArray,
        tag: String,
        iterations: Int,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ) {
        if (payload.length() < 42L) throw IOException("载体隐藏负载长度异常")
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        if (tagBytes.size != 6) throw IOException("暗号格式无效")
        RandomAccessFile(payload, "r").use { raf ->
            val length = raf.length()
            val tail16 = ByteArray(16)
            raf.seek(length - 16L)
            raf.readFully(tail16)
            val chunkedFooter = tail16.copyOfRange(0, 6).contentEquals(tagBytes) &&
                tail16[6] == 0x43.toByte() && tail16[7] == 0x47.toByte()
            val footerSize: Int
            val encryptedLength: Long
            if (chunkedFooter) {
                footerSize = 16
                encryptedLength = ByteBuffer.wrap(tail16, 8, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                val tail14 = ByteArray(14)
                raf.seek(length - 14L)
                raf.readFully(tail14)
                if (!tail14.copyOfRange(0, 6).contentEquals(tagBytes)) throw IOException("载体暗号不匹配或附件已损坏")
                footerSize = 14
                encryptedLength = ByteBuffer.wrap(tail14, 6, 8).order(ByteOrder.BIG_ENDIAN).long
            }
            if (encryptedLength <= 0L || encryptedLength > length - footerSize - 28L) throw IOException("载体加密负载长度异常")
            if (length - footerSize - encryptedLength != 28L) throw IOException("载体加密负载头部位置异常")
            raf.seek(0L)
            val salt = ByteArray(16).also { raf.readFully(it) }
            val iv = ByteArray(12).also { raf.readFully(it) }
            val marker = ByteArray(8).also { raf.readFully(it) }
            val markerV2 = "SGCM0002".toByteArray(Charsets.US_ASCII)
            val markerV1 = "SGCM0001".toByteArray(Charsets.US_ASCII)
            val hasChunkMarker = marker.contentEquals(markerV2) || marker.contentEquals(markerV1)
            val useArgon2id = marker.contentEquals(markerV2)
            if (chunkedFooter && !hasChunkMarker) throw IOException("分块加密标记损坏")
            val key = StegoCrypto.deriveKey(password, salt, iterations, useArgon2id)
            salt.fill(0)
            try {
                val offset = if (hasChunkMarker) 36L else 28L
                val encryptedBytes = if (hasChunkMarker) encryptedLength - 8L else encryptedLength
                if (encryptedBytes <= 0L) throw IOException("载体加密数据为空")
                raf.seek(offset)
                val bounded = BoundedRandomAccessInputStream(raf, encryptedBytes)
                FileOutputStream(outputZip).use { output ->
                    val decrypted: InputStream = if (hasChunkMarker) {
                        StegoCrypto.ChunkedGcmInputStream(bounded, key, iv)
                    } else {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                        CipherInputStream(bounded, cipher)
                    }
                    decrypted.use { input -> copyCancellable(input, output, encryptedBytes, isCancelled, progress) }
                }
            } finally { iv.fill(0) }
        }
    }

    private fun unpackEncryptedZipStream(
        decryptedInput: InputStream,
        outputDir: File,
        format: String,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ): List<ExtractedFile> {
        if (!outputDir.exists() && !outputDir.mkdirs()) throw IOException("无法创建 $format 提取目录")
        val result = mutableListOf<ExtractedFile>()
        val reserved = mutableSetOf<String>()
        var totalBytes = 0L
        var entryCount = 0
        val bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_4M)
        val buffer = ByteArray(bufferSize)
        val authenticatedInput = java.io.BufferedInputStream(decryptedInput, bufferSize)
        try {
            ZipInputStream(NonClosingInputStream(authenticatedInput)).use { zip ->
                while (true) {
                    checkCancelled(isCancelled)
                    val entry = zip.nextEntry ?: break
                    ArchiveSafetyPolicy.validateEntryCount(++entryCount, "$format 隐藏数据")
                    if (!entry.isDirectory) {
                        if (entry.size > 0L) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "$format 隐藏文件")
                        val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entryCount" }, reserved)
                        val target = File(outputDir, "entry_${entryCount}_$safeName")
                        var fileBytes = 0L
                        java.io.BufferedOutputStream(FileOutputStream(target), bufferSize).use { output ->
                            while (true) {
                                checkCancelled(isCancelled)
                                val count = zip.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                ArchiveSafetyPolicy.validateIncomingBytes(fileBytes, totalBytes, count)
                                output.write(buffer, 0, count)
                                fileBytes += count.toLong()
                                totalBytes = TaskByteMath.add(totalBytes, count.toLong())
                                val percent = (65L + (totalBytes / (1024L * 1024L)).coerceAtMost(27L)).toInt()
                                progress(percent.coerceIn(65, 92), "正在一步解密并提取 $format 文件：$safeName（${fileBytes / (1024 * 1024)} MB）")
                            }
                        }
                        if (entry.size >= 0L && fileBytes != entry.size) throw IOException("隐藏文件长度校验失败：${entry.name}")
                        result += ExtractedFile(target, safeName)
                    }
                    zip.closeEntry()
                }
            }
            // Drain past the ZIP central directory to force AES-GCM tag verification.
            while (true) {
                checkCancelled(isCancelled)
                val count = authenticatedInput.read(buffer)
                if (count < 0) break
                if (count == 0) continue
            }
            if (result.isEmpty()) throw IOException("$format 隐藏数据中没有可提取文件")
            return result
        } finally {
            buffer.fill(0)
        }
    }

    private class NonClosingInputStream(private val source: InputStream) : InputStream() {
        override fun read(): Int = source.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = source.read(bytes, offset, length)
        override fun close() = Unit
    }

    private fun unpackEncryptedZip(
        zipFile: File,
        outputDir: File,
        format: String,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ): List<ExtractedFile> {
        if (!outputDir.exists() && !outputDir.mkdirs()) throw IOException("无法创建 $format 提取目录")
        val result = mutableListOf<ExtractedFile>()
        val reserved = mutableSetOf<String>()
        var totalBytes = 0L
        ZipFile(zipFile).use { archive ->
            var entryCount = 0
            var expectedTotalBytes = 0L
            val scan = archive.entries()
            while (scan.hasMoreElements()) {
                checkCancelled(isCancelled)
                val entry = scan.nextElement()
                ArchiveSafetyPolicy.validateEntryCount(++entryCount, "$format 隐藏数据")
                if (!entry.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "$format 隐藏文件")
                    if (entry.size > 0L) expectedTotalBytes = Math.addExact(expectedTotalBytes, entry.size)
                }
            }
            expectedTotalBytes = expectedTotalBytes.coerceAtLeast(1L)
            val entries = archive.entries()
            entryCount = 0
            while (entries.hasMoreElements()) {
                checkCancelled(isCancelled)
                val entry = entries.nextElement()
                entryCount++
                if (entry.isDirectory) continue
                val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("[\\\\/:*?\\\"<>|]"), "_")
                val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$entryCount" }, reserved)
                val target = File(outputDir, "entry_${entryCount}_$safeName")
                var fileBytes = 0L
                archive.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M))
                        try {
                            while (true) {
                                checkCancelled(isCancelled)
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                ArchiveSafetyPolicy.validateIncomingBytes(fileBytes, totalBytes, count)
                                output.write(buffer, 0, count)
                                fileBytes += count.toLong()
                                totalBytes = TaskByteMath.add(totalBytes, count.toLong())
                                val p = (65L + TaskByteMath.scaled(totalBytes, expectedTotalBytes, 27)).toInt().coerceIn(65, 92)
                                progress(p, "正在解压 $format 隐藏文件：$safeName（${totalBytes / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(expectedTotalBytes)} MB）")
                            }
                        } finally { buffer.fill(0) }
                    }
                }
                if (entry.size >= 0L && fileBytes != entry.size) throw IOException("隐藏文件长度校验失败：${entry.name}")
                result += ExtractedFile(target, safeName)
            }
        }
        if (result.isEmpty()) throw IOException("$format 隐藏数据中没有可提取文件")
        return result
    }

    private fun loadExistingNames(context: Context, tree: Uri): MutableSet<String> {
        val names = mutableSetOf<String>()
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
        context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) while (cursor.moveToNext()) cursor.getString(column)?.let {
                names.add(it.lowercase(java.util.Locale.ROOT))
            }
        }
        return names
    }

    private fun copyCancellable(
        input: InputStream,
        output: FileOutputStream,
        total: Long,
        isCancelled: () -> Boolean,
        progress: (Int, String) -> Unit
    ) {
        val buffer = ByteArray(DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M))
        var copied = 0L
        try {
            while (true) {
                checkCancelled(isCancelled)
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                output.write(buffer, 0, count)
                copied = TaskByteMath.add(copied, count.toLong())
                val p = (8L + TaskByteMath.scaled(copied, total.coerceAtLeast(1L), 56)).toInt().coerceIn(8, 64)
                progress(p, "正在认证并解密隐藏数据：${copied / (1024 * 1024)} / ${TaskByteMath.mebibytesCeil(total)} MB")
            }
            output.fd.sync()
        } finally { buffer.fill(0) }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw java.util.concurrent.CancellationException("用户取消了文件任务")
        }
    }

    private class BoundedRandomAccessInputStream(
        private val file: RandomAccessFile,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val value = file.read()
            if (value >= 0) remaining-- else throw IOException("加密数据提前结束")
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0L) return -1
            val count = file.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw IOException("加密数据提前结束")
            remaining -= count.toLong()
            return count
        }
        override fun close() { /* RandomAccessFile is closed by the owner. */ }
    }
}
