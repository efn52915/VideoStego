package com.example.videostego

import android.content.Context
import com.example.videostego.ui.fm.FileManagerCacheHub
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Durable commit gate for deleting file or directory inputs after every archive task succeeds. */
internal object ArchiveBatchCommitStore {
    private const val DIR = "archive_batch_commits"
    private const val KEY = "archive_batch_commit_id"
    private const val BUFFER = 128 * 1024
    private const val MAX_DEPTH = 128
    private const val MAX_NODES = 100_000

    private data class Snapshot(val length: Long, val modified: Long, val digest: String, val directory: Boolean)
    private data class Source(
        val path: String, val length: Long, val modified: Long, val digest: String,
        val directory: Boolean, val deleted: Boolean
    )
    private data class Batch(val id: String, val tasks: List<String>, val state: String, val sources: List<Source>)

    fun key(): String = KEY

    @Synchronized
    fun prepare(context: Context, id: String, taskIds: List<UUID>, files: List<File>) {
        require(validId(id) && taskIds.isNotEmpty() && files.isNotEmpty())
        val sources = files.map { file ->
            val canonical = file.canonicalFile
            if (Files.isSymbolicLink(file.toPath())) throw IOException("不支持删除符号链接源项目：${file.name}")
            val snapshot = snapshot(canonical)
            Source(canonical.path, snapshot.length, snapshot.modified, snapshot.digest, snapshot.directory, false)
        }
        val paths = sources.map { it.path }
        if (paths.distinct().size != paths.size) throw IOException("批次源文件重复")
        paths.forEachIndexed { index, path ->
            if (paths.indices.any { other -> other != index && paths[other].startsWith(path.trimEnd(File.separatorChar) + File.separator) }) {
                throw IOException("批次源项目存在父子重叠，请仅选择父目录或子项目")
            }
        }
        save(context, Batch(id, taskIds.map(UUID::toString), "preparing", sources))
    }

    @Synchronized
    fun activate(context: Context, id: String) = update(context, id) { batch ->
        if (batch.state != "preparing") throw IOException("归档批次状态不允许激活")
        batch.copy(state = "active")
    }

    @Synchronized
    fun abort(context: Context, id: String, reason: String) {
        if (!validId(id)) return
        runCatching { update(context, id) { batch ->
            if (batch.state == "committed" || batch.state == "partial") batch
            else batch.copy(state = "aborted")
        } }.onFailure {
            DiagnosticCenter.record(context, "归档批次", "无法标记批次中止", "batch=$id; reason=${reason.take(200)}", it, "ERROR")
        }
    }

    /** Recover the narrow crash window between durable queue-row creation and batch activation. */
    fun reconcile(context: Context) {
        val root = runCatching { directory(context) }.getOrNull() ?: return
        val ids = runCatching {
            Files.newDirectoryStream(root.toPath(), "*.json").use { stream ->
                stream.mapNotNull { it.fileName.toString().removeSuffix(".json").takeIf(::validId) }.toList()
            }
        }.getOrDefault(emptyList())
        val queueIds = runCatching { ArchiveDirectQueueStore.all(context).map { it.id }.toSet() }.getOrNull() ?: return
        ids.forEach { id ->
            val batch = runCatching { load(context, id) }.getOrNull() ?: return@forEach
            when (batch.state) {
                "preparing" -> {
                    if (batch.tasks.all { it in queueIds }) runCatching { activate(context, id) }
                    else abort(context, id, "进程中断导致批次未完整入队")
                }
                "active" -> runCatching { commitIfAllFinished(context, id) }
                "deleting" -> {
                    // A crash during multi-file deletion leaves an ambiguous boundary for
                    // files deleted just before their per-file checkpoint. Never guess.
                    runCatching { update(context, id) { it.copy(state = "partial") } }
                    DiagnosticCenter.record(context, "归档批次", "源文件清理期间进程中断，已停止自动续删", "batch=$id; archivesRetained=true", severity = "WARN")
                }
            }
        }
    }

