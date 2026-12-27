package com.example.videostego.archive

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import java.util.zip.CRC32

/** Crash-recovery journal for non-atomic ZIP/7Z archive publication. */
internal object ArchiveEditRecovery {
    data class Report(
        val recovered: Int,
        val cleaned: Int,
        val conflicts: List<String>
    )

    private const val JOURNAL_SUFFIX = ".archive-edit.txn"
    private const val VERSION = "1"

    @Volatile
    private var journalDirectory: File = File(
        System.getProperty("java.io.tmpdir") ?: ".",
        "videostego-archive-edit-journal"
    )
    private val startupMonitor = Object()
    @Volatile private var startupReady = true

    fun configure(directory: File) {
        journalDirectory = directory
    }

    /** Starts recovery off the main thread; editors wait until the scan has finished. */
    fun initialize(directory: File, onComplete: (Report) -> Unit = {}) {
        journalDirectory = directory
        startupReady = false
        Thread({
            try {
                val report = recoverAll()
                runCatching { onComplete(report) }
            } finally {
                synchronized(startupMonitor) {
                    startupReady = true
                    startupMonitor.notifyAll()
                }
            }
        }, "archive-edit-recovery").apply { isDaemon = true }.start()
    }

    @Throws(InterruptedException::class)
    fun awaitStartupRecovery() {
        synchronized(startupMonitor) {
            while (!startupReady) startupMonitor.wait()
        }
    }

    fun journalDirectory(): File = journalDirectory

    internal data class Journal(
        val id: String,
        val target: File,
        val backup: File,
        val restore: File,
        val oldSize: Long,
        val oldCrc: Long,
        val newSize: Long,
        val newCrc: Long,
        val phase: String
    )

