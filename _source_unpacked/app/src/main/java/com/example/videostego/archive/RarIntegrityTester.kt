package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.github.junrar.Archive
import java.io.File
import java.io.IOException

/** Reads every RAR member to EOF; Junrar reports CRC/decompression failures through the stream. */
internal object RarIntegrityTester {
    data class Result(val entryCount: Int, val bytesRead: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun test(file: File, password: CharArray, onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        // Junrar's public Archive API accepts String only. Keep the unavoidable
        // conversion inside this narrow adapter instead of spreading password Strings
        // through task orchestration code.
        val passwordText = password.concatToString()
        return try {
            test(file, passwordText, onProgress)
        } finally {
            password.fill('\u0000')
        }
    }

    @Throws(IOException::class, InterruptedException::class)
    fun test(file: File, password: String = "", onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        if (!file.isFile || !file.canRead()) throw IOException("RAR 文件不可读取")
        var count = 0
        var bytesRead = 0L
        Archive(file, password).use { archive ->
            val headers = archive.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "RAR 压缩包")
            val pathGuard = ZipSelectionPolicy.EntryPathGuard()
            val buffer = ByteArray(1024 * 1024)
            for (header in headers) {
                pathGuard.reserve(ZipSelectionPolicy.safeRelativePath(header.fileName, header.isDirectory), header.isDirectory)
                if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 RAR 完整性测试")
                count++
                if (!header.isDirectory) {
                    val declared = header.fullUnpackSize
                    ArchiveSafetyPolicy.validateDeclaredSize(declared, "RAR 条目")
                    var entryBytes = 0L
                    var lastProgressBytes = bytesRead
                    archive.getInputStream(header).use { input ->
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 RAR 完整性测试")
                            val n = input.read(buffer)
                            if (n < 0) break
                            ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, bytesRead, n)
                            entryBytes += n.toLong()
                            bytesRead += n.toLong()
                            if (bytesRead - lastProgressBytes >= 4L * 1024L * 1024L) {
                                onProgress(count, headers.size, bytesRead, header.fileName)
                                lastProgressBytes = bytesRead
                            }
                        }
                    }
                    if (declared >= 0L && entryBytes != declared) throw IOException("条目长度校验失败：${header.fileName}")
                }
                onProgress(count, headers.size, bytesRead, header.fileName)
            }
        }
        return Result(count, bytesRead)
    }
}