    /** Called after a queue row is durably marked finished. It is safe to call again after process recovery. */
    @Synchronized
    fun commitIfAllFinished(context: Context, id: String): Boolean {
        if (!validId(id)) return false
        val batch = load(context, id) ?: return false
        if (batch.state == "committed") return true
        if (batch.state != "active") return false
        val rows = ArchiveDirectQueueStore.all(context).associateBy { it.id }
        val taskRows = batch.tasks.map { rows[it] ?: return false }
        if (taskRows.any { it.status != "finished" }) return false
        val history = FileTaskHistory(context).records().associateBy { it.id }
        if (taskRows.any { history[it.historyId]?.state != FileTaskHistory.State.FINISHED }) return false
        // Validate every source before deleting any of them. A changed or missing source
        // aborts the batch while all still-existing inputs remain untouched.
        try {
            batch.sources.forEach { source ->
                val file = File(source.path)
                if (Files.isSymbolicLink(file.toPath()) || file.canonicalPath != source.path) {
                    throw IOException("源项目路径在入队后发生变化，已保留：${file.name}")
                }
                val latest = snapshot(file)
                if (latest.directory != source.directory || latest.length != source.length ||
                    latest.modified != source.modified || latest.digest != source.digest) {
                    throw IOException("源项目在入队后发生变化，已保留：${file.name}")
                }
            }
        } catch (error: Exception) {
            update(context, id) { it.copy(state = "aborted") }
            DiagnosticCenter.record(context, "归档批次", "源文件校验未通过，未删除任何源文件", "batch=$id; error=${error.message}", error, "WARN")
            return false
        }
        update(context, id) { it.copy(state = "deleting") }
        var current = load(context, id) ?: return false
        val deletedPaths = ArrayList<String>()
        try {
            current.sources.forEachIndexed { index, source ->
                if (source.deleted) return@forEachIndexed
                val file = File(source.path)
                if (!file.exists()) {
                    throw IOException("源文件在删除提交前已消失：${file.name}")
                }
                if (Files.isSymbolicLink(file.toPath()) || file.canonicalPath != source.path) {
                    throw IOException("源项目路径已变化，停止删除：${file.name}")
                }
                val latest = snapshot(file)
                if (latest.directory != source.directory || latest.length != source.length ||
                    latest.modified != source.modified || latest.digest != source.digest) {
                    throw IOException("源项目内容已变化，停止删除：${file.name}")
                }
                deleteTree(file)
                deletedPaths += source.path
                update(context, id) { latest ->
                    latest.copy(sources = latest.sources.mapIndexed { i, item -> if (i == index) item.copy(deleted = true) else item })
                }
                current = load(context, id) ?: throw IOException("批次删除状态无法读取")
            }
            update(context, id) { it.copy(state = "committed") }
            refreshDeleted(context, deletedPaths)
            DiagnosticCenter.record(
                context, "归档批次", "所有归档成功，源文件已统一清理",
                "batch=$id; taskCount=${batch.tasks.size}; sourceCount=${deletedPaths.size}; archivesRetained=true"
            )
            return true
        } catch (error: Exception) {
            update(context, id) { it.copy(state = "partial") }
            refreshDeleted(context, deletedPaths)
            DiagnosticCenter.record(context, "归档批次", "归档已完成，但源文件清理部分失败；已保留全部归档结果", "batch=$id; deleted=${deletedPaths.size}; error=${error.message}", error, "ERROR")
            return false
        }
    }

