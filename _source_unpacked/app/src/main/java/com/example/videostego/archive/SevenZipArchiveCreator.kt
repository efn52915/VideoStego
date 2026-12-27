package com.example.videostego.archive

import android.content.Context
import com.example.videostego.ArchiveSafetyPolicy
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration

/** Streaming LZMA2 7Z creator with optional AES encryption and standard split volumes. */
internal object SevenZipArchiveCreator {
    data class Result(val entryCount: Int, val totalBytes: Long, val volumeCount: Int, val encrypted: Boolean, val engine: String = "commons-compress")
    private data class Entry(val file: File, val name: String, val directory: Boolean, val size: Long, val modified: Long, val canonical: String)

    @Throws(IOException::class, InterruptedException::class)
    fun create(
        sources: List<File>,
        output: File,
        password: CharArray?,
        splitSizeBytes: Long?,
        bufferSize: Int = 256 * 1024,
        contentCompression: SevenZMethod = SevenZMethod.LZMA2,
        codecThreads: Int = NativeSevenZipRunner.effectiveThreadCount(2),
        solidMode: Boolean = false,
        compressionLevel: Int = 1,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        context: Context? = null,
        onProgress: (String, Long, Long, String) -> Unit = { _, _, _, _ -> }
    ): Result = try {
        createInternal(context, sources, output, password, splitSizeBytes, bufferSize, contentCompression, codecThreads, solidMode, compressionLevel, isCancelled, onProgress)
    } finally {
        // Password ownership is transferred to this operation. Even preflight errors
        // and directory-scan failures must not leave a caller-owned copy in memory.
        password?.fill('\u0000')
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun createInternal(
        context: Context?,
        sources: List<File>,
        output: File,
        password: CharArray?,
        splitSizeBytes: Long?,
        bufferSize: Int,
        contentCompression: SevenZMethod,
        codecThreads: Int,
        solidMode: Boolean,
        compressionLevel: Int,
        isCancelled: () -> Boolean,
        onProgress: (String, Long, Long, String) -> Unit
    ): Result {
        if (sources.isEmpty()) throw IOException("没有选择待压缩项目")
        if (output.exists() || Files.isSymbolicLink(output.toPath())) throw IOException("7Z 输出文件已存在或路径不安全")
        if (splitSizeBytes != null && splitSizeBytes < 64L * 1024L) throw IOException("7Z 分卷大小不能小于 64 KiB")
        val parent = output.absoluteFile.parentFile ?: throw IOException("7Z 输出目录无效")
        if (!parent.isDirectory || !parent.canWrite() || Files.isSymbolicLink(parent.toPath()) || parent.canonicalPath != parent.absolutePath) {
            throw IOException("7Z 输出目录不可写或路径不安全")
        }
        if (splitSizeBytes != null && hasVolumeFiles(output)) throw IOException("同名 7Z 分卷已存在")
        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        onProgress("正在扫描待压缩项目", 0L, 0L, "正在枚举目录与文件")
        val entries = collect(sources, output, partial, isCancelled, onProgress)
        if (entries.isEmpty()) throw IOException("所选项目中没有可压缩的内容")
        ArchiveSafetyPolicy.validateEntryCount(entries.size, "待创建 7Z")
        var totalBytes = 0L
        entries.filterNot { it.directory }.forEach { entry ->
            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "待压缩文件")
            if (entry.size < 0L || entry.size > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalBytes) throw IOException("待压缩数据超过安全上限")
            totalBytes += entry.size
        }
        val size = ArchiveTurboPolicy.recommendedBufferBytes(
            entries.asSequence().filterNot { it.directory }.map { it.file }.asIterable(),
            bufferSize,
            com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
        )
        var processed = 0L
        var reusableSourceBuffer: ByteArray? = null
        var lastProgress = 0L
        var lastProgressAt = System.nanoTime()
        try {
            val nativeEligible = context != null && NativeSevenZipRunner.canCreate(context, sources, password, splitSizeBytes, contentCompression)
            var nativeUsed = false
            if (nativeEligible) {
                try {
                    NativeSevenZipRunner.create(context!!, sources, partial, totalBytes, codecThreads, solidMode, compressionLevel, isCancelled, onProgress)
                    entries.forEach(::ensureUnchanged)
                    nativeUsed = true
                } catch (cancelled: InterruptedException) {
                    throw cancelled
                } catch (nativeFailure: IOException) {
                    if (solidMode) throw nativeFailure
                    Files.deleteIfExists(partial.toPath())
                    onProgress("原生 7Z 引擎不可用，切换兼容引擎", 0L, totalBytes, output.name)
                }
            }
            if (!nativeUsed) {
            if (solidMode) {
                throw IOException("当前 7Z 固体模式仅支持可用的 ARM64 原生 LZMA2 快速路径；请关闭固体模式或调整压缩参数")
            }
            val writer = if ((password == null || password.isEmpty())) SevenZOutputFile(partial) else SevenZOutputFile(partial, password)
            writer.use { out ->
                try {
                // Pass a real LZMA2Options preset to Commons Compress. The selected
                // compression level is the same 0–9 policy used by the native 7-Zip
                // command line; level 0 is handled above as COPY / store-only.
                val level = compressionLevel.coerceIn(0, 9)
                val method = if (contentCompression == SevenZMethod.LZMA2 && level == 0) {
                    // Match 7-Zip -mx=0 semantics in the Java fallback: store without compression.
                    SevenZMethodConfiguration(SevenZMethod.COPY)
                } else if (contentCompression == SevenZMethod.LZMA2) {
                    val options = org.tukaani.xz.LZMA2Options(level)
                    val dictionaryBytes = NativeSevenZipRunner.dictionaryBytes(totalBytes, 1, Runtime.getRuntime().maxMemory())
                    options.setDictSize(dictionaryBytes)
                    if (dictionaryBytes < org.tukaani.xz.LZMA2Options.DICT_SIZE_MIN) {
                        throw IOException("LZMA2 字典配置无效：${dictionaryBytes} B（最小 4 KiB）")
                    }
                    SevenZMethodConfiguration(SevenZMethod.LZMA2, options)
                } else {
                    SevenZMethodConfiguration(contentCompression)
                }
                out.setContentMethods(listOf(method))
                entries.forEach { entry ->
                    checkCancelled(isCancelled)
                    ensureUnchanged(entry)
                    // The chosen method is an explicit user setting (including COPY / "仅存储").
                    // Do not silently replace LZMA/LZMA2 with COPY based on file extension:
                    // that changes compression ratio and violates the selected mode.
                    val archiveName = if (entry.directory) entry.name.trimEnd('/') + "/" else entry.name
                    val archiveEntry = out.createArchiveEntry(entry.file, archiveName)
                    out.putArchiveEntry(archiveEntry)
                    if (!entry.directory) {
                        var copied = 0L
                        fun writeChunk(bytes: ByteArray, count: Int) {
                            checkCancelled(isCancelled)
                            if (count.toLong() > entry.size - copied) throw IOException("源文件在压缩期间增长：${entry.file.name}")
                            out.write(bytes, 0, count)
                            copied = Math.addExact(copied, count.toLong())
                            processed = Math.addExact(processed, count.toLong())
                            val now = System.nanoTime()
                            if (processed - lastProgress >= 4L * 1024L * 1024L ||
                                now - lastProgressAt >= 200_000_000L || processed == totalBytes) {
                                lastProgress = processed
                                lastProgressAt = now
                                onProgress("正在压缩", processed, totalBytes, entry.file.name)
                            }
                        }
                        // Overlap source I/O with the encoder for large entries, regardless of
                        // codec. The writer remains single-threaded and preserves the selected method.
                        if (entry.size >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                            copied = ArchiveReadPipeline.copy(entry.file, size, { checkCancelled(isCancelled) }, ::writeChunk)
                            // copy() returns the source byte count; the callback tracks the same
                            // count for overflow protection and progress reporting.
                        } else {
                            val readBuffer = reusableSourceBuffer
                                ?: ByteArray(size).also { reusableSourceBuffer = it }
                            Files.newInputStream(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                                while (true) {
                                    checkCancelled(isCancelled)
                                    val count = ArchiveReadPipeline.readChunk(input, readBuffer)
                                    if (count < 0) break
                                    writeChunk(readBuffer, count)
                                }
                            }
                        }
                        if (copied != entry.size) throw IOException("源文件在压缩期间发生变化：${entry.file.name}")
                    }
                    out.closeArchiveEntry()
                    ensureUnchanged(entry)
                    // Publish an entry-boundary update even for empty/tiny files. Without
                    // this, a 7Z job containing many small entries can appear stuck at 0%.
                    val now = System.nanoTime()
                    if (now - lastProgressAt >= 200_000_000L || processed == totalBytes) {
                        lastProgress = processed
                        lastProgressAt = now
                        onProgress("正在压缩", processed, totalBytes, entry.file.name)
                    }
                }
                onProgress("正在写入 7Z 索引头", processed, totalBytes, output.name)
                out.finish()
                } finally {
                    reusableSourceBuffer?.fill(0)
                }
            }
            }
            checkCancelled(isCancelled)
            entries.filter { it.directory }.forEach(::ensureUnchanged)
            if (!partial.isFile || partial.length() <= 0L) throw IOException("7Z 临时归档为空")
            // Force archive bytes to stable storage before the atomic publish step.
            java.io.FileOutputStream(partial, true).use { it.fd.sync() }
            val volumeCount = if (splitSizeBytes == null) {
                if (output.exists() || Files.isSymbolicLink(output.toPath())) throw IOException("目标位置已存在 7Z 文件")
                Files.move(partial.toPath(), output.toPath())
                1
            } else {
                val split = SevenZipVolumeSplitter.split(partial, output, splitSizeBytes) { copied, total, volume ->
                    checkCancelled(isCancelled)
                    onProgress("正在生成分卷 $volume", copied, total, output.name)
                }
                split.volumeCount
            }
            return Result(entries.size, totalBytes, volumeCount, (password != null && password.isNotEmpty()), if (nativeUsed) "7zip-26.06-jni-mt-isolated" else "commons-compress")
        } catch (error: Throwable) {
            runCatching { partial.delete() }
            throw error
        } finally {
            password?.fill('\u0000')
            if (partial.exists()) runCatching { partial.delete() }
        }
    }

