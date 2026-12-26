package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import java.util.zip.CRC32

/** Reads every non-directory ZIP entry completely so the ZIP engine can verify its CRC. */
object ZipIntegrityTester {
    data class Result(val entryCount: Int, val bytesRead: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun test(file: File, onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        if (!file.isFile || !file.canRead()) throw IOException("ZIP 文件不可读取")
        var count = 0
        var bytesRead = 0L
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            val buffer = ByteArray(1024 * 1024)
            while (entries.hasMoreElements()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了完整性测试")
                val entry = entries.nextElement()
                count++
                ArchiveSafetyPolicy.validateEntryCount(count, "ZIP 压缩包")
                ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "ZIP 条目")
                if (!entry.isDirectory) {
                    val crc = CRC32()
                    zip.getInputStream(entry).use { input ->
                        var entryBytes = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了完整性测试")
                            val n = input.read(buffer)
                            if (n < 0) break
                            crc.update(buffer, 0, n)
                            entryBytes += n.toLong()
                            bytesRead += n.toLong()
                            if (entryBytes > ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES ||
                                bytesRead > ArchiveSafetyPolicy.MAX_TOTAL_BYTES) {
                                throw IOException("ZIP 展开数据超过安全测试上限")
                            }
                        }
                    }
                    if (entry.crc >= 0L && crc.value != entry.crc) {
                        throw IOException("CRC 校验失败：${entry.name}")
                    }
                }
                onProgress(count, zip.size(), bytesRead, entry.name)
            }
        }
        return Result(count, bytesRead)
    }
}
