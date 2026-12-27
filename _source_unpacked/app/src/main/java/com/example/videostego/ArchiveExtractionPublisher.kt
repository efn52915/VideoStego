package com.example.videostego

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.UUID

/** Crash-recoverable publisher for a fully extracted staging directory. */
internal object ArchiveExtractionPublisher {
    private const val JOURNAL_PREFIX = ".vst-extract-commit-"
    private const val JOURNAL_SUFFIX = ".properties"
    private const val BUFFER = 128 * 1024

    fun publish(stage: File, targetDirectory: File): Int {
        val target = targetDirectory.canonicalFile
        if (!target.isDirectory || !target.canWrite() || Files.isSymbolicLink(target.toPath())) {
            throw IOException("解压目标目录不可写或不安全：${target.path}")
        }
        val staged = stage.canonicalFile
        if (staged.parentFile != target || !staged.isDirectory || Files.isSymbolicLink(stage.toPath())) {
            throw IOException("解压暂存目录无效")
        }
        val lockFile = File(target, ".vst-extract-publish.lock")
        if (Files.isSymbolicLink(lockFile.toPath())) throw IOException("解压发布锁路径不安全")
        FileOutputStream(lockFile, true).channel.use { channel ->
            val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                ?: throw IOException("目标目录正在执行解压发布，请稍后重试")
            lock.use {
                recoverLocked(target)
                return publishLocked(staged, target)
            }
        }
    }