    private fun collect(
        sources: List<File>, output: File, partial: File,
        isCancelled: () -> Boolean,
        onProgress: (String, Long, Long, String) -> Unit
    ): List<Entry> {
        val entries = ArrayList<Entry>()
        val visited = HashSet<String>()
        val guard = ZipSelectionPolicy.EntryPathGuard()
        var totalBytes = 0L
        var scanned = 0L
        var lastScanReportAt = System.nanoTime()
        fun visit(file: File, name: String, depth: Int) {
            checkCancelled(isCancelled)
            scanned++
            val scanNow = System.nanoTime()
            if (scanned % 64L == 0L || scanNow - lastScanReportAt >= 200_000_000L) {
                lastScanReportAt = scanNow
                onProgress("正在扫描待压缩项目", scanned, 0L, name)
            }
            if (depth > 128) throw IOException("目录层级过深：${file.path}")
            if (Files.isSymbolicLink(file.toPath())) throw IOException("不允许压缩符号链接：${file.name}")
            if (!file.exists() || !file.canRead()) throw IOException("文件不可读取：${file.path}")
            val canonical = file.canonicalFile
            if (canonical == output.canonicalFile || canonical == partial.canonicalFile) return
            // Output and its temporary archive must not be placed inside a selected directory tree.
            if (file.isDirectory && output.canonicalFile.toPath().startsWith(canonical.toPath())) {
                throw IOException("7Z 输出文件不能位于待压缩目录内部")
            }
            if (file.isDirectory) {
                if (!visited.add(canonical.path)) return
                val safeName = ZipSelectionPolicy.safeRelativePath(name, true)
                guard.reserve(safeName, true)
                entries.add(Entry(file, safeName, true, 0L, file.lastModified(), canonical.path))
                ArchiveSafetyPolicy.validateEntryCount(entries.size, "待创建 7Z")
                // Stream directory entries to avoid an additional File[] allocation
                // for wide folders. Archive entry order is not semantically significant.
                Files.newDirectoryStream(file.toPath()).use { children ->
                    for (childPath in children) {
                        checkCancelled(isCancelled)
                        val child = childPath.toFile()
                        visit(child, "$safeName/${child.name}", depth + 1)
                    }
                }
            } else if (file.isFile) {
                val safeName = ZipSelectionPolicy.safeRelativePath(name, false)
                guard.reserve(safeName, false)
                val length = file.length()
                ArchiveSafetyPolicy.validateDeclaredSize(length, "待压缩文件")
                if (length > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalBytes) throw IOException("待压缩数据超过安全上限")
                totalBytes += length
                entries.add(Entry(file, safeName, false, length, file.lastModified(), canonical.path))
                ArchiveSafetyPolicy.validateEntryCount(entries.size, "待创建 7Z")
            } else throw IOException("不支持的文件类型：${file.path}")
        }
        val roots = HashSet<String>()
        sources.forEach { source ->
            if (!roots.add(source.name.lowercase(Locale.ROOT))) throw IOException("所选项目存在同名冲突：${source.name}")
            visit(source, source.name, 0)
        }
        return entries
    }

    private fun ensureUnchanged(entry: Entry) {
        if (Files.isSymbolicLink(entry.file.toPath()) || entry.file.canonicalPath != entry.canonical ||
            entry.file.lastModified() != entry.modified ||
            (entry.directory && !entry.file.isDirectory) || (!entry.directory && (!entry.file.isFile || entry.file.length() != entry.size))) {
            throw IOException("源文件或目录在压缩期间发生变化：${entry.file.name}")
        }
    }

    private fun hasVolumeFiles(base: File): Boolean {
        val prefix = base.name + "."
        val parent = base.parentFile ?: return false
        return try {
            Files.newDirectoryStream(parent.toPath()).use { entries ->
                val iterator = entries.iterator()
                var found = false
                while (!found && iterator.hasNext()) {
                    val name = iterator.next().fileName.toString()
                    found = name.startsWith(prefix, true) && name.substring(prefix.length).let { suffix ->
                        suffix.isNotEmpty() && suffix.all(Char::isDigit)
                    }
                }
                found
            }
        } catch (_: Exception) { false }
    }


    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("7Z 创建已取消")
    }
}
