package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Bounded-memory filesystem primitives shared by persistent file and archive tasks.
 * Traversal and publication helpers deliberately retain the worker's cancellation,
 * verification and durable-receipt semantics.
 */
internal fun PersistentFileTaskWorker.pathsOverlapPaths(sourcePath: String?, target: File): Boolean {
    if (sourcePath.isNullOrBlank() || !File(sourcePath).isAbsolute) return true
    val source = File(sourcePath).absoluteFile.toPath().normalize()
    val destination = target.absoluteFile.toPath().normalize()
    return source.startsWith(destination) || destination.startsWith(source)
}

internal fun PersistentFileTaskWorker.pathsOverlap(source: File, target: File): Boolean {
    val sourcePath = source.canonicalFile.toPath()
    val targetPath = target.absoluteFile.toPath().normalize()
    return targetPath.startsWith(sourcePath) || sourcePath.startsWith(targetPath)
}

internal fun PersistentFileTaskWorker.safeInput(path: String?): File? {
    if (path.isNullOrBlank() || !File(path).isAbsolute) return null
    val file = File(path)
    if (file.parentFile == null || !file.exists()) return null
    // Prefer symlink check over canonicalFile: resolving canonical paths on some
    // Android storage providers can block for a long time and freeze ZIP prep at 0%.
    return try {
        if (Files.isSymbolicLink(file.toPath())) null else file
    } catch (_: Exception) {
        null
    }
}

internal fun PersistentFileTaskWorker.safeTarget(path: String?, allowExisting: Boolean = false): File? {
    if (path.isNullOrBlank() || !File(path).isAbsolute) return null
    val target = File(path)
    return try {
        if (Files.isSymbolicLink(target.toPath()) || (target.exists() && !allowExisting)) return null
        if (target.exists() && !target.isFile && !target.isDirectory) return null
        val parent = target.parentFile ?: return null
        if (!parent.exists() || !parent.isDirectory || Files.isSymbolicLink(parent.toPath())) return null
        // Refuse special path components and keep the final target directly under a validated parent.
        if (target.name.isBlank() || target.name == "." || target.name == ".." || target.name.contains('/')) return null
        target
    } catch (_: Exception) {
        null
    }
}

