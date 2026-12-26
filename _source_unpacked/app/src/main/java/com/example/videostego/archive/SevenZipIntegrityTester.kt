package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.IOException
import java.util.zip.CRC32

/** Sequentially reads all 7Z members and verifies declared lengths and CRC values. */
internal object SevenZipIntegrityTester {
    data class Result(val entryCount: Int, val bytesRead: Long, val crcChecks: Int)

    @Throws(IOException::class, InterruptedException::class)
    fun test(file: File, password: String = "", onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        val chars = password.toCharArray()
        return try { test(file, chars, onProgress) } finally { chars.fill('\u0000') }
    }

    /** Preferred overload: callers holding a decrypted password can avoid creating an
     * additional long-lived immutable String just to open a 7Z archive. */
    @Throws(IOException::class, InterruptedException::class)
    fun test(file: File, password: CharArray, onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        if (!file.isFile || !file.canRead()) throw IOException("7Z 文件不可读取")
        val localPassword = password.takeIf { it.isNotEmpty() }?.copyOf()
        val archive = if (file.name.endsWith(".7z.001", true)) {
            val channel = SevenZipMultiVolumeChannel.open(file)
            try {
                val builder = SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setMaxMemoryLimitKb(128 * 1024)
                if (localPassword != null) builder.setPassword(localPassword)
                builder.get()
            } catch (e: Exception) {
                runCatching { channel.close() }
                throw e
            } finally {
                localPassword?.fill('\u0000')
            }
        } else if (localPassword == null) {
            SevenZFile(file)
        } else {
            try { SevenZFile(file, localPassword) } finally { localPassword.fill('\u0000') }
        }
        return test(archive, onProgress)
    }

    @Throws(IOException::class, InterruptedException::class)
    fun test(archive: SevenZFile, onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }): Result {
        var count = 0
        var bytesRead = 0L
        var crcChecks = 0
        archive.use { reader ->
            val buffer = ByteArray(1024 * 1024)
            var entry = reader.nextEntry
            while (entry != null) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 7Z 完整性测试")
                count++
                ArchiveSafetyPolicy.validateEntryCount(count, "7Z 压缩包")
                if (!entry.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 条目")
                    val crc = CRC32()
                    var entryBytes = 0L
                    var lastProgressBytes = bytesRead
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("用户取消了 7Z 完整性测试")
                        val n = reader.read(buffer).let { bulk ->
                            if (bulk != 0) bulk else reader.read().let { single ->
                                if (single < 0) -1 else { buffer[0] = single.toByte(); 1 }
                            }
                        }
                        if (n < 0) break
                        ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, bytesRead, n)
                        entryBytes += n.toLong()
                        bytesRead += n.toLong()
                        crc.update(buffer, 0, n)
                        if (bytesRead - lastProgressBytes >= 4L * 1024L * 1024L) {
                            onProgress(count, -1, bytesRead, entry.name)
                            lastProgressBytes = bytesRead
                        }
                    }
                    if (entry.size >= 0L && entryBytes != entry.size) throw IOException("条目长度校验失败：${entry.name}")
                    if (entry.hasCrc) {
                        if (crc.value != entry.crcValue) throw IOException("CRC 校验失败：${entry.name}")
                        crcChecks++
                    }
                }
                onProgress(count, -1, bytesRead, entry.name)
                entry = reader.nextEntry
            }
        }
        return Result(count, bytesRead, crcChecks)
    }
}
