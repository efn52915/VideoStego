package com.example.videostego.archive

import android.content.Context
import com.example.videostego.SeekableStorageFile
import com.example.videostego.StorageRef
import com.example.videostego.UnifiedStorage
import com.example.videostego.materializeSeekable
import java.io.File
import java.io.IOException

/**
 * URI-aware boundary for the existing File/RandomAccessFile based archive engines.
 * A SAF document is staged with bounded-memory streaming for the duration of the call;
 * the seekable temporary file is always released, including cancellation and exceptions.
 * This keeps archive implementations format-specific while centralizing storage access.
 */
object ArchiveStorageBridge {
    data class ExtractionResult(
        val format: ArchiveFormat,
        val entryCount: Int,
        val bytesWritten: Long,
        val failedEntries: List<String> = emptyList(),
        val engine: String = "unspecified"
    )

    /** Runs a File-based archive operation against either a path or a SAF document. */
    @JvmStatic
    @Throws(IOException::class)
    fun <T> withSeekableArchive(
        context: Context,
        source: StorageRef,
        stagingDirectory: File,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onStageProgress: (Long, Long?) -> Unit = { _, _ -> },
        action: (File, ArchiveFormat) -> T
    ): T {
        if (isCancelled()) throw InterruptedException("归档操作已取消")
        val storage = UnifiedStorage(context.applicationContext)
        val handle: SeekableStorageFile = storage.materializeSeekable(
            source, stagingDirectory, isCancelled, onStageProgress
        )
        handle.use {
            if (isCancelled()) throw InterruptedException("归档操作已取消")
            val format = ArchiveRegistry.detect(it.file)
                ?: throw IOException("文件格式无法识别或归档签名无效")
            return action(it.file, format)
        }
    }

    /** Lists ZIP entries through a SAF URI without converting content:// into a fake path. */
    @JvmStatic
    @Throws(IOException::class)
    fun listZipEntries(
        context: Context,
        source: StorageRef,
        stagingDirectory: File,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onStageProgress: (Long, Long?) -> Unit = { _, _ -> }
    ): List<ArchiveCatalog.EntryInfo> = withSeekableArchive(
        context, source, stagingDirectory, isCancelled, onStageProgress
    ) { file, format ->
        if (format != ArchiveFormat.ZIP) throw IOException("当前归档浏览入口仅支持 ZIP")
        Zip4jArchiveReader.list(file).map {
            ArchiveCatalog.EntryInfo(it.name, it.directory, it.size, it.encrypted)
        }
    }

    /**
     * Extracts supported formats into a private/local destination directory. The format
     * engines retain their own traversal, size, CRC/authentication and atomic-publish checks.
     * The caller can publish the completed directory's files to SAF after this returns.
     */
    @JvmStatic
    @Throws(IOException::class, InterruptedException::class)
    fun extractToDirectory(
        context: Context,
        source: StorageRef,
        stagingDirectory: File,
        destination: File,
        password: CharArray? = null,
        selectedNames: Set<String>? = null,
        bestEffortZipRecovery: Boolean = false,
        zipCharsetName: String = "AUTO",
        bufferSize: Int = 512 * 1024,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onStageProgress: (Long, Long?) -> Unit = { _, _ -> },
        onProgress: (Int, Long, String) -> Unit = { _, _, _ -> }
    ): ExtractionResult {
        return try {
            withSeekableArchive(
                context, source, stagingDirectory, isCancelled, onStageProgress
            ) { file, format ->
            if (isCancelled()) throw InterruptedException("归档提取已取消")
            // Avoid flooding the foreground-service journal/UI with one callback per I/O chunk.
            // Each engine still checks cancellation on every read; only display updates are throttled.
            var lastProgressAt = 0L
            var lastProgressBytes = 0L
            var latestProgressCount = 0
            var latestProgressBytes = 0L
            val emitProgress: (Int, Long, String) -> Unit = { countOrPercent, bytes, name ->
                // Keep the latest values even when their callback is coalesced; the final
                // notification below can then report the real last position.
                latestProgressCount = countOrPercent
                latestProgressBytes = bytes
                val now = System.nanoTime()
                val shouldEmit = lastProgressAt == 0L || bytes - lastProgressBytes >= 4L * 1024L * 1024L ||
                    now - lastProgressAt >= 180_000_000L
                if (shouldEmit) {
                    lastProgressAt = now
                    lastProgressBytes = bytes
                    onProgress(countOrPercent, bytes, name)
                }
            }
            val extractionResult = when (format) {
                ArchiveFormat.ZIP -> {
                    if (bestEffortZipRecovery && selectedNames == null) {
                        val result = Zip4jArchiveReader.extractBestEffort(file, destination, password, zipCharsetName, bufferSize) { percent, name, bytes ->
                            if (isCancelled()) throw InterruptedException("归档提取已取消")
                            emitProgress(percent, bytes, name)
                        }
                        ExtractionResult(format, result.entryCount, result.bytesRead, result.failedEntries)
                    } else {
                        val result = Zip4jArchiveReader.extract(file, destination, password, selectedNames, zipCharsetName, bufferSize) { percent, name, bytes ->
                            if (isCancelled()) throw InterruptedException("归档提取已取消")
                            emitProgress(percent, bytes, name)
                        }
                        ExtractionResult(format, result.entryCount, result.bytesRead)
                    }
                }
                ArchiveFormat.SEVEN_ZIP -> {
                    // Multi-volume .001 archives require sibling volume resolution and are not
                    // safely representable by a single SAF document grant.
                    if (file.name.endsWith(".7z.001", true)) throw IOException("SAF 单文件授权无法解析 7Z 分卷；请从包含全部分卷的目录执行")
                    val result = SevenZipArchiveExtractor.extract(
                        file, destination, password, selectedNames, bufferSize, isCancelled,
                        codecThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(),
                        context = context.applicationContext
                    ) { count, bytes, name ->
                        if (isCancelled()) throw InterruptedException("归档提取已取消")
                        emitProgress(count, bytes, name)
                    }
                    ExtractionResult(format, result.entryCount, result.bytesWritten, engine = result.engine)
                }
                ArchiveFormat.RAR -> {
                    val result = RarArchiveExtractor.extract(file, destination, password, selectedNames, bufferSize, isCancelled) { count, bytes, name ->
                        if (isCancelled()) throw InterruptedException("归档提取已取消")
                        emitProgress(count, bytes, name)
                    }
                    ExtractionResult(format, result.entryCount, result.bytesWritten)
                }
                ArchiveFormat.TAR, ArchiveFormat.TAR_GZIP, ArchiveFormat.TAR_BZIP2, ArchiveFormat.TAR_XZ -> {
                    if (password?.isNotEmpty() == true) throw IOException("TAR 格式不支持密码解密")
                    val result = TarArchiveExtractor.extract(file, destination, selectedNames, bufferSize, isCancelled) { count, bytes, name ->
                        if (isCancelled()) throw InterruptedException("归档提取已取消")
                        emitProgress(count, bytes, name)
                    }
                    ExtractionResult(format, result.entryCount, result.bytesWritten)
                }
            }
            // Always publish one terminal update even when the final chunk arrived less
            // than the UI throttle interval after the previous callback.
            runCatching {
                onProgress(if (format == ArchiveFormat.ZIP) 100 else latestProgressCount,
                    latestProgressBytes, destination.name)
            }
            extractionResult
        }
        } finally {
            // The bridge owns the password passed by its caller. Engines may also wipe
            // their input arrays after closing their readers; the extra wipe is intentional
            // and covers failures before an engine takes ownership.
            password?.fill('\u0000')
        }
    }
}
