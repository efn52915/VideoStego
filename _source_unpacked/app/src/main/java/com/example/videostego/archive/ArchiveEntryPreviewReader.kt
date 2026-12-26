package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.github.junrar.Archive
import com.github.junrar.rarfile.HostSystem
import com.github.junrar.rarfile.rar5.Rar5RedirType
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** Bounded, read-only previews for archive formats that do not expose random-access entry streams. */
internal object ArchiveEntryPreviewReader {
    const val DEFAULT_MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_SCAN_BYTES = 256L * 1024L * 1024L

    fun readRar(file: File, entryName: String, password: String = "", maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray {
        validateArchive(file)
        val wanted = normalizeRequested(entryName)
        Archive(file, password).use { archive ->
            val headers = archive.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "RAR 预览")
            val header = headers.firstOrNull { normalizeRequested(it.fileName) == wanted }
                ?: throw IOException("找不到 RAR 条目")
            if (header.isDirectory) throw IOException("文件夹不能预览")
            val redirection = header.redirection
            if (redirection != null && redirection.type != Rar5RedirType.NONE) {
                throw SecurityException("不支持预览 RAR 链接或重定向条目")
            }
            if (header.hostOS == HostSystem.unix) {
                val mode = header.fileAttr and 0xF000
                if (mode != 0 && mode != 0x8000) throw SecurityException("不支持预览 RAR 特殊文件")
            }
            val declared = header.fullUnpackSize
            validatePreviewSize(declared, maxBytes, "RAR")
            val output = ByteArrayOutputStream(minOf(declared.coerceAtLeast(0L).toInt(), maxBytes))
            archive.getInputStream(header).use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("预览已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() > maxBytes - count) throw IOException("预览内容超过 ${maxBytes / 1024} KB 限制")
                    output.write(buffer, 0, count)
                }
            }
            if (declared >= 0L && output.size().toLong() != declared) throw IOException("RAR 条目长度不匹配")
            return output.toByteArray()
        }
    }

    fun readSevenZip(file: File, entryName: String, password: String = "", maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray {
        validateArchive(file)
        val wanted = normalizeRequested(entryName)
        val secret = password.takeIf { it.isNotEmpty() }?.toCharArray()
        try {
            val archive = if (secret == null) SevenZFile(file) else SevenZFile(file, secret)
            archive.use { seven ->
                val buffer = ByteArray(32 * 1024)
                var scanned = 0L
                var count = 0
                var entry = seven.nextEntry
                while (entry != null) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("预览已取消")
                    ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 预览")
                    val safeName = ZipSelectionPolicy.safeRelativePath(entry.name, entry.isDirectory)
                    if (entry.isDirectory) {
                        if (safeName == wanted) throw IOException("文件夹不能预览")
                    } else {
                        validatePreviewSize(entry.size, maxBytes, "7Z")
                        val output = if (safeName == wanted) ByteArrayOutputStream(minOf(entry.size.coerceAtLeast(0L).toInt(), maxBytes)) else null
                        var entryBytes = 0L
                        while (true) {
                            val read = seven.read(buffer)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            if (output == null) {
                                scanned += read.toLong()
                                if (scanned > MAX_SCAN_BYTES) throw IOException("7Z 条目前置数据过大，已停止预览扫描")
                            } else {
                                if (output.size() > maxBytes - read) throw IOException("预览内容超过 ${maxBytes / 1024} KB 限制")
                                output.write(buffer, 0, read)
                            }
                        }
                        if (entry.size >= 0L && entryBytes != entry.size) throw IOException("7Z 条目长度不匹配：${entry.name}")
                        if (output != null) return output.toByteArray()
                    }
                    entry = seven.nextEntry
                }
            }
            throw IOException("找不到 7Z 条目")
        } finally {
            secret?.fill('\u0000')
        }
    }

    fun readTar(file: File, entryName: String, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray {
        validateArchive(file)
        val wanted = normalizeRequested(entryName)
        val lower = file.name.lowercase()
        val bufferSize = 64 * 1024
        val raw = BufferedInputStream(FileInputStream(file), bufferSize)
        val decoded = try {
            when {
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> GZIPInputStream(raw, bufferSize)
                lower.endsWith(".tar.bz2") || lower.endsWith(".tbz") || lower.endsWith(".tbz2") -> BZip2CompressorInputStream(raw, true)
                lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> XZInputStream(raw)
                lower.endsWith(".tar") -> raw
                else -> throw IOException("不支持的 TAR 格式")
            }
        } catch (error: Exception) {
            runCatching { raw.close() }
            throw error
        }
        decoded.use { decompressed ->
            TarArchiveInputStream(decompressed).use { tar ->
                val buffer = ByteArray(32 * 1024)
                var scanned = 0L
                var count = 0
                var entry = tar.nextTarEntry
                while (entry != null) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("预览已取消")
                    ArchiveSafetyPolicy.validateEntryCount(++count, "TAR 预览")
                    val safeName = ZipSelectionPolicy.safeRelativePath(entry.name, entry.isDirectory)
                    if (entry.isSymbolicLink || entry.isLink || (!entry.isDirectory && !entry.isFile)) {
                        throw SecurityException("不支持预览 TAR 链接或特殊文件")
                    }
                    if (entry.isDirectory) {
                        if (safeName == wanted) throw IOException("文件夹不能预览")
                    } else {
                        validatePreviewSize(entry.size, maxBytes, "TAR")
                        val output = if (safeName == wanted) ByteArrayOutputStream(minOf(entry.size.toInt(), maxBytes)) else null
                        var entryBytes = 0L
                        while (true) {
                            val read = tar.read(buffer)
                            if (read < 0) break
                            entryBytes += read.toLong()
                            if (output == null) {
                                scanned += read.toLong()
                                if (scanned > MAX_SCAN_BYTES) throw IOException("TAR 条目前置数据过大，已停止预览扫描")
                            } else {
                                if (output.size() > maxBytes - read) throw IOException("预览内容超过 ${maxBytes / 1024} KB 限制")
                                output.write(buffer, 0, read)
                            }
                        }
                        if (entryBytes != entry.size) throw IOException("TAR 条目长度不匹配：${entry.name}")
                        if (output != null) return output.toByteArray()
                    }
                    entry = tar.nextTarEntry
                }
            }
        }
        throw IOException("找不到 TAR 条目")
    }

    private fun validateArchive(file: File) {
        if (!file.isFile || !file.canRead() || java.nio.file.Files.isSymbolicLink(file.toPath())) {
            throw IOException("压缩包不可读取或路径不安全")
        }
    }

    private fun normalizeRequested(path: String): String =
        ZipSelectionPolicy.safeRelativePath(path, path.endsWith('/'))

    private fun validatePreviewSize(size: Long, maxBytes: Int, format: String) {
        if (size < 0L || size > maxBytes.toLong()) {
            throw IOException("$format 条目过大（预览上限 ${maxBytes / 1024} KB），请先解压后查看")
        }
    }
}
