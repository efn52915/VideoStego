package com.example.videostego

import androidx.work.ListenableWorker.Result
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

/**
 * Ordinary file-task execution. The WorkManager adapter owns lifecycle/dispatch only;
 * this file owns copy, move, delete and rename workflows including their durable
 * transaction receipts and rollback rules.
 */
/**
 * Storage-analyzer cleanup is intentionally non-recursive: if the directory gained
 * contents after scanning, the policy refuses to remove it.
 */
internal suspend fun PersistentFileTaskWorker.executeDeleteEmptyDirectoryTask(sourcePath: String?): Result =
    withContext(Dispatchers.IO) {
        failurePhase = "清理空文件夹"
        val raw = sourcePath?.takeIf { it.isNotBlank() && File(it).isAbsolute }
            ?: return@withContext taskFailure("空文件夹路径无效")
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("空文件夹清理已取消")
        }
        try {
            EmptyDirectoryDeletionPolicy.deleteIfEmpty(File(raw).toPath())
        } catch (error: Exception) {
            return@withContext taskFailure("空文件夹未删除：${error.message ?: error.javaClass.simpleName}")
        }
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to "empty_directory_deleted"))
    }

internal suspend fun PersistentFileTaskWorker.executeDeleteFileTask(sourcePath: String?): Result =
    withContext(Dispatchers.IO) {
        failurePhase = "删除文件"
        val raw = sourcePath?.takeIf { it.isNotBlank() && File(it).isAbsolute }
            ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        val candidate = File(raw)
        val trash = deletionTrashFile(candidate)
        // Recover an interrupted delete first. The original path is atomically
        // detached before recursive cleanup, so cancellation cannot leave a
        // partially deleted tree at the user's visible path.
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("删除任务已取消")
        }
        if (trash.exists() || Files.isSymbolicLink(trash.toPath())) {
            publishIndeterminateProgress("正在清理删除暂存…")
            deleteTreeCancellable(trash, reportProgress = true)
            return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to "deleted"))
        }
        if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) {
            return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to "deleted"))
        }
        val parent = candidate.parentFile ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        if (!parent.exists() || !parent.isDirectory || Files.isSymbolicLink(parent.toPath()) ||
            parent.canonicalFile.path != parent.absoluteFile.path) {
            return@withContext taskFailure("删除路径的父目录不安全")
        }
        // Validate ordinary nodes, but unlink a final-component symlink itself.
        if (!Files.isSymbolicLink(candidate.toPath()) && safeInput(raw) == null) {
            return@withContext taskFailure("删除源路径不安全")
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("删除任务已取消")
        }
        val detached = try {
            Files.move(candidate.toPath(), trash.toPath())
            true
        } catch (error: java.io.IOException) {
            // Android FUSE / external storage (e.g. vivo) can reject renaming a busy
            // directory or file to .deleting with EBUSY (Device or resource busy).
            // Fall back to direct NOFOLLOW_LINKS recursive deletion.
            PersistentTaskDiagnosticJournal.record(
                applicationContext, id, "删除前重命名暂存失败，改为直接删除",
                "reason=${error.javaClass.simpleName}: ${error.message}"
            )
            false
        }
        try {
            if (detached) {
                deleteTreeCancellable(trash, reportProgress = true)
            } else {
                deleteTreeCancellable(candidate, reportProgress = true)
            }
        } catch (cancelled: CancellationException) {
            if (detached && (trash.exists() || Files.isSymbolicLink(trash.toPath())) &&
                !candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) {
                val restored = runCatching {
                    Files.move(trash.toPath(), candidate.toPath())
                    true
                }.getOrElse {
                    runCatching { trash.renameTo(candidate) }.getOrDefault(false)
                }
                PersistentTaskDiagnosticJournal.record(
                    applicationContext, id,
                    if (restored) "删除取消，已恢复未删完的暂存路径" else "删除取消，暂存路径恢复失败",
                    "restored=$restored; trash=${trash.name}"
                )
            }
            throw cancelled
        }
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to "deleted"))

    }

internal suspend fun PersistentFileTaskWorker.executeRenameFileTask(sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
        val source = safeInput(sourcePath) ?: return@withContext taskFailure("重命名源文件不存在或路径不安全")
        val target = safeTarget(targetPath) ?: return@withContext taskFailure("重命名目标已存在或路径不安全")
        val sourceParent = source.parentFile ?: return@withContext taskFailure("不能重命名存储根目录")
        val targetParent = target.parentFile ?: return@withContext taskFailure("重命名目标目录无效")
        if (sourceParent.canonicalFile.path != targetParent.canonicalFile.path || pathsOverlap(source, target)) {
            return@withContext taskFailure("重命名只能在同一目录内进行")
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("重命名任务已取消")
        }
        Files.move(source.toPath(), target.toPath())
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))

    }

