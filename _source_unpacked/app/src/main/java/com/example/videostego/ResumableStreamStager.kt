package com.example.videostego

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Resumable staging for sequential sources (for example SAF document streams).
 * A resumed source is reopened from byte zero and its persisted prefix is compared
 * byte-for-byte before appending. No seek/skip capability is assumed from the provider.
 */
internal object ResumableStreamStager {
    private const val MAGIC = 0x5354524D // STRM
    private const val VERSION = 1
    private const val CHECKPOINT_BYTES = 8L * 1024L * 1024L

    fun copy(
        root: File,
        identity: ByteArray,
        displayName: String,
        expectedSize: Long?,
        bufferSize: Int,
        openSource: () -> InputStream,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): File {
        require(identity.size == 32) { "source identity must be SHA-256" }
        if (Files.isSymbolicLink(root.toPath())) throw IOException("持久化输入目录不能是符号链接")
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建持久化输入目录")
        if (!root.isDirectory) throw IOException("持久化输入路径不是目录")
        val token = identity.take(12).joinToString("") { "%02x".format(it) }
        val safeName = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(120).ifBlank { "saf_input" }
        val base = "saf_${token}_$safeName"
        val destination = File(root, base)
        val part = File(root, ".$base.part")
        val journal = File(root, ".$base.resume")
        if (Files.isSymbolicLink(destination.toPath()) || Files.isSymbolicLink(part.toPath()) ||
            Files.isSymbolicLink(journal.toPath())) throw IOException("持久化输入路径不安全")
        val buffer = ByteArray(bufferSize.coerceIn(8 * 1024, 1024 * 1024))

        fun checkCancelled() {
            if (cancelled() || Thread.currentThread().isInterrupted) {
                throw CancellationException("SAF 文件导入已取消；已保存的检查点会保留")
            }
        }

        fun digest(file: File): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                while (true) {
                    checkCancelled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) md.update(buffer, 0, n)
                }
            }
            return md.digest()
        }

        fun sameAsSource(file: File): Boolean {
            if (!file.isFile || (expectedSize != null && file.length() != expectedSize)) return false
            val sourceDigest = MessageDigest.getInstance("SHA-256")
            openSource().use { input ->
                while (true) {
                    checkCancelled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) sourceDigest.update(buffer, 0, n)
                }
            }
            return MessageDigest.isEqual(sourceDigest.digest(), digest(file))
        }

        // Recover the narrow crash window after part -> destination rename.
        if (destination.isFile) {
            if (sameAsSource(destination)) {
                journal.delete()
                part.delete()
                return destination
            }
            if (!destination.delete()) throw IOException("无法清理来源已变化的旧导入文件")
        }

        val state = loadJournal(journal, identity, expectedSize)
        var offset = state ?: 0L
        if (!part.isFile || part.length() < offset) {
            offset = 0L
            if (part.exists() && !part.delete()) throw IOException("无法重置 SAF 导入暂存文件")
        }
        if (expectedSize != null && offset > expectedSize) offset = 0L
        if (part.isFile && part.length() > offset) {
            RandomAccessFile(part, "rw").use { it.setLength(offset) }
        }

        // Persist an offset-zero checkpoint before the first read. This makes even an
        // early interruption distinguishable from an abandoned arbitrary .part file.
        saveJournal(journal, identity, expectedSize, offset)

        // Hash the exact source bytes as they are consumed. On resume, the already
        // committed prefix is hashed during the mandatory byte-for-byte comparison;
        // the remaining bytes are hashed in the write loop. This avoids reopening and
        // rereading both multi-GB source and staging file after every successful import.
        val importedDigest = MessageDigest.getInstance("SHA-256")
        var source = openSource()
        try {
            if (offset > 0L) {
                var compared = 0L
                FileInputStream(part).use { saved ->
                    while (compared < offset) {
                        checkCancelled()
                        val wanted = minOf(buffer.size.toLong(), offset - compared).toInt()
                        val sourceCount = readAtMost(source, buffer, wanted)
                        if (sourceCount <= 0) break
                        val savedBuffer = ByteArray(sourceCount)
                        var savedRead = 0
                        while (savedRead < sourceCount) {
                            val n = saved.read(savedBuffer, savedRead, sourceCount - savedRead)
                            if (n < 0) break
                            if (n > 0) savedRead += n
                        }
                        if (savedRead != sourceCount || !buffer.copyOf(sourceCount).contentEquals(savedBuffer)) break
                        importedDigest.update(buffer, 0, sourceCount)
                        compared += sourceCount
                    }
                }
                if (compared != offset) {
                    source.close()
                    source = openSource()
                    importedDigest.reset()
                    offset = 0L
                    RandomAccessFile(part, "rw").use { it.setLength(0L) }
                    saveJournal(journal, identity, expectedSize, 0L)
                }
            }

            RandomAccessFile(part, "rw").use { output ->
                output.setLength(offset)
                output.seek(offset)
                var lastCheckpoint = offset
                while (true) {
                    checkCancelled()
                    val n = source.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    output.write(buffer, 0, n)
                    importedDigest.update(buffer, 0, n)
                    offset += n
                    if (expectedSize != null && offset > expectedSize) {
                        throw IOException("SAF 来源实际长度超过提供方声明的大小")
                    }
                    if (offset - lastCheckpoint >= CHECKPOINT_BYTES) {
                        output.fd.sync()
                        saveJournal(journal, identity, expectedSize, offset)
                        lastCheckpoint = offset
                    }
                }
                output.fd.sync()
            }
        } finally {
            runCatching { source.close() }
        }

        checkCancelled()
        if (expectedSize != null && part.length() != expectedSize) {
            throw IOException("SAF 来源长度变化或读取不完整：${part.length()} / $expectedSize")
        }
        // The input stream is consumed once (apart from the mandatory resume-prefix
        // comparison). Verify the bytes actually persisted in the staging file against
        // that live-stream digest: this retains an independent disk-write check while
        // avoiding the old second full read of the SAF provider source.
        val importedSha256 = importedDigest.digest()
        val stagedSha256 = digest(part)
        val stagingMatches = MessageDigest.isEqual(importedSha256, stagedSha256)
        importedSha256.fill(0)
        stagedSha256.fill(0)
        if (!stagingMatches) throw IOException("SAF 暂存文件校验失败，拒绝发布")
        saveJournal(journal, identity, expectedSize, part.length())
        checkCancelled()
        try {
            Files.move(part.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(part.toPath(), destination.toPath())
        }
        journal.delete()
        return destination
    }

    private fun readAtMost(input: InputStream, buffer: ByteArray, wanted: Int): Int {
        var count = 0
        while (count < wanted) {
            val n = input.read(buffer, count, wanted - count)
            if (n < 0) break
            if (n > 0) count += n
        }
        return count
    }

    private fun loadJournal(file: File, identity: ByteArray, expectedSize: Long?): Long? {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() != 56L) return null
        return try {
            DataInputStream(FileInputStream(file)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                val storedIdentity = ByteArray(32).also(input::readFully)
                val storedSize = input.readLong()
                val offset = input.readLong()
                if (input.read() != -1 || !MessageDigest.isEqual(storedIdentity, identity)) return null
                if (storedSize != (expectedSize ?: -1L) || offset < 0L) return null
                offset
            }
        } catch (_: Exception) { null }
    }

    private fun saveJournal(file: File, identity: ByteArray, expectedSize: Long?, offset: Long) {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("持久化输入检查点路径不安全")
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("持久化输入检查点暂存路径不安全")
            FileOutputStream(temp).use { stream ->
                DataOutputStream(stream).use { out ->
                    out.writeInt(MAGIC)
                    out.writeInt(VERSION)
                    out.write(identity)
                    out.writeLong(expectedSize ?: -1L)
                    out.writeLong(offset)
                    out.flush()
                    stream.fd.sync()
                }
            }
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
