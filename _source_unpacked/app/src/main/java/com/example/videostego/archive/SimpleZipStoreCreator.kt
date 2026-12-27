package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.nio.file.Files
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Password-free streaming ZIP using JDK ZipOutputStream.
 * Uses DEFLATED + NO_COMPRESSION so CRC/size are written with a data descriptor;
 * source bytes are read once and progress starts during the actual write, not a CRC pre-scan.
 */
internal object SimpleZipStoreCreator {
    data class Result(val entryCount: Int, val totalBytes: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun create(
        output: File,
        sources: List<File>,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): Result = createWithProgress(output, sources, null, null, onProgress)

    @Throws(IOException::class, InterruptedException::class)
    fun createWithProgress(
        output: File,
        sources: List<File>,
        estimatedTotalBytes: Long?,
        onByteProgress: ((Long, Long, Int, String) -> Unit)?,
        onProgress: (Int, String) -> Unit
    ): Result {
        if (sources.isEmpty()) throw IOException("没有选择待压缩项目")
        if (output.exists()) throw IOException("输出文件已存在：${output.name}")
        val parent = output.absoluteFile.parentFile ?: throw IOException("输出目录无效")
        if (!parent.isDirectory) throw IOException("输出目录不是文件夹")

        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        if (partial.exists()) partial.delete()

        // Do not pre-read file contents to calculate CRC. JDK DEFLATED entries
        // support streaming CRC/size via a data descriptor, avoiding a full extra pass.
        var estimatedTotal = estimatedTotalBytes?.coerceAtLeast(0L) ?: 0L
        var estimateKnown = estimatedTotalBytes != null
        if (!estimateKnown) {
            sources.forEach { source ->
                when {
                    source.isFile -> estimatedTotal = safeAdd(estimatedTotal, source.length().coerceAtLeast(0L))
                    source.isDirectory -> estimateKnown = false
                    else -> throw IOException("不支持的文件类型：${source.name}")
                }
            }
        }

        onProgress(0, "正在打开压缩流：${output.name}")

        var entryCount = 0
        var writtenBytes = 0L
        var outputPublished = false
        var lastReportAt = 0L
        var lastPct = -1
        val roots = HashSet<String>()
        val guard = ZipSelectionPolicy.EntryPathGuard()
        val buffer = ByteArray(IO_BUFFER_SIZE)

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(partial), IO_BUFFER_SIZE)).use { zip ->
                zip.setMethod(ZipEntry.DEFLATED)
                zip.setLevel(Deflater.NO_COMPRESSION)

                fun report(pct: Int, detail: String, force: Boolean = false, doneBytes: Long = writtenBytes) {
                    val now = System.currentTimeMillis()
                    val p = if (pct <= 0) 0 else pct.coerceIn(1, 99)
                    if (!force && p == lastPct && now - lastReportAt < PROGRESS_INTERVAL_MS) return
                    lastPct = p
                    lastReportAt = now
                    onProgress(p, detail)
                    if (estimateKnown) onByteProgress?.invoke(doneBytes.coerceIn(0L, estimatedTotal), estimatedTotal, p, detail)
                }

                fun addFile(file: File, entryName: String) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 创建已取消")
                    if (!file.isFile) throw IOException("不是文件：${file.name}")
                    val length = file.length().coerceAtLeast(0L)
                    ArchiveSafetyPolicy.validateDeclaredSize(length, "待压缩文件")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(writtenBytes, length, "待创建 ZIP")
                    ArchiveSafetyPolicy.validateEntryCount(entryCount + 1, "待创建 ZIP")
                    val safe = ZipSelectionPolicy.safeRelativePathForCreate(entryName, false)
                    guard.reserve(safe, false)

                    val entry = ZipEntry(safe).apply {
                        method = ZipEntry.DEFLATED
                        time = file.lastModified()
                    }
                    zip.putNextEntry(entry)
                    var copied = 0L
                    BufferedInputStream(FileInputStream(file), IO_BUFFER_SIZE).use { input ->
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 创建已取消")
                            val n = input.read(buffer)
                            if (n < 0) break
                            // The read buffer can cover a whole small file, so write and report
                            // in bounded slices; otherwise files below the buffer size never
                            // publish intermediate byte progress.
                            var offset = 0
                            while (offset < n) {
                                val slice = minOf(n - offset, PROGRESS_CHUNK_BYTES)
                                zip.write(buffer, offset, slice)
                                offset += slice
                                copied += slice.toLong()
                                val overall = writtenBytes + copied
                                val pct = if (estimateKnown && estimatedTotal > 0L) {
                                    ((overall.coerceAtMost(estimatedTotal).toDouble() / estimatedTotal) * 100.0)
                                        .toInt().coerceIn(1, 99)
                                } else 0
                                report(
                                    pct,
                                    "存储 ${file.name} · ${fmt(copied)}${if (length > 0L) "/${fmt(length)}" else ""}",
                                    doneBytes = overall
                                )
                            }
                        }
                    }
                    zip.closeEntry()
                    if (length > 0L && copied != length) {
                        throw IOException("源文件被截断：${file.name}")
                    }
                    writtenBytes += copied
                    entryCount++
                }

                fun addDir(entryName: String) {
                    ArchiveSafetyPolicy.validateEntryCount(entryCount + 1, "待创建 ZIP")
                    val safe = ZipSelectionPolicy.safeRelativePathForCreate(entryName, true)
                    guard.reserve(safe, true)
                    val entry = ZipEntry("$safe/").apply {
                        method = ZipEntry.STORED
                        size = 0L
                        compressedSize = 0L
                        crc = 0L
                    }
                    zip.putNextEntry(entry)
                    zip.closeEntry()
                    entryCount++
                }

                fun walk(file: File, name: String, depth: Int) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 创建已取消")
                    if (depth > 128) throw IOException("目录过深：${file.name}")
                    if (Files.isSymbolicLink(file.toPath())) throw IOException("不允许压缩符号链接：${file.name}")
                    when {
                        file.isDirectory -> {
                            addDir(name)
                            try {
                                Files.newDirectoryStream(file.toPath()).use { children ->
                                    for (child in children) {
                                        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 创建已取消")
                                        walk(child.toFile(), "$name/${child.fileName}", depth + 1)
                                    }
                                }
                            } catch (error: InterruptedException) {
                                throw error
                            } catch (error: IOException) {
                                throw error
                            } catch (error: Exception) {
                                throw IOException("无法读取目录：${file.name}", error)
                            }
                        }
                        file.isFile -> addFile(file, name)
                        else -> throw IOException("不支持的类型：${file.name}")
                    }
                }

                sources.forEach { source ->
                    val root = source.name
                    if (!roots.add(root.lowercase(Locale.ROOT))) {
                        throw IOException("同名冲突：$root")
                    }
                    walk(source, root, 0)
                }
                if (entryCount == 0) throw IOException("没有可压缩内容")
                onProgress(99, "正在关闭压缩包…")
            }

            if (!partial.isFile || partial.length() <= 0L) {
                throw IOException("压缩结果为空")
            }
            // Both files are in the same parent directory: publish with a no-replace
            // filesystem move. Never fall back to FileOutputStream(target), which can
            // truncate a concurrently-created destination.
            Files.move(partial.toPath(), output.toPath())
            outputPublished = true
            onProgress(100, "ZIP 创建完成")
            if (estimateKnown && estimatedTotal > 0L) onByteProgress?.invoke(estimatedTotal, estimatedTotal, 100, "ZIP 创建完成")
            return Result(entryCount, writtenBytes)
        } catch (error: Exception) {
            runCatching { partial.delete() }
            if (outputPublished) runCatching { output.delete() }
            throw error
        }
    }

    private fun fmt(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = -1
        while (v >= 1024.0 && i < units.lastIndex) {
            v /= 1024.0
            i++
        }
        return if (i < 0) "$bytes B" else String.format(Locale.US, "%.1f %s", v, units[i])
    }

    private val IO_BUFFER_SIZE get() = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(16 * 1024 * 1024)
    private const val PROGRESS_INTERVAL_MS = 100L
    private const val PROGRESS_CHUNK_BYTES = 1024 * 1024

    private fun safeAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
}
