package com.example.videostego

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.zip.CRC32

/** Durable pending extraction inputs. Passwords and output grants are deliberately excluded. */
internal object StegoWorkspaceExtractQueueStore {
    private const val FILE_NAME = "workspace_extract_queue.bin"
    private const val PART_NAME = ".workspace_extract_queue.part"
    private const val BACKUP_NAME = ".workspace_extract_queue.bak"
    private const val MAGIC = 0x53585131 // SXQ1
    private const val VERSION = 1
    private const val MAX_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_QUEUE_FILES = 128
    private const val MAX_PATH_BYTES = 4096

    data class RestoreResult(
        val files: List<File>,
        val discardedFiles: Int,
        val wasCorrupt: Boolean
    )

    private data class Stamp(val path: String, val length: Long, val modified: Long)

    @Synchronized
    @Throws(IOException::class)
    fun save(root: File, files: List<File>) {
        if (files.size > MAX_QUEUE_FILES) throw IOException("提取队列最多支持 $MAX_QUEUE_FILES 个文件")
        val stamps = files.map(::stamp)
        val paths = stamps.map { it.path }
        if (paths.distinct().size != paths.size) throw IOException("提取队列包含重复文件")

        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(stamps.size)
            stamps.forEach { writeStamp(output, it) }
        }
        val bytes = body.toByteArray()
        if (bytes.size + 8 > MAX_FILE_BYTES) throw IOException("提取队列记录过大")
        val checksum = CRC32().apply { update(bytes) }.value
        if (Files.isSymbolicLink(root.toPath())) throw IOException("提取队列目录不能是符号链接")
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建提取队列目录")
        if (!root.isDirectory) throw IOException("提取队列存储路径不是目录")