    fun write(journal: Journal) {
        val directory = journalDirectory
        if (!journal.id.matches(Regex("[a-fA-F0-9-]{20,40}"))) throw IOException("归档恢复记录 ID 无效")
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建归档恢复记录目录")
        if (Files.isSymbolicLink(directory.toPath()) || !Files.isDirectory(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("归档恢复记录目录不安全")
        }
        val destination = File(directory, journal.id + JOURNAL_SUFFIX)
        val temporary = File(directory, ".${journal.id}.tmp")
        if (Files.isSymbolicLink(destination.toPath()) ||
            Files.exists(temporary.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("归档恢复记录目标不安全或临时记录已存在")
        }
        val properties = Properties().apply {
            setProperty("version", VERSION)
            setProperty("id", journal.id)
            setProperty("target", journal.target.canonicalPath)
            setProperty("backup", journal.backup.canonicalPath)
            setProperty("restore", journal.restore.canonicalPath)
            setProperty("oldSize", journal.oldSize.toString())
            setProperty("oldCrc", journal.oldCrc.toString())
            setProperty("newSize", journal.newSize.toString())
            setProperty("newCrc", journal.newCrc.toString())
            setProperty("phase", journal.phase)
        }
        FileOutputStream(temporary).use { output ->
            properties.store(output, "Archive edit recovery journal")
            output.flush()
            output.fd.sync()
        }
        try {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun recoverAll(): Report {
        val directory = journalDirectory
        if (!Files.exists(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return Report(0, 0, emptyList())
        if (Files.isSymbolicLink(directory.toPath()) || !Files.isDirectory(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return Report(0, 0, listOf("恢复记录目录不是安全的普通目录"))
        }
        var recovered = 0
        var cleaned = 0
        val conflicts = ArrayList<String>()
        val files = ArrayList<File>()
        // Process temporary writes immediately and retain only actual journals. This
        // avoids a second full-directory File[] plus filtered copies during startup.
        try {
            Files.newDirectoryStream(directory.toPath()).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name.startsWith(".") && name.endsWith(".tmp")) {
                        if (Files.isSymbolicLink(entry)) {
                            conflicts.add("${name}: 临时记录是符号链接，已保留")
                        } else if (Files.isRegularFile(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            val removed = runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)
                            if (!removed && Files.exists(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                                conflicts.add("${name}: 临时记录清理失败，已保留")
                            }
                        }
                    } else if (name.endsWith(JOURNAL_SUFFIX)) {
                        if (files.size >= 10_000) {
                            conflicts.add("恢复记录超过 10000 项安全上限；本次拒绝执行恢复，所有归档备份均保留")
                            return Report(0, 0, conflicts)
                        }
                        files.add(entry.toFile())
                    }
                }
            }
        } catch (error: Exception) {
            conflicts.add("恢复记录目录枚举失败：${error.message ?: error.javaClass.simpleName}；未执行事务恢复")
            return Report(0, 0, conflicts)
        }
        // A duplicated target means the journal set is ambiguous (e.g. a stale transaction
        // was copied or a prior recovery was interrupted while a second edit began). Do not
        // let directory iteration order decide which transaction wins. Quarantine every
        // journal for that target and leave all backups untouched for explicit recovery.
        val targetGroups = files.mapNotNull { file ->
            runCatching {
                if (Files.isSymbolicLink(file.toPath()) ||
                    !Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@runCatching null
                val properties = Properties()
                FileInputStream(file).use { properties.load(it) }
                val rawTarget = properties.getProperty("target")?.takeIf { it.isNotBlank() } ?: return@runCatching null
                file to File(rawTarget).canonicalPath
            }.getOrNull()
        }.groupBy({ it.second }, { it.first })
        val ambiguousFiles = targetGroups.values.filter { it.size > 1 }.flatten().toSet()
        ambiguousFiles.forEach { file ->
            conflicts.add("${file.name}: 同一目标存在多个未完成事务，已隔离且未修改任何备份")
        }
        files.filterNot { it in ambiguousFiles }.forEach { file ->
            try {
                if (Files.isSymbolicLink(file.toPath()) || !Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("恢复记录不是普通文件；已拒绝跟随或读取")
                }
                when (recoverOne(file)) {
                    "recovered" -> recovered++
                    "cleaned" -> cleaned++
                    else -> conflicts.add(file.name)
                }
            } catch (error: Exception) {
                conflicts.add("${file.name}: ${error.message ?: error.javaClass.simpleName}")
            }
        }
        return Report(recovered, cleaned, conflicts)
    }

    private fun recoverOne(file: File): String {
        val journalParent = journalDirectory.canonicalFile
        if (file.canonicalFile.parentFile != journalParent) throw IOException("恢复记录路径越界")
        val p = Properties()
        FileInputStream(file).use { p.load(it) }
        if (p.getProperty("version") != VERSION) throw IOException("不支持的恢复记录版本")
        val id = required(p, "id")
        if (!id.matches(Regex("[a-fA-F0-9-]{20,40}"))) throw IOException("恢复记录 ID 无效")
        if (file.name != id + JOURNAL_SUFFIX) throw IOException("恢复记录文件名与事务 ID 不匹配")
        val target = File(required(p, "target"))
        val backup = File(required(p, "backup"))
        val restore = File(required(p, "restore"))
        val targetParent = target.canonicalFile.parentFile ?: throw IOException("目标目录无效")
        if (backup.canonicalFile.parentFile != targetParent || restore.canonicalFile.parentFile != targetParent) {
            throw IOException("备份路径与目标归档不在同一目录")
        }
        if (!backup.name.startsWith(".${target.name}.") || !backup.name.endsWith(".edit-backup") ||
            !restore.name.startsWith(".${target.name}.") || !restore.name.endsWith(".restore")) {
            throw IOException("恢复文件名不符合事务约束")
        }
        val oldSize = required(p, "oldSize").toLongOrNull()
            ?: throw IOException("原归档长度字段无效")
        val oldCrc = required(p, "oldCrc").toLongOrNull()
            ?: throw IOException("原归档 CRC 字段无效")
        val newSize = required(p, "newSize").toLongOrNull()
            ?: throw IOException("新归档长度字段无效")
        val newCrc = required(p, "newCrc").toLongOrNull()
            ?: throw IOException("新归档 CRC 字段无效")
        val phase = required(p, "phase")
        if (oldSize < 0L || newSize < 0L || oldCrc !in 0L..0xFFFF_FFFFL || newCrc !in 0L..0xFFFF_FFFFL) {
            throw IOException("恢复记录中的长度或 CRC 超出有效范围")
        }
        if (phase !in setOf("PREPARING", "BACKUP_READY", "PUBLISHING", "COMMITTED")) {
            throw IOException("恢复记录事务阶段无效")
        }
        if (backup.name != ".${target.name}.$id.edit-backup" ||
            restore.name != ".${target.name}.$id.restore") {
            throw IOException("恢复文件名与事务 ID 不匹配")
        }
        if (Files.isSymbolicLink(backup.toPath())) throw IOException("原归档备份是符号链接；已保留恢复记录")
        if (Files.isSymbolicLink(restore.toPath())) throw IOException("恢复临时文件是符号链接；已保留恢复记录")
        val journal = Journal(id, target, backup, restore, oldSize, oldCrc, newSize, newCrc, phase)
        val targetIsOld = matches(target, journal.oldSize, journal.oldCrc)
        val targetIsNew = matches(target, journal.newSize, journal.newCrc)

        if (Files.isSymbolicLink(target.toPath())) throw IOException("目标归档变成符号链接；已保留恢复备份")
        if (targetIsOld || targetIsNew) {
            cleanup(journal, file)
            return "cleaned"
        }
        if (!target.exists() && matches(backup, journal.oldSize, journal.oldCrc)) {
            copyAndSync(backup, restore)
            if (!matches(restore, journal.oldSize, journal.oldCrc)) throw IOException("恢复临时文件校验失败")
            try {
                Files.move(restore.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(restore.toPath(), target.toPath())
            }
            if (!matches(target, journal.oldSize, journal.oldCrc)) throw IOException("恢复后的原归档校验失败")
            cleanup(journal, file)
            return "recovered"
        }
        // Existing but unknown content may belong to an external editor. Never overwrite it.
        throw IOException("目标归档内容与事务记录不符；已保留备份：${backup.absolutePath}")
    }

    internal fun matches(file: File, expectedSize: Long, expectedCrc: Long): Boolean {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
        val before = runCatching { ArchiveEditLock.snapshot(file) }.getOrNull() ?: return false
        if (before.size != expectedSize) return false
        val checksum = runCatching { crc32(file) }.getOrNull() ?: return false
        val after = runCatching { ArchiveEditLock.snapshot(file) }.getOrNull() ?: return false
        return before == after && checksum == expectedCrc
    }

    internal fun crc32(file: File): Long {
        val crc = CRC32()
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                crc.update(buffer, 0, count)
            }
        }
        return crc.value
    }

    internal fun copyAndSync(source: File, destination: File) {
        if (Files.isSymbolicLink(source.toPath())) throw IOException("恢复源文件是符号链接")
        if (Files.isSymbolicLink(destination.toPath())) throw IOException("恢复目标是符号链接；拒绝覆盖")
        if (destination.exists() && !destination.delete()) throw IOException("无法清理恢复临时文件")
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.flush()
                output.fd.sync()
            }
        }
    }

    /** Delete transaction artifacts before the journal; retain the journal if any cleanup fails. */
    @Throws(IOException::class)
    internal fun cleanup(journal: Journal, journalFile: File) {
        deleteIfPresent(journal.restore, "恢复临时文件")
        deleteIfPresent(journal.backup, "原归档备份")
        deleteIfPresent(journalFile, "事务记录")
    }

    private fun deleteIfPresent(file: File, label: String) {
        try {
            if (Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                !Files.deleteIfExists(file.toPath())) {
                throw IOException("无法删除$label：${file.absolutePath}")
            }
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException("无法删除$label：${file.absolutePath}", error)
        }
    }

    private fun required(properties: Properties, key: String): String =
        properties.getProperty(key)?.takeIf { it.isNotBlank() } ?: throw IOException("恢复记录缺少字段：$key")

    internal fun newId(): String = UUID.randomUUID().toString()
}
