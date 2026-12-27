package com.example.videostego

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Backend-neutral single-file operation executor. Batch workers remain responsible for
 * durable scheduling; this class owns the actual cross-backend copy/move/delete/rename rules.
 * Directories are deliberately rejected here until recursive SAF rollback can be guaranteed.
 */
class UnifiedFileOperationEngine(private val storage: UnifiedStorage) {
    enum class ConflictPolicy { SKIP, AUTO_RENAME }
    enum class Operation { COPY, MOVE }

    data class ItemResult(
        val source: StorageRef,
        val destination: StorageRef?,
        val operation: Operation,
        val bytes: Long,
        val success: Boolean,
        val message: String? = null
    )

    data class BatchResult(val results: List<ItemResult>) {
        val succeeded: Int get() = results.count { it.success }
        val failed: Int get() = results.size - succeeded
        val bytes: Long get() = results.asSequence().filter { it.success }.fold(0L) { total, item ->
            if (item.bytes > 0L && total > Long.MAX_VALUE - item.bytes) Long.MAX_VALUE else total + item.bytes
        }
    }

    fun executeBatch(
        sources: List<StorageRef>,
        destinationDirectory: StorageRef,
        operation: Operation,
        conflictPolicy: ConflictPolicy,
        isCancelled: () -> Boolean = { false },
        onProgress: (itemIndex: Int, itemCount: Int, copied: Long, total: Long?) -> Unit = { _, _, _, _ -> }
    ): BatchResult {
        validateDestinationDirectory(destinationDirectory)
        if (sources.isEmpty()) return BatchResult(emptyList())
        // A SAF provider directory query can be expensive. Snapshot destination names once
        // for the whole batch instead of re-enumerating the same folder for every source.
        val reservedNames = try {
            storage.list(destinationDirectory, isCancelled = isCancelled).mapTo(HashSet()) { it.name }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Preserve per-item failure reporting if the provider cannot supply a batch snapshot.
            null
        }
        val results = ArrayList<ItemResult>(sources.size)
        sources.forEachIndexed { index, source ->
            if (isCancelled()) throw CancellationException("文件操作已取消")
            try {
                results += executeOneInternal(
                    source = source,
                    destinationDirectory = destinationDirectory,
                    operation = operation,
                    conflictPolicy = conflictPolicy,
                    isCancelled = isCancelled,
                    onProgress = { copied, total -> onProgress(index + 1, sources.size, copied, total) },
                    reservedNames = reservedNames
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                results += ItemResult(source, null, operation, 0L, false, error.message ?: error.javaClass.simpleName)
            }
        }
        return BatchResult(results)
    }

    fun executeOne(
        source: StorageRef,
        destinationDirectory: StorageRef,
        operation: Operation,
        conflictPolicy: ConflictPolicy,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> },
        onDestinationCreated: (StorageRef) -> Unit = {},
        onDestinationVerified: (StorageRef) -> Unit = {},
        onStagingCreated: (File) -> Unit = {}
    ): ItemResult = executeOneInternal(
        source, destinationDirectory, operation, conflictPolicy, isCancelled,
        onProgress, onDestinationCreated, onDestinationVerified, onStagingCreated, null
    )

