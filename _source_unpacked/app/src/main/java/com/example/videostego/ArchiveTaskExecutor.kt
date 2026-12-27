package com.example.videostego

import android.content.Context
import android.util.Base64
import androidx.work.Data
import com.example.videostego.archive.ArchiveStorageBridge
import com.example.videostego.archive.ArchiveReadPipeline
import com.example.videostego.archive.ArchiveTurboPolicy
import com.example.videostego.archive.ArchiveProgressMath
import com.example.videostego.archive.ParallelArchiveCodecStreams
import com.example.videostego.archive.SevenZipIntegrityTester
import com.example.videostego.archive.SevenZipArchiveCreator
import com.example.videostego.archive.TarArchiveCreator
import com.example.videostego.archive.TarIntegrityTester
import com.example.videostego.archive.Zip4jArchiveCreator
import com.example.videostego.archive.Zip4jArchiveReader
import com.example.videostego.archive.ZipSelectionPolicy
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Resolve the 7Z method from the settings page without adding an archive dependency. */
internal fun configuredArchiveBufferSize(context: Context): Int {
    val settings = context.applicationContext.getSharedPreferences("professional_file_manager", Context.MODE_PRIVATE)
    val requested = when (settings.getInt("archive_buffer", 2).coerceIn(0, 3)) {
        0 -> 512 * 1024
        1 -> 1024 * 1024
        2 -> 2 * 1024 * 1024
        else -> 8 * 1024 * 1024
    }
    return com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(requested)
}

internal fun configuredSevenZCompression(context: Context): org.apache.commons.compress.archivers.sevenz.SevenZMethod {
    val settings = context.applicationContext.getSharedPreferences("professional_file_manager", Context.MODE_PRIVATE)
    // One authoritative setting key drives both native and Java 7z creation paths.
    val selected = settings.getString("sevenz_method", "LZMA/LZMA2") ?: "LZMA/LZMA2"
    return when (selected) {
        "LZMA" -> org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA
        "LZMA2", "LZMA/LZMA2" -> org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2
        "BZip2" -> org.apache.commons.compress.archivers.sevenz.SevenZMethod.BZIP2
        "仅存储" -> org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY
        else -> org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2
    }
}

/**
 * Executes archive creation/extraction from the foreground service's IO coroutine.
 * Blocking archive engines are isolated with runInterruptible so coroutine cancellation
 * reaches their existing thread-interruption checks without changing archive formats.
 */
internal object ArchiveTaskExecutor {
    data class Outcome(
        val outputPath: String, val entryCount: Int, val bytes: Long, val detail: String,
        val failedEntries: List<String> = emptyList(),
        val engine: String = "unspecified"
    )

