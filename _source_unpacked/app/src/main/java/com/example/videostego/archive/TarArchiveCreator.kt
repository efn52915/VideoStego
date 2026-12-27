package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.zip.Deflater
import java.util.UUID

/** Streaming TAR family writer. Symlinks and ambiguous archive paths are rejected. */
object TarArchiveCreator {
    data class Result(val entryCount: Int, val totalBytes: Long)
    private data class SourceEntry(val file: File, val name: String, val directory: Boolean, val size: Long, val modified: Long, val canonical: String)

    fun create(
        sources: List<File>,
        output: File,
        format: String,
        isCancelled: () -> Boolean = { false },
        bufferSize: Int = 8 * 1024 * 1024,
        onProgress: (processedBytes: Long, totalBytes: Long, entryName: String) -> Unit = { _, _, _ -> }
    ): Result {
        require(sources.isNotEmpty()) { "没有待压缩的文件" }
        require(format in setOf("tar", "tar.gz", "tar.bz2", "tar.xz")) { "不支持的 TAR 格式：$format" }
        val parent = output.absoluteFile.parentFile ?: throw java.io.IOException("输出目录无效")
        require(parent.isDirectory && parent.canWrite()) { "输出目录不存在或不可写" }
        require(!output.exists() && !Files.isSymbolicLink(output.toPath())) { "目标文件已存在或路径不安全：${output.name}" }
        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        val entries = collectEntries(sources, isCancelled, output, partial)
        require(entries.isNotEmpty()) { "没有可写入的文件条目" }
        var total = 0L
        entries.forEach { entry ->
            if (!entry.directory) {
                ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "待压缩文件 ${entry.file.name}")
                ArchiveSafetyPolicy.validateDeclaredTotalSize(total, entry.size, "待创建 TAR")
                total += entry.size
            }
        }
        ArchiveSafetyPolicy.validateEntryCount(entries.size, "待创建 TAR")
        val ioBufferSize = ArchiveTurboPolicy.recommendedBufferBytes(entries.asSequence().filterNot { it.directory }.map { it.file }.asIterable(), bufferSize, com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024))
        var processed = 0L
        var lastProgressAt = System.nanoTime()
        fun report(name: String, force: Boolean = false) {
            val now = System.nanoTime()
            if (force || now - lastProgressAt >= 150_000_000L) {
                lastProgressAt = now
                onProgress(processed, total, name)
            }
        }
        var reusableSourceBuffer: ByteArray? = null
        val outputBufferSize = minOf(ioBufferSize, 1024 * 1024).coerceAtLeast(ArchiveTurboPolicy.MIN_IO_BUFFER_BYTES)
        try {
            FileOutputStream(partial).use { fileOutput ->
                BufferedOutputStream(fileOutput, outputBufferSize).use { raw ->
                    val compressed: OutputStream = when (format) {
                        // Explicitly select speed-first settings. Relying on the library
                        // defaults silently used DEFLATE's default level, BZIP2 level 9,
                        // and XZ preset 6 on Android builds.
                        "tar.gz" -> GzipCompressorOutputStream(raw, GzipParameters().apply {
                            // Use DEFLATE's fastest real compression level rather than level 0 (STORE).
                            // Level 0 makes .tar.gz nearly as large as the raw TAR; BEST_SPEED
                            // preserves a useful compression ratio without the cost of NORMAL.
                            // GzipParameters.bufferSize is read-only in the bundled
                            // Commons Compress version; buffering is applied to the
                            // underlying stream above instead.
                            setCompressionLevel(Deflater.BEST_SPEED)
                        })
                        // BZIP2 and XZ permit concatenated streams. On multi-core devices,
                        // encode fixed-size independent members on two bounded workers and
                        // write completed members in order. Single-core devices keep the
                        // original single-stream encoder to avoid reset/dispatch overhead.
                        "tar.bz2" -> ParallelArchiveCodecStreams.bzip2(raw, isCancelled)
                        "tar.xz" -> ParallelArchiveCodecStreams.xz(raw, isCancelled)
                        else -> raw
                    }
                    compressed.use { compressedOutput ->
                        TarArchiveOutputStream(compressedOutput, "UTF-8").use { tar ->
                            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                            tar.setAddPaxHeadersForNonAsciiNames(true)
                            try {
                                entries.forEach { item ->
                                    if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 创建已取消")
                                    verifyUnchanged(item)
                                    val tarEntry = TarArchiveEntry(item.name)
                                    tarEntry.setModTime(item.modified.coerceAtLeast(0L))
                                    if (item.directory) {
                                        tarEntry.size = 0L
                                        tar.putArchiveEntry(tarEntry)
                                        tar.closeArchiveEntry()
                                    } else {
                                        tarEntry.size = item.size
                                        tar.putArchiveEntry(tarEntry)
                                        var written = 0L
                                        fun writeChunk(bytes: ByteArray, count: Int) {
                                            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 创建已取消")
                                            if (count.toLong() > item.size - written) throw java.io.IOException("源文件在压缩期间增长：${item.file.name}")
                                            tar.write(bytes, 0, count)
                                            written = Math.addExact(written, count.toLong())
                                            processed = Math.addExact(processed, count.toLong())
                                            report(item.name)
                                        }
                                        if (item.size >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                            ArchiveReadPipeline.copy(item.file, ioBufferSize, {
                                                if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 创建已取消")
                                            }, ::writeChunk).also { written = it }
                                        } else {
                                            val readBuffer = reusableSourceBuffer
                                                ?: ByteArray(ioBufferSize).also { reusableSourceBuffer = it }
                                            Files.newInputStream(item.file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                                                while (true) {
                                                    if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 创建已取消")
                                                    val count = ArchiveReadPipeline.readChunk(input, readBuffer)
                                                    if (count < 0) break
                                                    writeChunk(readBuffer, count)
                                                }
                                            }
                                        }
                                        if (written != item.size) throw java.io.IOException("源文件在压缩期间发生变化：${item.file.name}")
                                        tar.closeArchiveEntry()
                                    }
                                    verifyUnchanged(item)
                                    report(item.name)
                                }
                                tar.finish()
                            } finally { reusableSourceBuffer?.fill(0) }
                        }
                    }
                }
            }
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 创建已取消")
            entries.filter { it.directory }.forEach(::verifyUnchanged)
            if (!partial.isFile || partial.length() <= 0L) throw java.io.IOException("TAR 临时归档为空")
            FileOutputStream(partial, true).use { it.fd.sync() }
            if (output.exists() || Files.isSymbolicLink(output.toPath())) throw java.io.IOException("目标文件已存在：${output.name}")
            Files.move(partial.toPath(), output.toPath())
            runCatching { report(output.name, true) }
            return Result(entries.size, total)
        } catch (error: Throwable) {
            runCatching { partial.delete() }
            throw error
        } finally {
            if (partial.exists()) runCatching { partial.delete() }
        }
    }


    private fun verifyUnchanged(entry: SourceEntry) {
        if (Files.isSymbolicLink(entry.file.toPath()) || entry.file.canonicalPath != entry.canonical ||
            entry.file.lastModified() != entry.modified ||
            (entry.directory && !entry.file.isDirectory) ||
            (!entry.directory && (!entry.file.isFile || entry.file.length() != entry.size))) {
            throw java.io.IOException("源文件或目录在压缩期间发生变化：${entry.file.name}")
        }
    }

    private fun collectEntries(sources: List<File>, isCancelled: () -> Boolean, outputFile: File, partial: File): List<SourceEntry> {
        val output = ArrayList<SourceEntry>()
        val seen = HashSet<String>()
        val fileNames = HashSet<String>()
        fun add(file: File, rawName: String, directory: Boolean) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 扫描已取消")
            val name = normalizeName(rawName, directory)
            val key = name.trimEnd('/').lowercase(Locale.ROOT)
            require(seen.add(key)) { "归档内存在重名条目：$name" }
            if (!directory) fileNames.add(key)
            val canonical = file.canonicalFile
            if (canonical == outputFile.canonicalFile || canonical == partial.canonicalFile) throw java.io.IOException("不能将 TAR 输出文件放入待压缩内容")
            if (directory && (outputFile.canonicalFile.toPath().startsWith(canonical.toPath()) || partial.canonicalFile.toPath().startsWith(canonical.toPath()))) {
                throw java.io.IOException("TAR 输出文件不能位于待压缩目录内部")
            }
            val length = if (directory) 0L else file.length()
            if (length < 0L) throw java.io.IOException("无法确定源文件大小：${file.name}")
            output.add(SourceEntry(file, name, directory, length, file.lastModified(), canonical.path))
            ArchiveSafetyPolicy.validateEntryCount(output.size, "待创建 TAR")
        }
        sources.forEach { source ->
            require(source.exists() && source.canRead()) { "源文件不存在或不可读：${source.name}" }
            require(!Files.isSymbolicLink(source.toPath())) { "不允许将符号链接加入归档：${source.name}" }
            val rootName = source.name.ifBlank { "root" }
            if (source.isFile) {
                add(source, rootName, false)
            } else {
                add(source, "$rootName/", true)
                Files.walkFileTree(source.toPath(), emptySet(), 128, object : SimpleFileVisitor<java.nio.file.Path>() {
                    override fun preVisitDirectory(dir: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 扫描已取消")
                        if (Files.isSymbolicLink(dir)) throw java.io.IOException("目录包含符号链接：$dir")
                        if (dir != source.toPath()) {
                            val relative = source.toPath().relativize(dir).joinToString("/")
                            add(dir.toFile(), "$rootName/$relative/", true)
                        }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (Files.isSymbolicLink(file) || !attrs.isRegularFile) throw java.io.IOException("不支持的文件类型：$file")
                        val relative = source.toPath().relativize(file).joinToString("/")
                        add(file.toFile(), "$rootName/$relative", false)
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        }
        // Check each path's ancestors rather than comparing every file against
        // every directory. This also detects a file used as another file's parent.
        for (path in seen) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 扫描已取消")
            var separator = path.indexOf('/')
            while (separator >= 0) {
                require(path.substring(0, separator) !in fileNames) { "文件与目录路径冲突：$path" }
                separator = path.indexOf('/', separator + 1)
            }
        }
        return output
    }

    private fun normalizeName(raw: String, directory: Boolean): String {
        val name = raw.replace('\\', '/').trimStart('/')
        require(name.isNotBlank() && '\u0000' !in name) { "归档条目名称无效" }
        val segments = name.trimEnd('/').split('/')
        require(segments.none { it.isBlank() || it == "." || it == ".." }) { "归档条目包含不安全路径：$raw" }
        return if (directory) name.trimEnd('/') + "/" else name.trimEnd('/')
    }
}