        val target = File(root, FILE_NAME)
        val part = File(root, PART_NAME)
        val backup = File(root, BACKUP_NAME)
        if (listOf(target, part, backup).any { Files.isSymbolicLink(it.toPath()) }) {
            throw IOException("提取队列存储文件路径不安全")
        }
        part.delete()
        try {
            FileOutputStream(part).use { stream ->
                stream.write(bytes)
                DataOutputStream(stream).writeLong(checksum)
                stream.fd.sync()
            }
            if (backup.exists() && !backup.delete()) throw IOException("无法清理提取队列备份")
            if (target.exists() && !target.renameTo(backup)) throw IOException("无法备份旧提取队列")
            if (!part.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                throw IOException("提取队列提交失败")
            }
            backup.delete()
        } catch (error: Exception) {
            part.delete()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            if (error is IOException) throw error
            throw IOException("保存提取队列失败", error)
        }
    }

    /**
     * Commit removal of one successfully extracted input before the caller mutates its
     * in-memory queue. If persistence fails, the previous durable queue remains authoritative.
     */
    @Synchronized
    @Throws(IOException::class)
    fun commitCompleted(root: File, current: List<File>, completed: File): List<File> {
        val completedPath = try { completed.canonicalPath } catch (error: Exception) {
            throw IOException("无法解析已完成的提取文件路径：${completed.name}", error)
        }
        val index = current.indexOfFirst { file ->
            runCatching { file.canonicalPath }.getOrNull() == completedPath
        }
        if (index < 0) {
            throw IOException("已完成的提取文件不在待处理队列中，队列未修改")
        }
        val next = current.toMutableList().also { it.removeAt(index) }
        save(root, next)
        return next
    }

    @Synchronized
    fun load(root: File): RestoreResult {
        val target = File(root, FILE_NAME)
        val backup = File(root, BACKUP_NAME)
        val part = File(root, PART_NAME)
        if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(target.toPath()) ||
            Files.isSymbolicLink(backup.toPath()) || Files.isSymbolicLink(part.toPath())) {
            return RestoreResult(emptyList(), 0, true)
        }
        if (!root.exists()) return RestoreResult(emptyList(), 0, false)
        part.delete()
        val primary = if (target.isFile) runCatching { decode(target) }.getOrNull() else null
        if (primary != null) {
            backup.delete()
            return compact(root, primary)
        }
        val fallback = if (backup.isFile) runCatching { decode(backup) }.getOrNull() else null
        if (fallback != null) {
            val restore = File(root, PART_NAME)
            var restoredToPrimary = false
            try {
                FileInputStream(backup).use { input ->
                    FileOutputStream(restore).use { output -> input.copyTo(output); output.fd.sync() }
                }
                target.delete()
                if (!restore.renameTo(target)) throw IOException("无法恢复提取队列备份")
                restoredToPrimary = true
                backup.delete()
            } catch (_: Exception) {
                restore.delete()
            }
            return if (restoredToPrimary) compact(root, fallback) else fallback
        }
        val hadAny = target.exists() || backup.exists()
        if (hadAny) { target.delete(); backup.delete(); part.delete() }
        return RestoreResult(emptyList(), 0, hadAny)
    }

    private fun compact(root: File, restored: RestoreResult): RestoreResult {
        if (restored.discardedFiles > 0) runCatching { save(root, restored.files) }
        return restored
    }

    private fun decode(file: File): RestoreResult {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() !in 16L..MAX_FILE_BYTES.toLong()) {
            throw IOException("提取队列文件大小或路径异常")
        }
        val bytes = FileInputStream(file).use { it.readBytes() }
        val bodySize = bytes.size - 8
        val expected = DataInputStream(ByteArrayInputStream(bytes, bodySize, 8)).readLong()
        val actual = CRC32().apply { update(bytes, 0, bodySize) }.value
        if (expected != actual) throw IOException("提取队列校验失败")
        val input = DataInputStream(ByteArrayInputStream(bytes, 0, bodySize))
        if (input.readInt() != MAGIC || input.readInt() != VERSION) throw IOException("提取队列版本不支持")
        val count = input.readInt()
        if (count !in 0..MAX_QUEUE_FILES) throw IOException("提取队列数量异常")
        val restored = ArrayList<File>(count)
        var discarded = 0
        val seen = HashSet<String>()
        repeat(count) {
            val file = readStamp(input).toValidatedFile()
            if (file == null || !seen.add(file.canonicalPath)) discarded++ else restored += file
        }
        if (input.available() != 0) throw IOException("提取队列包含多余数据")
        return RestoreResult(restored, discarded, false)
    }

    @Synchronized
    fun hasRecord(root: File): Boolean =
        File(root, FILE_NAME).isFile || File(root, BACKUP_NAME).isFile

    @Synchronized
    fun clear(root: File) {
        File(root, FILE_NAME).delete()
        File(root, PART_NAME).delete()
        File(root, BACKUP_NAME).delete()
    }

    private fun stamp(file: File): Stamp {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("提取队列文件不能是符号链接：${file.name}")
        val canonical = try { file.canonicalFile } catch (error: Exception) {
            throw IOException("无法解析提取文件路径：${file.name}", error)
        }
        if (!canonical.isFile || !canonical.canRead() || canonical.length() <= 0L) {
            throw IOException("提取文件不可读取或为空：${file.name}")
        }
        return Stamp(canonical.path, canonical.length(), canonical.lastModified())
    }

    private fun writeStamp(output: DataOutputStream, stamp: Stamp) {
        val path = stamp.path.toByteArray(Charsets.UTF_8)
        if (path.isEmpty() || path.size > MAX_PATH_BYTES) throw IOException("提取文件路径长度异常")
        output.writeInt(path.size)
        output.write(path)
        output.writeLong(stamp.length)
        output.writeLong(stamp.modified)
    }

    private fun readStamp(input: DataInputStream): Stamp {
        val size = input.readInt()
        if (size !in 1..MAX_PATH_BYTES) throw IOException("提取文件路径长度异常")
        val pathBytes = ByteArray(size)
        input.readFully(pathBytes)
        val path = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(pathBytes)).toString()
        if (path.isBlank() || path.indexOf('\u0000') >= 0) throw IOException("提取文件路径无效")
        val length = input.readLong()
        val modified = input.readLong()
        if (length <= 0L || modified < 0L) throw IOException("提取文件快照无效")
        return Stamp(path, length, modified)
    }

    private fun Stamp.toValidatedFile(): File? {
        val file = try { File(path).canonicalFile } catch (_: Exception) { return null }
        if (file.path != path || !file.isFile || !file.canRead()) return null
        if (file.length() != length || file.lastModified() != modified) return null
        return file
    }
}