internal suspend fun PersistentFileTaskWorker.copyNode(
    source: File,
    target: File,
    depth: Int = 0,
    counter: PersistentFileTaskWorker.CopyCounter = PersistentFileTaskWorker.CopyCounter()
) {
    if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) throw CancellationException("复制任务已取消")
    if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++counter.nodes > PersistentFileTaskWorker.MAX_NODES) {
        throw IllegalArgumentException("目录层级或项目数量超过安全限制")
    }
    if (Files.isSymbolicLink(source.toPath())) throw IllegalArgumentException("不支持复制符号链接：${source.name}")
    if (target.exists()) throw IllegalStateException("目标已存在：${target.name}")
    try {
        if (source.isDirectory) {
            if (!target.mkdir()) throw IllegalStateException("无法创建目录：${target.name}")
            // DirectoryStream yields one child at a time. Unlike listFiles(), it does not
            // allocate a File[] for a directory containing tens of thousands of entries.
            Files.newDirectoryStream(source.toPath()).use { children ->
                for (childPath in children) {
                    copyNode(childPath.toFile(), File(target, childPath.fileName.toString()), depth + 1, counter)
                }
            }
        } else if (source.isFile) {
            target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IllegalStateException("无法创建目标目录") }
            val temp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.partial")
            try {
                var lastFileCopied = 0L
                val copied = StorageStreamTransfer.copyFileZeroCopy(
                    source = source,
                    target = temp,
                    isCancelled = { isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted },
                    onProgress = { copied, _ ->
                        val delta = copied - lastFileCopied
                        counter.bytes = if (delta > 0L && counter.bytes > Long.MAX_VALUE - delta) Long.MAX_VALUE else counter.bytes + delta
                        lastFileCopied = copied
                        if (counter.bytes - counter.lastPublishedBytes >= PersistentFileTaskWorker.PROGRESS_INTERVAL_BYTES || counter.bytes == counter.totalBytes) {
                            counter.lastPublishedBytes = counter.bytes
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (counter.lastSpeedSampleAtMs > 0L && counter.bytes >= counter.lastSpeedSampleBytes) {
                                val elapsedMs = now - counter.lastSpeedSampleAtMs
                                val deltaBytes = counter.bytes - counter.lastSpeedSampleBytes
                                if (elapsedMs >= 250L && deltaBytes > 0L) {
                                    val instantRate = deltaBytes * 1000.0 / elapsedMs.toDouble()
                                    counter.smoothedBytesPerSecond = if (counter.smoothedBytesPerSecond <= 0.0) instantRate
                                        else counter.smoothedBytesPerSecond * 0.72 + instantRate * 0.28
                                }
                            }
                            counter.lastSpeedSampleBytes = counter.bytes
                            counter.lastSpeedSampleAtMs = now
                            val speedSuffix = if (counter.smoothedBytesPerSecond > 0.0) {
                                " · ${formatSize(counter.smoothedBytesPerSecond.toLong())}/s"
                            } else ""
                            val remainingBytes = (counter.totalBytes - counter.bytes).coerceAtLeast(0L)
                            val etaSuffix = if (counter.smoothedBytesPerSecond > 0.0 && remainingBytes > 0L) {
                                val seconds = (remainingBytes / counter.smoothedBytesPerSecond).toLong().coerceAtLeast(0L)
                                " · 剩余 ${seconds / 60L}分${seconds % 60L}秒"
                            } else ""
                            offerCallbackProgress(
                                if (counter.totalBytes > 0L) ((counter.bytes.coerceAtMost(counter.totalBytes).toDouble() / counter.totalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0,
                                "正在复制 ${source.name}$speedSuffix$etaSuffix",
                                indeterminate = counter.totalBytes <= 0L,
                                completedBytes = counter.bytes,
                                totalBytes = counter.totalBytes.takeIf { it > 0L }
                            )
                        }
                    },
                    calculateSha256 = true
                )
                try {
                    // Verify both sides by content, not just length. The source digest is
                    // calculated after streaming, so same-length concurrent modifications
                    // during the copy are detected; hashing the staged file independently
                    // also detects short writes or storage corruption before publication.
                    val sourceDigest = sha256(source)
                    val stagedDigest = sha256(temp)
                    if (!sourceDigest.equals(stagedDigest, ignoreCase = true) ||
                        !sourceDigest.equals(copied.sha256.joinToString("") { "%02x".format(it) }, ignoreCase = true)) {
                        throw IllegalStateException("文件复制内容校验失败或源文件在复制期间发生变化：${source.name}")
                    }
                } finally {
                    copied.sha256.fill(0)
                }
                if (temp.length() != source.length()) throw IllegalStateException("文件长度不一致")
                // Files.move without REPLACE_EXISTING prevents a race from silently overwriting
                // a destination created after the initial existence check.
                try {
                    Files.move(temp.toPath(), target.toPath())
                } catch (e: java.nio.file.FileAlreadyExistsException) {
                    throw IllegalStateException("目标已存在，未覆盖：${target.name}", e)
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        } else {
            throw IllegalArgumentException("不支持复制的文件类型：${source.name}")
        }
    } catch (error: Exception) {
        // Cancellation sets isStopped before the coroutine unwinds. Cleanup must therefore
        // have a separate non-cancellable path or partially copied trees would be stranded.
        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
            runCatching { deleteTreeIgnoringCancellation(target) }
        }
        throw error
    }
}

internal fun PersistentFileTaskWorker.deleteTreeIgnoringCancellation(file: File) =
    deleteTreeInternal(file, checkCancel = false, onProgress = null)

internal suspend fun PersistentFileTaskWorker.deleteTreeCancellable(file: File, reportProgress: Boolean = false) {
    var visited = 0
    var deletedCount = 0
    var lastReportAt = 0L

    suspend fun remove(node: File, depth: Int) {
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("删除任务已取消")
        }
        if (!node.exists() && !Files.isSymbolicLink(node.toPath())) return
        if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++visited > PersistentFileTaskWorker.MAX_NODES) {
            throw IllegalArgumentException("删除目录层级或项目数量超过安全限制")
        }
        if (!Files.isSymbolicLink(node.toPath()) && node.isDirectory) {
            try {
                // Keep only the active recursion path in memory; do not enqueue every
                // child of a large flat directory before the first delete completes.
                Files.newDirectoryStream(node.toPath()).use { children ->
                    for (childPath in children) remove(childPath.toFile(), depth + 1)
                }
            } catch (error: java.nio.file.DirectoryIteratorException) {
                throw IllegalStateException("读取目录失败：${node.name}", error)
            }
        }
        if (!node.delete() && (node.exists() || Files.isSymbolicLink(node.toPath()))) {
            throw IllegalStateException("无法删除：${node.name}")
        }
        deletedCount++
        if (reportProgress) {
            val now = android.os.SystemClock.elapsedRealtime()
            // Report on the clock only: a per-item publish gate reopens on every node once a
            // single publish takes longer than the gate, which made deletion self-throttle.
            // Publishing is fire-and-forget, so the loop keeps its filesystem speed.
            if (deletedCount == 1 || now - lastReportAt >= 500L) {
                lastReportAt = now
                publishIndeterminateProgressAsync("已删除 $deletedCount 项：${node.name}")
            }
        }
    }

    remove(file, 0)
}

