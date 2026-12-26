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

/** Durable recovery receipts for SAF-to-local file copies. */
internal object SafImportRecoveryJournal {
    data class RecoveredOutput(val sourceUri: String, val targetPath: String)
    data class RecoveryResult(val completed: List<RecoveredOutput>, val unresolved: Int)

    private data class Entry(
        val sourceUri: String,
        val treeUri: String,
        val targetPath: String,
        val stagingPath: String,
        val stagingModified: Long,
        val published: Boolean
    )

    private fun directory(context: Context, taskId: String, create: Boolean): File? {
        require(taskId.isNotBlank() && taskId.length <= 128 && taskId.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val base = context.noBackupFilesDir.canonicalFile
        val root = File(base, "saf_import_recovery")
        if (Files.isSymbolicLink(root.toPath())) throw IOException("SAF 导入恢复根目录不安全")
        if (!root.exists()) {
            if (!create) return null
            if (!root.mkdirs() && !root.isDirectory) throw IOException("无法创建 SAF 导入恢复目录")
        }
        if (!root.isDirectory || root.canonicalFile.parentFile != base) throw IOException("SAF 导入恢复根目录无效")
        val task = File(root, taskId)
        if (Files.isSymbolicLink(task.toPath())) throw IOException("SAF 导入任务恢复目录不安全")
        if (!task.exists()) {
            if (!create) return null
            if (!task.mkdirs() && !task.isDirectory) throw IOException("无法创建 SAF 导入任务恢复目录")
        }
        if (!task.isDirectory || task.canonicalFile.parentFile != root.canonicalFile) throw IOException("SAF 导入任务恢复目录越界")
        return task.canonicalFile
    }

    private fun receipt(context: Context, taskId: String, targetPath: String): File {
        val key = "$taskId\n$targetPath".toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory(context, taskId, true), "$hash.properties")
    }

    @Synchronized
    fun record(context: Context, taskId: String, source: Uri, tree: Uri, target: File) {
        if (source.scheme != "content" || tree.scheme != "content") throw IOException("SAF 导入源 URI 无效")
        val parent = target.parentFile?.canonicalFile ?: throw IOException("SAF 导入目标目录无效")
        if (target.canonicalFile.parentFile != parent || Files.isSymbolicLink(target.toPath())) throw IOException("SAF 导入目标路径不安全")
        write(receipt(context, taskId, target.absolutePath), Entry(source.toString(), tree.toString(), target.canonicalPath, "", -1L, false))
    }

    @Synchronized
    fun markStaging(context: Context, taskId: String, target: File, staging: File) {
        val current = read(receipt(context, taskId, target.absolutePath))
        val parent = target.parentFile?.canonicalFile ?: throw IOException("SAF 导入目标父目录缺失")
        if (staging.canonicalFile.parentFile != parent || Files.isSymbolicLink(staging.toPath()) ||
            !staging.name.startsWith(".${target.name}.") || !staging.name.endsWith(".partial")) {
            throw IOException("SAF 导入暂存路径不属于当前目标")
        }
        write(receipt(context, taskId, target.absolutePath), current.copy(
            stagingPath = staging.canonicalPath,
            stagingModified = if (staging.exists()) staging.lastModified() else -1L
        ))
    }

    @Synchronized
    fun markPublished(context: Context, taskId: String, target: File) {
        val current = read(receipt(context, taskId, target.absolutePath))
        if (!target.isFile || Files.isSymbolicLink(target.toPath()) || target.canonicalPath != current.targetPath) {
            throw IOException("SAF 导入完成目标身份无效")
        }
        write(receipt(context, taskId, target.absolutePath), current.copy(published = true))
    }

