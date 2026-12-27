package com.example.videostego

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** SAF bridge worker. Runs in the same durable serial queue as path-based file operations. */
class SafTransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // Keep the source identity beside each output so rollback can prove ownership
    // before deleting anything that may have been changed externally.
    private val createdLocalOutputs = LinkedHashMap<File, Uri?>()
    private val createdDocumentOutputs = LinkedHashMap<Uri, File?>()
    private val traversalBudget = SafTransferTraversalBudget()
    private val recoveredExportSources = HashSet<String>()
    private val recoveredImportTargets = HashMap<String, String>()
    private val recoveredImportDirectories = HashMap<String, String>()
    private val recoveredExportDirectories = HashMap<String, String>()
    private var nextRecoveryOutputIndex = 0
    private var activeTreeUri: Uri? = null
    private var recoveryBlocked = false

    private fun checkNode(depth: Int) {
        traversalBudget.visit(depth)
        if (isStopped) throw CancellationException("任务已取消")
    }

    private fun recoveryTaskId(): String =
        inputData.getString(KEY_RECOVERY_ID)?.takeIf { it.isNotBlank() } ?: id.toString()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        createdLocalOutputs.clear()
        createdDocumentOutputs.clear()
        traversalBudget.reset()
        recoveredExportSources.clear()
        recoveredImportTargets.clear()
        recoveredImportDirectories.clear()
        recoveredExportDirectories.clear()
        nextRecoveryOutputIndex = 0
        recoveryBlocked = false
        var committed = false
        val direction = inputData.getString(KEY_DIRECTION) ?: return@withContext failure("缺少传输方向")
        if (direction !in setOf(IMPORT, EXPORT)) return@withContext failure("SAF 传输方向无效")
        val treeUri = runCatching { Uri.parse(inputData.getString(KEY_TREE_URI) ?: "") }.getOrNull()
            ?: return@withContext failure("SAF 目录授权无效")
        activeTreeUri = treeUri
        val permission = applicationContext.contentResolver.persistedUriPermissions.firstOrNull { it.uri == treeUri }
        // Export must read back provider output for byte verification as well as write it.
        val hasRequiredGrant = if (direction == IMPORT) permission?.isReadPermission == true
            else permission?.let { it.isReadPermission && it.isWritePermission } == true
        if (!hasRequiredGrant) return@withContext failure("SAF 目录缺少所需读写授权，请重新授权")
        val root = DocumentFile.fromTreeUri(applicationContext, treeUri)?.takeIf { it.exists() && it.isDirectory }
            ?: return@withContext failure("SAF 目录不可访问，请重新授权")
        try {
            setForeground(foreground("正在准备 SAF 文件传输", 0))
            val files = inputData.getStringArray(KEY_PATHS)?.map(::File).orEmpty()
            if (files.isEmpty()) return@withContext failure("没有选择文件")
            if (files.any { !it.isAbsolute }) return@withContext failure("本地路径无效")
            val taskId = inputData.getString(KEY_RECOVERY_ID)?.takeIf { it.isNotBlank() } ?: id.toString()
            if (direction == IMPORT) {
                val directoryRecovery = try {
                    SafDirectoryRecoveryJournal.recoverImport(applicationContext, taskId)
                } catch (error: Exception) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("SAF 导入目录恢复记录无法读取；已保留目录，暂停重试", error)
                }
                if (directoryRecovery.unresolved > 0) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("有 ${directoryRecovery.unresolved} 个 SAF 导入目录无法确认归属；已保留目录，暂停重复导入")
                }
                directoryRecovery.completed.forEach { output ->
                    recoveredImportDirectories[output.sourceUri] = output.targetPath
                    createdLocalOutputs[File(output.targetPath)] = null
                }
                val recovery = try {
                    SafImportRecoveryJournal.recover(applicationContext, taskId)
                } catch (error: Exception) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("SAF 导入恢复记录无法读取；已保留本地目标和暂存文件，暂停重试", error)
                }
                if (recovery.unresolved > 0) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("有 ${recovery.unresolved} 个 SAF 导入输出无法确认归属；已保留文件，暂停重复导入")
                }
                recovery.completed.forEach { output -> recoveredImportTargets[output.targetPath] = output.sourceUri }
                val roots = files.mapNotNull { file -> runCatching { file.canonicalPath }.getOrNull() }
                val recoveredImportPaths = recoveredImportTargets.keys + recoveredImportDirectories.values
                if (recoveredImportPaths.any { path ->
                        roots.none { root -> path.startsWith(root.trimEnd(File.separatorChar) + File.separator) }
                    }) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("已恢复的 SAF 导入文件或目录与当前目标目录不匹配；已保留输出")
                }
            }
            if (direction == EXPORT) {
                val directoryRecovery = try {
                    SafDirectoryRecoveryJournal.recoverExport(applicationContext, taskId)
                } catch (error: Exception) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("SAF 导出目录恢复记录无法读取；已保留目标目录，暂停重试", error)
                }
                if (directoryRecovery.unresolved > 0) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("有 ${directoryRecovery.unresolved} 个 SAF 导出目录无法确认归属；已保留目录，暂停重复导出")
                }
                directoryRecovery.completed.forEach { output ->
                    recoveredExportDirectories[output.sourcePath] = output.targetUri
                    createdDocumentOutputs[Uri.parse(output.targetUri)] = null
                }
                val recovery = try {
                    SafOutputRecoveryJournal.recover(applicationContext, taskId)
                } catch (error: Exception) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("SAF 导出恢复记录无法读取；已保留目标文件，暂停重试", error)
                }
                if (recovery.unresolved > 0) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("有 ${recovery.unresolved} 个 SAF 导出文件无法确认归属；已保留文件，暂停重复导出")
                }
                recovery.completed.forEach { output ->
                    recoveredExportSources += output.sourcePath
                    nextRecoveryOutputIndex = maxOf(nextRecoveryOutputIndex, output.index + 1)
                }
                val roots = files.mapNotNull { file -> runCatching { file.canonicalPath }.getOrNull() }
                val orphaned = recoveredExportSources.any { path ->
                    roots.none { root -> path == root || path.startsWith(root.trimEnd(File.separatorChar) + File.separator) }
                }
                if (orphaned) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("已发布 SAF 文件与当前任务源清单不匹配；为避免重复导出，已保留现有文件")
                }
                val directoryRoots = files.filter { it.isDirectory }.mapNotNull { file ->
                    runCatching { file.canonicalPath }.getOrNull()
                }
                if (recoveredExportDirectories.keys.any { path ->
                        directoryRoots.none { root -> path == root || path.startsWith(root.trimEnd(File.separatorChar) + File.separator) }
                    }) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("已恢复的 SAF 目录与当前源目录清单不匹配；已保留输出")
                }
            }
            val selectedDocumentUris = inputData.getStringArray(KEY_DOCUMENT_URIS)?.map { raw ->
                val uri = runCatching { Uri.parse(raw) }.getOrElse {
                    throw IllegalStateException("选中的 SAF 文档 URI 无效", it)
                }
                if (uri.scheme != "content") throw IllegalStateException("选中的 SAF 文档 URI 类型无效")
                uri
            }.orEmpty()
            var completed = 0
            var bytes = 0L
            // One shared preflight budget covers every selected root. Previously each
            // root restarted its own node counter, and leaf files were not counted by
            // SAF estimates, allowing preflight scans to greatly exceed transfer limits.
            val estimateBudget = SafTransferTraversalBudget()
            val total = (if (direction == IMPORT) {
                if (selectedDocumentUris.isNotEmpty()) {
                    selectedDocumentUris.fold(0L) { accumulated, uri ->
                        safeAdd(accumulated, estimateSafDocument(uri, treeUri, estimateBudget))
                    }
                } else estimateDocument(treeUri, estimateBudget)
            } else {
                files.fold(0L) { accumulated, file -> safeAdd(accumulated, estimate(file, estimateBudget)) }
            }).coerceAtLeast(1L)
            files.forEachIndexed { index, file ->
                if (isStopped) throw CancellationException("任务已取消")
                bytes = safeAdd(bytes, if (direction == IMPORT) {
                    require(file.exists() && file.isDirectory && !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
                        file.canonicalFile.path == file.absoluteFile.path) { "导入目标必须是安全的本地目录" }
                    if (selectedDocumentUris.isNotEmpty()) {
                        selectedDocumentUris.fold(0L) { accumulated, uri ->
                            safeAdd(accumulated, importDocument(uri, treeUri, file, total, safeAdd(bytes, accumulated)))
                        }
                    } else importTree(treeUri, file, total, bytes)
                } else {
                    require(file.exists()) { "源文件不存在：${file.name}" }
                    exportNode(file, root, treeUri, total, bytes)
                })
                completed = index + 1
                publish(bytes, total, "已处理 $completed/${files.size} 项")
            }
            // Clear directory receipts first. File receipts are the final commit marker:
            // if their cleanup fails, a retry still sees enough ownership evidence to stop safely.
            SafDirectoryRecoveryJournal.clear(applicationContext, taskId)
            if (direction == EXPORT) SafOutputRecoveryJournal.clear(applicationContext, taskId)
            else SafImportRecoveryJournal.clear(applicationContext, taskId)
            committed = true
            Result.success(workDataOf(KEY_RESULT_COUNT to completed, KEY_RESULT_BYTES to bytes))
        } catch (e: CancellationException) {
            val cleanup = if (!committed) cleanupCreatedOutputs() else SafTransferCleanupReport.EMPTY
            if (cleanup.failed > 0) {
                e.addSuppressed(IOException("任务已取消，但有 ${cleanup.failed} 项 SAF/本地输出无法确认清理；请检查目标目录"))
                DiagnosticCenter.record(
                    applicationContext, "SAF 文件传输", "取消后的回滚未完全确认",
                    "direction=$direction; unresolved=${cleanup.failed}; localOutputs=${createdLocalOutputs.size}; documentOutputs=${createdDocumentOutputs.size}",
                    e, "ERROR"
                )
            }
            throw e
        } catch (e: Exception) {
            val cleanup = if (!committed) cleanupCreatedOutputs() else SafTransferCleanupReport.EMPTY
            val message = buildString {
                append(e.message ?: e.javaClass.simpleName)
                if (cleanup.failed > 0) append("；回滚后仍有 ${cleanup.failed} 项输出无法确认删除，请检查目标目录")
            }
            DiagnosticCenter.record(
                applicationContext, "SAF 文件传输", "传输任务失败",
                "direction=$direction; cleanupFailed=${cleanup.failed}; localOutputs=${createdLocalOutputs.size}; documentOutputs=${createdDocumentOutputs.size}; recoveryBlocked=$recoveryBlocked; retrySafe=${cleanup.failed == 0 && !recoveryBlocked}; reason=${message.take(360)}",
                e, if (cleanup.failed == 0 && !recoveryBlocked) "WARN" else "ERROR"
            )
            if (cleanup.failed == 0 && !recoveryBlocked && TaskFailurePolicy.isRetryable(e) && runAttemptCount < MAX_TRANSIENT_RETRIES) {
                Result.retry()
            } else {
                // The queue UI may offer manual retry only when rollback proved that
                // no task-owned partial output remains. Unknown ownership is a hard stop.
                failure(message, retrySafe = cleanup.failed == 0 && !recoveryBlocked)
            }
        } finally {
            // Catch paths perform and report rollback before deciding retry/failure.
            // This is a last-resort guard for early returns and unexpected exits.
            if (!committed && (createdLocalOutputs.isNotEmpty() || createdDocumentOutputs.isNotEmpty())) {
                cleanupCreatedOutputs()
            }
        }
    }

    private suspend fun importTree(treeUri: Uri, destination: File, total: Long, initial: Long): Long {
        val entries = UnifiedStorage(applicationContext).list(StorageRef.Document(treeUri, treeUri), isCancelled = { isStopped })
        var copied = 0L
        entries.forEach { entry ->
            if (isStopped) throw CancellationException("任务已取消")
            copied = safeAdd(copied, importDocument(entry.ref.let { (it as StorageRef.Document).uri }, treeUri, destination, total, safeAdd(initial, copied)))
        }
        return copied
    }

    private suspend fun importDocument(uri: Uri, treeUri: Uri, destination: File, total: Long, initial: Long, depth: Int = 0): Long {
        checkNode(depth)
        val taskId = recoveryTaskId()
        val document = (if (uri == treeUri) DocumentFile.fromTreeUri(applicationContext, uri)
            else DocumentFile.fromSingleUri(applicationContext, uri))
            ?: throw IllegalStateException("无法读取 SAF 文档")
        val name = safeName(document.name ?: "未命名文件")
        val target = File(destination, name)
        require(target.parentFile?.canonicalFile?.path == destination.canonicalFile.path) { "导入目标路径不安全" }
        if (document.isDirectory) {
            val recoveredTarget = recoveredImportDirectories[uri.toString()]
            if (target.exists()) {
                if (recoveredTarget != target.canonicalPath) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("导入目录目标已存在且无法证明属于当前任务：$name；已保留原目录")
                }
                createdLocalOutputs[target] = null
            } else {
                SafDirectoryRecoveryJournal.recordImportIntent(applicationContext, taskId, uri, treeUri, target)
                if (!target.mkdir()) throw IllegalStateException("无法创建目录：$name")
                createdLocalOutputs[target] = null
                SafDirectoryRecoveryJournal.markImportCreated(applicationContext, taskId, uri, target)
            }
            try {
                var copied = 0L
                UnifiedStorage(applicationContext).list(StorageRef.Document(uri, treeUri), isCancelled = { isStopped }).forEach { child ->
                    if (isStopped) throw CancellationException("任务已取消")
                    val childUri = (child.ref as StorageRef.Document).uri
                    copied = safeAdd(copied, importDocument(childUri, treeUri, target, total, safeAdd(initial, copied), depth + 1))
                }
                return copied
            } catch (error: Exception) {
                // Keep rollback centralized so every created child is verified and
                // failures are reported instead of silently ignoring delete results.
                throw error
            }
        }
        if (!document.isFile) throw IOException("SAF 节点既不是普通文件也不是目录：$name")
        val targetPath = target.canonicalPath
        if (target.exists()) {
            if (recoveredImportTargets[targetPath] == uri.toString() && target.isFile) return target.length()
            recoveryBlocked = true
            throw SafOutputRecoveryPendingException("导入目标已存在且无法证明属于当前任务：$name；已保留原文件")
        }
        val engine = UnifiedFileOperationEngine(UnifiedStorage(applicationContext))
        val result = engine.executeOne(
            source = StorageRef.Document(uri, treeUri),
            destinationDirectory = StorageRef.Path(destination),
            operation = UnifiedFileOperationEngine.Operation.COPY,
            conflictPolicy = UnifiedFileOperationEngine.ConflictPolicy.SKIP,
            isCancelled = { isStopped },
            onProgress = { copied, _ ->
                runBlocking { publish(safeAdd(initial, copied), total, "正在导入：$name") }
            },
            onDestinationCreated = { created ->
                val file = (created as? StorageRef.Path)?.file
                    ?: throw IllegalStateException("导入目标类型无效")
                createdLocalOutputs[file] = uri
                SafImportRecoveryJournal.record(applicationContext, taskId, uri, treeUri, file)
            },
            onDestinationVerified = { created ->
                val file = (created as? StorageRef.Path)?.file
                    ?: throw IllegalStateException("已校验的导入目标类型无效")
                SafImportRecoveryJournal.markPublished(applicationContext, taskId, file)
            },
            onStagingCreated = { staging ->
                SafImportRecoveryJournal.markStaging(applicationContext, taskId, target, staging)
            }
        )
        if (!result.success) throw IllegalStateException(result.message ?: "导入失败：$name")
        val output = (result.destination as? StorageRef.Path)?.file ?: throw IllegalStateException("导入结果路径无效")
        if (!createdLocalOutputs.containsKey(output)) throw IllegalStateException("导入目标未登记到事务回滚记录")
        return result.bytes
    }

    private suspend fun exportNode(source: File, destination: DocumentFile, treeUri: Uri, total: Long, initial: Long, depth: Int = 0): Long {
        checkNode(depth)
        val taskId = recoveryTaskId()
        require(!java.nio.file.Files.isSymbolicLink(source.toPath()) && source.canonicalFile.path == source.absoluteFile.path) { "拒绝导出符号链接或不安全路径：${source.name}" }
        val name = safeName(source.name)
        if (source.isFile) {
            val sourcePath = source.canonicalPath
            if (sourcePath in recoveredExportSources) return source.length()
        }
        if (source.isDirectory) {
            val recoveredUri = recoveredExportDirectories[source.canonicalPath]
            val existing = UnifiedStorage(applicationContext)
                .list(StorageRef.Document(destination.uri, treeUri), isCancelled = { isStopped })
                .firstOrNull { it.name == name }
            val existingUri = (existing?.ref as? StorageRef.Document)?.uri
            val childUri = if (existing != null) {
                if (!existing.isDirectory || existingUri == null || recoveredUri != existingUri.toString()) {
                    recoveryBlocked = true
                    throw SafOutputRecoveryPendingException("SAF 目录目标已存在且无法证明属于当前任务：$name；已保留原目录")
                }
                existingUri
            } else {
                SafDirectoryRecoveryJournal.recordExportIntent(
                    applicationContext, taskId, source, destination.uri, treeUri, name
                )
                val created = UnifiedStorage(applicationContext).createDirectory(
                    StorageRef.Document(destination.uri, treeUri), name
                ) ?: throw IllegalStateException("无法创建 SAF 目录：$name")
                createdDocumentOutputs[created] = null
                SafDirectoryRecoveryJournal.markExportCreated(
                    applicationContext, taskId, source, destination.uri, name, created
                )
                created
            }
            createdDocumentOutputs[childUri] = null
            val childDir = DocumentFile.fromSingleUri(applicationContext, childUri)
                ?: throw IOException("SAF 目录已创建，但无法重新打开：$name")
            try {
                var copied = 0L
                // Stream directory entries instead of allocating a complete File[] for
                // directories that may contain tens of thousands of children.
                java.nio.file.Files.newDirectoryStream(source.toPath()).use { children ->
                    for (childPath in children) {
                        if (isStopped) throw CancellationException("任务已取消")
                        copied = safeAdd(copied, exportNode(childPath.toFile(), childDir, treeUri, total, safeAdd(initial, copied), depth + 1))
                    }
                }
                return copied
            } catch (error: Exception) {
                // Parent and child documents are removed in reverse creation order
                // by the verified transaction rollback below.
                throw error
            }
        }
        if (!source.isFile) throw IOException("不支持导出此类文件系统节点：${source.name}")
        if (destination.findFile(name)?.exists() == true) {
            recoveryBlocked = true
            throw SafOutputRecoveryPendingException("SAF 目标已存在且无法证明属于当前任务：$name")
        }
        val journalIndex = nextRecoveryOutputIndex++
        val engine = UnifiedFileOperationEngine(UnifiedStorage(applicationContext))
        val result = engine.executeOne(
            source = StorageRef.Path(source),
            destinationDirectory = StorageRef.Document(destination.uri, treeUri),
            operation = UnifiedFileOperationEngine.Operation.COPY,
            conflictPolicy = UnifiedFileOperationEngine.ConflictPolicy.SKIP,
            isCancelled = { isStopped },
            onProgress = { copied, _ ->
                runBlocking { publish(safeAdd(initial, copied), total, "正在导出：$name") }
            },
            onDestinationCreated = { created ->
                val uri = (created as? StorageRef.Document)?.uri
                    ?: throw IllegalStateException("导出目标 URI 无效")
                createdDocumentOutputs[uri] = source
                SafOutputRecoveryJournal.record(
                    applicationContext, taskId, uri, source, journalIndex, name
                )
            },
            onDestinationVerified = { created ->
                val uri = (created as? StorageRef.Document)?.uri
                    ?: throw IllegalStateException("已校验的导出 URI 无效")
                SafOutputRecoveryJournal.markPublished(
                    applicationContext, taskId, uri, source, journalIndex, name
                )
            }
        )
        if (!result.success) throw IllegalStateException(result.message ?: "导出失败：$name")
        val outputUri = (result.destination as? StorageRef.Document)?.uri ?: throw IllegalStateException("导出结果 URI 无效")
        if (!createdDocumentOutputs.containsKey(outputUri)) throw IllegalStateException("导出目标未登记到事务回滚记录")
        return result.bytes
    }

    private suspend fun publish(done: Long, total: Long, detail: String) {
        // Use floating-point division to avoid Long overflow for very large transfers.
        val percent = ((done.coerceAtMost(total).toDouble() / total.coerceAtLeast(1L).toDouble()) * 100.0)
            .toInt().coerceIn(0, 100)
        setProgress(workDataOf(PersistentFileTaskWorker.KEY_PERCENT to percent, PersistentFileTaskWorker.KEY_DETAIL to detail))
        setForeground(foreground(detail, percent))
    }

    private fun foreground(text: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "SAF 文件传输", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("隐匿文件管家 · SAF 传输")
            .setContentText(text)
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private fun cleanupCreatedOutputs(): SafTransferCleanupReport {
        val outcomes = ArrayList<SafTransferCleanupReport.Outcome>(createdDocumentOutputs.size + createdLocalOutputs.size)
        val remainingDocuments = LinkedHashMap<Uri, File?>()
        val remainingFiles = LinkedHashMap<File, Uri?>()

        // File documents are deleted only when their bytes still match the source file.
        // Directory documents are deleted only when their child listing is readable and empty.
        createdDocumentOutputs.entries.toList().asReversed().forEach { (uri, sourceFile) ->
            val confirmed = runCatching {
                if (sourceFile != null) {
                    SafOutputPublisher.deleteIfOwned(
                        applicationContext, uri, sourceFile, requireCompleteDocument = false
                    )
                } else {
                    val tree = activeTreeUri ?: return@runCatching false
                    val ref = StorageRef.Document(uri, tree)
                    if (!UnifiedStorage(applicationContext).isDirectory(ref)) {
                        false
                    } else {
                        if (UnifiedStorage(applicationContext).list(ref).isNotEmpty()) false
                        else {
                            UnifiedStorage(applicationContext).delete(ref)
                            isDocumentConfirmedAbsent(uri)
                        }
                    }
                }
            }.getOrDefault(false)
            outcomes += SafTransferCleanupReport.Outcome("SAF 文档", confirmed)
            if (!confirmed) remainingDocuments[uri] = sourceFile
        }

        // Local imported files are removed only after byte-for-byte comparison with
        // their SAF source. Directories are removed with File.delete() only when empty;
        // never use deleteRecursively(), which could erase files added by the user.
        createdLocalOutputs.entries.toList().asReversed().forEach { (file, sourceUri) ->
            val confirmed = runCatching {
                if (java.nio.file.Files.isSymbolicLink(file.toPath()) || file.absoluteFile.path != file.canonicalFile.path) {
                    false
                } else if (sourceUri == null) {
                    if (!file.exists()) true
                    else if (!file.isDirectory) false
                    else {
                        val empty = java.nio.file.Files.newDirectoryStream(file.toPath()).use { entries ->
                            !entries.iterator().hasNext()
                        }
                        empty && file.delete() && !file.exists()
                    }
                } else {
                    if (!file.exists()) true
                    else if (!file.isFile || !matchesSafDocument(file, sourceUri, activeTreeUri ?: return@runCatching false)) false
                    else file.delete() && !file.exists()
                }
            }.getOrDefault(false)
            outcomes += SafTransferCleanupReport.Outcome("本地输出", confirmed)
            if (!confirmed) remainingFiles[file] = sourceUri
        }

        createdDocumentOutputs.clear()
        createdDocumentOutputs.putAll(remainingDocuments.entries.reversed().associate { it.key to it.value })
        createdLocalOutputs.clear()
        createdLocalOutputs.putAll(remainingFiles.entries.reversed().associate { it.key to it.value })
        return SafTransferCleanupReport.from(outcomes)
    }

    private fun isDocumentConfirmedAbsent(uri: Uri): Boolean {
        return try {
            val cursor = applicationContext.contentResolver.query(
                uri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            ) ?: return false
            cursor.use { !it.moveToFirst() }
        } catch (_: Exception) {
            false
        }
    }

    private fun matchesSafDocument(file: File, uri: Uri, treeUri: Uri): Boolean {
        if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath())) return false
        val initialLength = file.length()
        val initialModified = file.lastModified()
        val input = UnifiedStorage(applicationContext).openInput(StorageRef.Document(uri, treeUri)) ?: return false
        val matches = input.use { source -> file.inputStream().use { target -> streamsEqual(source, target) } }
        return matches && file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
            file.length() == initialLength && file.lastModified() == initialModified
    }

    private fun streamsEqual(source: java.io.InputStream, target: java.io.InputStream): Boolean {
        val sourceBuffer = ByteArray(64 * 1024)
        val targetBuffer = ByteArray(64 * 1024)
        try {
            while (true) {
                // Rollback must finish even after WorkManager has marked the task stopped.
                val sourceCount = readChunk(source, sourceBuffer)
                val targetCount = readChunk(target, targetBuffer)
                if (sourceCount != targetCount) return false
                if (sourceCount < 0) return true
                for (index in 0 until sourceCount) {
                    if (sourceBuffer[index] != targetBuffer[index]) return false
                }
            }
        } finally {
            sourceBuffer.fill(0)
            targetBuffer.fill(0)
        }
    }

    private fun readChunk(input: java.io.InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) return if (offset == 0) -1 else offset
            if (count > 0) offset += count
            else {
                val single = input.read()
                if (single < 0) return if (offset == 0) -1 else offset
                buffer[offset++] = single.toByte()
            }
        }
        return offset
    }


    private fun estimate(file: File, budget: SafTransferTraversalBudget): Long {
        val pending = ArrayDeque<Pair<File, Int>>()
        // Charge nodes when they enter the frontier, not when they leave it.
        // This bounds the pending stack even for a single directory with an
        // extremely large number of children.
        budget.reserve(0)
        pending.add(file to 0)
        var total = 0L
        while (pending.isNotEmpty()) {
            val (item, depth) = pending.removeLast()
            if (isStopped) throw CancellationException("目录大小预估已取消")
            if (java.nio.file.Files.isSymbolicLink(item.toPath())) continue
            if (item.isFile) total = safeAdd(total, item.length())
            else if (item.isDirectory) {
                try {
                    java.nio.file.Files.newDirectoryStream(item.toPath()).use { children ->
                        for (childPath in children) {
                            if (isStopped) throw CancellationException("目录大小预估已取消")
                            budget.reserve(depth + 1)
                            pending.add(childPath.toFile() to depth + 1)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw IOException("无法读取本地目录：${item.absolutePath}", error)
                }
            } else throw IOException("不支持扫描此类文件系统节点：${item.absolutePath}")
        }
        return total
    }

    private data class PendingDocument(
        val uri: Uri,
        val depth: Int,
        val isDirectory: Boolean,
        val size: Long?
    )

    private fun estimateDocument(treeUri: Uri, budget: SafTransferTraversalBudget): Long {
        val storage = UnifiedStorage(applicationContext)
        val pending = ArrayDeque<PendingDocument>()
        val root = DocumentFile.fromTreeUri(applicationContext, treeUri)
            ?: throw IOException("SAF 根目录不可访问，无法估算传输大小")
        budget.reserve(0)
        pending.add(PendingDocument(treeUri, 0, root.isDirectory, root.length().takeIf { it >= 0L }))
        var total = 0L
        while (pending.isNotEmpty()) {
            if (isStopped) throw CancellationException("SAF 目录扫描已取消")
            val current = pending.removeLast()
            if (!current.isDirectory) {
                total = safeAdd(total, current.size?.coerceAtLeast(0L) ?: 0L)
                continue
            }
            storage.list(StorageRef.Document(current.uri, treeUri), isCancelled = { isStopped }).forEach { entry ->
                if (isStopped) throw CancellationException("SAF 目录扫描已取消")
                val childUri = (entry.ref as StorageRef.Document).uri
                budget.reserve(current.depth + 1)
                pending.add(PendingDocument(childUri, current.depth + 1, entry.isDirectory, entry.size))
            }
        }
        return total
    }

    private fun estimateSafDocument(
        uri: Uri,
        treeUri: Uri,
        budget: SafTransferTraversalBudget
    ): Long {
        val storage = UnifiedStorage(applicationContext)
        val pending = ArrayDeque<PendingDocument>()
        val document = (if (uri == treeUri) DocumentFile.fromTreeUri(applicationContext, uri)
            else DocumentFile.fromSingleUri(applicationContext, uri))
            ?: throw IOException("SAF 文档不可访问，无法估算传输大小")
        budget.reserve(0)
        pending.add(PendingDocument(uri, 0, document.isDirectory, document.length().takeIf { it >= 0L }))
        var total = 0L
        while (pending.isNotEmpty()) {
            if (isStopped) throw CancellationException("SAF 目录扫描已取消")
            val current = pending.removeLast()
            if (!current.isDirectory) {
                total = safeAdd(total, current.size?.coerceAtLeast(0L) ?: 0L)
                continue
            }
            storage.list(StorageRef.Document(current.uri, treeUri), isCancelled = { isStopped }).forEach { entry ->
                if (isStopped) throw CancellationException("SAF 目录扫描已取消")
                val childUri = (entry.ref as StorageRef.Document).uri
                budget.reserve(current.depth + 1)
                pending.add(PendingDocument(childUri, current.depth + 1, entry.isDirectory, entry.size))
            }
        }
        return total
    }

    private fun safeAdd(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
    private fun safeName(name: String): String {
        return StorageNamePolicy.normalized(name) ?: throw IllegalArgumentException("文件名不安全")
    }
    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "mp4" -> "video/mp4"; "pdf" -> "application/pdf"; "zip" -> "application/zip"; else -> "application/octet-stream"
    }
    private fun formatBytes(bytes: Long): String = when { bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1048576.0); bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0); else -> "$bytes B" }
    private fun failure(message: String, retrySafe: Boolean = true) = Result.failure(
        workDataOf(
            PersistentFileTaskWorker.KEY_ERROR to message,
            KEY_RETRY_SAFE to retrySafe
        )
    )

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 2
        const val KEY_DIRECTION = "saf_direction"
        const val KEY_TREE_URI = "saf_tree_uri"
        const val KEY_PATHS = "saf_local_paths"
        const val KEY_DOCUMENT_URIS = "saf_document_uris"
        const val KEY_RESULT_COUNT = "saf_result_count"
        const val KEY_RESULT_BYTES = "saf_result_bytes"
        const val KEY_RETRY_SAFE = "saf_retry_safe"
        const val KEY_RECOVERY_ID = "saf_recovery_id"
        const val IMPORT = "import"
        const val EXPORT = "export"
        const val OPERATION = "saf_transfer"
        const val QUEUE = "persistent-file-task-serial-queue"
        private const val CHANNEL = "saf_file_transfer"
        private const val NOTIFICATION_ID = 73211
    }
}
