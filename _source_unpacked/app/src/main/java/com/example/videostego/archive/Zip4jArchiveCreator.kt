package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import net.lingala.zip4j.io.outputstream.SplitOutputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.Zip4jConfig
import net.lingala.zip4j.model.ZipModel
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

/**
 * ZIP writer with a single filesystem snapshot, bounded reusable I/O buffers and
 * streaming entry writes. Already-compressed media is stored verbatim in standard/fastest
 * modes; the explicit maximum-compression mode remains DEFLATE for every file.
 */
internal object Zip4jArchiveCreator {
    data class Result(
        val entryCount: Int,
        val totalBytes: Long,
        val encrypted: Boolean,
        val volumeCount: Int
    )

    private data class SourceEntry(
        val file: File,
        val entryName: String,
        val isDirectory: Boolean,
        val expectedSize: Long,
        val modifiedMillis: Long,
        val canonicalPath: String
    )

    @Throws(IOException::class, InterruptedException::class)
    fun create(
        output: File,
        sources: List<File>,
        compressionLevel: Int,
        password: CharArray?,
        splitSizeBytes: Long? = null,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): Result = createWithProgress(output, sources, compressionLevel, password, splitSizeBytes, null, null, onProgress, 4)

    @Throws(IOException::class, InterruptedException::class)
    fun createWithProgress(
        output: File,
        sources: List<File>,
        compressionLevel: Int,
        password: CharArray?,
        splitSizeBytes: Long?,
        @Suppress("UNUSED_PARAMETER") estimatedTotalBytes: Long?,
        onByteProgress: ((Long, Long, Int, String) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        encryptionMode: Int = 4,
        bufferSize: Int = IO_BUFFER_SIZE
    ): Result = try {
        createInternal(output, sources, compressionLevel, password, splitSizeBytes, onByteProgress, onProgress, encryptionMode, bufferSize)
    } finally {
        password?.fill('\u0000')
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun createInternal(
        output: File,
        sources: List<File>,
        compressionLevel: Int,
        password: CharArray?,
        splitSizeBytes: Long?,
        onByteProgress: ((Long, Long, Int, String) -> Unit)?,
        onProgress: (Int, String) -> Unit,
        encryptionMode: Int,
        requestedBufferSize: Int
    ): Result {
        if (sources.isEmpty()) throw IOException("没有选择待压缩项目")
        if (output.exists()) throw IOException("输出文件已存在：${output.name}")
        if (splitSizeBytes != null && splitSizeBytes < MIN_SPLIT_BYTES) {
            throw IOException("ZIP 标准分卷大小不能小于 128 KiB")
        }

        val parent = output.absoluteFile.parentFile
            ?: throw IOException("输出目录无效")
        if (!parent.isDirectory) throw IOException("输出目录不是文件夹：${parent.path}")

        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        if (partial.exists() && !partial.delete()) {
            throw IOException("无法清理旧的临时文件：${partial.name}")
        }

        val outputAbsolute = output.absoluteFile
        var entryCount = 0
        var writtenBytes = 0L
        val publishedFiles = ArrayList<File>()
        var lastReportAt = 0L
        val guard = ZipSelectionPolicy.EntryPathGuard()
        // Snapshot the filesystem once. The old path first measured every directory in
        // ArchiveTaskExecutor and then walked the same tree again while writing ZIP entries.
        // A single bounded scan gives accurate totals and avoids duplicate metadata I/O.
        onProgress(0, "正在扫描压缩条目：${output.name}")
        val sourceEntries = ArrayList<SourceEntry>()
        val rootNames = HashSet<String>()
        var estimatedTotal = 0L
        var scannedNodes = 0
        fun collect(file: File, entryName: String, depth: Int) {
            checkCancelled()
            if (depth > 128) throw IOException("目录层级过深：${file.name}")
            if (++scannedNodes > 100_000) throw IOException("待压缩项目数量超过安全上限")
            if (Files.isSymbolicLink(file.toPath())) throw IOException("不允许压缩符号链接：${file.name}")
            val canonical = file.canonicalFile
            if (canonical == output.canonicalFile || canonical == partial.canonicalFile) {
                throw IOException("不能将 ZIP 输出文件自身加入压缩")
            }
            when {
                file.isDirectory -> {
                    if (output.canonicalFile.toPath().startsWith(canonical.toPath()) ||
                        partial.canonicalFile.toPath().startsWith(canonical.toPath())) {
                        throw IOException("ZIP 输出文件不能位于待压缩目录内部")
                    }
                    sourceEntries += SourceEntry(file, entryName, true, 0L, file.lastModified(), canonical.path)
                    ArchiveSafetyPolicy.validateEntryCount(sourceEntries.size, "待创建 ZIP")
                    Files.newDirectoryStream(file.toPath()).use { children ->
                        for (childPath in children) {
                            checkCancelled()
                            val child = childPath.toFile()
                            collect(child, "$entryName/${child.name}", depth + 1)
                        }
                    }
                }
                file.isFile -> {
                    val length = file.length()
                    ArchiveSafetyPolicy.validateDeclaredSize(length, "待压缩文件 ${file.name}")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(estimatedTotal, length, "待创建 ZIP")
                    estimatedTotal += length
                    sourceEntries += SourceEntry(file, entryName, false, length, file.lastModified(), canonical.path)
                    ArchiveSafetyPolicy.validateEntryCount(sourceEntries.size, "待创建 ZIP")
                }
                else -> throw IOException("不支持的文件类型：${file.name}")
            }
        }
        sources.forEach { source ->
            checkCancelled()
            val rootName = source.name
            if (!rootNames.add(rootName.lowercase(Locale.ROOT))) throw IOException("所选项目存在同名冲突：$rootName")
            collect(source, rootName, 0)
        }
        if (sourceEntries.isEmpty()) throw IOException("所选项目没有可压缩的内容")
        // Choose the transfer size after directory enumeration so nested video files
        // receive the video profile too, not only videos selected as top-level items.
        val ioBufferSize = ArchiveTurboPolicy.recommendedBufferBytes(
            sourceEntries.asSequence().filterNot { it.isDirectory }.map { it.file }.asIterable(),
            requestedBufferSize,
            com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
        )
        // Keep encrypted ZIP I/O in a moderate, reusable 1 MiB window to bound
        // per-task memory on Android. The bundled Zip4j AES encrypter is patched to
        // batch CTR counter blocks through the platform JCE provider; compression
        // methods, key strengths and WinZip AES wire format remain unchanged.
        val encryptedIoBufferSize = 1024 * 1024
        val outputBufferSize = minOf(encryptedIoBufferSize, ioBufferSize)
        // The fresh scan is authoritative; supplied totals from legacy callers may be stale.
        val estimateKnown = true
        onProgress(0, "正在打开压缩流：${output.name}")

        try {
            val rawOutput = if (splitSizeBytes == null) {
                FileOutputStream(partial)
            } else {
                SplitOutputStream(partial, splitSizeBytes)
            }

            // Keep the raw file/volume stream in a use block as well as the Zip4j
            // wrapper. If constructing the buffer or ZipOutputStream fails, the raw
            // descriptor is still closed instead of leaking until process teardown.
            rawOutput.use { ownedRawOutput ->
                // SplitOutputStream owns volume-boundary accounting; do not put another
                // buffering layer in front of it. Ordinary single-volume output is buffered.
                val zipOutput = if (splitSizeBytes == null) {
                    BufferedOutputStream(ownedRawOutput, outputBufferSize)
                } else ownedRawOutput
                // Zip4j's convenience constructor hard-codes a 4 KiB internal buffer.
                // Supply an explicit config so DEFLATE paths do not churn tiny blocks;
                // STORE/AES paths retain the same format and cryptographic settings.
                val zipInternalBuffer = (if (password != null) 256 * 1024 else ioBufferSize).coerceIn(64 * 1024, 1024 * 1024)
                val zipConfig = Zip4jConfig(StandardCharsets.UTF_8, zipInternalBuffer, true)
                ZipOutputStream(zipOutput, password, zipConfig, ZipModel()).use { zip ->
                // Zip4j SplitOutputStream can cross only one volume boundary per write;
                // keep each source chunk at most half a volume to preserve valid STORE entries.
                val preferredSourceBuffer = if (password != null) encryptedIoBufferSize else ioBufferSize
                val sourceBufferSize = splitSizeBytes?.let { minOf(preferredSourceBuffer.toLong(), (it / 2L).coerceAtLeast(32L * 1024L)).toInt() }
                    ?: preferredSourceBuffer
                fun report(percent: Int, detail: String, force: Boolean = false, doneBytes: Long = writtenBytes) {
                    val now = System.currentTimeMillis()
                    val p = if (percent <= 0 || doneBytes <= 0L) 0 else percent.coerceIn(1, 99)
                    if (!force && lastReportAt != 0L && now - lastReportAt < PROGRESS_INTERVAL_MS) return
                    lastReportAt = now
                    onProgress(p, detail)
                    if (estimateKnown && estimatedTotal > 0L && doneBytes > 0L) {
                        onByteProgress?.invoke(doneBytes.coerceIn(0L, estimatedTotal), estimatedTotal, p, detail)
                    }
                }

                // Reuse one lazily allocated source buffer for every synchronous entry.
                // The former per-entry allocation created and wiped a 4–8 MiB array for
                // every small file, causing severe allocation/GC churn in large folders.
                var reusableSourceBuffer: ByteArray? = null

                fun addFile(entry: SourceEntry) {
                    val file = entry.file
                    val entryName = entry.entryName
                    val expectedLength = entry.expectedSize
                    checkCancelled()
                    if (!file.isFile) throw IOException("文件不存在或不是普通文件：${file.name}")
                    if (file.absoluteFile == outputAbsolute || file.absoluteFile == partial.absoluteFile) {
                        throw IOException("不能将输出 ZIP 自身加入压缩")
                    }

                    val length = expectedLength.coerceAtLeast(0L)
                    if (file.length() != length) throw IOException("源文件在压缩前发生变化：${file.name}")
                    ArchiveSafetyPolicy.validateDeclaredSize(length, "待压缩文件")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(writtenBytes, length, "待创建 ZIP")
                    ArchiveSafetyPolicy.validateEntryCount(entryCount + 1, "待创建 ZIP")

                    val safe = ZipSelectionPolicy.safeRelativePathForCreate(entryName, false)
                    guard.reserve(safe, false)

                    // Standard/fastest modes avoid wasting CPU on formats that are already
                    // compressed (video, images, nested archives, PDF/Office containers).
                    // Level 2 remains an explicit DEFLATE maximum-compression request;
                    // level 0 remains explicit STORE for every entry.
                    val useStore = ArchiveTurboPolicy.shouldStoreZipEntry(file, compressionLevel)

                    val parameters = ZipParameters().apply {
                        fileNameInZip = safe
                        compressionMethod = if (useStore) CompressionMethod.STORE else CompressionMethod.DEFLATE
                        this.compressionLevel = when {
                            useStore -> CompressionLevel.NO_COMPRESSION
                            compressionLevel >= 3 -> CompressionLevel.FASTEST
                            compressionLevel >= 2 -> CompressionLevel.ULTRA
                            else -> CompressionLevel.NORMAL
                        }
                        setLastModifiedFileTime(file.lastModified())
                        setEncryptFiles(password != null)
                        if (password != null) {
                            when (encryptionMode.coerceIn(1, 4)) {
                                1 -> encryptionMethod = EncryptionMethod.ZIP_STANDARD
                                2 -> {
                                    encryptionMethod = EncryptionMethod.AES
                                    aesKeyStrength = AesKeyStrength.KEY_STRENGTH_128
                                }
                                else -> {
                                    encryptionMethod = EncryptionMethod.AES
                                    aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                                }
                            }
                        }
                        if (useStore) setEntrySize(length)
                        setOverrideExistingFilesInZip(false)
                        setWriteExtendedLocalFileHeader(true)
                    }

                    report(
                        when {
                            estimateKnown && estimatedTotal > 0L ->
                                ((writtenBytes.coerceAtMost(estimatedTotal).toDouble() / estimatedTotal) * 100.0)
                                    .toInt().coerceIn(1, 99)
                            else -> 0
                        },
                        "开始写入：${file.name}",
                        doneBytes = writtenBytes
                    )

                    zip.putNextEntry(parameters)
                    var copied = 0L
                    fun consumeChunk(data: ByteArray, count: Int) {
                        checkCancelled()
                        copied = Math.addExact(copied, count.toLong())
                        if (length > 0L && copied > length) {
                            throw IOException("源文件在压缩过程中变大：${file.name}")
                        }
                        zip.write(data, 0, count)
                        val overall = writtenBytes + copied
                        val percent = if (estimateKnown && estimatedTotal > 0L) {
                            ((overall.coerceAtMost(estimatedTotal).toDouble() / estimatedTotal) * 100.0)
                                .toInt().coerceIn(1, 99)
                        } else 0
                        // Formatting paths and byte counts for every chunk is costly even
                        // when the callback itself is throttled. Cancellation remains per chunk.
                        if (lastReportAt != 0L && System.currentTimeMillis() - lastReportAt < PROGRESS_INTERVAL_MS) return
                        val mode = if (useStore) "存储" else "压缩"
                        report(
                            percent,
                            "$mode ${file.name} · ${formatBytes(copied)}${if (length > 0L) "/${formatBytes(length)}" else ""}",
                            doneBytes = overall
                        )
                    }
                    // For unencrypted ZIP, overlap source storage reads with both STORE
                    // writes and DEFLATE encoding. Keep AES/ZipCrypto and split-volume
                    // writes serial: cipher CPU contention and volume-boundary constraints
                    // can erase the benefit or break a split entry.
                    val useReadAhead = password == null &&
                        length >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES && splitSizeBytes == null
                    if (useReadAhead) {
                        ArchiveReadPipeline.copy(
                            file,
                            ArchiveTurboPolicy.recommendedReadAheadBufferBytes(ioBufferSize, ioBufferSize),
                            ::checkCancelled,
                            ::consumeChunk
                        )
                    } else {
                        val bufferForRead = reusableSourceBuffer
                            ?: ByteArray(sourceBufferSize).also { reusableSourceBuffer = it }
                        Files.newInputStream(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use { input ->
                            while (true) {
                                checkCancelled()
                                val count = ArchiveReadPipeline.readChunk(input, bufferForRead)
                                if (count < 0) break
                                consumeChunk(bufferForRead, count)
                            }
                        }
                    }
                    zip.closeEntry()

                    if (length > 0L && copied != length) {
                        throw IOException("源文件在压缩过程中被截断：${file.name}（读到 ${formatBytes(copied)} / ${formatBytes(length)}）")
                    }
                    writtenBytes += copied
                    if (!estimateKnown) estimatedTotal = writtenBytes
                    entryCount++
                }

                fun addDirectory(entryName: String) {
                    checkCancelled()
                    ArchiveSafetyPolicy.validateEntryCount(entryCount + 1, "待创建 ZIP")
                    val safe = ZipSelectionPolicy.safeRelativePathForCreate(entryName, true)
                    guard.reserve(safe, true)
                    val parameters = ZipParameters().apply {
                        fileNameInZip = "$safe/"
                        compressionMethod = CompressionMethod.STORE
                        this.compressionLevel = CompressionLevel.NO_COMPRESSION
                        setEncryptFiles(false)
                        setEntrySize(0L)
                        setOverrideExistingFilesInZip(false)
                        setWriteExtendedLocalFileHeader(true)
                    }
                    zip.putNextEntry(parameters)
                    zip.closeEntry()
                    entryCount++
                }

                try {
                    sourceEntries.forEach { entry ->
                        checkCancelled()
                        verifySourceUnchanged(entry)
                        if (entry.isDirectory) addDirectory(entry.entryName)
                        else addFile(entry)
                        verifySourceUnchanged(entry)
                    }
                } finally {
                    // Source bytes may contain plaintext. Wipe the reused buffer once,
                    // after all entries have completed (or the task has failed/cancelled).
                    reusableSourceBuffer?.fill(0)
                }

                if (entryCount == 0) throw IOException("所选项目没有可压缩的内容")
                onProgress(99, "正在关闭压缩包…")
                }
            }

            // Ensure every closed ZIP stream has reached stable storage before its
            // temporary name is published as a final archive/volume.
            val syncTargets = if (splitSizeBytes == null) {
                listOf(partial)
            } else {
                val prefix = partial.name + "."
                Files.newDirectoryStream(parent.toPath()).use { paths ->
                    paths.map { it.toFile() }.filter { candidate ->
                        candidate.isFile && !Files.isSymbolicLink(candidate.toPath()) &&
                            (candidate.name == partial.name || candidate.name.startsWith(prefix))
                    }
                }
            }
            if (syncTargets.isEmpty()) throw IOException("ZIP 临时输出为空")
            syncTargets.forEach { candidate ->
                if (!candidate.isFile || candidate.length() <= 0L) throw IOException("ZIP 临时分卷为空：${candidate.name}")
                FileOutputStream(candidate, true).use { it.fd.sync() }
            }

            if (splitSizeBytes == null) {
                if (!partial.isFile || partial.length() <= 0L) {
                    throw IOException("压缩结果为空，未生成有效 ZIP")
                }
                publishFinal(partial, output)
                publishedFiles.add(output)
                onProgress(100, "ZIP 创建完成")
                if (estimateKnown && estimatedTotal > 0L) onByteProgress?.invoke(estimatedTotal, estimatedTotal, 100, "ZIP 创建完成")
                return Result(entryCount, writtenBytes, password != null, 1)
            }

            val base = partial.name
            val parts = ArrayList<File>()
            try {
                java.nio.file.Files.newDirectoryStream(parent.toPath()).use { stream ->
                    for (path in stream) {
                        val file = path.toFile()
                        if (!java.nio.file.Files.isSymbolicLink(path) && file.isFile &&
                            (file.name == base || file.name.startsWith("$base."))) parts += file
                    }
                }
            } catch (error: Exception) {
                throw IOException("无法枚举 ZIP 分卷输出目录", error)
            }
            parts.sortBy { it.name.lowercase(Locale.ROOT) }
            if (parts.isEmpty()) throw IOException("分卷输出为空")
            val published = ArrayList<File>()
            try {
                parts.forEach { part ->
                    val dest = if (part.absolutePath == partial.absolutePath) {
                        output
                    } else {
                        // Standard split ZIP naming: name.z01/name.z02/... plus name.zip.
                        File(parent, output.nameWithoutExtension + part.name.removePrefix(base))
                    }
                    if (dest.exists()) throw IOException("分卷目标已存在：${dest.name}")
                    publishFinal(part, dest)
                    published.add(dest)
                    publishedFiles.add(dest)
                }
            } catch (error: Exception) {
                published.forEach { runCatching { it.delete() } }
                throw error
            }
            onProgress(100, "ZIP 创建完成")
            if (estimateKnown && estimatedTotal > 0L) onByteProgress?.invoke(estimatedTotal, estimatedTotal, 100, "ZIP 创建完成")
            return Result(entryCount, writtenBytes, password != null, published.size)
        } catch (error: Exception) {
            runCatching { if (partial.exists()) partial.delete() }
            publishedFiles.asReversed().forEach { runCatching { it.delete() } }
            when (error) {
                is IOException, is InterruptedException -> throw error
                else -> throw IOException(error.message ?: error.javaClass.simpleName, error)
            }
        }
    }

    private fun verifySourceUnchanged(entry: SourceEntry) {
        val file = entry.file
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalPath != entry.canonicalPath ||
            file.lastModified() != entry.modifiedMillis ||
            (entry.isDirectory && !file.isDirectory) ||
            (!entry.isDirectory && (!file.isFile || file.length() != entry.expectedSize))) {
            throw IOException("源文件或目录在压缩期间发生变化：${file.name}")
        }
    }

    private fun publishFinal(source: File, target: File) {
        if (target.exists()) throw IOException("目标已存在：${target.name}")
        // Temporary and final files share a parent directory. A no-replace move is
        // both cheaper and safer than copying into a target that may race into existence.
        Files.move(source.toPath(), target.toPath())
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 创建已取消")
    }

    private val IO_BUFFER_SIZE get() = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
    private const val PROGRESS_INTERVAL_MS = 100L

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (unit < 0) "$bytes B" else String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    private const val MIN_SPLIT_BYTES = 128L * 1024L
}
