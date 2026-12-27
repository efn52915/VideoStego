package com.example.videostego

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** Durable ownership receipts for directory nodes created by SAF tree transfers. */
internal object SafDirectoryRecoveryJournal {
    data class ImportDirectory(val sourceUri: String, val targetPath: String)
    data class ExportDirectory(val sourcePath: String, val targetUri: String)
    data class RecoveryResult<T>(val completed: List<T>, val unresolved: Int)

    private data class Entry(
        val direction: String,
        val source: String,
        val treeUri: String,
        val target: String,
        val parent: String,
        val name: String,
        val created: Boolean,
        val identity: String,
        val targetIdentity: String,
        val sourceModified: Long
    )

    private fun taskDirectory(context: Context, taskId: String, create: Boolean): File? {
        require(taskId.isNotBlank() && taskId.length <= 128 && taskId.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val base = context.noBackupFilesDir.canonicalFile
        val root = File(base, "saf_directory_recovery")
        if (Files.isSymbolicLink(root.toPath())) throw IOException("SAF 目录恢复根路径不安全")
        if (!root.exists()) {
            if (!create) return null
            if (!root.mkdirs() && !root.isDirectory) throw IOException("无法创建 SAF 目录恢复根路径")
        }
        if (!root.isDirectory || root.canonicalFile.parentFile != base) throw IOException("SAF 目录恢复根路径无效")
        val task = File(root, taskId)
        if (Files.isSymbolicLink(task.toPath())) throw IOException("SAF 目录恢复任务路径不安全")
        if (!task.exists()) {
            if (!create) return null
            if (!task.mkdir() && !task.isDirectory) throw IOException("无法创建 SAF 目录恢复任务路径")
        }
        if (!task.isDirectory || task.canonicalFile.parentFile != root.canonicalFile) throw IOException("SAF 目录恢复任务路径越界")
        return task.canonicalFile
    }

    private fun key(direction: String, source: String, target: String): String = "$direction\n$source\n$target"
    private fun receipt(context: Context, taskId: String, direction: String, source: String, target: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key(direction, source, target).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(taskDirectory(context, taskId, true), "$digest.properties")
    }

    @Synchronized
    fun recordImportIntent(context: Context, taskId: String, source: Uri, tree: Uri, target: File) {
        requireContent(source, "导入源"); requireContent(tree, "授权树")
        val parent = target.parentFile?.canonicalFile ?: throw IOException("导入目录父路径无效")
        if (target.absoluteFile.path != target.canonicalPath || target.canonicalFile.parentFile != parent || Files.isSymbolicLink(target.toPath())) {
            throw IOException("导入目录目标路径不安全")
        }
        write(receipt(context, taskId, IMPORT, source.toString(), target.canonicalPath), Entry(
            IMPORT, source.toString(), tree.toString(), target.canonicalPath, parent.path, target.name, false, "", "",
            sourceDirectoryModified(context, source, tree)
        ))
    }

    @Synchronized
    fun markImportCreated(context: Context, taskId: String, source: Uri, target: File) {
        val file = receipt(context, taskId, IMPORT, source.toString(), target.canonicalPath)
        val entry = read(file)
        val sourceModified = sourceDirectoryModified(context, source, Uri.parse(entry.treeUri))
        if (entry.sourceModified >= 0L && sourceModified != entry.sourceModified) throw IOException("SAF 导入源目录在传输期间发生变化")
        if (!target.isDirectory || Files.isSymbolicLink(target.toPath()) || target.canonicalPath != entry.target) {
            throw IOException("导入目录创建结果身份无效")
        }
        val identity = fileIdentity(target)
        write(file, entry.copy(created = true, targetIdentity = identity))
    }

    @Synchronized
    fun recordExportIntent(context: Context, taskId: String, source: File, parent: Uri, tree: Uri, name: String) {
        requireContent(parent, "导出父目录"); requireContent(tree, "授权树")
        val canonical = canonicalSourceDirectory(source)
        if (name.isBlank()) throw IOException("导出目录名称无效")
        write(receipt(context, taskId, EXPORT, canonical.path, "$parent\n$name"), Entry(
            EXPORT, canonical.path, tree.toString(), "", parent.toString(), name, false, fileIdentity(canonical), "",
            canonical.lastModified()
        ))
    }

    @Synchronized
    fun markExportCreated(context: Context, taskId: String, source: File, parent: Uri, name: String, target: Uri) {
        val canonical = canonicalSourceDirectory(source)
        val file = receipt(context, taskId, EXPORT, canonical.path, "$parent\n$name")
        val entry = read(file)
        if (fileIdentity(canonical) != entry.identity || canonical.lastModified() != entry.sourceModified) {
            throw IOException("导出目录源在创建过程中发生变化")
        }
        if (!isDocumentDirectory(context, target) || !sameDocumentChild(context, parent, Uri.parse(entry.treeUri), name, target)) {
            throw IOException("导出目录创建结果身份无效")
        }
        write(file, entry.copy(target = target.toString(), created = true, targetIdentity = documentIdentity(target)))
    }

    @Synchronized
    fun recoverImport(context: Context, taskId: String): RecoveryResult<ImportDirectory> {
        val entries = readEntries(context, taskId, IMPORT)
        val completed = ArrayList<ImportDirectory>()
        var unresolved = 0
        entries.forEach { entry ->
            val target = File(entry.target)
            val safe = target.absoluteFile.path == target.canonicalPath && !Files.isSymbolicLink(target.toPath()) &&
                target.parentFile?.canonicalFile?.path == entry.parent
            if (!safe) { unresolved++; return@forEach }
            val decision = SafDirectoryRecoveryPolicy.decide(
                entry.created, target.exists(), target.exists() && runCatching { fileIdentity(target) == entry.targetIdentity }.getOrDefault(false)
            )
            if (decision == SafDirectoryRecoveryPolicy.Decision.RETRY_CREATION) {
                remove(context, taskId, entry)
                return@forEach
            }
            if (decision == SafDirectoryRecoveryPolicy.Decision.BLOCK_UNKNOWN) { unresolved++; return@forEach }
            val source = runCatching { Uri.parse(entry.source) }.getOrNull()
            val tree = runCatching { Uri.parse(entry.treeUri) }.getOrNull()
            val sourceDoc = if (source != null && tree != null) {
                runCatching { if (source == tree) DocumentFile.fromTreeUri(context, source) else DocumentFile.fromSingleUri(context, source) }.getOrNull()
            } else null
            val sourceUnchanged = sourceDoc?.exists() == true && sourceDoc.isDirectory &&
                (entry.sourceModified < 0L || sourceDoc.lastModified() == entry.sourceModified)
            if (target.isDirectory && sourceUnchanged) {
                completed += ImportDirectory(entry.source, entry.target)
            } else unresolved++
        }
        return RecoveryResult(completed, unresolved)
    }

    @Synchronized
    fun recoverExport(context: Context, taskId: String): RecoveryResult<ExportDirectory> {
        val entries = readEntries(context, taskId, EXPORT)
        val completed = ArrayList<ExportDirectory>()
        var unresolved = 0
        entries.forEach { entry ->
            val source = File(entry.source)
            val safeSource = runCatching { canonicalSourceDirectory(source) }.getOrNull()
            if (safeSource == null || safeSource.path != entry.source || fileIdentity(safeSource) != entry.identity ||
                safeSource.lastModified() != entry.sourceModified) {
                unresolved++; return@forEach
            }
            val parent = runCatching { Uri.parse(entry.parent) }.getOrNull()
            if (parent == null) { unresolved++; return@forEach }
            val tree = runCatching { Uri.parse(entry.treeUri) }.getOrNull()
            val existing = if (tree == null) throw IOException("SAF 授权树恢复信息无效") else
                UnifiedStorage(context).list(StorageRef.Document(parent, tree)).firstOrNull { it.name == entry.name }
            val target = runCatching { Uri.parse(entry.target).takeIf { entry.target.isNotBlank() } }.getOrNull()
            val exists = existing != null
            val identityMatches = target != null && runCatching { documentIdentity(target) == entry.targetIdentity }.getOrDefault(false)
            when (SafDirectoryRecoveryPolicy.decide(entry.created, exists, identityMatches)) {
                SafDirectoryRecoveryPolicy.Decision.RETRY_CREATION -> {
                    remove(context, taskId, entry)
                    return@forEach
                }
                SafDirectoryRecoveryPolicy.Decision.BLOCK_UNKNOWN -> { unresolved++; return@forEach }
                SafDirectoryRecoveryPolicy.Decision.RESUME_OWNED -> Unit
            }
            if (target != null && isDocumentDirectory(context, target) && sameDocumentChild(context, parent, tree, entry.name, target)) {
                completed += ExportDirectory(entry.source, entry.target)
            } else unresolved++
        }
        return RecoveryResult(completed, unresolved)
    }

    @Synchronized
    fun clear(context: Context, taskId: String) {
        val dir = taskDirectory(context, taskId, false) ?: return
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path) || !path.fileName.toString().matches(Regex("[0-9a-f]{64}\\.properties"))) {
                    throw IOException("SAF 目录恢复目录包含未知条目")
                }
                Files.delete(path)
            }
        }
        if (!dir.delete() && dir.exists()) throw IOException("无法清除 SAF 目录恢复任务目录")
    }

    private fun readEntries(context: Context, taskId: String, direction: String): List<Entry> {
        val dir = taskDirectory(context, taskId, false) ?: return emptyList()
        val result = ArrayList<Entry>()
        val temp = Regex("^\\.[0-9a-f]{64}\\.properties\\.[0-9a-fA-F-]{36}\\.tmp$")
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) throw IOException("SAF 目录恢复目录包含不安全条目")
                val file = path.toFile()
                if (temp.matches(file.name)) {
                    if (!file.delete() && file.exists()) throw IOException("无法清理目录恢复临时回执")
                } else if (file.name.matches(Regex("[0-9a-f]{64}\\.properties"))) {
                    if (result.size >= 10000) throw IOException("SAF 目录恢复回执数量超限")
                    val entry = read(file)
                    if (entry.direction == direction) result += entry
                } else throw IOException("SAF 目录恢复目录包含未知文件")
            }
        }
        return result
    }

    private fun remove(context: Context, taskId: String, entry: Entry) {
        val target = if (entry.direction == IMPORT) entry.target else "${entry.parent}\n${entry.name}"
        val file = receipt(context, taskId, entry.direction, entry.source, target)
        if (file.exists() && !file.delete()) throw IOException("无法清除已恢复目录回执")
    }

    private fun read(file: File): Entry {
        val p = Properties().apply { FileInputStream(file).use { load(it) } }
        if (p.getProperty("version") != "1") throw IOException("SAF 目录恢复回执版本无效")
        fun required(name: String) = p.getProperty(name)?.takeIf { it.isNotBlank() } ?: throw IOException("SAF 目录恢复回执缺少 $name")
        val direction = required("direction")
        if (direction != IMPORT && direction != EXPORT) throw IOException("SAF 目录恢复方向无效")
        return Entry(direction, required("source"), p.getProperty("treeUri", ""), p.getProperty("target", ""),
            required("parent"), required("name"), p.getProperty("created")?.toBooleanStrictOrNull()
                ?: throw IOException("SAF 目录恢复状态无效"), p.getProperty("identity", ""), p.getProperty("targetIdentity", ""),
            p.getProperty("sourceModified")?.toLongOrNull() ?: throw IOException("SAF 目录源修改时间无效"))
    }

    private fun write(file: File, entry: Entry) {
        val p = Properties().apply {
            setProperty("version", "1"); setProperty("direction", entry.direction); setProperty("source", entry.source)
            setProperty("treeUri", entry.treeUri); setProperty("target", entry.target); setProperty("parent", entry.parent)
            setProperty("name", entry.name); setProperty("created", entry.created.toString()); setProperty("identity", entry.identity)
            setProperty("targetIdentity", entry.targetIdentity); setProperty("sourceModified", entry.sourceModified.toString())
        }
        val parent = file.parentFile?.canonicalFile ?: throw IOException("SAF 目录恢复回执父路径缺失")
        if (file.canonicalFile.parentFile != parent || Files.isSymbolicLink(file.toPath())) throw IOException("SAF 目录恢复回执路径不安全")
        val temp = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { it.also { p.store(it, "SAF directory ownership receipt") }.fd.sync() }
            try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally { temp.delete() }
    }

    private fun canonicalSourceDirectory(file: File): File {
        if (!file.isDirectory || Files.isSymbolicLink(file.toPath()) || file.absoluteFile.path != file.canonicalPath) {
            throw IOException("SAF 目录源路径无效或不安全")
        }
        return file.canonicalFile
    }

    private fun sourceDirectoryModified(context: Context, source: Uri, tree: Uri): Long {
        val document = (if (source == tree) DocumentFile.fromTreeUri(context, source)
            else DocumentFile.fromSingleUri(context, source))
            ?: throw IOException("SAF 源目录无法读取")
        if (!document.exists() || !document.isDirectory) throw IOException("SAF 源目录不存在或类型已变化")
        return document.lastModified().takeIf { it > 0L } ?: -1L
    }

    private fun fileIdentity(file: File): String {
        val key = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey()
            ?: throw IOException("当前文件系统无法提供目录身份，不能安全恢复")
        return key.toString()
    }

    private fun documentIdentity(uri: Uri): String = android.provider.DocumentsContract.getDocumentId(uri)

    private fun isDocumentDirectory(context: Context, uri: Uri): Boolean =
        runCatching { DocumentFile.fromSingleUri(context, uri)?.let { it.exists() && it.isDirectory } == true }.getOrDefault(false)

    private fun sameDocumentChild(context: Context, parent: Uri, tree: Uri, name: String, target: Uri): Boolean =
        UnifiedStorage(context).list(StorageRef.Document(parent, tree)).any { entry ->
            entry.name == name && (entry.ref as? StorageRef.Document)?.uri == target
        }

    private fun requireContent(uri: Uri, label: String) {
        if (uri.scheme != "content") throw IOException("$label URI 无效")
    }

    private const val IMPORT = "import"
    private const val EXPORT = "export"
}