    private fun executeOneInternal(
        source: StorageRef,
        destinationDirectory: StorageRef,
        operation: Operation,
        conflictPolicy: ConflictPolicy,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long?) -> Unit,
        onDestinationCreated: (StorageRef) -> Unit = {},
        onDestinationVerified: (StorageRef) -> Unit = {},
        onStagingCreated: (File) -> Unit = {},
        reservedNames: MutableSet<String>?
    ): ItemResult {
        if (isCancelled()) throw CancellationException("文件操作已取消")
        validateDestinationDirectory(destinationDirectory)
        validateSource(source)
        require(!storage.isDirectory(source)) { "当前统一执行器暂不处理目录，请使用持久化目录任务" }
        val sourceName = when (source) {
            is StorageRef.Path -> source.file.name
            is StorageRef.Document -> storage.displayName(source.uri)
        }?.let { StorageNamePolicy.normalized(it) } ?: throw IOException("源文件名无效")
        val targetName = resolveName(destinationDirectory, sourceName, conflictPolicy, reservedNames)
            ?: return ItemResult(source, null, operation, 0L, false, "目标已存在，已跳过：$sourceName")
        val target = createTarget(destinationDirectory, targetName, sourceName)
        // Reserve only after the destination has actually been created. A failed
        // preflight or provider create must not force later same-name items to rename.
        val reservedHere = reservedNames != null && targetName !in reservedNames
        if (reservedHere) reservedNames!!.add(targetName)
        // Once the destination has been read back and SHA-256 verified, it becomes a
        // recoverable copy. Never roll it back merely because the subsequent MOVE cleanup
        // (source re-check/delete) fails or is cancelled: preserving both copies is safer
        // than risking loss of the only verified destination.
        var destinationVerified = false
        try {
            // Register ownership immediately after creation. A worker may be cancelled
            // after verification but before this method returns; rollback must already
            // know about the target. Keep this inside the guarded block so callback
            // failures also clean up the just-created target.
            onDestinationCreated(target)
            val expectedLength = when (source) {
                is StorageRef.Path -> source.file.length()
                is StorageRef.Document -> storage.querySize(source.uri)
            }
            val copied = storage.copyToNew(
                source = source,
                destination = target,
                expectedLength = expectedLength,
                isCancelled = isCancelled,
                onProgress = onProgress,
                documentTargetIsNew = target is StorageRef.Document,
                onPathStagingCreated = onStagingCreated
            )
            // copyToNew hashes the streamed source bytes and independently hashes the
            // destination read-back before returning. Reuse that verified digest instead
            // of reading the destination a second time.
            destinationVerified = true
            onDestinationVerified(target)
            if (isCancelled()) throw CancellationException("文件操作已取消")
            if (operation == Operation.MOVE) {
                if (isCancelled()) throw CancellationException("目标已复制并校验，源文件保留；移动清理已取消")
                val sourceStillMatches = MessageDigest.isEqual(copied.sha256, digest(source, isCancelled))
                if (!sourceStillMatches) {
                    return ItemResult(source, target, operation, copied.bytesCopied, false,
                        "目标已复制并校验，但移动期间源文件发生变化；源文件保留")
                }
                if (!storage.delete(source)) {
                    return ItemResult(source, target, operation, copied.bytesCopied, false,
                        "目标已复制并校验，但源文件删除失败；两处文件均已保留")
                }
            }
            return ItemResult(source, target, operation, copied.bytesCopied, true)
        } catch (error: Exception) {
            // Before verification, remove only the task-owned incomplete target. After
            // verification, retain it so cancellation or source cleanup failure cannot
            // destroy the only known-good copy. A failed rollback is surfaced explicitly;
            // callers must not report a clean failure while an unverified output remains.
            if (!destinationVerified) {
                val rollback = runCatching {
                    if (storage.exists(target)) storage.delete(target)
                    !storage.exists(target)
                }
                val absent = rollback.getOrDefault(false)
                if (absent) {
                    if (reservedHere) reservedNames?.remove(targetName)
                } else {
                    error.addSuppressed(
                        IOException("未能确认清理未完成的目标文件：$targetName；请检查目标目录")
                    )
                }
            }
            throw error
        }
    }

    fun delete(ref: StorageRef): Boolean = storage.delete(ref)

    fun rename(ref: StorageRef, newName: String): Boolean = storage.rename(ref, newName)

    private fun validateDestinationDirectory(destination: StorageRef) {
        require(storage.isDirectory(destination)) { "目标位置不是文件夹" }
        when (destination) {
            is StorageRef.Path -> {
                val directory = destination.file
                require(!java.nio.file.Files.isSymbolicLink(directory.toPath()) &&
                    directory.absoluteFile.path == directory.canonicalFile.path) { "目标目录路径不安全" }
            }
            is StorageRef.Document -> require(destination.uri.scheme == "content" && destination.treeUri.scheme == "content") {
                "SAF 目标 URI 无效"
            }
        }
    }

    private fun validateSource(source: StorageRef) {
        when (source) {
            is StorageRef.Path -> {
                val file = source.file
                require(file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
                    file.absoluteFile.path == file.canonicalFile.path) { "源文件不存在或路径不安全" }
            }
            is StorageRef.Document -> require(source.uri.scheme == "content") { "SAF 源 URI 无效" }
        }
    }

    private fun resolveName(
        parent: StorageRef,
        original: String,
        policy: ConflictPolicy,
        reservedNames: MutableSet<String>? = null
    ): String? {
        val existing = reservedNames ?: storage.list(parent).mapTo(HashSet()) { it.name }
        if (original !in existing) return original
        if (policy == ConflictPolicy.SKIP) return null
        val dot = original.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < original.lastIndex
        val base = if (hasExtension) original.substring(0, dot) else original
        val extension = if (hasExtension) original.substring(dot) else ""
        var index = 1
        while (index < Int.MAX_VALUE) {
            val candidate = "$base ($index)$extension"
            if (candidate !in existing) return candidate
            index++
        }
        throw IOException("无法生成不冲突的文件名")
    }

    private fun createTarget(parent: StorageRef, targetName: String, originalName: String): StorageRef {
        return when (parent) {
            is StorageRef.Path -> {
                val rawDirectory = parent.file
                val directory = rawDirectory.canonicalFile
                require(!java.nio.file.Files.isSymbolicLink(rawDirectory.toPath()) &&
                    rawDirectory.absoluteFile.path == directory.path) { "目标目录路径不安全" }
                val target = java.io.File(directory, targetName)
                require(target.parentFile?.canonicalFile == directory && !target.exists()) { "目标路径不安全或已存在" }
                StorageRef.Path(target)
            }
            is StorageRef.Document -> {
                val mime = when (originalName.substringAfterLast('.', "").lowercase()) {
                    "jpg", "jpeg" -> "image/jpeg"
                    "png" -> "image/png"
                    "mp4" -> "video/mp4"
                    "pdf" -> "application/pdf"
                    "zip" -> "application/zip"
                    else -> "application/octet-stream"
                }
                val uri = storage.createFile(parent, targetName, mime) ?: throw IOException("无法在 SAF 目录创建目标文件")
                StorageRef.Document(uri, parent.treeUri)
            }
        }
    }

    private fun digest(ref: StorageRef, isCancelled: () -> Boolean): ByteArray {
        val input = storage.openInput(ref) ?: throw IOException("无法读取文件以进行校验")
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        try {
            input.use { stream ->
                while (true) {
                    if (isCancelled()) throw CancellationException("校验已取消")
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest()
        } finally {
            buffer.fill(0)
        }
    }
}
