package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import com.example.videostego.archive.ZipSelectionPolicy
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream

/** Safe streaming TAR/TAR.GZ/TAR.BZ2/TAR.XZ extraction with private staging and atomic publication. */
internal object TarArchiveExtractor {
    data class Result(val entryCount: Int, val bytesWritten: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun extract(
        archive: File,
        destination: File,
        selectedNames: Set<String>? = null,
        bufferSize: Int = 8 * 1024 * 1024,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Int, Long, String) -> Unit = { _, _, _ -> }
    /**
     * onProgress bytes count regular-file payload bytes consumed, including skipped entries.
     * TAR headers and trailing codec bytes are excluded; Result.bytesWritten counts published output.
     */
    ): Result {
        if (!archive.isFile || !archive.canRead() || Files.isSymbolicLink(archive.toPath())) {
            throw IOException("TAR 文件不可读取或路径不安全")
        }
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
            throw IOException("解压目标已存在：${destination.name}")
        }
        val parent = destination.absoluteFile.parentFile ?: throw IOException("解压目标目录无效")
        if (!parent.isDirectory || !parent.canWrite() || Files.isSymbolicLink(parent.toPath()) ||
            parent.canonicalPath != parent.absolutePath) throw IOException("解压目标父目录不可写或不安全")

        val staging = File(parent, ".${destination.name}.tar-${UUID.randomUUID()}.partial")
        if (!staging.mkdir()) throw IOException("无法创建 TAR 临时解压目录")
        var entries = 0
        var expanded = 0L
        // Count every decompressed regular-file byte, including entries omitted by the
        // selection filter. TAR streams must still be consumed to reach later entries;
        // without this independent budget, selecting one small file could force an
        // effectively unbounded decompression of all the unselected entries.
        var scannedBytes = 0L
        var extractedEntries = 0
        val normalizedSelection = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }
        val size = ArchiveTurboPolicy.recommendedTransferBufferBytes(archive, bufferSize, com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024))
        val codecInputBufferSize = minOf(size, 1024 * 1024)
        var synchronousBuffer: ByteArray? = null
        try {
            val lower = archive.name.lowercase()
            val raw = BufferedInputStream(FileInputStream(archive), codecInputBufferSize)
            val decoded = try {
                when {
                    lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> GZIPInputStream(raw, codecInputBufferSize)
                    lower.endsWith(".tar.bz2") || lower.endsWith(".tbz") || lower.endsWith(".tbz2") -> BZip2CompressorInputStream(raw, true)
                    lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> XZInputStream(raw)
                    lower.endsWith(".tar") -> raw
                    else -> throw IllegalArgumentException("不支持的 TAR 压缩格式")
                }
            } catch (error: Exception) {
                runCatching { raw.close() }
                throw error
            }
            decoded.use { decompressed ->
                // Closing TarArchiveInputStream at the TAR end marker must not close the
                // decompressor before its checksum/size trailer has been consumed.
                val nonClosing = object : FilterInputStream(decompressed) {
                    override fun close() {}
                }
                TarArchiveInputStream(nonClosing).use { input ->
                    var lastProgressAt = System.nanoTime()
                    var lastProgressBytes = 0L
                    val guard = ZipSelectionPolicy.EntryPathGuard()
                    var entry = input.nextTarEntry
                    while (entry != null) {
                        checkCancelled(isCancelled)
                        ArchiveSafetyPolicy.validateEntryCount(++entries, "TAR 压缩包")
                        val name = try {
                            ZipSelectionPolicy.safeRelativePath(entry.name, entry.isDirectory)
                        } catch (error: IOException) {
                            throw SecurityException("TAR 包含非法路径：${entry.name}", error)
                        }
                        if (entry.isSymbolicLink || entry.isLink || (!entry.isDirectory && !entry.isFile)) {
                            throw SecurityException("不支持 TAR 中的链接或特殊文件：${entry.name}")
                        }
                        guard.reserve(name, entry.isDirectory)
                        val chosen = normalizedSelection == null || ZipSelectionPolicy.isSelected(name, entry.isDirectory, normalizedSelection)
                        val output = if (chosen) File(staging, name).canonicalFile else null
                        if (output != null && !ZipSelectionPolicy.isContainedInRoot(output, staging)) throw SecurityException("TAR 包含越界路径：${entry.name}")
                        if (entry.isDirectory) {
                            if (!chosen) { entry = input.nextTarEntry; continue }
                            val target = output ?: throw IOException("TAR 目录目标无效")
                            if (target.exists() && !target.isDirectory) throw IOException("目录与文件路径冲突：${entry.name}")
                            if (!target.exists() && !target.mkdirs()) throw IOException("无法创建目录：${entry.name}")
                            extractedEntries++
                        } else {
                            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "TAR 包内文件")
                            if (entry.size < 0L || entry.size > ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES ||
                                entry.size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - scannedBytes ||
                                (chosen && entry.size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - expanded)) {
                                throw IOException("TAR 声明的展开体积超过安全上限")
                            }
                            val target = if (chosen) output ?: throw IOException("TAR 文件目标无效") else null
                            if (target != null) {
                                target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目录：${it.path}") }
                                if (target.exists() || Files.isSymbolicLink(target.toPath())) throw IOException("TAR 包内存在重复目标路径：${entry.name}")
                            }
                            var entryBytes = 0L
                            val entryName = entry.name
                            val outputBufferSize = ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(size, entry.size)
                            val out = target?.let { BufferedOutputStream(FileOutputStream(it), outputBufferSize) }
                            try {
                                fun consumeChunk(bytes: ByteArray, count: Int) {
                                    checkCancelled(isCancelled)
                                    ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, scannedBytes, count)
                                    entryBytes = Math.addExact(entryBytes, count.toLong())
                                    scannedBytes = Math.addExact(scannedBytes, count.toLong())
                                    if (chosen) {
                                        expanded = Math.addExact(expanded, count.toLong())
                                        out!!.write(bytes, 0, count)
                                    }
                                    val now = System.nanoTime()
                                    if (scannedBytes - lastProgressBytes >= 4L * 1024L * 1024L ||
                                        now - lastProgressAt >= 150_000_000L) {
                                        lastProgressBytes = scannedBytes
                                        lastProgressAt = now
                                        onProgress(entries, scannedBytes, entryName)
                                    }
                                }
                                if (chosen && entry.size >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                    ArchiveReadPipeline.copyCurrentEntry(input, size, { checkCancelled(isCancelled) }, ::consumeChunk)
                                } else {
                                    val readBuffer = synchronousBuffer
                                        ?: ByteArray(size).also { synchronousBuffer = it }
                                    while (true) {
                                        checkCancelled(isCancelled)
                                        val count = ArchiveReadPipeline.readChunk(input, readBuffer)
                                        if (count < 0) break
                                        consumeChunk(readBuffer, count)
                                    }
                                }
                            } finally { out?.close() }
                            if (entryBytes != entry.size) throw IOException("文件数据长度不匹配：${entry.name}")
                            if (chosen) extractedEntries++
                        }
                        val now = System.nanoTime()
                        if (now - lastProgressAt >= 150_000_000L) {
                            lastProgressAt = now
                            lastProgressBytes = scannedBytes
                            onProgress(entries, scannedBytes, entry.name)
                        }
                        entry = input.nextTarEntry
                    }
                }
                // TAR end markers can appear before the end of the compressed stream.
                // Drain the outer codec explicitly so GZIP CRC/ISIZE, BZIP2 and XZ
                // integrity checks run before staged files are atomically published.
                val drainBuffer = ByteArray(codecInputBufferSize)
                var trailingBytes = 0L
                while (true) {
                    checkCancelled(isCancelled)
                    val count = ArchiveReadPipeline.readChunk(decompressed, drainBuffer)
                    if (count < 0) break
                    val totalConsumed = scannedBytes + trailingBytes
                    if (count.toLong() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES - totalConsumed) {
                        throw IOException("TAR 压缩流尾部展开数据超过安全上限")
                    }
                    trailingBytes += count.toLong()
                }
            }
            if (normalizedSelection != null && extractedEntries == 0) throw IOException("所选项目没有可提取的 TAR 条目")
            onProgress(entries, scannedBytes, archive.name)
            checkCancelled(isCancelled)
            if (destination.exists() || Files.isSymbolicLink(destination.toPath())) throw IOException("解压目标已被其他操作创建")
            Files.move(staging.toPath(), destination.toPath())
            return Result(extractedEntries, expanded)
        } catch (error: Exception) {
            runCatching { staging.deleteRecursively() }
            throw error
        } finally {
            synchronousBuffer?.fill(0)
            if (staging.exists()) runCatching { staging.deleteRecursively() }
        }
    }


    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 解压已取消")
    }
}