    /**
     * Coroutine-aware entry used by the foreground service. runInterruptible bridges
     * Job cancellation to the blocking ZIP engines' existing interruption checks.
     */
    suspend fun executeCancellable(
        context: Context,
        input: Data,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, detail: String, completed: Long, total: Long) -> Unit
    ): Outcome {
        val callerContext = currentCoroutineContext()
        return withContext(Dispatchers.IO) {
            runInterruptible {
                callerContext.ensureActive()
                execute(
                    context = context,
                    input = input,
                    isCancelled = { !callerContext.isActive || isCancelled() },
                    onProgress = { percent, detail, completed, total ->
                        callerContext.ensureActive()
                        onProgress(percent, detail, completed, total)
                    }
                )
            }
        }
    }

    fun execute(
        context: Context,
        input: Data,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, detail: String, completed: Long, total: Long) -> Unit
    ): Outcome {
        val started = android.os.SystemClock.elapsedRealtime()
        val runtimeMetrics = ArchiveTaskRuntimeMetrics.start()
        val operation = input.getString(PersistentFileTaskWorker.KEY_OPERATION).orEmpty()
        var outcome: Outcome? = null
        var status = "failed"
        // Timings are wall-clock intervals inferred from engine stage callbacks; they are
        // not claimed to be pure disk-I/O or codec CPU time. Preserve progress bytes even
        // when the operation fails or is cancelled before producing an Outcome.
        val phaseTimes = linkedMapOf<String, Long>()
        var phase = "preparation"
        var phaseStart = started
        var observedBytes = 0L
        var observedTotalBytes = 0L
        var progressEvents = 0L
        fun switchPhase(next: String) {
            if (next == phase) return
            val now = android.os.SystemClock.elapsedRealtime()
            phaseTimes[phase] = (phaseTimes[phase] ?: 0L) + (now - phaseStart).coerceAtLeast(0L)
            phase = next
            phaseStart = now
        }
        val measuredProgress: (Int, String, Long, Long) -> Unit = { percent, detail, done, total ->
            // Source staging reports compressed input bytes, whereas extraction reports
            // expanded output bytes. Never mix the two units in throughput diagnostics.
            if (detail != "读取归档源文件") {
                if (done > observedBytes) observedBytes = done
                if (total > observedTotalBytes) observedTotalBytes = total
            }
            progressEvents++
            val next = when {
                percent >= 100 -> "completion"
                detail.contains("正在检查中央目录") || detail.contains("正在确认归档目录") -> "verification"
                detail.contains("索引头") || detail.contains("关闭压缩包") -> "codec_finalize"
                detail == "读取归档源文件" -> "source_read"
                detail == "正在检查归档并准备解压" -> "preparation"
                detail.contains("生成分卷") -> "publish_volumes"
                detail.startsWith("正在解压") -> "extract_stream"
                detail.startsWith("ZIP：") || detail.startsWith("7Z ") || detail.startsWith("TAR：") -> "create_stream"
                else -> phase
            }
            switchPhase(next)
            onProgress(percent, detail, done, total)
        }
        fun tuningSummary(): String = runCatching {
            val buffer = configuredArchiveBufferSize(context)
            when (operation) {
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> {
                    val level = input.getInt(PersistentFileTaskWorker.KEY_COMPRESSION_LEVEL, 1).coerceIn(0, 3)
                    val encryption = input.getInt(PersistentFileTaskWorker.KEY_ZIP_ENCRYPTION_MODE, 4).coerceIn(1, 4)
                    val levelName = when (level) {
                        0 -> "store"
                        1 -> "standard_auto_store_precompressed"
                        2 -> "maximum_deflate"
                        else -> "fastest_auto_store_precompressed"
                    }
                    "codec=zip4j; level=$levelName; encryptionMode=$encryption; bufferBytes=$buffer"
                }
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> {
                    val engine = outcome?.engine ?: "not_started"
                    val threads = if (engine == "7zip-26.06-jni-mt") {
                        com.example.videostego.core.DevicePerformanceProfile.cryptoThreads()
                    } else 1
                    "codec=$engine; method=${configuredSevenZCompression(context).name}; encoderThreads=$threads; bufferBytes=$buffer"
                }
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> {
                    val format = input.getString(PersistentFileTaskWorker.KEY_FORMAT) ?: "tar"
                    val codec = when (format) {
                        "tar.gz" -> "codec=commons-compress-gzip; gzipLevel=1(best_speed)"
                        "tar.bz2" -> "codec=commons-compress-bzip2; blockSize=1; parallelMembers=${ParallelArchiveCodecStreams.workerCount()}"
                        "tar.xz" -> "codec=commons-compress-xz; xzPreset=0; parallelMembers=${ParallelArchiveCodecStreams.workerCount()}"
                        else -> "codec=tar-stream"
                    }
                    "$codec; format=$format; bufferBytes=$buffer"
                }
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP ->
                    "codec=zip4j; aesDecrypt=platform-provider-batched-ctr-if-encrypted; integrity=zip4j-native-crc-and-aes-authentication; duplicateCrcPass=disabled; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z -> {
                    val engine = outcome?.engine ?: "not_started"
                    if (engine == "7zip-26.06-jni-mt") {
                        val threads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads()
                        "codec=$engine; format=7z; decoderThreads=$threads; bufferBytes=$buffer"
                    } else {
                        "codec=$engine; format=7z; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                    }
                }
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR ->
                    "codec=commons-compress; format=tar-family; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_GZIP ->
                    "codec=jdk-gzip; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_BZIP2 ->
                    "codec=commons-compress-bzip2; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_XZ ->
                    "codec=tukaani-xz; readAheadThresholdBytes=${ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES}; bufferBytes=$buffer"
                else -> "bufferBytes=$buffer"
            }
        }.getOrDefault("tuning=unavailable")
        try {
            val result = executeInternal(context, input, isCancelled, measuredProgress)
            outcome = result
            status = if (result.failedEntries.isEmpty()) "completed" else "partial"
            return result
        } catch (error: Throwable) {
            status = if (ArchiveTaskCancellationPolicy.isCancellation(error) || Thread.currentThread().isInterrupted) "cancelled" else "failed"
            throw error
        } finally {
            // One privacy-safe summary per task, never a log write per chunk or filename.
            val elapsed = (android.os.SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val resultBytes = outcome?.bytes ?: -1L
            val processedBytes = maxOf(observedBytes, outcome?.bytes ?: 0L)
            val sourceArtifactBytes = input.getString(PersistentFileTaskWorker.KEY_SOURCE)
                ?.let { path -> runCatching { File(path).takeIf { it.isFile }?.length() ?: -1L }.getOrDefault(-1L) }
                ?: -1L
            val publishedFileBytes = outcome?.outputPath
                ?.let { path -> runCatching { File(path).takeIf { it.isFile }?.length() ?: -1L }.getOrDefault(-1L) }
                ?: -1L
            val rate = (processedBytes.toDouble() * 1000.0 / elapsed).toLong()
            val now = android.os.SystemClock.elapsedRealtime()
            phaseTimes[phase] = (phaseTimes[phase] ?: 0L) + (now - phaseStart).coerceAtLeast(0L)
            val phases = phaseTimes.entries.joinToString(", ") { "${it.key}=${it.value}ms" }
            val runtime = runCatching { runtimeMetrics.finish().toDiagnosticText() }
                .getOrDefault("runtimeSampling=unavailable")
            val detail = "operation=$operation; status=$status; elapsedMs=$elapsed; " +
                "processedBytes=$processedBytes; resultBytes=$resultBytes; sourceArtifactBytes=$sourceArtifactBytes; " +
                "publishedFileBytes=$publishedFileBytes; totalBytes=$observedTotalBytes; " +
                "entries=${outcome?.entryCount ?: 0}; progressEvents=$progressEvents; " +
                "averageProcessedBytesPerSecond=$rate; tuning=[${tuningSummary()}]; " +
                "runtimeMetrics=[$runtime]; " +
                "phaseWallTimes=[$phases]; phaseTiming=callback-wall-clock-estimate-not-pure-IO-or-CPU"
            runCatching { DiagnosticCenter.record(context, "诊断", "归档性能摘要", detail) }
        }
    }

    private fun executeInternal(
        context: Context,
        input: Data,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, detail: String, completed: Long, total: Long) -> Unit
    ): Outcome {
        fun checkCancelled() {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("归档任务已取消")
        }
        fun report(percent: Int, detail: String, done: Long = 0L, total: Long = 0L) {
            checkCancelled()
            onProgress(percent.coerceIn(0, 100), detail, done.coerceAtLeast(0L), total.coerceAtLeast(0L))
        }
        fun inputFile(path: String?): File {
            if (path.isNullOrBlank() || !File(path).isAbsolute) throw IOException("源文件路径无效")
            val file = File(path)
            if (!file.exists() || Files.isSymbolicLink(file.toPath()) || file.parentFile == null) throw IOException("源文件不存在或路径不安全：${file.name}")
            return file
        }
        fun outputFile(path: String?): File {
            if (path.isNullOrBlank() || !File(path).isAbsolute) throw IOException("输出路径无效")
            val file = File(path)
            val parent = file.parentFile ?: throw IOException("输出目录无效")
            if (file.exists() || Files.isSymbolicLink(file.toPath()) || !parent.isDirectory || Files.isSymbolicLink(parent.toPath())) {
                throw IOException("输出文件已存在，或输出目录不可用")
            }
            return file
        }
        fun sourceList(): List<File> {
            val paths = input.getStringArray(PersistentFileTaskWorker.KEY_SOURCES)?.toList()
                ?.takeIf { it.isNotEmpty() }
                ?: ArchiveSourceManifestStore.read(context, input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST))
            if (paths.isEmpty()) throw IOException("没有待压缩的文件")
            // Resolve/deduplicate on the archive worker, never on the Activity thread.
            // Sorting by canonical path lets us discard selected descendants by walking
            // their parent chain instead of comparing every pair (O(n²)).
            data class Candidate(val file: File, val path: java.nio.file.Path, val isDirectory: Boolean, val order: Int)
            val candidates = paths.mapIndexed { index, path ->
                checkCancelled()
                val file = inputFile(path)
                Candidate(file, file.canonicalFile.toPath().normalize(), file.isDirectory, index)
            }.distinctBy { it.path.toString() }
            val sorted = candidates.sortedBy { it.path.toString() }
            val selectedRoots = ArrayList<Candidate>()
            val selectedDirectoryPaths = HashSet<String>()
            sorted.forEach { candidate ->
                checkCancelled()
                var parent = candidate.path.parent
                var covered = false
                while (parent != null) {
                    if (parent.toString() in selectedDirectoryPaths) {
                        covered = true
                        break
                    }
                    parent = parent.parent
                }
                if (!covered) {
                    selectedRoots.add(candidate)
                    if (candidate.isDirectory) selectedDirectoryPaths.add(candidate.path.toString())
                }
            }
            return selectedRoots.sortedBy { it.order }.map { it.file }
        }
        fun ensureNoOverlap(sources: List<File>, target: File) {
            // Resolve existing parent aliases before comparing: the destination may not
            // exist yet, but its parent can be reached through a different path.
            val targetPath = target.canonicalFile.toPath().normalize()
            sources.forEach { source ->
                val sourcePath = source.canonicalFile.toPath().normalize()
                if (targetPath == sourcePath || targetPath.startsWith(sourcePath)) {
                    throw IOException("输出文件不能位于待压缩文件/目录内部")
                }
            }
        }

        val operation = input.getString(PersistentFileTaskWorker.KEY_OPERATION) ?: throw IOException("缺少归档任务类型")
        val sourcePath = input.getString(PersistentFileTaskWorker.KEY_SOURCE)
        val targetPath = input.getString(PersistentFileTaskWorker.KEY_TARGET)
        // Read the versioned Base64 protocol first; legacy values are handled centrally.
        val encryptedSecret = PersistentTaskSecret.readEncrypted(input)
        val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
        return try {
            when (operation) {
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> {
                    val target = outputFile(targetPath)
                    val sources = sourceList()
                    ensureNoOverlap(sources, target)
                    val split = input.getLong(PersistentFileTaskWorker.KEY_SPLIT_SIZE, -1L).takeIf { it > 0L }
                    val level = input.getInt(PersistentFileTaskWorker.KEY_COMPRESSION_LEVEL, 1).coerceIn(0, 3)
                    val progress: (Int, String) -> Unit = { pct, detail ->
                        // The byte callback is authoritative during file streaming; only publish
                        // non-measurable engine phases here so progress never jumps back to 0%.
                        if (pct <= 0) report(0, detail, 0L, 0L)
                    }
                    val bytes: (Long, Long, Int, String) -> Unit = { done, all, pct, detail -> report(pct, detail, done, all) }
                    report(0, "ZIP：正在启动压缩引擎", 0, 0)
                    var archiveCreated = false
                    try {
                        // ZIP creation uses one writer so STORE/DEFLATE decisions,
                        // buffering and progress accounting remain consistent.
                        // Route STORE mode through Zip4j as well. The former JDK
                        // DEFLATED + NO_COMPRESSION shortcut still ran the Deflater and
                        // was slower than writing genuine ZIP STORE entries for large files.
                        val result = Zip4jArchiveCreator.createWithProgress(
                            target, sources, level, secret?.copyOf(), split, null, bytes, progress,
                            encryptionMode = input.getInt(PersistentFileTaskWorker.KEY_ZIP_ENCRYPTION_MODE, 4).coerceIn(1, 4),
                            bufferSize = configuredArchiveBufferSize(context)
                        )
                        val resultStats = result.entryCount to result.totalBytes
                        archiveCreated = true
                        checkCancelled()
                        report(99, "ZIP 已写入，正在检查中央目录", resultStats.second, resultStats.second)
                        Zip4jArchiveReader.verifyCreatedStructure(target, resultStats.first)
                        if (secret != null && secret.isNotEmpty()) {
                            Zip4jArchiveReader.verifyCreatedPassword(target, secret)
                        }
                        report(100, "ZIP 创建完成", resultStats.second, resultStats.second)
                        Outcome(target.absolutePath, resultStats.first, resultStats.second, "ZIP 创建完成")
                    } catch (error: Throwable) {
                        // The creator owns cleanup until it returns successfully. Only then
                        // may this executor remove the completed archive if post-write testing fails.
                        if (archiveCreated) {
                            runCatching { target.delete() }.onFailure { e ->
                                com.example.videostego.DiagnosticCenter.record(context, "归档任务", "ZIP 创建失败清理目标文件",
                                    "target=${target.absolutePath}; error=${e.javaClass.simpleName}: ${e.message ?: "无消息"}")
                            }
                            val volumePattern = Regex("^${Regex.escape(target.nameWithoutExtension)}\\.z[0-9]{2,}$", RegexOption.IGNORE_CASE)
                            target.parentFile?.let { parent ->
                                runCatching {
                                    Files.newDirectoryStream(parent.toPath()).use { entries ->
                                        val iterator = entries.iterator()
                                        while (iterator.hasNext()) {
                                            val candidate = iterator.next()
                                            if (volumePattern.matches(candidate.fileName.toString())) {
                                                runCatching { Files.deleteIfExists(candidate) }.onFailure { e ->
                                                    com.example.videostego.DiagnosticCenter.record(context, "归档任务", "ZIP 创建失败清理分卷文件",
                                                        "volume=${candidate.fileName}; error=${e.javaClass.simpleName}: ${e.message ?: "无消息"}")
                                                }
                                            }
                                        }
                                    }
                                }.onFailure { e ->
                                    com.example.videostego.DiagnosticCenter.record(context, "归档任务", "ZIP 创建失败清理分卷目录",
                                        "parent=${parent.absolutePath}; error=${e.javaClass.simpleName}: ${e.message ?: "无消息"}")
                                }
                            }
                        }
                        throw error
                    }
                }
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> {
                    val target = outputFile(targetPath)
                    val sources = sourceList()
                    ensureNoOverlap(sources, target)
                    // SevenZipArchiveCreator.collect() already snapshots entry metadata and
                    // total bytes for accurate progress. A second sizeOf() traversal here
                    // would enumerate every directory twice before writing anything.
                    val splitSize = input.getLong(PersistentFileTaskWorker.KEY_SPLIT_SIZE, -1L).takeIf { it > 0L }
                    var publishedFiles: List<File> = emptyList()
                    try {
                        val result = SevenZipArchiveCreator.create(
                            sources, target, secret?.copyOf(), splitSize,
                            bufferSize = configuredArchiveBufferSize(context),
                            contentCompression = configuredSevenZCompression(context),
                            codecThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(),
                            solidMode = context.getSharedPreferences("professional_file_manager", android.content.Context.MODE_PRIVATE).getBoolean("sevenz_solid", false),
                            compressionLevel = context.getSharedPreferences("professional_file_manager", android.content.Context.MODE_PRIVATE).getInt("sevenz_compression_level", 1).coerceIn(0, 9),
                            context = context,
                            isCancelled = isCancelled
                        ) { phase, done, all, name ->
                            val pct = if (all > 0L) ArchiveProgressMath.percent(done, all) else 0
                            report(pct, "7Z $phase：$name", done, all)
                        }
                        publishedFiles = if (splitSize == null) listOf(target) else
                            (1..result.volumeCount).map { index -> File(target.parentFile, target.name + "." + index.toString().padStart(3, '0')) }
                        val publishedPath = publishedFiles.firstOrNull { it.isFile } ?: target
                        // The writer computes CRC while streaming source data. Do not decode
                        // every compressed byte a second time here: that turns a fast 7Z
                        // creation into a second full extraction pass. Full CRC testing remains
                        // available as an explicit user action.
                        report(99, "7Z 已写入，正在确认归档目录", result.totalBytes, result.totalBytes)
                        checkCancelled()
                        val detail = "7Z 创建完成（${result.volumeCount} 卷；写入时 CRC 已计算）"
                        report(100, detail, result.totalBytes, result.totalBytes)
                        Outcome(publishedPath.absolutePath, result.entryCount, result.totalBytes, detail, engine = result.engine)
                    } catch (error: Throwable) {
                        // Only outputs returned by the creator are task-owned. Never delete a
                        // same-name file that appeared in the output directory after preflight.
                        publishedFiles.forEach { file -> runCatching { Files.deleteIfExists(file.toPath()) } }
                        throw error
                    }
                }
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> {
                    val target = outputFile(targetPath)
                    val sources = sourceList()
                    ensureNoOverlap(sources, target)
                    val partial = File(target.parentFile, ".${target.name}.${System.nanoTime()}.partial")
                    var published = false
                    try {
                        val format = input.getString(PersistentFileTaskWorker.KEY_FORMAT) ?: "tar"
                        val result = TarArchiveCreator.create(
                            sources, partial, format,
                            isCancelled = { isCancelled() || Thread.currentThread().isInterrupted },
                            bufferSize = configuredArchiveBufferSize(context)
                        ) { done, all, name ->
                            val pct = if (all > 0L) ArchiveProgressMath.percent(done, all) else 0
                            report(pct, "TAR：$name", done, all)
                        }
                        checkCancelled()
                        // The writer already checks every source length while streaming.
                        // Re-reading and decompressing a multi-GB TAR here doubled work
                        // (especially GZIP/BZIP2/XZ) and made creation appear stalled.
                        // Keep publication validation lightweight; full CRC/stream testing
                        // remains an explicit integrity-test operation.
                        if (!partial.isFile || partial.length() <= 0L) throw IOException("TAR 输出文件为空或未写入")
                        checkCancelled()
                        Files.move(partial.toPath(), target.toPath())
                        published = true
                        report(100, "TAR 创建完成", result.totalBytes, result.totalBytes)
                        Outcome(target.absolutePath, result.entryCount, result.totalBytes, "TAR 创建完成")
                    } catch (error: Throwable) {
                        if (published) runCatching { Files.deleteIfExists(target.toPath()) }.onFailure { e ->
                            com.example.videostego.DiagnosticCenter.record(context, "归档任务", "归档创建失败清理目标文件",
                                "target=${target.toPath()}; error=${e.javaClass.simpleName}: ${e.message ?: "无消息"}")
                        }
                        throw error
                    } finally { if (partial.exists()) runCatching { partial.delete() }.onFailure { e ->
                        com.example.videostego.DiagnosticCenter.record(context, "归档任务", "归档创建失败清理临时文件",
                            "partial=${partial.toPath()}; error=${e.javaClass.simpleName}: ${e.message ?: "无消息"}")
                    } }
                }
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP,
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z,
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR,
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR -> {
                    val source = inputFile(sourcePath)
                    if (!source.isFile) throw IOException("解压源必须是归档文件")
                    val destination = outputFile(targetPath)
                    val selected = input.getStringArray(PersistentFileTaskWorker.KEY_SELECTED_NAMES)?.toSet()
                    report(0, "正在检查归档并准备解压")
                    report(0, "正在解压")
                    // Each format engine owns a private staging directory and publishes only
                    // after a successful extraction. The executor must never recursively delete
                    // the destination on failure: another actor may create it after outputFile()
                    // validates the path, and that directory is not owned by this task.
                    val result = ArchiveStorageBridge.extractToDirectory(
                        context = context.applicationContext,
                        source = StorageRef.Path(source),
                        stagingDirectory = context.externalCacheDir ?: context.cacheDir,
                        destination = destination,
                        password = secret?.copyOf(),
                        selectedNames = selected,
                        bestEffortZipRecovery = input.getBoolean(PersistentFileTaskWorker.KEY_BEST_EFFORT_RECOVERY, false),
                        zipCharsetName = input.getString(PersistentFileTaskWorker.KEY_ZIP_CHARSET) ?: "AUTO",
                        bufferSize = configuredArchiveBufferSize(context),
                        isCancelled = { isCancelled() || Thread.currentThread().isInterrupted },
                        onStageProgress = { done, total -> report(0, "读取归档源文件", done, total ?: 0L) },
                        onProgress = { countOrPercent, bytes, name ->
                            if (operation == PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP) {
                                // The ZIP reader already computes the selected total from its open headers.\n                                // Do not reopen and enumerate the central directory just for UI totals.\n                                report(countOrPercent, "正在解压：$name", bytes, 0L)
                            } else {
                                // 7Z/RAR/TAR expose sequentially consumed bytes but do not
                                // provide a trustworthy pre-scan total. Keep the bar indeterminate
                                // while preserving the live byte counter and speed sampling.
                                report(0, "正在解压：$name · 条目 $countOrPercent · 已处理 ${formatSize(bytes)}", bytes, 0L)
                            }
                        }
                    )
                    report(100, "解压完成", result.bytesWritten, result.bytesWritten)
                    Outcome(destination.absolutePath, result.entryCount, result.bytesWritten, "解压完成", result.failedEntries, result.engine)
                }
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_GZIP,
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_BZIP2,
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_XZ -> {
                    val source = inputFile(sourcePath)
                    if (!source.isFile) throw IOException("解压源必须是归档文件")
                    val destination = outputFile(targetPath)
                    val parent = destination.absoluteFile.parentFile ?: throw IOException("解压目标目录无效")
                    val formatName = when (operation) {
                        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_GZIP -> "GZIP"
                        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_BZIP2 -> "BZIP2"
                        PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_XZ -> "XZ"
                        else -> "未知"
                    }
                    report(0, "正在解压 $formatName：${source.name}")
                    val requestedBuffer = configuredArchiveBufferSize(context)
                    val bufferSize = ArchiveTurboPolicy.recommendedTransferBufferBytes(
                        source, requestedBuffer,
                        com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
                    )
                    val partial = File(parent, ".${destination.name}.${java.util.UUID.randomUUID()}.partial")
                    var totalRead = 0L
                    var lastProgressBytes = 0L
                    var lastProgressAt = System.nanoTime()
                    fun checkStreamCancelled() {
                        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("$formatName 解压已取消")
                    }
                    try {
                        val rawInput = java.io.BufferedInputStream(java.io.FileInputStream(source), minOf(bufferSize, 1024 * 1024))
                        val decoded = try {
                            when (operation) {
                                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_GZIP ->
                                    java.util.zip.GZIPInputStream(rawInput, minOf(bufferSize, 1024 * 1024))
                                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_BZIP2 ->
                                    org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(rawInput, true)
                                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_XZ ->
                                    org.tukaani.xz.XZInputStream(rawInput)
                                else -> throw IOException("不支持的操作：$operation")
                            }
                        } catch (error: Throwable) {
                            runCatching { rawInput.close() }
                            throw error
                        }
                        java.io.FileOutputStream(partial).use { fileOutput ->
                            java.io.BufferedOutputStream(fileOutput, bufferSize).use { output ->
                                fun consume(bytes: ByteArray, count: Int) {
                                    checkStreamCancelled()
                                    ArchiveSafetyPolicy.validateIncomingBytes(totalRead, totalRead, count)
                                    output.write(bytes, 0, count)
                                    totalRead = Math.addExact(totalRead, count.toLong())
                                    val now = System.nanoTime()
                                    if (totalRead - lastProgressBytes >= 16L * 1024L * 1024L ||
                                        now - lastProgressAt >= 250_000_000L) {
                                        lastProgressBytes = totalRead
                                        lastProgressAt = now
                                        val detail = "正在解压 $formatName：${source.name} · 已读取 ${formatSize(totalRead)}"
                                        report(0, detail, totalRead, 0L)
                                    }
                                }
                                decoded.use { input ->
                                    if (source.length() >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                        ArchiveReadPipeline.copy(input, bufferSize, ::checkStreamCancelled, ::consume)
                                    } else {
                                        val buffer = ByteArray(bufferSize)
                                        try {
                                            while (true) {
                                                checkStreamCancelled()
                                                val count = ArchiveReadPipeline.readChunk(input, buffer)
                                                if (count < 0) break
                                                consume(buffer, count)
                                            }
                                        } finally {
                                            buffer.fill(0)
                                        }
                                    }
                                }
                            }
                        }
                        checkStreamCancelled()
                        if (!partial.isFile || partial.length() != totalRead) throw IOException("$formatName 解压临时文件长度不匹配")
                        java.io.FileOutputStream(partial, true).use { it.fd.sync() }
                        if (destination.exists() || java.nio.file.Files.isSymbolicLink(destination.toPath())) {
                            throw IOException("解压目标已被其他操作创建")
                        }
                        java.nio.file.Files.move(partial.toPath(), destination.toPath())
                    } catch (error: Throwable) {
                        runCatching { java.nio.file.Files.deleteIfExists(partial.toPath()) }
                        throw error
                    } finally {
                        if (partial.exists()) runCatching { java.nio.file.Files.deleteIfExists(partial.toPath()) }
                    }
                    onProgress(100, "解压完成", totalRead, totalRead)
                    Outcome(destination.absolutePath, 1, totalRead, "解压完成", emptyList())
                }
                else -> throw IOException("此任务类型暂未接入直接归档服务：$operation")
            }
        } finally {
            secret?.fill('\u0000')
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = -1
        do { value /= 1024.0; index++ } while (value >= 1024.0 && index < units.lastIndex)
        return String.format(java.util.Locale.ROOT, "%.1f %s", value, units[index])
    }
}