    @Synchronized
    fun recover(context: Context, taskId: String): RecoveryResult {
        val dir = directory(context, taskId, false) ?: return RecoveryResult(emptyList(), 0)
        val entries = ArrayList<Entry>()
        val tempPattern = Regex("^\\.[0-9a-f]{64}\\.properties\\.[0-9a-fA-F-]{36}\\.tmp$")
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) throw IOException("SAF 导入恢复目录包含不安全条目")
                val file = path.toFile()
                if (tempPattern.matches(file.name)) {
                    if (!file.delete() && file.exists()) throw IOException("无法清理 SAF 导入恢复临时回执")
                } else if (file.name.endsWith(".properties")) {
                    if (entries.size >= 10000) throw IOException("SAF 导入恢复回执数量超出限制")
                    entries += read(file)
                } else throw IOException("SAF 导入恢复目录包含未知文件")
            }
        }
        val completed = ArrayList<RecoveredOutput>()
        var unresolved = 0
        entries.forEach { entry ->
            val source = runCatching { Uri.parse(entry.sourceUri) }.getOrNull()
            val tree = runCatching { Uri.parse(entry.treeUri) }.getOrNull()
            val target = File(entry.targetPath)
            val parent = target.parentFile?.canonicalFile
            val safeTarget = source?.scheme == "content" && tree?.scheme == "content" && parent != null &&
                !Files.isSymbolicLink(target.toPath()) && target.absoluteFile.path == target.canonicalFile.path &&
                target.canonicalFile.parentFile == parent
            if (!safeTarget || parent == null) {
                unresolved++
                return@forEach
            }
            val targetExists = target.exists()
            val targetComplete = targetExists && target.isFile && matchesSource(context, source!!, tree!!, target, true)
            val staging = entry.stagingPath.takeIf { it.isNotBlank() }?.let(::File)
            val stagingRemoved = if (staging == null || !staging.exists()) true else {
                val safeStage = staging.parentFile?.canonicalFile == parent &&
                    staging.canonicalFile.parentFile == parent && !Files.isSymbolicLink(staging.toPath()) &&
                    staging.name.startsWith(".${target.name}.") && staging.name.endsWith(".partial")
                val owned = safeStage && ((staging.isFile && staging.length() == 0L &&
                        (entry.stagingModified == -1L || staging.lastModified() == entry.stagingModified)) ||
                    (staging.isFile && matchesSource(context, source!!, tree!!, staging, false)))
                owned && staging.delete() && !staging.exists()
            }
            when {
                targetComplete && stagingRemoved -> {
                    completed += RecoveredOutput(entry.sourceUri, entry.targetPath)
                    // Keep the receipt until the whole WorkRequest commits.
                }
                targetComplete -> unresolved++
                !targetExists && stagingRemoved -> removeReceipt(context, taskId, entry.targetPath)
                !targetExists -> unresolved++
                else -> unresolved++
            }
        }
        return RecoveryResult(completed, unresolved)
    }

    @Synchronized
    fun clear(context: Context, taskId: String) {
        val dir = directory(context, taskId, false) ?: return
        val receiptPattern = Regex("^[0-9a-f]{64}\\.properties$")
        val tempPattern = Regex("^\\.[0-9a-f]{64}\\.properties\\.[0-9a-fA-F-]{36}\\.tmp$")
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            stream.forEach { path ->
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) throw IOException("SAF 导入恢复目录包含不安全条目")
                val name = path.fileName.toString()
                if (!receiptPattern.matches(name) && !tempPattern.matches(name)) throw IOException("SAF 导入恢复目录包含未知文件")
                if (!Files.deleteIfExists(path)) throw IOException("无法清除 SAF 导入恢复回执")
            }
        }
        if (!dir.delete() && dir.exists()) throw IOException("无法清除 SAF 导入恢复目录")
    }

    private fun matchesSource(context: Context, source: Uri, tree: Uri, local: File, complete: Boolean): Boolean {
        if (!local.isFile || Files.isSymbolicLink(local.toPath())) return false
        val length = local.length()
        val modified = local.lastModified()
        val input = runCatching { UnifiedStorage(context).openInput(StorageRef.Document(source, tree)) }.getOrNull() ?: return false
        val matches = input.use remoteUse@ { remote -> FileInputStream(local).use fileUse@ { file ->
            val a = ByteArray(64 * 1024)
            val b = ByteArray(64 * 1024)
            try {
                var remaining = length
                while (remaining > 0L) {
                    val wanted = minOf(a.size.toLong(), remaining).toInt()
                    if (readFully(remote, a, wanted) != wanted || readFully(file, b, wanted) != wanted) return@fileUse false
                    for (i in 0 until wanted) if (a[i] != b[i]) return@fileUse false
                    remaining -= wanted
                }
                !complete || remote.read() == -1
            } finally { a.fill(0); b.fill(0) }
        } }
        return matches && local.isFile && local.length() == length && local.lastModified() == modified
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray, length: Int): Int {
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count < 0) break
            if (count > 0) offset += count else {
                val value = input.read()
                if (value < 0) break
                buffer[offset++] = value.toByte()
            }
        }
        return offset
    }

    private fun removeReceipt(context: Context, taskId: String, targetPath: String) {
        val file = receipt(context, taskId, targetPath)
        if (file.exists() && !file.delete()) throw IOException("无法清除 SAF 导入恢复回执")
    }

    private fun read(file: File): Entry {
        val p = Properties().apply { FileInputStream(file).use { load(it) } }
        if (p.getProperty("version") != "1") throw IOException("SAF 导入恢复回执版本无效")
        return Entry(
            p.getProperty("sourceUri")?.takeIf { it.isNotBlank() } ?: throw IOException("SAF 导入源 URI 缺失"),
            p.getProperty("treeUri")?.takeIf { it.isNotBlank() } ?: throw IOException("SAF 导入树 URI 缺失"),
            p.getProperty("targetPath")?.takeIf { it.isNotBlank() } ?: throw IOException("SAF 导入目标路径缺失"),
            p.getProperty("stagingPath").orEmpty(),
            p.getProperty("stagingModified")?.toLongOrNull() ?: -1L,
            p.getProperty("published")?.toBooleanStrictOrNull() ?: throw IOException("SAF 导入发布状态无效")
        )
    }

    private fun write(file: File, entry: Entry) {
        val p = Properties().apply {
            setProperty("version", "1"); setProperty("sourceUri", entry.sourceUri); setProperty("treeUri", entry.treeUri)
            setProperty("targetPath", entry.targetPath); setProperty("stagingPath", entry.stagingPath)
            setProperty("stagingModified", entry.stagingModified.toString()); setProperty("published", entry.published.toString())
        }
        val parent = file.parentFile?.canonicalFile ?: throw IOException("SAF 导入回执目录缺失")
        if (file.canonicalFile.parentFile != parent || Files.isSymbolicLink(file.toPath())) throw IOException("SAF 导入回执路径不安全")
        val temp = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath()) || Files.isSymbolicLink(file.toPath())) throw IOException("SAF 导入回执提交路径不安全")
            FileOutputStream(temp).use { output -> p.store(output, "SAF import recovery receipt"); output.fd.sync() }
            try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally { temp.delete() }
    }
}
