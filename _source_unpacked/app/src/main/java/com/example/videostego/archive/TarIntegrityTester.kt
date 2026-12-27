package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.GZIPInputStream

/** Reads all TAR members and drains the outer stream so gzip/bzip2/xz trailers are verified. */
internal object TarIntegrityTester {
    data class Result(val entryCount: Int, val bytesRead: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun test(
        file: File,
        bufferSize: Int = 1024 * 1024,
        onProgress: (Int, Long, String) -> Unit = { _, _, _ -> },
        format: String? = null
    ): Result {
        if (!file.isFile || !file.canRead()) throw IOException("TAR 文件不可读取")
        val size = bufferSize.coerceIn(64 * 1024, 4 * 1024 * 1024)
        val lower = (format ?: file.name).lowercase(Locale.ROOT).removePrefix(".")
        val raw = BufferedInputStream(FileInputStream(file), size)
        val decoded: java.io.InputStream = try {
            when {
                lower == "tar.gz" || lower.endsWith(".tar.gz") || lower == "tgz" || lower.endsWith(".tgz") -> GZIPInputStream(raw, size)
                lower == "tar.bz2" || lower.endsWith(".tar.bz2") || lower == "tbz" || lower.endsWith(".tbz") || lower == "tbz2" || lower.endsWith(".tbz2") -> BZip2CompressorInputStream(raw, true)
                lower == "tar.xz" || lower.endsWith(".tar.xz") || lower == "txz" || lower.endsWith(".txz") -> XZInputStream(raw)
                lower == "tar" || lower.endsWith(".tar") -> raw
                else -> throw IOException("不支持的 TAR 格式")
            }
        } catch (e: Exception) {
            try { raw.close() } catch (_: Exception) {}
            throw e
        }
        var entries = 0
        var bytesRead = 0L
        var lastReportAt = System.nanoTime()
        decoded.use { outer ->
            // TAR's end-of-archive marker can precede the compressed stream footer. Keep the
            // decompressor open after the TAR reader closes, then consume the remaining bytes.
            val nonClosing = object : FilterInputStream(outer) { override fun close() {} }
            TarArchiveInputStream(nonClosing).use { tar ->
                val buffer = ByteArray(size)
                var entry = tar.nextTarEntry
                while (entry != null) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 TAR 完整性测试")
                    ArchiveSafetyPolicy.validateEntryCount(++entries, "TAR 压缩包")
                    if (!entry.isDirectory) {
                        ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "TAR 条目")
                        var entryBytes = 0L
                        var lastProgressBytes = bytesRead
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 TAR 完整性测试")
                            val count = ArchiveReadPipeline.readChunk(tar, buffer)
                            if (count < 0) break
                            ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, bytesRead, count)
                            entryBytes += count.toLong()
                            bytesRead += count.toLong()
                            if (bytesRead - lastProgressBytes >= 4L * 1024L * 1024L && System.nanoTime() - lastReportAt >= 150_000_000L) {
                                onProgress(entries, bytesRead, entry.name)
                                lastProgressBytes = bytesRead
                                lastReportAt = System.nanoTime()
                            }
                        }
                        if (entry.size >= 0L && entryBytes != entry.size) throw IOException("条目长度校验失败：${entry.name}")
                    }
                    val now = System.nanoTime()
                    if (now - lastReportAt >= 150_000_000L) {
                        lastReportAt = now
                        onProgress(entries, bytesRead, entry.name)
                    }
                    entry = tar.nextTarEntry
                }
            }
            val drainBuffer = ByteArray(size)
            var trailingBytes = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 TAR 完整性测试")
                val count = ArchiveReadPipeline.readChunk(outer, drainBuffer)
                if (count < 0) break
                val totalConsumed = bytesRead + trailingBytes
                if (count.toLong() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES - totalConsumed) {
                    throw IOException("TAR 压缩流尾部展开数据超过安全上限")
                }
                trailingBytes += count.toLong()
            }
        }
        onProgress(entries, bytesRead, file.name)
        return Result(entries, bytesRead)
    }
}
