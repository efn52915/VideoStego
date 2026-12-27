package com.example.videostego

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32

/** Durable storage for pending hide-workspace queue entries. Passwords and output grants are never stored here. */
internal object StegoWorkspaceQueueStore {
    private const val FILE_NAME = "workspace_embed_queue.bin"
    private const val PART_NAME = ".workspace_embed_queue.part"
    private const val BACKUP_NAME = ".workspace_embed_queue.bak"
    private const val MAGIC = 0x53575131 // SWQ1
    private const val VERSION = 1
    private const val MAX_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_QUEUE_ITEMS = 64
    private const val MAX_FILES_PER_ITEM = 512
    private const val MAX_PATH_BYTES = 4096

    data class Entry(val carrier: File, val payloads: List<File>)
    data class RestoreResult(val entries: List<Entry>, val discardedEntries: Int, val wasCorrupt: Boolean)

    private data class FileStamp(val path: String, val length: Long, val modified: Long)

    @Synchronized
    @Throws(IOException::class)
    fun save(root: File, entries: List<Entry>) {
        if (entries.size > MAX_QUEUE_ITEMS) throw IOException("隐藏队列超过 $MAX_QUEUE_ITEMS 项")
        val seen = HashSet<String>(entries.size)
        val body = ByteArrayOutputStream()
        DataOutputStream(body).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeInt(entries.size)
            entries.forEach { entry ->
                if (entry.payloads.isEmpty() || entry.payloads.size > MAX_FILES_PER_ITEM) {
                    throw IOException("隐藏队列中的文件数量无效")
                }
                val carrier = stamp(entry.carrier)
                val payloads = entry.payloads.map(::stamp)
                if (payloads.any { it.path == carrier.path }) throw IOException("同一文件不能同时作为载体和隐藏内容")
                if (payloads.map { it.path }.toSet().size != payloads.size) {
                    throw IOException("同一隐藏任务中不能重复添加文件")
                }
                val identity = queueIdentity(carrier.path, payloads.map { it.path })
                if (!seen.add(identity)) throw IOException("隐藏队列包含重复任务")
                writeStamp(out, carrier)
                out.writeInt(payloads.size)
                payloads.forEach { writeStamp(out, it) }
            }
        }
        val payload = body.toByteArray()
        if (payload.size + 8 > MAX_FILE_BYTES) throw IOException("隐藏队列记录过大")
        val crc = CRC32().apply { update(payload) }.value
        if (Files.isSymbolicLink(root.toPath())) throw IOException("隐藏队列目录不能是符号链接")
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建隐藏队列目录")
        if (!root.isDirectory) throw IOException("隐藏队列存储路径不是目录")
        val target = File(root, FILE_NAME)
        val part = File(root, PART_NAME)
        val backup = File(root, BACKUP_NAME)
        if (listOf(target, part, backup).any { Files.isSymbolicLink(it.toPath()) }) {
            throw IOException("隐藏队列存储文件路径不安全")
        }
        part.delete()
        try {
            FileOutputStream(part).use { stream ->
                stream.write(payload)
                DataOutputStream(stream).writeLong(crc)
                stream.fd.sync()
            }
            if (backup.exists() && !backup.delete()) throw IOException("无法清理旧队列备份")
            if (target.exists() && !target.renameTo(backup)) throw IOException("无法备份旧隐藏队列")
            if (!part.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                throw IOException("隐藏队列提交失败")
            }
            backup.delete()
        } catch (error: Exception) {
            part.delete()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            if (error is IOException) throw error
            throw IOException("保存隐藏队列失败", error)
        }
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
            // The committed file was damaged after a previous save. Prefer the last
            // verified backup instead of deleting both copies and losing the queue.
            val restore = File(root, PART_NAME)
            var restoredToPrimary = false
            try {
                FileInputStream(backup).use { input ->
                    FileOutputStream(restore).use { output -> input.copyTo(output); output.fd.sync() }
                }
                target.delete()
                if (!restore.renameTo(target)) throw IOException("无法恢复隐藏队列备份")
                restoredToPrimary = true
                backup.delete()
            } catch (_: Exception) {
                restore.delete()
                // The validated backup remains available for the next launch.
            }
            return if (restoredToPrimary) compact(root, fallback) else fallback
        }
        val hadAny = target.exists() || backup.exists()
        if (hadAny) deleteCorruptFiles(target, backup, part)
        return RestoreResult(emptyList(), 0, hadAny)
    }

    private fun compact(root: File, restored: RestoreResult): RestoreResult {
        if (restored.discardedEntries > 0) runCatching { save(root, restored.entries) }
        return restored
    }

    private fun decode(file: File): RestoreResult {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() !in 16L..MAX_FILE_BYTES.toLong()) {
            throw IOException("队列文件大小或路径异常")
        }
        val bytes = FileInputStream(file).use { it.readBytes() }
        val contentSize = bytes.size - 8
        val expectedCrc = DataInputStream(ByteArrayInputStream(bytes, contentSize, 8)).readLong()
        val actualCrc = CRC32().apply { update(bytes, 0, contentSize) }.value
        if (expectedCrc != actualCrc) throw IOException("队列校验失败")
        val input = DataInputStream(ByteArrayInputStream(bytes, 0, contentSize))
        if (input.readInt() != MAGIC || input.readInt() != VERSION) throw IOException("队列版本不支持")
        val count = input.readInt()
        if (count !in 0..MAX_QUEUE_ITEMS) throw IOException("队列项目数量异常")
        val restored = ArrayList<Entry>(count)
        val seen = HashSet<String>(count)
        var discarded = 0
        repeat(count) {
            val carrier = readStamp(input)
            val payloadCount = input.readInt()
            if (payloadCount !in 1..MAX_FILES_PER_ITEM) throw IOException("队列文件数量异常")
            val payloadStamps = ArrayList<FileStamp>(payloadCount)
            repeat(payloadCount) { payloadStamps += readStamp(input) }
            val validCarrier = carrier.toValidatedFile()
            val validPayloads = payloadStamps.map { it.toValidatedFile() }
            if (validCarrier == null || validPayloads.any { it == null }) {
                discarded++
            } else {
                val payloadFiles = validPayloads.filterNotNull()
                val payloadPaths = payloadFiles.map { it.path }
                val identity = queueIdentity(validCarrier.path, payloadPaths)
                if (validCarrier.path in payloadPaths || payloadPaths.toSet().size != payloadPaths.size || !seen.add(identity)) discarded++
                else restored += Entry(validCarrier, payloadFiles)
            }
        }
        if (input.available() != 0) throw IOException("队列包含多余数据")
        return RestoreResult(restored, discarded, false)
    }

    @Synchronized
    fun clear(root: File) {
        File(root, FILE_NAME).delete()
        File(root, PART_NAME).delete()
        File(root, BACKUP_NAME).delete()
    }


    /** Length-prefix paths so legal filename characters cannot create identity collisions. */
    private fun queueIdentity(carrierPath: String, payloadPaths: List<String>): String = buildString {
        append(carrierPath.length).append(':').append(carrierPath).append('|')
        payloadPaths.sorted().forEach { path -> append(path.length).append(':').append(path).append('|') }
    }

    private fun stamp(file: File): FileStamp {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("队列文件不能是符号链接：${file.name}")
        val canonical = try { file.canonicalFile } catch (error: Exception) {
            throw IOException("无法解析队列文件路径：${file.name}", error)
        }
        if (!canonical.isFile || !canonical.canRead() || canonical.length() <= 0L) {
            throw IOException("队列文件不可读取或为空：${file.name}")
        }
        return FileStamp(canonical.path, canonical.length(), canonical.lastModified())
    }

    private fun writeStamp(out: DataOutputStream, stamp: FileStamp) {
        val path = stamp.path.toByteArray(Charsets.UTF_8)
        if (path.isEmpty() || path.size > MAX_PATH_BYTES) throw IOException("队列路径长度异常")
        out.writeInt(path.size)
        out.write(path)
        out.writeLong(stamp.length)
        out.writeLong(stamp.modified)
    }

    private fun readStamp(input: DataInputStream): FileStamp {
        val size = input.readInt()
        if (size !in 1..MAX_PATH_BYTES) throw IOException("队列路径长度异常")
        val bytes = ByteArray(size)
        input.readFully(bytes)
        val path = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        if (path.isBlank() || path.indexOf('\u0000') >= 0) throw IOException("队列路径无效")
        val length = input.readLong()
        val modified = input.readLong()
        if (length <= 0L || modified < 0L) throw IOException("队列文件元数据异常")
        return FileStamp(path, length, modified)
    }

    private fun FileStamp.toValidatedFile(): File? {
        val file = try { File(path).canonicalFile } catch (_: Exception) { return null }
        if (file.path != path || !file.isFile || !file.canRead()) return null
        if (file.length() != length || file.lastModified() != modified) return null
        return file
    }

    private fun deleteCorruptFiles(target: File, backup: File, part: File) {
        target.delete(); backup.delete(); part.delete()
    }

}