    /** Rolls back only files whose content still matches the durable intent. */
    fun recover(targetDirectory: File): Int {
        val target = targetDirectory.canonicalFile
        if (!target.isDirectory || Files.isSymbolicLink(target.toPath())) return 0
        val lockFile = File(target, ".vst-extract-publish.lock")
        if (Files.isSymbolicLink(lockFile.toPath())) return 0
        return FileOutputStream(lockFile, true).channel.use { channel ->
            val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null } ?: return@use 0
            lock.use { recoverLocked(target) }
        }
    }

    private fun publishLocked(stage: File, target: File): Int {
        val children = ArrayList<File>()
        Files.newDirectoryStream(stage.toPath()).use { stream -> for (path in stream) children += path.toFile() }
        children.sortBy { it.name.lowercase(Locale.ROOT) }
        if (children.isEmpty()) {
            if (!stage.delete()) throw IOException("空解压暂存目录清理失败")
            return 0
        }
        val journal = File(target, JOURNAL_PREFIX + UUID.randomUUID() + JOURNAL_SUFFIX)
        val entries = children.mapIndexed { index, source ->
            if (Files.isSymbolicLink(source.toPath()) || source.canonicalFile.parentFile != stage) {
                throw IOException("解压暂存项目路径不安全：${source.name}")
            }
            val destination = uniqueTarget(source, target)
            fingerprint(source).let { Entry(index, source.name, destination.name, it.first, it.second) }
        }
        val properties = Properties().apply {
            setProperty("version", "1")
            setProperty("state", "publishing")
            setProperty("stage", stage.name)
            setProperty("count", entries.size.toString())
            entries.forEach { entry ->
                val p = "item.${entry.index}."
                setProperty(p + "source", entry.source)
                setProperty(p + "target", entry.target)
                setProperty(p + "length", entry.length.toString())
                setProperty(p + "sha256", entry.sha256)
                setProperty(p + "moved", "false")
            }
        }
        writeJournal(journal, properties)
        try {
            entries.forEach { entry ->
                val source = File(stage, entry.source)
                val destination = File(target, entry.target)
                if (source.canonicalFile.parentFile != stage || destination.canonicalFile.parentFile != target ||
                    Files.isSymbolicLink(source.toPath()) || destination.exists()) {
                    throw IOException("解压发布目标发生变化：${entry.target}")
                }
                Files.move(source.toPath(), destination.toPath())
                properties.setProperty("item.${entry.index}.moved", "true")
                writeJournal(journal, properties)
            }
            properties.setProperty("state", "committed")
            writeJournal(journal, properties)
            if (!stage.deleteRecursively()) throw IOException("解压完成但暂存目录清理失败：${stage.name}")
            if (!journal.delete() && journal.exists()) throw IOException("解压完成但事务记录清理失败")
            return entries.size
        } catch (error: Exception) {
            val rollbackError = runCatching { rollback(journal, target) }.exceptionOrNull()
            if (rollbackError != null) error.addSuppressed(rollbackError)
            throw error
        }
    }

    private fun recoverLocked(target: File): Int {
        val journals = Files.newDirectoryStream(target.toPath(), "$JOURNAL_PREFIX*$JOURNAL_SUFFIX").use { stream ->
            stream.map { it.toFile() }.toList()
        }
        var recovered = 0
        journals.forEach { journal ->
            if (Files.isSymbolicLink(journal.toPath()) || !journal.isFile) return@forEach
            val count = runCatching { rollback(journal, target) }.getOrElse {
                throw IOException("发现未完成的解压发布事务，自动恢复已暂停：${journal.name}", it)
            }
            recovered += count
        }
        return recovered
    }

    private fun rollback(journal: File, target: File): Int {
        val p = Properties()
        FileInputStreamCompat.read(journal, p)
        if (p.getProperty("version") != "1") throw IOException("解压事务记录版本不受支持")
        val stageName = p.getProperty("stage") ?: throw IOException("解压事务缺少暂存目录")
        if (!safeLeaf(stageName)) throw IOException("解压事务暂存目录名称无效")
        val stage = File(target, stageName)
        if (stage.exists() && (Files.isSymbolicLink(stage.toPath()) || stage.canonicalFile.parentFile != target)) {
            throw IOException("解压事务暂存目录路径不安全")
        }
        if (p.getProperty("state") == "committed") {
            if (stage.exists() && !stage.deleteRecursively()) throw IOException("无法清理已提交事务的暂存目录")
            if (!journal.delete() && journal.exists()) throw IOException("无法清理已提交事务记录")
            return 0
        }
        if (p.getProperty("state") != "publishing") throw IOException("解压事务状态无效")
        val count = p.getProperty("count")?.toIntOrNull()?.takeIf { it in 1..10000 }
            ?: throw IOException("解压事务项目数量无效")
        var removed = 0
        repeat(count) { index ->
            val prefix = "item.$index."
            val name = p.getProperty(prefix + "target") ?: throw IOException("解压事务目标缺失")
            val length = p.getProperty(prefix + "length")?.toLongOrNull()?.takeIf { it >= 0 }
                ?: throw IOException("解压事务长度无效")
            val sha = p.getProperty(prefix + "sha256")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                ?: throw IOException("解压事务摘要无效")
            if (!safeLeaf(name)) throw IOException("解压事务目标名称无效")
            val sourceName = p.getProperty(prefix + "source") ?: throw IOException("解压事务源项目缺失")
            if (!safeLeaf(sourceName)) throw IOException("解压事务源项目名称无效")
            val source = File(stage, sourceName)
            if (Files.isSymbolicLink(source.toPath())) throw IOException("解压事务源项目变成符号链接")
            val output = File(target, name)
            if (Files.isSymbolicLink(output.toPath())) throw IOException("解压事务目标变成符号链接，拒绝删除")
            // If the staged source still exists, the move never happened. This also
            // protects a same-named file created by another process after journaling.
            if (!source.exists() && output.exists()) {
                if (output.canonicalFile.parentFile != target || fingerprint(output) != (length to sha)) {
                    throw IOException("解压事务目标内容已变化，拒绝自动删除：$name")
                }
                if (!output.deleteRecursively()) throw IOException("无法回滚解压输出：$name")
                removed++
            }
        }
        if (stage.exists() && !stage.deleteRecursively()) throw IOException("无法清理解压事务暂存目录")
        if (!journal.delete() && journal.exists()) throw IOException("无法清理解压事务记录")
        return removed
    }

    private data class Entry(val index: Int, val source: String, val target: String, val length: Long, val sha256: String)

    private fun uniqueTarget(source: File, target: File): File {
        val original = source.name
        var candidate = File(target, original)
        if (!candidate.exists()) return candidate
        val dot = if (source.isFile) original.lastIndexOf('.').takeIf { it > 0 } ?: -1 else -1
        val base = if (dot > 0) original.substring(0, dot) else original
        val extension = if (dot > 0) original.substring(dot) else ""
        var index = 1
        while (candidate.exists()) candidate = File(target, "$base ($index)${extension}").also { index++ }
        return candidate
    }

    private fun safeLeaf(value: String): Boolean = value.isNotBlank() && value != "." && value != ".." &&
        '/' !in value && '\\' !in value && value.none { it.code < 32 || it.code == 127 }

    private fun writeJournal(file: File, properties: Properties) {
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            FileOutputStream(temp).use { output -> properties.store(output, "VideoStego extraction publish transaction"); output.fd.sync() }
            try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            FileOutputStream(file, true).use { it.fd.sync() }
        } finally { temp.delete() }
    }

    private fun fingerprint(root: File): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var total = 0L
        fun visit(file: File, relative: String) {
            if (Files.isSymbolicLink(file.toPath())) throw IOException("解压发布项目包含符号链接")
            md.update(relative.toByteArray(Charsets.UTF_8)); md.update(0.toByte())
            if (file.isDirectory) {
                md.update(1.toByte())
                val children = file.listFiles()?.sortedWith(compareBy<File> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
                    ?: throw IOException("无法读取解压目录：${file.name}")
                children.forEach { visit(it, if (relative.isEmpty()) it.name else "$relative/${it.name}") }
            } else if (file.isFile) {
                md.update(2.toByte())
                file.inputStream().buffered(BUFFER).use { input ->
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total = Math.addExact(total, n.toLong()); md.update(buffer, 0, n)
                    }
                }
            } else throw IOException("解压发布项目类型无效：${file.name}")
        }
        visit(root, "")
        return total to md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private object FileInputStreamCompat {
        fun read(file: File, properties: Properties) = file.inputStream().use(properties::load)
    }
}
