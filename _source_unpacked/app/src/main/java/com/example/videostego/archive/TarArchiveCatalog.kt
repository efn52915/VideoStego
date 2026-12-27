package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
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
        decoded.use { stream ->
            TarArchiveInputStream(stream).use { tar ->
                val entries = ArrayList<Triple<String, Boolean, Long>>()
                var declaredBytes = 0L
                var entry = tar.nextTarEntry
                while (entry != null) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        throw InterruptedException("TAR 目录扫描已取消")
                    }
                    ArchiveSafetyPolicy.validateEntryCount(entries.size + 1, "TAR 目录")
                    if (entry.isFile) {
                        ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "TAR 条目")
                        ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredBytes, entry.size, "TAR 压缩包")
                        declaredBytes = Math.addExact(declaredBytes, entry.size)
                    }
                    entries.add(Triple(entry.name, entry.isDirectory, entry.size.coerceAtLeast(0L)))
                    entry = tar.nextTarEntry
                }
                return entries
            }
        }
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