internal fun PersistentFileTaskWorker.deleteTreeInternal(root: File, checkCancel: Boolean, onProgress: ((String) -> Unit)?) {
    var visited = 0
    var deletedCount = 0

    fun remove(node: File, depth: Int) {
        if (checkCancel && (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted)) {
            throw CancellationException("删除任务已取消")
        }
        if (!node.exists() && !Files.isSymbolicLink(node.toPath())) return
        if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++visited > PersistentFileTaskWorker.MAX_NODES) {
            throw IllegalArgumentException("删除目录层级或项目数量超过安全限制")
        }
        if (!Files.isSymbolicLink(node.toPath()) && node.isDirectory) {
            try {
                Files.newDirectoryStream(node.toPath()).use { children ->
                    for (childPath in children) remove(childPath.toFile(), depth + 1)
                }
            } catch (error: java.nio.file.DirectoryIteratorException) {
                throw IllegalStateException("读取目录失败：${node.name}", error)
            }
        }
        if (!node.delete() && (node.exists() || Files.isSymbolicLink(node.toPath()))) {
            throw IllegalStateException("无法删除：${node.name}")
        }
        deletedCount++
        onProgress?.invoke("已删除 $deletedCount 项：${node.name}")
    }

    remove(root, 0)
}

internal fun PersistentFileTaskWorker.stagingTarget(target: File): File =
    File(target.parentFile, ".fm-$id.partial")

internal fun PersistentFileTaskWorker.backupTarget(target: File): File = File(target.parentFile, ".fm-$id.backup")

/** Publishes a verified staging tree. Existing data is first moved to a task-private backup. */
internal fun PersistentFileTaskWorker.publishStaging(staging: File, target: File, overwrite: Boolean) {
    val backup = backupTarget(target)
    var movedOldTarget = false
    if (target.exists() || Files.isSymbolicLink(target.toPath())) {
        if (!overwrite || Files.isSymbolicLink(target.toPath()) || backup.exists()) {
            throw IllegalStateException("目标已存在或覆盖事务冲突，未覆盖：${target.name}")
        }
        Files.move(target.toPath(), backup.toPath())
        movedOldTarget = true
    }
    try {
        Files.move(staging.toPath(), target.toPath())
    } catch (error: Exception) {
        if (movedOldTarget && backup.exists() && !target.exists()) {
            runCatching { Files.move(backup.toPath(), target.toPath()) }
        }
        if (error is java.nio.file.FileAlreadyExistsException) {
            throw IllegalStateException("目标已存在，未覆盖：${target.name}", error)
        }
        throw error
    }
}


internal suspend fun PersistentFileTaskWorker.sha256(file: File, onProgress: (suspend (Long) -> Unit)? = null): String {
    val beforeSize = file.length()
    val beforeModified = file.lastModified()
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    var readBytes = 0L
    try {
        FileInputStream(file).use { input ->
            while (true) {
                if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
                    throw CancellationException("SHA-256 计算已取消")
                }
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                digest.update(buffer, 0, count)
                readBytes = if (readBytes > Long.MAX_VALUE - count.toLong()) Long.MAX_VALUE else readBytes + count.toLong()
                onProgress?.invoke(readBytes)
            }
        }
        if (!file.exists() || file.length() != beforeSize || file.lastModified() != beforeModified) {
            throw IllegalStateException("计算期间源文件发生变化")
        }
        val result = digest.digest()
        try {
            return result.joinToString("") { "%02x".format(it) }
        } finally {
            result.fill(0)
        }
    } finally {
        buffer.fill(0)
        digest.reset()
    }
}

