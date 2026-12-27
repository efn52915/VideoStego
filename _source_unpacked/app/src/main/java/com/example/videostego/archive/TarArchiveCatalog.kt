package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream

/**
 * Bounded, cancellable TAR-family directory scan shared by archive browsing.
 *
 * The decoder owns the raw stream. If decoder construction fails, the raw stream is
 * closed immediately; after construction, nested use blocks close both TAR and codec
 * layers even when scanning, validation, or cancellation fails.
 */
internal object TarArchiveCatalog {
    @Throws(IOException::class, InterruptedException::class)
    fun list(
        archive: File,
        bufferSize: Int,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): List<Triple<String, Boolean, Long>> {
        if (!archive.isFile || !archive.canRead()) throw IOException("TAR 文件不可读取")
        val safeBufferSize = bufferSize.coerceIn(16 * 1024, 1024 * 1024)
        val raw = BufferedInputStream(FileInputStream(archive), safeBufferSize)
        val decoded = openDecodedInput(raw, archive.name, safeBufferSize)
        val entries = ArrayList<Triple<String, Boolean, Long>>()
        decoded.use { stream ->
            // Keep the codec open after the TAR end marker so its footer/checksum is
            // consumed and validated before the browser reports a successful listing.
            val nonClosing = object : FilterInputStream(stream) {
                override fun close() {}
            }
            TarArchiveInputStream(nonClosing).use { tar ->
                val buffer = ByteArray(safeBufferSize)
                var expandedBytes = 0L
                var entry = tar.nextTarEntry
                while (entry != null) {
                    checkCancelled(isCancelled)
                    ArchiveSafetyPolicy.validateEntryCount(entries.size + 1, "TAR 目录")
                    ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "TAR 条目")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(expandedBytes, entry.size, "TAR 压缩包")
                    var entryBytes = 0L
                    while (true) {
                        checkCancelled(isCancelled)
                        val count = tar.read(buffer)
                        if (count < 0) break
                        ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, expandedBytes, count)
                        entryBytes = Math.addExact(entryBytes, count.toLong())
                        expandedBytes = Math.addExact(expandedBytes, count.toLong())
                    }
                    if (entry.size >= 0L && entryBytes != entry.size) {
                        throw IOException("TAR 条目数据长度不匹配：${entry.name}")
                    }
                    entries.add(Triple(entry.name, entry.isDirectory, entry.size.coerceAtLeast(0L)))
                    entry = tar.nextTarEntry
                }
            }
            // TAR end markers may precede the compressed stream footer. Drain the
            // remaining decoded bytes to validate GZIP/BZIP2/XZ integrity and bound
            // any trailing expanded data rather than silently accepting a bad trailer.
            val drainBuffer = ByteArray(safeBufferSize)
            var trailingBytes = 0L
            while (true) {
                checkCancelled(isCancelled)
                val count = stream.read(drainBuffer)
                if (count < 0) break
                val consumed = Math.addExact(expandedBytes, trailingBytes)
                if (count.toLong() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES - consumed) {
                    throw IOException("TAR 压缩流尾部展开数据超过安全上限")
                }
                trailingBytes = Math.addExact(trailingBytes, count.toLong())
            }
        }
        return entries
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("TAR 目录扫描已取消")
    }

    internal fun openDecodedInput(raw: InputStream, fileName: String, bufferSize: Int): InputStream {
        val lower = fileName.lowercase(Locale.ROOT)
        return try {
            when {
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ->
                    GZIPInputStream(raw, bufferSize.coerceAtLeast(512))
                lower.endsWith(".tar.bz2") || lower.endsWith(".tbz") || lower.endsWith(".tbz2") ->
                    BZip2CompressorInputStream(raw, true)
                lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> XZInputStream(raw)
                lower.endsWith(".tar") -> raw
                else -> throw IllegalArgumentException("不支持的 TAR 压缩格式")
            }
        } catch (error: Throwable) {
            runCatching { raw.close() }
            throw error
        }
    }
}