internal suspend fun PersistentFileTaskWorker.executeBatchRenameTask(sourcePath: String?): Result =
    withContext(Dispatchers.IO) {
        val resultText = try {
            PersistentBatchRenameStore.execute(
                applicationContext,
                sourcePath,
                { isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted },
                { percent, detail ->
                    setProgressAsync(workDataOf(PersistentFileTaskWorker.KEY_PERCENT to percent, PersistentFileTaskWorker.KEY_DETAIL to detail))
                }
            )
        } catch (cancelled: InterruptedException) {
            throw CancellationException("批量重命名任务已取消").also { it.initCause(cancelled) }
        }
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to resultText))

    }

internal suspend fun PersistentFileTaskWorker.executeMoveFileTask(sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
        val rawSource = sourcePath?.takeIf { it.isNotBlank() && File(it).isAbsolute }
            ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        val rawTarget = targetPath?.takeIf { it.isNotBlank() && File(it).isAbsolute }
            ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("移动任务已取消")
        }
        val sourceCandidate = File(rawSource)
        val sourceParent = sourceCandidate.parentFile
        if (sourceParent == null || !sourceParent.exists() || !sourceParent.isDirectory ||
            Files.isSymbolicLink(sourceParent.toPath()) ||
            sourceParent.canonicalFile.path != sourceParent.absoluteFile.path ||
            (sourceCandidate.exists() && safeInput(rawSource) == null) ||
            Files.isSymbolicLink(sourceCandidate.toPath())) {
            return@withContext taskFailure("移动源路径无效或不安全")
        }
        val overwrite = inputData.getBoolean(PersistentFileTaskWorker.KEY_OVERWRITE, false)
        val targetCandidate = safeTarget(rawTarget, allowExisting = true) ?:
            return@withContext taskFailure("移动目标路径无效或不安全")
        if (pathsOverlapPaths(rawSource, targetCandidate)) {
            return@withContext taskFailure("移动目标不能与源文件或源目录重叠")
        }
        val backup = backupTarget(targetCandidate)

        // Recover an interrupted overwrite transaction. If the new target was
        // published and matches the source, finish the move; otherwise restore
        // the previous target before attempting the operation again.
        if (backup.exists() || Files.isSymbolicLink(backup.toPath())) {
            if (Files.isSymbolicLink(backup.toPath())) {
                return@withContext taskFailure("移动覆盖备份包含符号链接，源文件已保留")
            }
            val expectedMarker = moveMarkerContent(sourceCandidate, targetCandidate)
            val marker = moveMarkerFile()
            val markerMatches = moveMarkerMatches(marker, sourceCandidate, targetCandidate)
            if (targetCandidate.exists() && !sourceCandidate.exists() &&
                !Files.isSymbolicLink(sourceCandidate.toPath()) && markerMatches) {
                moveSourceToTrash(sourceCandidate)
                runCatching { deleteTreeIgnoringCancellation(backup) }
                return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to targetCandidate.absolutePath))
            }
            if (targetCandidate.exists() && sourceCandidate.exists() &&
                runCatching { treeDigest(sourceCandidate) == treeDigest(targetCandidate) }.getOrDefault(false)) {
                FileOutputStream(marker).use { output ->
                    output.write(expectedMarker.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                moveSourceToTrash(sourceCandidate)
                runCatching { deleteTreeIgnoringCancellation(backup) }
                return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to targetCandidate.absolutePath))
            }
            if (!targetCandidate.exists() && !Files.isSymbolicLink(targetCandidate.toPath())) {
                Files.move(backup.toPath(), targetCandidate.toPath())
            } else {
                return@withContext taskFailure("检测到未完成的覆盖事务，未删除源文件")
            }
        }

        // A worker may be stopped after publishing the verified destination but
        // before WorkManager records success. On retry, finish the move only when
        // both trees still exist and their content digests match exactly.
        val moveMarker = moveMarkerFile()
        val markerContent = moveMarkerContent(sourceCandidate, targetCandidate)
        val ownsMoveTarget = moveMarkerMatches(moveMarker, sourceCandidate, targetCandidate)
        if (!sourceCandidate.exists() && !Files.isSymbolicLink(sourceCandidate.toPath())) {
            if (ownsMoveTarget && targetCandidate.exists() &&
                targetCandidate.canonicalFile.path == targetCandidate.absoluteFile.path) {
                moveSourceToTrash(sourceCandidate)
                return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to targetCandidate.absolutePath))
            }
            return@withContext taskFailure("移动源文件不存在，且没有可验证的本任务提交记录")
        }
        val source = safeInput(rawSource) ?: return@withContext taskFailure("移动源文件不存在或路径不安全")
        if (pathsOverlap(source, targetCandidate)) return@withContext taskFailure("移动目标不能与源文件或源目录重叠")
        if (targetCandidate.exists() && ownsMoveTarget && runAttemptCount > 0) {
            if (Files.isSymbolicLink(targetCandidate.toPath()) ||
                targetCandidate.canonicalFile.path != targetCandidate.absoluteFile.path) {
                return@withContext taskFailure("目标路径不安全")
            }
            val sourceDigest = treeDigest(source)
            val targetDigest = treeDigest(targetCandidate)
            if (sourceDigest != targetDigest) {
                return@withContext taskFailure("目标或源文件已变化，未删除源文件")
            }
            moveSourceToTrash(source)
            if (backup.exists()) runCatching { deleteTreeIgnoringCancellation(backup) }
            return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to targetCandidate.absolutePath))
        }
        if (targetCandidate.exists() && !overwrite) {
            return@withContext taskFailure("目标已存在，未覆盖")
        }
        val target = safeTarget(rawTarget, allowExisting = overwrite) ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        failurePhase = "执行移动操作"
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) {
            if (Files.isSymbolicLink(moveMarker.toPath())) {
                throw IllegalStateException("移动事务标记路径包含符号链接")
            }
            // Persist ownership BEFORE the fast same-volume move. If the process
            // dies after the filesystem commit but before WorkManager records
            // success, the retry can prove that this task created the destination.
            // Files.move without REPLACE_EXISTING also closes the target-creation
            // race that File.renameTo() could otherwise turn into an overwrite.
            val markerReady = runCatching {
                FileOutputStream(moveMarker).use { output ->
                    output.write(markerContent.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
            }.isSuccess
            if (markerReady) {
                if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
                    // The marker belongs to this serialized task; remove it when the
                    // atomic move has not started so a cancelled request leaves no residue.
                    runCatching { moveMarker.delete() }
                    throw CancellationException("移动任务已取消")
                }
                val moved = try {
                    Files.move(source.toPath(), target.toPath())
                    true
                } catch (_: Exception) {
                    // Some providers can report an error after the rename has
                    // reached the filesystem. Accept only the task-owned target
                    // with the source absent; otherwise continue through the
                    // verified staging-copy path without overwriting anything.
                    !source.exists() && !Files.isSymbolicLink(source.toPath()) &&
                        target.exists() && !Files.isSymbolicLink(target.toPath()) &&
                        moveMarkerMatches(moveMarker, sourceCandidate, targetCandidate)
                }
                if (moved) {
                    if (backup.exists()) runCatching { deleteTreeIgnoringCancellation(backup) }
                    safeSetProgress(workDataOf(
                        PersistentFileTaskWorker.KEY_PROGRESS to 100L,
                        PersistentFileTaskWorker.KEY_TOTAL to 100L,
                        PersistentFileTaskWorker.KEY_PERCENT to 100,
                        PersistentFileTaskWorker.KEY_DETAIL to "移动完成",
                        PersistentFileTaskWorker.KEY_INDETERMINATE to false,
                        PersistentFileTaskWorker.KEY_PROGRESS_IS_BYTES to false,
                        PersistentFileTaskWorker.KEY_PROGRESS_UPDATED_AT to System.currentTimeMillis()
                    ))
                    return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))
                }
            }
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("移动任务已取消")
        }
        val staging = stagingTarget(target)
        if (staging.exists() || Files.isSymbolicLink(staging.toPath())) {
            deleteTreeIgnoringCancellation(staging)
        }
        val totalBytes = measureBytes(source)
        val sourceBefore = treeDigest(source, totalBytes, "移动前校验")
        copyNode(source, staging, counter = PersistentFileTaskWorker.CopyCounter(totalBytes = totalBytes))
        publishProgress(totalBytes, totalBytes, "移动校验中")
        val verification = try {
            Triple(
                sourceBefore,
                treeDigest(source, totalBytes, "正在校验源文件"),
                treeDigest(staging, totalBytes, "正在校验目标副本")
            )
        }
        catch (verificationError: Exception) {
            runCatching { deleteTreeIgnoringCancellation(staging) }
            throw verificationError
        }
        if (verification.first != verification.second || verification.second != verification.third) {
            deleteTreeIgnoringCancellation(staging)
            throw IllegalStateException("移动期间源文件发生变化或校验不一致，源文件已保留")
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            deleteTreeIgnoringCancellation(staging)
            throw CancellationException("移动任务已取消")
        }
        publishStaging(staging, target, overwrite)
        // Re-check both trees after publication and immediately before source
        // detachment. If the source changed during the publish window, keep it.
        if (treeDigest(source, totalBytes, "移动发布前复核") !=
            treeDigest(target, totalBytes, "正在复核目标副本")) {
            throw IllegalStateException("发布后源文件发生变化，已保留源文件和目标副本")
        }
        val marker = moveMarkerFile()
        try {
            FileOutputStream(marker).use { output ->
                output.write(moveMarkerContent(source, target).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
        } catch (markerError: Exception) {
            // The verified destination is retained. Never delete it merely because
            // the receipt could not be persisted; the original source is untouched.
            throw IllegalStateException("无法写入移动事务标记，源文件已保留；目标副本已保留", markerError)
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("移动任务已取消；目标副本已验证，源文件已保留")
        }
        moveSourceToTrash(source)
        if (backup.exists()) runCatching { deleteTreeIgnoringCancellation(backup) }
        // Keep this tiny private receipt until expiry so a process death between
        // unlink and WorkManager's success commit can be recognized on retry.
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))

    }

