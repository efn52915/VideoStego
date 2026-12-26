package com.example.videostego

import java.io.File
import java.nio.file.Files

/** Pure selection planning helpers shared by file actions and selection summaries. */
internal object FileManagerSelectionOperations {
    /**
     * Removes duplicate selections and selected descendants so a parent tree is never
     * copied, moved, deleted, or measured twice. Canonical-path work belongs on the
     * caller's worker thread, not the UI thread.
     */
    fun topLevelSelectedFiles(
        files: List<File>,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): List<File> {
        require(files.size <= MAX_SELECTION_ITEMS) { "所选项目过多，已停止批量操作" }
        fun checkCancelled() {
            if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("整理所选项目已取消")
        }
        data class Entry(val file: File, val path: String)
        val unique = LinkedHashMap<String, Entry>(files.size.coerceAtMost(16_384))
        files.forEachIndexed { index, file ->
            checkCancelled()
            // A selected symlink is an unlinkable filesystem entry, not an alias for
            // the directory/file it points at. Canonicalizing it would collapse the
            // link with its target and could silently drop a separately selected target.
            val isLink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
            val identity = if (isLink) file.absoluteFile.normalize() else
                runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile.normalize())
            val path = normalizePath(identity.toPath().normalize().toString())
            unique.putIfAbsent(path, Entry(file, path))
            if ((index and 127) == 0) onProgress(index + 1, files.size)
        }
        val selectedPaths = unique.keys
        val result = ArrayList<File>(unique.size)
        unique.values.forEachIndexed { index, entry ->
            checkCancelled()
            var parent = File(entry.path).parentFile
            var nested = false
            while (parent != null) {
                checkCancelled()
                val parentPath = normalizePath(parent.toPath().normalize().toString())
                if (parentPath in selectedPaths) {
                    nested = true
                    break
                }
                parent = parent.parentFile
            }
            if (!nested) result.add(entry.file)
            if ((index and 127) == 0) onProgress(files.size + index + 1, files.size + unique.size)
        }
        return result
    }

    private const val MAX_SELECTION_ITEMS = 100_000

    private fun normalizePath(path: String): String {
        val trimmed = path.trimEnd(File.separatorChar)
        return trimmed.ifBlank { File.separator }
    }
}
