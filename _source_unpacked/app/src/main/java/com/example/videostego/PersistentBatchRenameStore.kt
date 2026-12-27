package com.example.videostego

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Durable manifest for one atomic, same-directory batch rename. */
internal object PersistentBatchRenameStore {
    private const val DIRECTORY = "batch_rename_manifests"
    data class Entry(val source: File, val target: File, val temporary: File)

    private fun directory(context: Context): File {
        val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY)
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("批量重命名清单目录不安全")
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建批量重命名清单目录")
        return directory
    }

    fun write(context: Context, plans: List<Pair<File, File>>): String {
        if (plans.isEmpty()) throw IOException("没有待重命名项目")
        if (plans.size > 10_000) throw IOException("批量重命名项目数量过多")
        val id = UUID.randomUUID().toString()
        val dir = directory(context)
        val targetFile = File(dir, "$id.json")
        val tempFile = File(dir, ".$id.tmp")
        if (targetFile.exists() || Files.isSymbolicLink(targetFile.toPath()) || Files.isSymbolicLink(tempFile.toPath())) {
            throw IOException("批量重命名清单目标路径已存在或不安全")
        }
        val entries = JSONArray()
        plans.forEachIndexed { index, pair ->
            val source = pair.first.absoluteFile
            val target = pair.second.absoluteFile
            val parent = source.parentFile ?: throw IOException("不能重命名存储根目录")
            if (target.parentFile?.canonicalFile != parent.canonicalFile || source.name.isBlank() || target.name.isBlank() ||
                Files.isSymbolicLink(source.toPath()) || Files.isSymbolicLink(target.toPath())) {
                throw IOException("批量重命名仅允许同目录且非符号链接操作")
            }
            val temporary = File(parent, ".${source.name}.rename-$id-$index.tmp")
            if (Files.isSymbolicLink(temporary.toPath())) throw IOException("批量重命名暂存路径不安全")
            entries.put(JSONObject().put("source", source.path).put("target", target.path).put("temporary", temporary.path))
        }
        val payload = JSONObject().put("version", 1).put("entries", entries).toString().toByteArray(Charsets.UTF_8)
        if (payload.size > 16_000_000) throw IOException("批量重命名清单过大")
        try {
            FileOutputStream(tempFile).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            try { Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(tempFile.toPath(), targetFile.toPath()) }
            return targetFile.absolutePath
        } catch (error: Exception) {
            tempFile.delete()
            throw IOException("保存批量重命名清单失败：${error.message}", error)
        }
    }

    fun read(context: Context, path: String?): Pair<File, List<Entry>> {
        if (path.isNullOrBlank() || !File(path).isAbsolute) throw IOException("批量重命名清单路径无效")
        val root = directory(context).canonicalFile
        val requested = File(path).absoluteFile
        if (requested.parentFile?.canonicalFile != root || Files.isSymbolicLink(requested.toPath())) {
            throw IOException("批量重命名清单路径不安全")
        }
        val file = requested.canonicalFile
        if (file.parentFile != root || !file.isFile) throw IOException("批量重命名清单不存在或路径不安全")
        if (file.length() !in 1..16_000_000L) throw IOException("批量重命名清单大小无效")
        val json = JSONObject(file.readText(Charsets.UTF_8))
        if (json.optInt("version") != 1) throw IOException("批量重命名清单版本不支持")
        val array = json.getJSONArray("entries")
        if (array.length() == 0 || array.length() > 10000) throw IOException("批量重命名项目数量无效")
        val entries = List(array.length()) { i ->
            val item = array.getJSONObject(i)
            val source = File(item.getString("source")).absoluteFile
            val target = File(item.getString("target")).absoluteFile
            val temporary = File(item.getString("temporary")).absoluteFile
            val parent = source.parentFile?.canonicalFile ?: throw IOException("重命名源目录无效")
            if (target.parentFile?.canonicalFile != parent || temporary.parentFile?.canonicalFile != parent ||
                source.name.isBlank() || target.name.isBlank() || temporary.name.isBlank() ||
                source.name == "." || source.name == ".." || target.name == "." || target.name == ".." ||
                Files.isSymbolicLink(source.toPath()) || Files.isSymbolicLink(target.toPath()) || Files.isSymbolicLink(temporary.toPath())) {
                throw IOException("批量重命名清单包含不安全路径")
            }
            Entry(source, target, temporary)
        }
        if (entries.map { it.source.path }.distinct().size != entries.size ||
            entries.map { it.target.path }.distinct().size != entries.size ||
            entries.map { it.temporary.path }.distinct().size != entries.size) throw IOException("批量重命名清单存在重复路径")
        return file to entries
    }

    fun delete(context: Context, path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val file = File(path).absoluteFile
            val root = directory(context).canonicalFile
            if (file.parentFile?.canonicalFile == root && !Files.isSymbolicLink(file.toPath())) file.delete()
        }
    }


    /**
     * Removes an orphan manifest only when no rename staging file remains and the
     * filesystem is in an unambiguous all-source or all-target state. Mixed states,
     * swaps/cycles, missing entries, and any staging residue retain the manifest.
     */
    fun cleanupSettledOrphan(context: Context, path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return runCatching {
            val requested = File(path).absoluteFile
            val root = directory(context).canonicalFile
            val canonical = requested.canonicalFile
            if (canonical.parentFile != root || requested.parentFile?.canonicalFile != root ||
                Files.isSymbolicLink(requested.toPath())) return@runCatching false
            if (!canonical.exists()) return@runCatching true
            val (manifest, entries) = read(context, canonical.path)
            val changed = entries.filter { it.source.path != it.target.path }
            if (changed.isEmpty()) {
                delete(context, manifest.path)
                return@runCatching !manifest.exists()
            }
            if (changed.any { it.temporary.exists() || Files.isSymbolicLink(it.temporary.toPath()) }) {
                return@runCatching false
            }
            val sourcePaths = changed.map { it.source.canonicalPath }.toSet()
            // A target that is another source means this may be a rename cycle. Without
            // durable per-entry identity receipts, its pre/post state is ambiguous.
            if (changed.any { it.target.canonicalPath in sourcePaths }) return@runCatching false
            val untouched = changed.all { it.source.exists() && !it.target.exists() }
            val committed = changed.all { !it.source.exists() && it.target.exists() }
            if (!untouched && !committed) return@runCatching false
            delete(context, manifest.path)
            !manifest.exists()
        }.getOrDefault(false)
    }

    /** Infer each durable phase from source/temp/target existence; this closes the crash window around each rename syscall. */
    fun execute(context: Context, path: String?, isCancelled: () -> Boolean, progress: (Int, String) -> Unit): String {
        val (manifest, entries) = read(context, path)
        val changed = entries.filter { it.source.path != it.target.path }
        if (changed.isEmpty()) { delete(context, manifest.path); return "没有需要更改名称的项目" }
        val sources = entries.map { it.source.path }.toSet()
        entries.forEach { entry ->
            if (entry.source.exists() && entry.target.exists() && entry.target.path !in sources) throw IOException("目标已被占用：${entry.target.name}")
            if (entry.temporary.exists() && entry.source.exists()) throw IOException("检测到源文件与暂存文件同时存在：${entry.source.name}")
            if (entry.temporary.exists() && entry.target.exists() && entry.target.path !in sources) throw IOException("暂存期间目标被外部项目占用：${entry.target.name}")
            if (!entry.source.exists() && !entry.temporary.exists() && !entry.target.exists()) throw IOException("源文件、暂存文件和目标文件均不存在：${entry.source.name}")
        }
        try {
            // Phase 1: stage every source. If a previous process died after Files.move but before
            // WorkManager committed success, source-missing/temp-present is treated as staged.
            entries.forEachIndexed { index, entry ->
                if (entry.source.path == entry.target.path || entry.temporary.exists() ||
                    (!entry.source.exists() && entry.target.exists())) return@forEachIndexed
                if (isCancelled()) throw InterruptedException("批量重命名已取消")
                if (entry.source.exists() && !entry.temporary.exists()) {
                    Files.move(entry.source.toPath(), entry.temporary.toPath())
                } else {
                    throw IOException("无法恢复暂存状态：${entry.source.name}")
                }
                progress(((index + 1) * 50 / entries.size).coerceIn(1, 50), "暂存 ${entry.source.name}")
            }
            // Phase 2: promote all staged names. Already-promoted targets are durable commits.
            entries.forEachIndexed { index, entry ->
                if (entry.source.path == entry.target.path || (!entry.temporary.exists() && entry.target.exists())) return@forEachIndexed
                if (isCancelled()) throw InterruptedException("批量重命名已取消")
                if (!entry.temporary.exists()) throw IOException("暂存文件丢失：${entry.temporary.name}")
                if (entry.target.exists()) throw IOException("提交目标被占用：${entry.target.name}")
                Files.move(entry.temporary.toPath(), entry.target.toPath())
                progress((50 + (index + 1) * 50 / entries.size).coerceIn(51, 99), "提交 ${entry.target.name}")
            }
            delete(context, manifest.path)
            progress(100, "批量重命名完成")
            return "批量重命名完成：${changed.size} 项"
        } catch (error: Exception) {
            // Roll back committed targets and staged temporaries in reverse order. A failed
            // rollback is reported explicitly; the manifest is retained for manual recovery.
            val rollbackErrors = ArrayList<String>()
            // First move committed targets back to their unique temporary names. This
            // avoids collisions for swaps/cycles such as A->B and B->A.
            entries.asReversed().forEach { entry ->
                runCatching {
                    if (!entry.temporary.exists() && !entry.source.exists() && entry.target.exists()) {
                        Files.move(entry.target.toPath(), entry.temporary.toPath())
                    }
                }.onFailure { rollbackErrors.add("${entry.target.name}: ${it.message}") }
            }
            // Then restore every staged item to its original source path.
            entries.asReversed().forEach { entry ->
                runCatching {
                    if (entry.temporary.exists() && !entry.source.exists()) Files.move(entry.temporary.toPath(), entry.source.toPath())
                }.onFailure { rollbackErrors.add("${entry.source.name}: ${it.message}") }
            }
            if (rollbackErrors.isNotEmpty()) throw IOException("批量重命名失败且回滚不完整；恢复清单已保留：${rollbackErrors.take(5).joinToString("；")}", error)
            throw error
        }
    }
}