internal suspend fun PersistentFileTaskWorker.executeCopyFileTask(sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("复制任务已取消")
        }
        val rawSource = sourcePath?.takeIf { it.isNotBlank() && File(it).isAbsolute }
            ?: return@withContext taskFailure("复制源路径无效")
        val overwrite = inputData.getBoolean(PersistentFileTaskWorker.KEY_OVERWRITE, false)
        val target = safeTarget(targetPath, allowExisting = true)
            ?: return@withContext taskFailure("复制目标路径无效或不安全")
        if (pathsOverlapPaths(rawSource, target)) {
            return@withContext taskFailure("复制目标不能与源文件或源目录重叠")
        }
        val staging = stagingTarget(target)
        val backup = backupTarget(target)
        val marker = copyMarkerFile()

        // A committed v3 manifest is also the durable success receipt. This closes
        // the crash window between publishing the target and WorkManager committing success.
        val manifest = readCopyManifest()
        if (manifest != null) {
            if (!copyManifestMatches(manifest, rawSource, target, staging, backup) ||
                Files.isSymbolicLink(staging.toPath()) || Files.isSymbolicLink(backup.toPath())) {
                return@withContext taskFailure("复制事务清单与当前任务不匹配，已保留所有文件")
            }
            val targetMatches = target.exists() &&
                runCatching { treeDigest(target) == manifest.digest }.getOrDefault(false)
            val action = PersistentCopyRecoveryPolicy.decide(
                targetMatches, target.exists(), staging.exists(), backup.exists(), overwrite
            )
            when (action) {
                PersistentCopyRecoveryPolicy.Action.COMPLETE -> {
                    if (backup.exists()) deleteTreeIgnoringCancellation(backup)
                    if (staging.exists()) deleteTreeIgnoringCancellation(staging)
                    return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))
                }
                PersistentCopyRecoveryPolicy.Action.PUBLISH_STAGING -> {
                    if (runCatching { treeDigest(staging) == manifest.digest }.getOrDefault(false).not()) {
                        return@withContext taskFailure("复制暂存内容与事务摘要不一致，已保留源文件和备份")
                    }
                    if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                        Files.move(target.toPath(), backup.toPath())
                    }
                    if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
                        throw CancellationException("复制恢复已取消")
                    }
                    Files.move(staging.toPath(), target.toPath())
                    if (treeDigest(target, detail = "复制恢复后校验") != manifest.digest) {
                        throw IllegalStateException("复制恢复发布后校验失败；源文件和覆盖备份均已保留")
                    }
                    if (backup.exists()) deleteTreeIgnoringCancellation(backup)
                    return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))
                }
                PersistentCopyRecoveryPolicy.Action.RESTORE_BACKUP_AND_RETRY -> {
                    Files.move(backup.toPath(), target.toPath())
                    if (!marker.delete() && marker.exists()) {
                        return@withContext taskFailure("已恢复原目标，但无法清理复制事务清单")
                    }
                }
                PersistentCopyRecoveryPolicy.Action.RETRY -> {
                    if (!marker.delete() && marker.exists()) return@withContext taskFailure("无法清理失效复制事务清单")
                }
                PersistentCopyRecoveryPolicy.Action.CONFLICT ->
                    return@withContext taskFailure("复制目标与事务记录不一致，拒绝覆盖或删除现有数据")
            }
        } else if (marker.exists() || Files.isSymbolicLink(marker.toPath())) {
            // Keep compatibility with the previous three-line receipt format.
            val legacyReceipt = readCopyReceipt(rawSource, target)
            if (legacyReceipt != null && target.exists()) {
                if (runCatching { copyReceiptMatches(target, legacyReceipt) }.getOrDefault(false)) {
                    if (backup.exists()) deleteTreeIgnoringCancellation(backup)
                    return@withContext Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))
                }
                return@withContext taskFailure("本任务已发布的目标内容发生变化，拒绝再次覆盖")
            }
            if (backup.exists() || Files.isSymbolicLink(backup.toPath())) {
                if (Files.isSymbolicLink(backup.toPath())) return@withContext taskFailure("覆盖备份路径不安全")
                if (!target.exists()) Files.move(backup.toPath(), target.toPath())
                else return@withContext taskFailure("旧版复制事务状态不明确，已保留原目标和当前文件")
            }
            if (marker.exists() && legacyReceipt == null) {
                return@withContext taskFailure("复制事务清单损坏或版本不支持，已保留源文件和目标")
            }
        } else if (backup.exists() || Files.isSymbolicLink(backup.toPath())) {
            if (Files.isSymbolicLink(backup.toPath())) return@withContext taskFailure("覆盖备份路径包含符号链接，已拒绝恢复")
            if (!target.exists()) Files.move(backup.toPath(), target.toPath())
            else return@withContext taskFailure("检测到未完成的覆盖事务，已保留原目标和当前文件")
        }

        if (target.exists() && !overwrite) return@withContext taskFailure("目标已存在，未覆盖")
        val source = safeInput(rawSource) ?: return@withContext taskFailure("复制源文件不存在或路径不安全")
        if (pathsOverlap(source, target)) return@withContext taskFailure("复制目标不能与源文件或源目录重叠")
        if (staging.exists() || Files.isSymbolicLink(staging.toPath())) {
            if (Files.isSymbolicLink(staging.toPath())) return@withContext taskFailure("复制暂存路径包含符号链接")
            deleteTreeIgnoringCancellation(staging)
        }
        val totalBytes = measureBytes(source)
        copyNode(source, staging, counter = PersistentFileTaskWorker.CopyCounter(totalBytes = totalBytes))
        publishProgress(totalBytes, totalBytes, "复制校验中")
        val digest = try {
            val sourceDigest = treeDigest(source, totalBytes, "正在校验源文件")
            val stagingDigest = treeDigest(staging, totalBytes, "正在校验复制结果")
            if (sourceDigest == stagingDigest) stagingDigest else null
        } catch (verificationError: Exception) {
            runCatching { deleteTreeIgnoringCancellation(staging) }
            throw verificationError
        }
        if (digest == null) {
            deleteTreeIgnoringCancellation(staging)
            throw IllegalStateException("复制校验失败，已清理不完整暂存文件")
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            deleteTreeIgnoringCancellation(staging)
            throw CancellationException("复制任务已取消")
        }

        // Persist the transaction intent before touching an existing destination.
        // A retry can now distinguish our own partially published tree from unrelated data.
        writeCopyManifest(source, target, staging, backup, digest)
        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
            if (!overwrite || Files.isSymbolicLink(target.toPath()) || backup.exists()) {
                throw IllegalStateException("复制目标已存在或覆盖备份冲突，源文件和暂存副本已保留")
            }
            Files.move(target.toPath(), backup.toPath())
        }
        if (isStopped || PersistentFileTaskWorker.isFastCancelled(id) || Thread.currentThread().isInterrupted) {
            throw CancellationException("复制任务已取消；原目标备份和暂存副本已保留")
        }
        Files.move(staging.toPath(), target.toPath())
        if (treeDigest(target, detail = "正在校验已发布副本") != digest) {
            throw IllegalStateException("复制发布后校验失败；源文件和覆盖备份已保留")
        }
        // Keep the manifest as a durable completion receipt until normal expiry cleanup.
        // The backup is removed only after the published target has passed verification.
        if (backup.exists()) deleteTreeIgnoringCancellation(backup)
        Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to target.absolutePath))
    }
