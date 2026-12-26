package com.example.videostego

import java.io.File
import java.nio.file.Files

/** Pure planning layer shared by the single-window file manager before durable workers are enqueued. */
object FileOperationPlanner {
    const val CONFLICT_SKIP = 0
    const val CONFLICT_OVERWRITE = 1
    const val CONFLICT_RENAME = 2

    data class Plan(val source: File, val target: File, val overwrite: Boolean)
    data class Result(val plans: List<Plan>, val rejected: List<File>, val rejectionReasons: Map<String, String>)

    fun plan(sources: List<File>, destination: File, conflictMode: Int): Result {
        require(conflictMode in CONFLICT_SKIP..CONFLICT_RENAME) { "未知的文件冲突策略" }
        val destinationPath = destination.canonicalFile.toPath()
        require(destination.exists() && destination.isDirectory && !Files.isSymbolicLink(destination.toPath()) &&
            destination.absoluteFile.path == destination.canonicalFile.path) { "目标目录无效或不安全" }

        val unique = LinkedHashMap<String, File>()
        val canonicalPaths = HashMap<String, java.nio.file.Path>()
        val dirKeys = HashSet<String>()
        sources.forEach { file ->
            val resolved = runCatching { file.canonicalFile.toPath() }.getOrNull()
            val key = resolved?.toString() ?: file.absolutePath
            if (unique.putIfAbsent(key, file) == null) {
                if (resolved != null) canonicalPaths[key] = resolved
                if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
                    dirKeys += key
                }
            }
        }
        val candidates = unique.entries.filter { (key, _) ->
            val path = canonicalPaths[key] ?: return@filter true
            var ancestor = path.parent
            var nested = false
            while (ancestor != null) {
                val ancKey = ancestor.toString()
                if (ancKey != key && ancKey in dirKeys) {
                    nested = true
                    break
                }
                ancestor = ancestor.parent
            }
            !nested
        }.map { it.value }

        val plans = ArrayList<Plan>()
        val rejected = ArrayList<File>()
        val reasons = LinkedHashMap<String, String>()
        val reserved = HashSet<String>()
        candidates.forEach { source ->
            val reason = validateSource(source, destinationPath)
            if (reason != null) {
                rejected += source
                reasons[source.absolutePath] = reason
                return@forEach
            }
            var target = File(destination, source.name)
            val targetKey = target.absoluteFile.normalize().path
            // File.exists() follows links and returns false for a dangling symlink. Treat
            // every directory entry as occupied so planning never queues a target that
            // the transactional worker must later reject as unsafe.
            val targetIsSymbolicLink = Files.isSymbolicLink(target.toPath())
            if (targetIsSymbolicLink && conflictMode != CONFLICT_RENAME) {
                rejected += source
                reasons[source.absolutePath] = "目标路径包含符号链接，已跳过"
                return@forEach
            }
            val targetEntryExists = targetIsSymbolicLink ||
                Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
            if (targetEntryExists && !targetIsSymbolicLink && !target.isFile && !target.isDirectory) {
                rejected += source
                reasons[source.absolutePath] = "目标不是普通文件或目录，已跳过"
                return@forEach
            }
            val occupied = targetEntryExists || targetKey in reserved
            if (occupied && conflictMode == CONFLICT_SKIP) {
                rejected += source; reasons[source.absolutePath] = "目标已存在，已跳过"; return@forEach
            }
            if (occupied && (conflictMode == CONFLICT_RENAME || targetKey in reserved)) {
                target = uniqueTarget(destination, source.name, reserved)
            }
            val key = target.absoluteFile.normalize().path
            if (key in reserved || runCatching { target.canonicalFile == source.canonicalFile }.getOrDefault(false)) {
                rejected += source; reasons[source.absolutePath] = "目标与源文件冲突"; return@forEach
            }
            reserved += key
            plans += Plan(source, target, overwrite = conflictMode == CONFLICT_OVERWRITE && target.exists())
        }
        return Result(plans, rejected, reasons)
    }

    private fun validateSource(source: File, destination: java.nio.file.Path): String? {
        if (!source.exists()) return "源文件不存在"
        if (Files.isSymbolicLink(source.toPath())) return "不支持复制或移动符号链接"
        val canonical = runCatching { source.canonicalFile }.getOrNull() ?: return "源路径无法解析"
        if (source.absoluteFile.path != canonical.path) return "源路径不安全"
        val sourcePath = canonical.toPath()
        if (destination == sourcePath || destination.startsWith(sourcePath)) return "不能将目录复制或移动到自身内部"
        return null
    }

    private fun uniqueTarget(destination: File, originalName: String, reserved: Set<String>): File {
        val dot = originalName.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < originalName.lastIndex
        val base = if (hasExtension) originalName.substring(0, dot) else originalName
        val extension = if (hasExtension) originalName.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = File(destination, "$base ($index)$extension")
            val key = candidate.absoluteFile.normalize().path
            if (!Files.exists(candidate.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && key !in reserved) return candidate
            index++
        }
    }
}
