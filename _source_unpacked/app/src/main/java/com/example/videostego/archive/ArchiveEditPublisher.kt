package com.example.videostego.archive

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Publishes a rebuilt archive and journals non-atomic fallback for process-death recovery. */
internal object ArchiveEditPublisher {
    @Throws(IOException::class, InterruptedException::class)
    fun publish(
        rebuilt: File,
        target: File,
        expectedSource: ArchiveEditLock.Snapshot,
        move: (Path, Path, Boolean) -> Unit = ::movePath
    ) {
        ArchiveEditRecovery.awaitStartupRecovery()
        checkNotCancelled()
        if (Files.isSymbolicLink(rebuilt.toPath())) throw IOException("不允许发布符号链接临时归档")
        if (!rebuilt.isFile || !rebuilt.canRead()) throw IOException("编辑后的临时归档不可读取")
        if (!expectedSource.stillMatches(target)) throw IOException("原归档在发布前发生变化，已拒绝覆盖")
        val parent = target.absoluteFile.parentFile ?: throw IOException("归档目录无效")
        if (rebuilt.canonicalFile.parentFile != parent.canonicalFile) throw IOException("临时归档必须与原归档位于同一目录")

        // Same-directory atomic rename is the preferred no-extra-copy fast path.
        try {
            checkNotCancelled()
            if (Files.isSymbolicLink(rebuilt.toPath())) throw IOException("临时归档在发布前变成符号链接")
            if (!expectedSource.stillMatches(target)) throw IOException("原归档在原子发布前发生变化，已拒绝覆盖")
            move(rebuilt.toPath(), target.toPath(), true)
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Continue with a journaled backup transaction.
        }
        checkNotCancelled()
        if (Files.isSymbolicLink(rebuilt.toPath())) throw IOException("临时归档在回退发布前变成符号链接")
        if (!expectedSource.stillMatches(target)) throw IOException("原归档在回退发布前发生变化，已拒绝覆盖")

        val id = ArchiveEditRecovery.newId()
        val backup = File(parent, ".${target.name}.$id.edit-backup")
        val restore = File(parent, ".${target.name}.$id.restore")
        val oldCrc = crc32Cancellable(target)
        val newCrc = crc32Cancellable(rebuilt)
        val transaction = ArchiveEditRecovery.Journal(
            id = id,
            target = target,
            backup = backup,
            restore = restore,
            oldSize = expectedSource.size,
            oldCrc = oldCrc,
            newSize = rebuilt.length(),
            newCrc = newCrc,
            phase = "PREPARING"
        )
        var journalWritten = false
        var backupReady = false
        var replacementAttempted = false
        var publicationVerified = false
        try {
            ArchiveEditRecovery.write(transaction)
            journalWritten = true
            copyAndSyncCancellable(target, backup)
            backupReady = true
            if (!ArchiveEditRecovery.matches(backup, expectedSource.size, oldCrc) || !expectedSource.stillMatches(target)) {
                throw IOException("创建原归档备份期间源文件发生变化或备份校验失败")
            }
            ArchiveEditRecovery.write(transaction.copy(phase = "BACKUP_READY"))
            if (!expectedSource.stillMatches(target)) throw IOException("原归档在发布前发生变化，已拒绝覆盖")
            ArchiveEditRecovery.write(transaction.copy(phase = "PUBLISHING"))

            // Cancellation is honored until the replacement operation begins. Once the
            // filesystem rename starts, it is treated as the transaction commit point.
            checkNotCancelled()
            if (!expectedSource.stillMatches(target)) throw IOException("原归档在提交点发生变化，已拒绝覆盖")
            replacementAttempted = true
            move(rebuilt.toPath(), target.toPath(), false)
            if (!ArchiveEditRecovery.matches(target, transaction.newSize, newCrc)) {
                throw IOException("新归档发布后完整性校验失败")
            }
            // From this point the new archive is the verified committed content.
            // Backup/journal cleanup failures must never be reported as failed rollback
            // or trigger an attempt to replace this already-valid target.
            publicationVerified = true
            ArchiveEditRecovery.write(transaction.copy(phase = "COMMITTED"))
            ArchiveEditRecovery.cleanup(transaction, journalFile(id))
        } catch (publishError: Exception) {
            if (publicationVerified) {
                throw IOException(
                    "新归档已发布并通过完整性校验，但事务备份清理或提交记录更新未完成；恢复记录已保留，残留事务文件可在下次启动时清理",
                    publishError
                )
            }
            if (replacementAttempted && backupReady && backup.isFile) {
                try {
                    when {
                        ArchiveEditRecovery.matches(target, transaction.newSize, newCrc) -> {
                            // Move completed despite an exception: retain the valid new archive.
                            ArchiveEditRecovery.cleanup(transaction, journalFile(id))
                        }
                        ArchiveEditRecovery.matches(target, expectedSource.size, oldCrc) -> {
                            // Original is intact; discard the unused backup and journal.
                            ArchiveEditRecovery.cleanup(transaction, journalFile(id))
                        }
                        !target.exists() -> {
                            restoreOriginal(transaction)
                            ArchiveEditRecovery.cleanup(transaction, journalFile(id))
                        }
                        else -> {
                            // Ambiguous/external content: keep the verified backup and journal.
                            throw IOException("目标归档内容不明；为避免覆盖外部修改，备份保留在：${backup.absolutePath}")
                        }
                    }
                } catch (restoreError: Exception) {
                    publishError.addSuppressed(restoreError)
                    throw IOException("归档发布失败，自动恢复未完成；恢复记录和备份已保留：${backup.absolutePath}", publishError)
                }
            } else if (journalWritten) {
                // Before replacement, target must still be the original. Clean only if proven.
                if (ArchiveEditRecovery.matches(target, expectedSource.size, oldCrc)) {
                    ArchiveEditRecovery.cleanup(transaction, journalFile(id))
                }
                // If source differs, retain journal/backup for conservative recovery review.
            }
            if (publishError is InterruptedException) throw publishError
            if (publishError is IOException) throw publishError
            throw IOException("归档发布失败", publishError)
        }
    }

    private fun restoreOriginal(transaction: ArchiveEditRecovery.Journal) {
        ArchiveEditRecovery.copyAndSync(transaction.backup, transaction.restore)
        if (!ArchiveEditRecovery.matches(transaction.restore, transaction.oldSize, transaction.oldCrc)) {
            throw IOException("原归档恢复临时文件校验失败")
        }
        try {
            Files.move(transaction.restore.toPath(), transaction.target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(transaction.restore.toPath(), transaction.target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        if (!ArchiveEditRecovery.matches(transaction.target, transaction.oldSize, transaction.oldCrc)) {
            throw IOException("原归档恢复后内容校验失败")
        }
    }

    private fun checkNotCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("归档发布已取消")
    }

    private fun crc32Cancellable(file: File): Long {
        val crc = java.util.zip.CRC32()
        java.io.FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                checkNotCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                crc.update(buffer, 0, count)
            }
        }
        checkNotCancelled()
        return crc.value
    }

    private fun copyAndSyncCancellable(source: File, destination: File) {
        if (destination.exists() && !destination.delete()) throw IOException("无法清理临时备份文件")
        java.io.FileInputStream(source).use { input ->
            java.io.FileOutputStream(destination).use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("归档发布已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                checkNotCancelled()
                output.flush()
                output.fd.sync()
            }
        }
    }

    private fun journalFile(id: String): File = File(ArchiveEditRecovery.journalDirectory(), "$id.archive-edit.txn")

    private fun movePath(source: Path, target: Path, atomic: Boolean) {
        if (atomic) Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        else Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}