internal fun PersistentFileTaskWorker.encodeMarkerPath(path: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))

internal fun PersistentFileTaskWorker.decodeMarkerPath(value: String): String? =
    runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8) }.getOrNull()

internal fun PersistentFileTaskWorker.copyMarkerFile(): File {
    val directory = File(applicationContext.noBackupFilesDir, "persistent_copy_transactions")
    if (Files.isSymbolicLink(directory.toPath())) throw IllegalStateException("复制事务目录包含符号链接")
    if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("无法创建复制事务目录")
    if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath()) ||
        directory.canonicalFile.path != directory.absoluteFile.path) {
        throw IllegalStateException("复制事务目录路径不安全")
    }
    return File(directory, "$id.marker")
}

internal fun PersistentFileTaskWorker.copyMarkerContent(sourcePath: String, target: File, digest: String): String =
    "${encodeMarkerPath(sourcePath)}\n${encodeMarkerPath(target.absolutePath)}\n$digest"

internal data class PersistentCopyManifest(
    val sourcePath: String,
    val targetPath: String,
    val stagingPath: String,
    val backupPath: String,
    val digest: String
)

/** Durable intent and completion receipt for a copy transaction. Filesystem state
 * (target/staging/backup) determines the last committed step after process death. */
internal fun PersistentFileTaskWorker.readCopyManifest(): PersistentCopyManifest? {
    val marker = copyMarkerFile()
    if (!marker.isFile || Files.isSymbolicLink(marker.toPath()) || marker.length() !in 1..32_768L) return null
    val lines = runCatching { marker.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
    if (lines.size != 6 || lines[0] != "copy-txn-v1") return null
    val source = decodeMarkerPath(lines[1]) ?: return null
    val target = decodeMarkerPath(lines[2]) ?: return null
    val staging = decodeMarkerPath(lines[3]) ?: return null
    val backup = decodeMarkerPath(lines[4]) ?: return null
    val digest = lines[5]
    if (!File(source).isAbsolute || !File(target).isAbsolute || !File(staging).isAbsolute ||
        !File(backup).isAbsolute || !digest.matches(Regex("[0-9a-f]{64}"))) return null
    return PersistentCopyManifest(source, target, staging, backup, digest)
}

internal fun PersistentFileTaskWorker.writeCopyManifest(
    source: File, target: File, staging: File, backup: File, digest: String
) {
    require(digest.matches(Regex("[0-9a-f]{64}"))) { "复制事务摘要格式无效" }
    val marker = copyMarkerFile()
    val directory = marker.parentFile ?: throw IllegalStateException("复制事务目录无效")
    if (Files.isSymbolicLink(directory.toPath()) || Files.isSymbolicLink(marker.toPath())) {
        throw IllegalStateException("复制事务清单路径不安全")
    }
    val temporary = File(directory, "${marker.name}.tmp")
    if (Files.isSymbolicLink(temporary.toPath())) throw IllegalStateException("复制事务临时清单路径不安全")
    val payload = listOf(
        "copy-txn-v1", encodeMarkerPath(source.absolutePath), encodeMarkerPath(target.absolutePath),
        encodeMarkerPath(staging.absolutePath), encodeMarkerPath(backup.absolutePath), digest
    ).joinToString("\n").toByteArray(Charsets.UTF_8)
    try {
        FileOutputStream(temporary).use { output -> output.write(payload); output.flush(); output.fd.sync() }
        try {
            Files.move(temporary.toPath(), marker.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), marker.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (error: Exception) {
        runCatching { Files.deleteIfExists(temporary.toPath()) }
        throw IllegalStateException("无法持久化复制事务清单", error)
    } finally {
        payload.fill(0)
    }
}

internal fun PersistentFileTaskWorker.copyManifestMatches(
    manifest: PersistentCopyManifest, sourcePath: String?, target: File, staging: File, backup: File
): Boolean = sourcePath != null && manifest.sourcePath == sourcePath &&
    manifest.targetPath == target.absolutePath && manifest.stagingPath == staging.absolutePath &&
    manifest.backupPath == backup.absolutePath


internal fun PersistentFileTaskWorker.readCopyReceipt(sourcePath: String?, target: File): String? {
    if (sourcePath.isNullOrBlank()) return null
    readCopyManifest()?.let { manifest ->
        if (manifest.sourcePath == sourcePath && manifest.targetPath == target.absolutePath) return "v3:${manifest.digest}"
    }
    val marker = copyMarkerFile()
    if (!marker.isFile || Files.isSymbolicLink(marker.toPath())) return null
    val lines = runCatching { marker.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
    if (lines.size != 3 || decodeMarkerPath(lines[0]) != sourcePath ||
        decodeMarkerPath(lines[1]) != target.absolutePath) return null
    val storedDigest = lines[2]
    return when {
        storedDigest.matches(Regex("v2:[0-9a-f]{64}")) -> storedDigest
        storedDigest.matches(Regex("[0-9a-f]{64}")) -> "v1:$storedDigest" // pre-streaming receipt
        else -> null
    }
}

internal suspend fun PersistentFileTaskWorker.copyReceiptMatches(target: File, receipt: String): Boolean =
    when {
        receipt.startsWith("v3:") -> treeDigest(target) == receipt.removePrefix("v3:")
        receipt.startsWith("v2:") -> treeDigest(target) == receipt.removePrefix("v2:")
        receipt.startsWith("v1:") -> treeDigestLegacy(target) == receipt.removePrefix("v1:")
        else -> false
    }

internal fun PersistentFileTaskWorker.writeCopyReceipt(sourcePath: String, target: File, digest: String) {
    require(digest.matches(Regex("[0-9a-f]{64}"))) { "复制事务摘要格式无效" }
    val marker = copyMarkerFile()
    if (Files.isSymbolicLink(marker.toPath())) throw IllegalStateException("复制事务收据路径包含符号链接")
    FileOutputStream(marker).use { output ->
        output.write(copyMarkerContent(sourcePath, target, "v2:$digest").toByteArray(Charsets.UTF_8))
        output.fd.sync()
    }
}

internal fun PersistentFileTaskWorker.moveMarkerContent(source: File, target: File): String =
    "${encodeMarkerPath(source.absolutePath)}\n${encodeMarkerPath(target.absolutePath)}\n${encodeMarkerPath(moveTrashFile(source).absolutePath)}"

internal fun PersistentFileTaskWorker.moveMarkerMatches(marker: File, source: File, target: File): Boolean {
    if (!marker.isFile || Files.isSymbolicLink(marker.toPath())) return false
    return runCatching {
        val stored = marker.readText(Charsets.UTF_8)
        stored == moveMarkerContent(source, target) ||
            stored == "${source.absolutePath}\n${target.absolutePath}" // legacy receipt from the previous worker revision
    }.getOrDefault(false)
}

internal fun PersistentFileTaskWorker.moveTrashFile(source: File): File =
    File(source.parentFile, ".fm-$id.moving")

internal fun PersistentFileTaskWorker.deletionTrashFile(source: File): File =
    File(source.parentFile, ".fm-$id.deleting")

/** Atomically detaches the verified source before recursive cleanup, so cancellation
 * cannot leave a half-deleted tree at the user's original path. */
internal fun PersistentFileTaskWorker.moveSourceToTrash(source: File) {
    val trash = moveTrashFile(source)
    if (Files.isSymbolicLink(trash.toPath())) {
        throw IllegalStateException("移动清理暂存路径包含符号链接，已保留源文件")
    }
    if (source.exists() || Files.isSymbolicLink(source.toPath())) {
        if (trash.exists()) throw IllegalStateException("移动清理暂存路径已存在，未覆盖")
        Files.move(source.toPath(), trash.toPath())
    }
    if (trash.exists()) deleteTreeIgnoringCancellation(trash)
}

internal fun PersistentFileTaskWorker.moveMarkerFile(): File {
    val directory = File(applicationContext.noBackupFilesDir, "persistent_move_transactions")
    if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("无法创建移动事务目录")
    return File(directory, "$id.marker")
}

internal fun PersistentFileTaskWorker.cleanupExpiredMoveMarkers() {
    val directory = File(applicationContext.noBackupFilesDir, "persistent_move_transactions")
    val cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
    runCatching {
        Files.newDirectoryStream(directory.toPath()).use { markers ->
            for (markerPath in markers) {
        val marker = markerPath.toFile()
        if (!marker.isFile || marker.lastModified() >= cutoff || Files.isSymbolicLink(markerPath)) continue
        val taskId = marker.nameWithoutExtension
        try {
            val lines = marker.readLines(Charsets.UTF_8)
            // New receipts store the trash path explicitly. Older two-line receipts
            // can still be recovered from their recorded source path and task UUID.
            val storedTrashPath = lines.getOrNull(2).orEmpty()
            val recordedSource = decodeMarkerPath(lines.getOrNull(0).orEmpty())
                ?: lines.getOrNull(0).orEmpty()
            val sourceFile = recordedSource.takeIf { it.isNotBlank() }?.let(::File)
            if (sourceFile == null || !sourceFile.isAbsolute || sourceFile.parentFile == null || lines.size < 2) {
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id, "过期移动事务标记内容不完整，保留待核查",
                    "marker=${marker.name}"
                )
                continue
            }
            val trashPath = (decodeMarkerPath(storedTrashPath) ?: storedTrashPath)
                .ifBlank { File(sourceFile.parentFile, ".fm-$taskId.moving").absolutePath }
            if (trashPath.isNotBlank()) {
                val trash = File(trashPath)
                val parent = trash.parentFile
                val safeTrash = trash.isAbsolute && trash.name == ".fm-$taskId.moving" &&
                    parent != null && parent.exists() && parent.isDirectory &&
                    !Files.isSymbolicLink(parent.toPath()) &&
                    parent.canonicalFile.path == parent.absoluteFile.path &&
                    !Files.isSymbolicLink(trash.toPath())
                if (!safeTrash) {
                    PersistentTaskDiagnosticJournal.record(
                        applicationContext, id, "过期移动事务标记路径不安全，保留待核查",
                        "marker=${marker.name}"
                    )
                    continue
                }
                if (trash.exists()) deleteTreeIgnoringCancellation(trash)
                // Do not discard the recovery receipt until the detached source tree
                // is demonstrably gone. A failed/partial cleanup must remain retryable.
                if (trash.exists() || Files.isSymbolicLink(trash.toPath())) {
                    PersistentTaskDiagnosticJournal.record(
                        applicationContext, id, "过期移动暂存清理未完成，保留事务标记",
                        "marker=${marker.name}; trash=${trash.name}"
                    )
                    continue
                }
            }
            if (!marker.delete() && marker.exists()) {
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id, "过期移动事务标记删除失败",
                    "marker=${marker.name}"
                )
            }
        } catch (error: Exception) {
            // Keep the marker whenever parsing or trash cleanup fails; it is the only
            // durable pointer that may allow a later run to finish this transaction.
            PersistentTaskDiagnosticJournal.record(
                applicationContext, id, "过期移动事务清理异常，保留事务标记",
                "marker=${marker.name}; error=${error.javaClass.simpleName}: ${error.message}"
            )
        }
            }
        }
    }.onFailure { error ->
        PersistentTaskDiagnosticJournal.record(
            applicationContext, id, "移动事务目录无法枚举，保留全部恢复标记",
            "error=${error.javaClass.simpleName}: ${error.message}"
        )
    }
}

internal fun PersistentFileTaskWorker.cleanupExpiredCopyMarkers() {
    val directory = File(applicationContext.noBackupFilesDir, "persistent_copy_transactions")
    val cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L
    runCatching {
        Files.newDirectoryStream(directory.toPath()).use { markers ->
            for (markerPath in markers) {
                val marker = markerPath.toFile()
                if (marker.isFile && marker.lastModified() < cutoff && !Files.isSymbolicLink(markerPath)) {
                    runCatching { Files.deleteIfExists(markerPath) }
                }
            }
        }
    }.onFailure { error ->
        PersistentTaskDiagnosticJournal.record(
            applicationContext, id, "复制事务目录无法枚举，保留恢复标记",
            "error=${error.javaClass.simpleName}: ${error.message}"
        )
    }
}


internal suspend fun PersistentFileTaskWorker.measureBytes(
    root: File,
    onProgress: (suspend (nodes: Int, bytes: Long, name: String) -> Unit)? = null
): Long {
    var total = 0L
    var nodes = 0
    var lastReportAt = 0L

    suspend fun visit(item: File, depth: Int) {
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) throw CancellationException("目录扫描已取消")
        if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++nodes > PersistentFileTaskWorker.MAX_NODES) {
            throw IllegalArgumentException("目录层级或项目数量超过安全限制")
        }
        if (Files.isSymbolicLink(item.toPath())) throw IllegalArgumentException("目录中包含符号链接")
        if (item.isDirectory) {
            try {
                // Depth-first streaming keeps auxiliary memory proportional to tree depth.
                Files.newDirectoryStream(item.toPath()).use { children ->
                    for (childPath in children) visit(childPath.toFile(), depth + 1)
                }
            } catch (error: java.nio.file.DirectoryIteratorException) {
                throw IllegalStateException("无法读取目录：${item.name}", error)
            }
        } else if (item.isFile) {
            val length = item.length().coerceAtLeast(0L)
            total = if (Long.MAX_VALUE - total < length) Long.MAX_VALUE else total + length
        } else {
            throw IllegalArgumentException("不支持的文件类型：${item.name}")
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (onProgress != null && (nodes == 1 || nodes % 32 == 0 || now - lastReportAt >= 750L)) {
            lastReportAt = now
            onProgress.invoke(nodes, total, item.name)
        }
    }

    visit(root, 0)
    return total
}

/**
 * Order-independent streaming tree digest. A directory is represented by a count,
 * a modular sum and an XOR of its child contributions, so a wide directory never
 * requires listFiles() or an in-memory sort. The child contribution includes the
 * name and the child's digest, preserving names and hierarchy in the final hash.
 */
internal suspend fun PersistentFileTaskWorker.treeDigest(
    file: File,
    totalBytes: Long? = null,
    detail: String = "正在校验文件"
): String {
    var visitedNodes = 0
    var processedBytes = 0L
    var lastPublishedBytes = 0L

    fun cancelled(): Boolean =
        isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted

    fun addUnsigned256(accumulator: ByteArray, value: ByteArray) {
        var carry = 0L
        for (index in accumulator.lastIndex downTo 0) {
            val sum = (accumulator[index].toInt() and 0xff).toLong() +
                (value[index].toInt() and 0xff).toLong() + carry
            accumulator[index] = sum.toByte()
            carry = sum ushr 8
        }
    }

    suspend fun visit(node: File, depth: Int): ByteArray {
        if (cancelled()) throw CancellationException("目录校验已取消")
        if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++visitedNodes > PersistentFileTaskWorker.MAX_NODES) {
            throw IllegalArgumentException("目录层级或项目数量超过安全限制")
        }
        if (Files.isSymbolicLink(node.toPath())) throw IllegalStateException("目录中包含符号链接")

        if (node.isDirectory) {
            val sum = ByteArray(32)
            val xor = ByteArray(32)
            var childCount = 0L
            val entryDigest = MessageDigest.getInstance("SHA-256")
            try {
                Files.newDirectoryStream(node.toPath()).use { children ->
                    for (childPath in children) {
                        if (cancelled()) throw CancellationException("目录校验已取消")
                        val childName = childPath.fileName.toString().toByteArray(Charsets.UTF_8)
                        val childDigest = visit(childPath.toFile(), depth + 1)
                        try {
                            entryDigest.update("hidden-file-manager-tree-entry-v2".toByteArray(Charsets.US_ASCII))
                            entryDigest.update(0.toByte())
                            entryDigest.update(childName)
                            entryDigest.update(0.toByte())
                            entryDigest.update(childDigest)
                            val contribution = entryDigest.digest()
                            try {
                                addUnsigned256(sum, contribution)
                                for (index in xor.indices) xor[index] = (xor[index].toInt() xor contribution[index].toInt()).toByte()
                            } finally {
                                contribution.fill(0)
                            }
                        } finally {
                            childDigest.fill(0)
                            childName.fill(0)
                        }
                        childCount++
                    }
                }
            } catch (error: java.nio.file.DirectoryIteratorException) {
                throw IllegalStateException("无法读取目录：${node.name}", error)
            }
            return MessageDigest.getInstance("SHA-256").run {
                update("hidden-file-manager-tree-directory-v2".toByteArray(Charsets.US_ASCII))
                update(0.toByte())
                update(java.nio.ByteBuffer.allocate(java.lang.Long.BYTES).putLong(childCount).array())
                update(sum)
                update(xor)
                digest()
            }
        }

        if (!node.isFile) throw IllegalStateException("不支持的文件类型：${node.name}")
        val fileLength = node.length().coerceAtLeast(0L)
        val fileDigestHex = sha256(node) { bytes ->
            val done = if (processedBytes > Long.MAX_VALUE - bytes) Long.MAX_VALUE else processedBytes + bytes
            if (totalBytes != null &&
                (done - lastPublishedBytes >= PersistentFileTaskWorker.PROGRESS_INTERVAL_BYTES || done >= totalBytes)) {
                lastPublishedBytes = done
                publishProgress(done.coerceAtMost(totalBytes), totalBytes, detail)
            }
        }
        processedBytes = if (processedBytes > Long.MAX_VALUE - fileLength) Long.MAX_VALUE else processedBytes + fileLength
        val fileDigestBytes = ByteArray(32) { index -> fileDigestHex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        try {
            return MessageDigest.getInstance("SHA-256").run {
                update("hidden-file-manager-tree-file-v2".toByteArray(Charsets.US_ASCII))
                update(0.toByte())
                update(java.nio.ByteBuffer.allocate(java.lang.Long.BYTES).putLong(fileLength).array())
                update(fileDigestBytes)
                digest()
            }
        } finally {
            fileDigestBytes.fill(0)
        }
    }

    val rootDigest = visit(file, 0)
    try {
        return rootDigest.joinToString("") { "%02x".format(it) }
    } finally {
        rootDigest.fill(0)
    }
}

/** Validates a receipt written by the previous sorted-tree digest implementation. */
internal suspend fun PersistentFileTaskWorker.treeDigestLegacy(
    file: File,
    totalBytes: Long? = null,
    detail: String = "正在校验文件"
): String {
    val md = MessageDigest.getInstance("SHA-256")
    var visitedNodes = 0
    var processedBytes = 0L
    var lastPublishedBytes = 0L
    suspend fun visit(node: File, relative: String, depth: Int) {
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("目录校验已取消")
        }
        if (depth > PersistentFileTaskWorker.MAX_DEPTH || ++visitedNodes > PersistentFileTaskWorker.MAX_NODES) {
            throw IllegalArgumentException("目录层级或项目数量超过安全限制")
        }
        md.update(relative.toByteArray(Charsets.UTF_8))
        md.update(0.toByte())
        if (Files.isSymbolicLink(node.toPath())) throw IllegalStateException("目录中包含符号链接")
        if (node.isDirectory) {
            // Legacy digest compatibility requires lexicographic child order. Collect
            // only the current directory's children (not a second File[]), then sort.
            val children = ArrayList<File>()
            try {
                Files.newDirectoryStream(node.toPath()).use { stream ->
                    for (path in stream) children += path.toFile()
                }
            } catch (error: Exception) {
                throw IllegalStateException("无法读取目录", error)
            }
            children.sortBy { it.name }
            children.forEach { visit(it, "$relative/${it.name}", depth + 1) }
        } else if (node.isFile) {
            val fileLength = node.length()
            val digest = sha256(node) { bytes ->
                val done = if (processedBytes > Long.MAX_VALUE - bytes) Long.MAX_VALUE else processedBytes + bytes
                if (totalBytes != null &&
                    (done - lastPublishedBytes >= PersistentFileTaskWorker.PROGRESS_INTERVAL_BYTES || done >= totalBytes)) {
                    lastPublishedBytes = done
                    publishProgress(done.coerceAtMost(totalBytes), totalBytes, detail)
                }
            }
            md.update(digest.toByteArray(Charsets.US_ASCII))
            processedBytes = if (processedBytes > Long.MAX_VALUE - fileLength) Long.MAX_VALUE else processedBytes + fileLength
        } else throw IllegalStateException("不支持的文件类型")
    }
    visit(file, "", 0)
    val result = md.digest()
    try {
        return result.joinToString("") { "%02x".format(it) }
    } finally {
        result.fill(0)
        md.reset()
    }
}
