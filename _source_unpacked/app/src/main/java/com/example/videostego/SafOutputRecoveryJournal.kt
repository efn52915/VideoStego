package com.example.videostego

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** Durable ownership receipts for legacy WorkManager extraction workers. */
internal object SafOutputRecoveryJournal {
    data class RecoveredOutput(val index: Int, val uri: String, val displayName: String, val sourcePath: String)
    data class RecoveryResult(val recovered: Int, val unresolved: Int, val completed: List<RecoveredOutput>)

    private data class Entry(
        val uri: String,
        val sourcePath: String,
        val sourceLength: Long,
        val sourceModified: Long,
        val published: Boolean,
        val outputIndex: Int,
        val displayName: String
    )

    private fun taskDirectory(context: Context, taskId: String, createIfMissing: Boolean = true): File? {
        require(taskId.isNotBlank() && taskId.length <= 128 && taskId.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val base = context.noBackupFilesDir.canonicalFile
        val root = File(base, "saf_output_recovery")
        if (Files.isSymbolicLink(root.toPath())) throw IOException("SAF 输出恢复根目录不能是符号链接")
        if (!root.exists()) {
            if (!createIfMissing) return null
            if (!root.mkdirs() && !root.isDirectory) throw IOException("无法创建 SAF 输出恢复目录")
        }
        if (!root.isDirectory) throw IOException("SAF 输出恢复路径不是目录")
        val canonicalRoot = root.canonicalFile
        if (canonicalRoot.parentFile != base || Files.isSymbolicLink(canonicalRoot.toPath())) {
            throw IOException("SAF 输出恢复根目录越界")
        }
        val directory = File(canonicalRoot, taskId)
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("SAF 任务恢复目录不能是符号链接")
        if (!directory.exists()) {
            if (!createIfMissing) return null
            if (!directory.mkdirs() && !directory.isDirectory) throw IOException("无法创建 SAF 任务恢复目录")
        }
        if (!directory.isDirectory) throw IOException("SAF 任务恢复路径不是目录")
        val canonicalDirectory = directory.canonicalFile
        if (canonicalDirectory.parentFile != canonicalRoot || canonicalDirectory.name != taskId ||
            Files.isSymbolicLink(canonicalDirectory.toPath())) {
            throw IOException("SAF 任务恢复目录越界")
        }
        return canonicalDirectory
    }

    private fun receiptFile(context: Context, taskId: String, uri: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(taskDirectory(context, taskId), "$digest.properties")
    }

    @Synchronized
    fun record(context: Context, taskId: String, uri: Uri, sourceFile: File, outputIndex: Int, displayName: String) {
        if (!sourceFile.isFile || !sourceFile.canRead() || Files.isSymbolicLink(sourceFile.toPath())) {
            throw IOException("SAF 输出归属源文件不可读取或路径不安全")
        }
        if (outputIndex < 0 || displayName.isBlank()) throw IOException("SAF 输出恢复信息无效")
        val canonical = sourceFile.canonicalFile
        val entry = Entry(uri.toString(), canonical.path, canonical.length(), canonical.lastModified(), false, outputIndex, displayName)
        write(receiptFile(context, taskId, entry.uri), entry)
    }

    /** Persist the final URI as published only after provider bytes have been verified. */
    @Synchronized
    fun markPublished(context: Context, taskId: String, uri: Uri, sourceFile: File, outputIndex: Int, displayName: String) {
        if (outputIndex < 0 || displayName.isBlank()) throw IOException("SAF 已发布文件恢复信息无效")
        if (!sourceFile.isFile || !sourceFile.canRead() || Files.isSymbolicLink(sourceFile.toPath())) {
            throw IOException("SAF 已发布文件的归属源不可读取或路径不安全")
        }
        val canonical = sourceFile.canonicalFile
        val entry = Entry(uri.toString(), canonical.path, canonical.length(), canonical.lastModified(), true, outputIndex, displayName)
        write(receiptFile(context, taskId, entry.uri), entry)
    }

    /**
     * Recover receipts before a legacy worker reuses deterministic pending names.
     * Fully verified published outputs are retained and returned to the worker so a
     * process restart does not publish duplicates. Uncommitted staging documents are
     * deleted only when their current bytes still match a source prefix.
     */
    @Synchronized
    fun recover(context: Context, taskId: String): RecoveryResult {
        val directory = taskDirectory(context, taskId, createIfMissing = false)
            ?: return RecoveryResult(0, 0, emptyList())
        // A process may die while a receipt is being atomically replaced. Temporary files
        // are private journal artifacts, never SAF document references; remove only the
        // exact temp-name shape emitted by write(), then recover committed receipts.
        val receiptTempPattern = Regex("^\\.[0-9a-f]{64}\\.properties\\.[0-9a-fA-F-]{36}\\.tmp$")
        val files = ArrayList<File>()
        Files.newDirectoryStream(directory.toPath()).use { children ->
            for (path in children) {
                val child = path.toFile()
                if (Files.isSymbolicLink(path)) continue
                if (child.isFile && receiptTempPattern.matches(child.name)) {
                    if (!child.delete() && child.exists()) throw IOException("无法清理 SAF 恢复日志临时文件")
                } else if (child.isFile && child.name.endsWith(".properties")) {
                    if (files.size >= 10000) throw IOException("SAF 输出恢复回执数量超出限制")
                    files += child
                }
            }
        }
        val entries = files.map(::readEntry)
        if (entries.filter { it.published }.groupingBy { it.outputIndex }.eachCount().values.any { it > 1 }) {
            throw IOException("SAF 输出恢复回执包含重复的已发布序号")
        }
        var recovered = 0
        var unresolved = 0
        val completed = mutableListOf<RecoveredOutput>()
        entries.forEach { entry ->
            val source = File(entry.sourcePath)
            val sourceStillSame = source.isFile && source.canRead() && !Files.isSymbolicLink(source.toPath()) &&
                source.canonicalPath == entry.sourcePath &&
                source.length() == entry.sourceLength && source.lastModified() == entry.sourceModified
            if (!sourceStillSame) {
                unresolved++
                return@forEach
            }
            val uri = runCatching { Uri.parse(entry.uri) }.getOrNull()
            if (uri == null) {
                unresolved++
                return@forEach
            }
            val complete = entry.published && SafOutputPublisher.isCompleteOwnedDocument(context, uri, source)
            val safelyResolved = when {
                complete -> true
                entry.published -> SafOutputPublisher.isDocumentAbsent(context, uri)
                else -> SafOutputPublisher.deleteIfOwned(context, uri, source)
            }
            if (safelyResolved) {
                if (complete) {
                    completed += RecoveredOutput(entry.outputIndex, entry.uri, entry.displayName, entry.sourcePath)
                    // Keep published receipts until the entire task result is committed.
                } else {
                    val receipt = receiptFile(context, taskId, entry.uri)
                    if (receipt.exists() && !receipt.delete()) throw IOException("无法清除已恢复的 SAF 暂存回执")
                }
                recovered++
            } else {
                unresolved++
            }
        }
        val hasChildren = Files.newDirectoryStream(directory.toPath()).use { children -> children.iterator().hasNext() }
        if (!hasChildren) directory.delete()
        return RecoveryResult(recovered, unresolved, completed)
    }

    @Synchronized
    fun hasReceipts(context: Context, taskId: String): Boolean {
        val directory = taskDirectory(context, taskId, createIfMissing = false) ?: return false
        return Files.newDirectoryStream(directory.toPath()).use { children ->
            children.any { path -> !Files.isSymbolicLink(path) && path.fileName.toString().endsWith(".properties") && Files.isRegularFile(path) }
        }
    }

    @Synchronized
    fun clear(context: Context, taskId: String) {
        val directory = taskDirectory(context, taskId, createIfMissing = false) ?: return
        Files.newDirectoryStream(directory.toPath()).use { children ->
            for (path in children) {
                if (Files.isSymbolicLink(path)) throw IOException("SAF 输出恢复目录包含不安全符号链接")
                val child = path.toFile()
                if (child.isFile && !child.delete() && child.exists()) throw IOException("无法清除 SAF 输出恢复回执")
                if (child.isDirectory) throw IOException("SAF 输出恢复目录包含非预期子目录")
            }
        }
        if (directory.exists() && !directory.delete()) throw IOException("无法清除 SAF 任务恢复目录")
    }

    private fun readEntry(file: File): Entry {
        val properties = Properties().apply { FileInputStream(file).use { load(it) } }
        if (properties.getProperty("version") != "1") throw IOException("SAF 输出恢复回执版本无效")
        val uri = properties.getProperty("uri")?.takeIf { it.isNotBlank() }
            ?: throw IOException("SAF 输出恢复回执 URI 缺失")
        val path = properties.getProperty("sourcePath")?.takeIf { it.isNotBlank() }
            ?: throw IOException("SAF 输出恢复回执源路径缺失")
        val length = properties.getProperty("sourceLength")?.toLongOrNull()
            ?: throw IOException("SAF 输出恢复回执源长度无效")
        val modified = properties.getProperty("sourceModified")?.toLongOrNull()
            ?: throw IOException("SAF 输出恢复回执时间戳无效")
        val published = properties.getProperty("published")?.toBooleanStrictOrNull()
            ?: throw IOException("SAF 输出恢复回执发布状态无效")
        val outputIndex = properties.getProperty("outputIndex")?.toIntOrNull()
            ?: throw IOException("SAF 输出恢复回执输出序号无效")
        val displayName = properties.getProperty("displayName")?.takeIf { it.isNotBlank() }
            ?: throw IOException("SAF 输出恢复回执文件名缺失")
        if (length < 0L || modified < 0L || outputIndex < 0) throw IOException("SAF 输出恢复回执元数据无效")
        return Entry(uri, path, length, modified, published, outputIndex, displayName)
    }

    private fun write(file: File, entry: Entry) {
        val properties = Properties().apply {
            setProperty("version", "1")
            setProperty("uri", entry.uri)
            setProperty("sourcePath", entry.sourcePath)
            setProperty("sourceLength", entry.sourceLength.toString())
            setProperty("sourceModified", entry.sourceModified.toString())
            setProperty("published", entry.published.toString())
            setProperty("outputIndex", entry.outputIndex.toString())
            setProperty("displayName", entry.displayName)
        }
        val parent = file.parentFile?.canonicalFile ?: throw IOException("SAF 输出恢复回执目录缺失")
        if (file.canonicalFile.parentFile != parent || Files.isSymbolicLink(file.toPath())) {
            throw IOException("SAF 输出恢复回执目标路径不安全")
        }
        val temp = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("SAF 输出恢复回执暂存路径不安全")
            FileOutputStream(temp).use { output -> properties.store(output, "SAF output ownership recovery receipt"); output.fd.sync() }
            try {
                if (Files.isSymbolicLink(temp.toPath()) || Files.isSymbolicLink(file.toPath())) {
                    throw IOException("SAF 输出恢复回执提交路径不安全")
                }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                try {
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (fallback: Exception) {
                    if (!temp.renameTo(file)) throw IOException("SAF 输出恢复回执提交失败", fallback)
                }
            }
        } finally {
            temp.delete()
        }
    }
}

internal class SafOutputRecoveryPendingException(message: String, cause: Throwable? = null) : IOException(message, cause)