    private fun refreshDeleted(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        paths.map { File(it) }.mapNotNull { it.parentFile }.distinctBy { it.absolutePath }
            .forEach(FileManagerCacheHub::invalidateAfterMutation)
        runCatching {
            android.media.MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null, null)
        }
    }

    private fun snapshot(root: File): Snapshot {
        val rootAttrs = Files.readAttributes(
            root.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
        if (rootAttrs.isSymbolicLink || (!rootAttrs.isDirectory && !rootAttrs.isRegularFile)) {
            throw IOException("源项目不是普通文件或目录：${root.name}")
        }
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var nodes = 0
        fun visit(node: File, relative: String, depth: Int) {
            if (depth > MAX_DEPTH) throw IOException("源目录层级超过安全上限：${root.name}")
            if (++nodes > MAX_NODES) throw IOException("源目录项目数超过安全上限：${root.name}")
            if (Files.isSymbolicLink(node.toPath())) throw IOException("源目录包含符号链接，拒绝自动删除：${node.name}")
            val attrs = Files.readAttributes(
                node.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
            md.update(relative.toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update((if (attrs.isDirectory) 1 else 2).toByte())
            md.update(java.nio.ByteBuffer.allocate(16).putLong(attrs.size()).putLong(attrs.lastModifiedTime().toMillis()).array())
            if (attrs.isDirectory) {
                Files.newDirectoryStream(node.toPath()).use { children ->
                    val ordered = children.map { it.toFile() }.sortedBy { it.name }
                    ordered.forEach { child ->
                        val childRelative = if (relative.isEmpty()) child.name else "$relative/${child.name}"
                        visit(child, childRelative, depth + 1)
                    }
                }
            } else if (attrs.isRegularFile) {
                FileInputStream(node).use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        md.update(buffer, 0, count)
                    }
                }
            } else {
                throw IOException("源目录包含不支持的节点：${node.name}")
            }
        }
        try {
            visit(root, "", 0)
        } finally {
            buffer.fill(0)
        }
        return Snapshot(rootAttrs.size(), rootAttrs.lastModifiedTime().toMillis(), md.digest().joinToString("") { "%02x".format(it) }, rootAttrs.isDirectory)
    }

    private fun deleteTree(root: File) {
        if (!root.isDirectory) {
            if (!Files.deleteIfExists(root.toPath())) throw IOException("无法删除源文件：${root.name}")
            return
        }
        Files.walkFileTree(root.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (attrs.isSymbolicLink || Files.isSymbolicLink(file)) throw IOException("删除时发现符号链接，停止清理：${file.fileName}")
                Files.delete(file)
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: java.nio.file.Path, error: IOException?): java.nio.file.FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    private fun directory(context: Context): File {
        val root = File(context.applicationContext.noBackupFilesDir, DIR)
        if (Files.isSymbolicLink(root.toPath())) throw IOException("批次记录目录不安全")
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建批次记录目录")
        return root.canonicalFile
    }

    private fun file(context: Context, id: String): File {
        if (!validId(id)) throw IOException("批次编号无效")
        val root = directory(context)
        val target = File(root, "$id.json")
        if (target.parentFile?.canonicalFile != root || Files.isSymbolicLink(target.toPath())) throw IOException("批次记录路径不安全")
        return target
    }

    private fun save(context: Context, batch: Batch) {
        val json = JSONObject().put("id", batch.id).put("state", batch.state)
            .put("tasks", JSONArray(batch.tasks))
            .put("sources", JSONArray().apply { batch.sources.forEach { put(JSONObject()
                .put("path", it.path).put("length", it.length).put("modified", it.modified)
                .put("digest", it.digest).put("directory", it.directory).put("deleted", it.deleted)) } })
        val target = file(context, batch.id)
        val temp = File(target.parentFile, ".${batch.id}.${UUID.randomUUID()}.tmp")
        try {
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            if (bytes.size !in 1..2_000_000) throw IOException("归档批次记录超过安全容量")
            FileOutputStream(temp).use { out -> out.write(bytes); out.fd.sync() }
            try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally { temp.delete() }
    }

    private fun load(context: Context, id: String): Batch? {
        val target = file(context, id)
        if (!target.isFile || target.length() !in 1..2_000_000L) return null
        val json = JSONObject(target.readText(Charsets.UTF_8))
        if (json.getString("id") != id) throw IOException("批次记录编号不匹配")
        val tasks = json.getJSONArray("tasks").let { a -> (0 until a.length()).map { a.getString(it) }.also { list -> if (list.isEmpty() || list.any { !validId(it) }) throw IOException("批次任务编号无效") } }
        val array = json.getJSONArray("sources")
        val sources = (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            Source(
                item.getString("path"), item.getLong("length"), item.getLong("modified"),
                item.getString("digest"), item.optBoolean("directory", false), item.getBoolean("deleted")
            )
        }
        return Batch(id, tasks, json.getString("state"), sources)
    }

    private fun update(context: Context, id: String, transform: (Batch) -> Batch) {
        val old = load(context, id) ?: throw IOException("批次记录不存在")
        save(context, transform(old))
    }

    private fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
}
