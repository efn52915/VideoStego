package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.rarfile.HostSystem
import com.github.junrar.rarfile.rar5.Rar5RedirType
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** Streaming RAR extraction with explicit link rejection, staging, CRC verification and cancellation. */
internal object RarArchiveExtractor {
    data class Result(val entryCount: Int, val bytesWritten: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun extract(
        archiveFile: File,
        destination: File,
        password: CharArray?,
        selectedNames: Set<String>? = null,
        bufferSize: Int = 128 * 1024,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Int, Long, String) -> Unit = { _, _, _ -> }
    ): Result {
        if (!archiveFile.isFile || !archiveFile.canRead() || Files.isSymbolicLink(archiveFile.toPath())) {
            throw IOException("RAR 文件不可读取或路径不安全")
        }
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) throw IOException("解压目标已存在：${destination.name}")
        val parent = destination.absoluteFile.parentFile ?: throw IOException("RAR 解压目标目录无效")
        if (!parent.isDirectory || !parent.canWrite() || Files.isSymbolicLink(parent.toPath()) ||
            parent.canonicalPath != parent.absolutePath) throw IOException("RAR 解压目标父目录不可写或不安全")
        val staging = File(parent, ".${destination.name}.rar-${UUID.randomUUID()}.partial")
        if (!staging.mkdir()) throw IOException("无法创建 RAR 临时解压目录")
        val safeMaximum = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
        val size = ArchiveTurboPolicy.recommendedTransferBufferBytes(archiveFile, bufferSize, safeMaximum)
        val outputBufferSizeForEntry: (Long) -> Int = { entrySize ->
            ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(size, entrySize)
        }
        var entryCount = 0
        var totalBytes = 0L
        var synchronousBuffer: ByteArray? = null
        var lastProgressAt = 0L
        var lastProgressBytes = 0L
        fun reportProgress(name: String, force: Boolean = false) {
            val now = System.nanoTime()
            if (force || lastProgressAt == 0L || totalBytes - lastProgressBytes >= 4L * 1024L * 1024L ||
                now - lastProgressAt >= 150_000_000L) {
                lastProgressAt = now
                lastProgressBytes = totalBytes
                onProgress(entryCount, totalBytes, name)
            }
        }
        try {
            val optionsBuilder = ArchiveOptions.builder()
                .maxDictionarySize(128L * 1024L * 1024L)
            if (password != null) optionsBuilder.password(password)
            val options = optionsBuilder.build()
            val normalizedSelection = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }
            var extractedEntries = 0
            Archive(archiveFile, options).use { archive ->
                val headers = archive.fileHeaders
                if (archive.headerFailures.isNotEmpty()) throw IOException("RAR 压缩包包含损坏或无法读取的文件头")
                ArchiveSafetyPolicy.validateEntryCount(headers.size, "RAR 压缩包")
                val rootPath = staging.canonicalPath + File.separator
                val guard = ZipSelectionPolicy.EntryPathGuard()
                headers.forEach { header ->
                    checkCancelled(isCancelled)
                    ArchiveSafetyPolicy.validateEntryCount(++entryCount, "RAR 压缩包")
                    val redirection = header.redirection
                    if (redirection != null && redirection.type != Rar5RedirType.NONE) {
                        throw SecurityException("RAR 包含符号链接、硬链接或重定向条目：${header.fileName}")
                    }
                    if (header.hostOS == HostSystem.unix) {
                        val mode = header.fileAttr and 0xF000
                        if (mode != 0 && mode != 0x8000 && mode != 0x4000) {
                            throw SecurityException("RAR 包含 Unix 链接或特殊文件：${header.fileName}")
                        }
                    }
                    val name = ZipSelectionPolicy.safeRelativePath(header.fileName, header.isDirectory)
                    guard.reserve(name, header.isDirectory)
                    val chosen = normalizedSelection == null || ZipSelectionPolicy.isSelected(name, header.isDirectory, normalizedSelection)
                    val output = if (chosen) File(staging, name).canonicalFile else null
                    if (output != null && !output.path.startsWith(rootPath)) throw SecurityException("RAR 包含越界路径：${header.fileName}")
                    if (header.isDirectory) {
                        if (!chosen) return@forEach
                        val target = output ?: throw IOException("RAR 目录目标无效")
                        if (target.exists() && !target.isDirectory) throw IOException("文件与目录路径冲突：${header.fileName}")
                        if (!target.exists() && !target.mkdirs()) throw IOException("无法创建目录：${header.fileName}")
                        extractedEntries++
                    } else if (chosen) {
                        val declared = header.fullUnpackSize
                        if (!header.isUnpSizeUnknown() && declared >= 0L) {
                            ArchiveSafetyPolicy.validateDeclaredSize(declared, "RAR 包内文件")
                            if (declared > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalBytes) throw IOException("RAR 展开体积超过安全上限")
                        }
                        val target = output ?: throw IOException("RAR 文件目标无效")
                        target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目录：${it.path}") }
                        if (target.exists() || Files.isSymbolicLink(target.toPath())) throw IOException("RAR 包内存在重复目标路径：${header.fileName}")
                        var entryBytes = 0L
                        BufferedOutputStream(FileOutputStream(target), outputBufferSizeForEntry(declared)).use { out ->
                            val entryInput = archive.getInputStream(header)
                            fun writeChunk(bytes: ByteArray, count: Int) {
                                checkCancelled(isCancelled)
                                ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, totalBytes, count)
                                entryBytes = Math.addExact(entryBytes, count.toLong())
                                totalBytes = Math.addExact(totalBytes, count.toLong())
                                out.write(bytes, 0, count)
                                reportProgress(header.fileName)
                            }
                            if (!header.isUnpSizeUnknown() && declared >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                // The read-ahead pipeline owns and closes large-entry streams.
                                // Small entries remain in this scope and are closed here.
                                ArchiveReadPipeline.copy(entryInput, size, { checkCancelled(isCancelled) }, ::writeChunk)
                            } else {
                                val readBuffer = synchronousBuffer
                                    ?: ByteArray(size).also { synchronousBuffer = it }
                                entryInput.use { input ->
                                    while (true) {
                                        checkCancelled(isCancelled)
                                        val read = ArchiveReadPipeline.readChunk(input, readBuffer)
                                        if (read < 0) break
                                        writeChunk(readBuffer, read)
                                    }
                                }
                            }
                        }
                        if (!header.isUnpSizeUnknown() && declared >= 0L && entryBytes != declared) {
                            throw IOException("RAR 条目长度不匹配：${header.fileName}")
                        }
                        extractedEntries++
                    }
                    reportProgress(header.fileName)
                }
            }
            if (normalizedSelection != null && extractedEntries == 0) throw IOException("所选项目没有可提取的 RAR 条目")
            checkCancelled(isCancelled)
            reportProgress(archiveFile.name, force = true)
            if (destination.exists() || Files.isSymbolicLink(destination.toPath())) throw IOException("RAR 解压目标已被其他操作创建")
            Files.move(staging.toPath(), destination.toPath())
            return Result(extractedEntries, totalBytes)
        } catch (error: Exception) {
            runCatching { staging.deleteRecursively() }
            throw error
        } finally {
            synchronousBuffer?.fill(0)
            password?.fill('\u0000')
            if (staging.exists()) runCatching { staging.deleteRecursively() }
        }
    }


    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("RAR 解压已取消")
    }
}
