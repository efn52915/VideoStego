package com.example.videostego.archive

import android.content.Context
import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.FileVisitResult
import java.util.UUID
import org.apache.commons.compress.archivers.sevenz.SevenZFile

/** Streaming 7Z extraction for single-volume and project-supported .7z.001 sets. */
internal object SevenZipArchiveExtractor {
    data class Result(val entryCount: Int, val bytesWritten: Long, val engine: String = "commons-compress")

    @Throws(IOException::class, InterruptedException::class)
    fun extract(
        archive: File,
        destination: File,
        password: CharArray?,
        selectedNames: Set<String>? = null,
        bufferSize: Int = 8 * 1024 * 1024,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        codecThreads: Int = NativeSevenZipRunner.effectiveThreadCount(2),
        context: Context? = null,
        onProgress: (Int, Long, String) -> Unit = { _, _, _ -> }
    /**
     * onProgress bytes are sequential decompressed bytes consumed from the archive stream,
     * including skipped entries; Result.bytesWritten remains the bytes published to output.
     */
    ): Result {
        if (!archive.isFile || !archive.canRead() || Files.isSymbolicLink(archive.toPath())) {
            throw IOException("7Z 文件不可读取或路径不安全")
        }
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) throw IOException("解压目标已存在：${destination.name}")
        val parent = destination.absoluteFile.parentFile ?: throw IOException("解压目标目录无效")
        if (!parent.isDirectory || !parent.canWrite() || Files.isSymbolicLink(parent.toPath()) ||
            parent.canonicalPath != parent.absolutePath) throw IOException("解压目标父目录不可写或不安全")
        val staging = File(parent, ".${destination.name}.7z-${UUID.randomUUID()}.partial")
        if (!staging.mkdir()) throw IOException("无法创建 7Z 临时解压目录")
        val size = ArchiveTurboPolicy.recommendedTransferBufferBytes(archive, bufferSize, com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024))
        var count = 0
        var expanded = 0L
        var totalRead = 0L
        var synchronousBuffer: ByteArray? = null
        try {
            val nativePlan = if (context != null && NativeSevenZipBridge.isAvailable(context) && (password == null || password.isEmpty()) && selectedNames == null &&
                !archive.name.endsWith(".7z.001", true)) inspectNativePlan(archive, context) else null
            if (nativePlan != null) {
                try {
                    NativeSevenZipRunner.extract(
                        context!!, archive, staging, nativePlan.totalBytes, nativePlan.entryCount, codecThreads, isCancelled
                    ) { entries, bytes, name ->
                        checkCancelled(isCancelled)
                        onProgress(entries, bytes, name)
                    }
                    checkCancelled(isCancelled)
                    val nativeBytes = validateNativeOutput(staging, nativePlan.totalBytes)
                    if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
                        throw IOException("解压目标已被其他操作创建")
                    }
                    Files.move(staging.toPath(), destination.toPath())
                    runCatching { onProgress(nativePlan.entryCount, nativeBytes, destination.name) }
                    return Result(nativePlan.entryCount, nativeBytes, "7zip-26.06-jni-mt-isolated")
                } catch (cancelled: InterruptedException) {
                    throw cancelled
                } catch (nativeFailure: IOException) {
                    // A failed native attempt is never allowed to contaminate the Java
                    // fallback tree. Delete without following archive-created symlinks.
                    deleteTreeNoFollow(staging.toPath())
                    if (!staging.mkdir()) throw IOException("原生 7Z 失败后无法重建兼容解压目录", nativeFailure)
                    onProgress(0, 0L, "原生引擎不可用，切换兼容解压引擎")
                }
            }
            open(archive, password).use { input ->
                // Keep the decoder and output buffers bounded independently of archive size.
                val transferSize = ArchiveTurboPolicy.recommendedReadAheadBufferBytes(size, size)
                val guard = ZipSelectionPolicy.EntryPathGuard()
                val normalizedSelection = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }
                var extractedCount = 0
                var lastProgressAt = 0L
                // Progress measures decompressed stream bytes consumed, not only bytes
                // written to selected outputs. Solid 7Z entries before a selected item
                // still have to be decoded and otherwise make selective extraction look stuck.
                fun report(name: String) {
                    val now = System.nanoTime()
                    if (lastProgressAt == 0L || now - lastProgressAt >= 150_000_000L) {
                        lastProgressAt = now
                        onProgress(count, totalRead, name)
                    }
                }
                var entry = input.nextEntry
                while (entry != null) {
                    checkCancelled(isCancelled)
                    ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 压缩包")
                    report(entry.name)
                    if (!entry.isDirectory) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 包内文件")
                    val chosen = normalizedSelection == null ||
                        ZipSelectionPolicy.isSelected(entry.name, entry.isDirectory, normalizedSelection)
                    val output = if (chosen) {
                        val name = ZipSelectionPolicy.safeRelativePath(entry.name, entry.isDirectory)
                        guard.reserve(name, entry.isDirectory)
                        val candidate = File(staging, name).canonicalFile
                        if (!ZipSelectionPolicy.isContainedInRoot(candidate, staging)) throw SecurityException("7Z 包含越界路径：${entry.name}")
                        candidate
                    } else null
                    if (entry.isDirectory) {
                        if (output != null) {
                            if (output.exists() && !output.isDirectory) throw IOException("文件与目录路径冲突：${entry.name}")
                            if (!output.exists() && !output.mkdirs()) throw IOException("无法创建目录：${entry.name}")
                            extractedCount++
                        }
                    } else {
                        if (entry.size < 0L || entry.size > ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES ||
                            (chosen && entry.size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - expanded)) {
                            throw IOException("7Z 声明的展开体积超过安全上限")
                        }
                        if (output != null) {
                            output.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目录：${it.path}") }
                            if (output.exists() || Files.isSymbolicLink(output.toPath())) throw IOException("7Z 包内存在重复目标路径：${entry.name}")
                        }
                        var entryBytes = 0L
                        val entryName = entry.name
                        val outputBufferSize = ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(transferSize, entry.size)
                        val stream = output?.let { BufferedOutputStream(FileOutputStream(it), outputBufferSize) }
                        try {
                            fun consumeChunk(bytes: ByteArray, read: Int) {
                                checkCancelled(isCancelled)
                                ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, totalRead, read)
                                entryBytes = Math.addExact(entryBytes, read.toLong())
                                totalRead = Math.addExact(totalRead, read.toLong())
                                if (chosen) {
                                    expanded = Math.addExact(expanded, read.toLong())
                                    stream!!.write(bytes, 0, read)
                                }
                                report(entryName)
                            }
                            if (chosen && entry.size >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                val entryStream = object : java.io.InputStream() {
                                    override fun read(): Int = input.read()
                                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                                        input.read(bytes, offset, length)
                                    // ArchiveReadPipeline owns this adapter during read-ahead.
                                    // Closing only the adapter's default no-op close would leave
                                    // SevenZFile blocked in a read after task cancellation.
                                    override fun close() = input.close()
                                }
                                ArchiveReadPipeline.copyCurrentEntry(entryStream, transferSize, ::checkCancelled, ::consumeChunk)
                            } else {
                                val readBuffer = synchronousBuffer
                                    ?: ByteArray(transferSize).also { synchronousBuffer = it }
                                while (true) {
                                    checkCancelled(isCancelled)
                                    val read = input.read(readBuffer).let { bulk ->
                                        if (bulk != 0) bulk else input.read().let { single ->
                                            if (single < 0) -1 else { readBuffer[0] = single.toByte(); 1 }
                                        }
                                    }
                                    if (read < 0) break
                                    consumeChunk(readBuffer, read)
                                }
                            }
                        } finally {
                            stream?.close()
                        }
                        if (entryBytes != entry.size) throw IOException("7Z 条目长度不匹配：${entry.name}")
                        if (chosen) extractedCount++
                    }
                    report(entry.name)
                    entry = input.nextEntry
                }
                if (normalizedSelection != null && extractedCount == 0) throw IOException("所选项目没有可提取的 7Z 条目")
            }
            checkCancelled(isCancelled)
            if (destination.exists() || Files.isSymbolicLink(destination.toPath())) throw IOException("解压目标已被其他操作创建")
            Files.move(staging.toPath(), destination.toPath())
            runCatching { onProgress(count, totalRead, destination.name) }
            return Result(count, expanded)
        } catch (error: Exception) {
            runCatching { staging.deleteRecursively() }
            throw error
        } finally {
            synchronousBuffer?.fill(0)
            password?.fill('\u0000')
            if (staging.exists()) runCatching { staging.deleteRecursively() }
        }
    }

    private fun open(file: File, password: CharArray?): SevenZFile {
        if (file.name.endsWith(".7z.001", true)) {
            val channel = SevenZipMultiVolumeChannel.open(file)
            return try {
                val builder = SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setMaxMemoryLimitKb(128 * 1024)
                if ((password != null && password.isNotEmpty())) builder.setPassword(password)
                builder.get()
            } catch (error: Exception) {
                runCatching { channel.close() }
                throw error
            }
        }
        return if ((password == null || password.isEmpty())) SevenZFile(file) else SevenZFile(file, password)
    }


    private data class NativePlan(val entryCount: Int, val totalBytes: Long)

    /** Metadata-only preflight before handing extraction to the native engine. */
    private fun inspectNativePlan(archive: File, context: Context): NativePlan? {
        if (!NativeSevenZipBridge.isAvailable(context)) return null
        return try {
            open(archive, null).use { reader ->
                val guard = ZipSelectionPolicy.EntryPathGuard()
                var count = 0
                var totalBytes = 0L
                var entry = reader.nextEntry
                while (entry != null) {
                    ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 压缩包")
                    if (entry.isAntiItem || entry.name.contains('\\') ||
                        entry.name.contains('\n') || entry.name.contains('\r')) return null
                    if (entry.hasWindowsAttributes) {
                        val attributes = entry.windowsAttributes
                        val unixType = (attributes ushr 16) and 0xF000
                        val expectedType = if (entry.isDirectory) 0x4000 else 0x8000
                        if ((unixType != 0 && unixType != expectedType) || (attributes and 0x400) != 0) return null
                    }
                    if (entry.contentMethods.any { it.method.name.contains("AES", ignoreCase = true) }) return null
                    val safeName = ZipSelectionPolicy.safeRelativePath(entry.name, entry.isDirectory)
                    guard.reserve(safeName, entry.isDirectory)
                    if (!entry.isDirectory) {
                        ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 包内文件")
                        if (entry.size < 0L || entry.size > ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES ||
                            entry.size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalBytes) return null
                        totalBytes = Math.addExact(totalBytes, entry.size)
                    }
                    entry = reader.nextEntry
                }
                if (count == 0) null else NativePlan(count, totalBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Remove a failed native extraction tree without following symlinks. */
    private fun deleteTreeNoFollow(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** Verify the native engine's staged tree before the atomic publish. */
    private fun validateNativeOutput(staging: File, expectedBytes: Long): Long {
        var totalBytes = 0L
        Files.walkFileTree(staging.toPath(), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(dir)) throw IOException("7Z 解压结果包含符号链接")
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Files.isSymbolicLink(file) || !attrs.isRegularFile) {
                    throw IOException("7Z 解压结果包含不支持的文件类型")
                }
                val size = Files.size(file)
                if (size > ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES ||
                    size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalBytes) {
                    throw IOException("7Z 实际展开体积超过安全上限")
                }
                totalBytes = Math.addExact(totalBytes, size)
                return FileVisitResult.CONTINUE
            }
        })
        if (totalBytes != expectedBytes) throw IOException("7Z 原生解压后的文件总长度不匹配")
        return totalBytes
    }

    private fun checkCancelled(isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("7Z 解压已取消")
    }
}
