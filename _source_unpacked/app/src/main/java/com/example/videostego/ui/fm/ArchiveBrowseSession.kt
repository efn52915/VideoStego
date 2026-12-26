package com.example.videostego.ui.fm

import java.util.Locale
import com.example.videostego.archive.ZipSelectionPolicy

/**
 * 统一压缩包虚拟文件系统条目与会话模型（兼容 ZIP / 7z / TAR* / RAR）。
 */
internal data class VirtualArchiveEntry(
    val fullPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long = 0L
)

internal enum class ArchiveSortField { NAME, SIZE, TYPE }

internal class ArchiveBrowseSession(
    val archiveName: String,
    val formatLabel: String,
    rawEntries: List<VirtualArchiveEntry>,
    val canEdit: Boolean = false
) {
    private var rejectedCountDuringBuild = 0
    private val normalizedEntries: List<VirtualArchiveEntry> = buildList {
        val seenDirs = HashSet<String>()
        val seenFiles = HashSet<String>()
        // Keep display paths unchanged, but validate collisions with the same
        // case-folding rule used by EntryPathGuard during extraction. Otherwise the
        // browser could expose a tree that the extractor later rejects.
        val seenDirKeys = HashSet<String>()
        val explicitDirKeys = HashSet<String>()
        val seenFileKeys = HashSet<String>()
        fun key(path: String) = path.lowercase(Locale.ROOT)
        for (raw in rawEntries) {
            val clean = try {
                ZipSelectionPolicy.safeRelativePath(raw.fullPath, raw.isDirectory)
            } catch (_: Exception) {
                rejectedCountDuringBuild++
                continue
            }
            val parts = clean.split('/')
            if (parts.isEmpty()) {
                rejectedCountDuringBuild++
                continue
            }

            // Validate every ancestor before mutating the index. A rejected entry must
            // not leave orphan implicit directories behind in the visible virtual tree.
            var parent = ""
            var conflict = false
            for (index in 0 until parts.lastIndex) {
                parent = if (parent.isEmpty()) parts[index] else "$parent/${parts[index]}"
                if (key(parent) in seenFileKeys) {
                    conflict = true
                    break
                }
            }
            val cleanKey = key(clean)
            if (conflict || (raw.isDirectory && (cleanKey in seenFileKeys || cleanKey in explicitDirKeys)) ||
                (!raw.isDirectory && (cleanKey in seenDirKeys || cleanKey in seenFileKeys))) {
                rejectedCountDuringBuild++
                continue
            }

            parent = ""
            for (index in 0 until parts.lastIndex) {
                parent = if (parent.isEmpty()) parts[index] else "$parent/${parts[index]}"
                val parentKey = key(parent)
                if (parentKey in seenFileKeys) {
                    conflict = true
                    break
                }
                seenDirKeys.add(parentKey)
                if (seenDirs.add(parent)) add(VirtualArchiveEntry(parent, parts[index], true, 0L, 0L))
            }
            if (conflict) {
                rejectedCountDuringBuild++
                continue
            }
            if (raw.isDirectory) {
                seenDirKeys.add(cleanKey)
                explicitDirKeys.add(cleanKey)
                if (seenDirs.add(clean)) add(VirtualArchiveEntry(clean, parts.last(), true, 0L, raw.lastModified))
            } else {
                seenFileKeys.add(cleanKey)
                seenFiles.add(clean)
                add(VirtualArchiveEntry(clean, parts.last(), false, raw.size.coerceAtLeast(0L), raw.lastModified))
            }
        }
    }

    /** Number of hostile, malformed or conflicting paths omitted from the virtual tree. */
    val rejectedUnsafeEntryCount: Int = rejectedCountDuringBuild

    val totalFiles: Int = normalizedEntries.count { !it.isDirectory }
    val totalBytes: Long = normalizedEntries.fold(0L) { total, entry ->
        if (entry.isDirectory) total else safeAdd(total, entry.size.coerceAtLeast(0L))
    }
    private val directoryPaths: Set<String> = normalizedEntries.asSequence()
        .filter { it.isDirectory }.mapTo(HashSet()) { it.fullPath }
    private val childrenByParent: Map<String, List<VirtualArchiveEntry>> = normalizedEntries
        .groupBy { entry -> entry.fullPath.substringBeforeLast('/', "") }
    // A single sorted file index makes directory expansion a prefix-range scan rather
    // than filtering every archive entry once for every selected directory.
    private val sortedFilesByPath = normalizedEntries.filterTo(ArrayList()) { !it.isDirectory }
        .apply { sortBy { it.fullPath } }

    private fun safeAdd(left: Long, right: Long): Long =
        if (right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right

    fun listChildren(
        currentPath: String,
        query: String = "",
        sortField: ArchiveSortField = ArchiveSortField.NAME,
        ascending: Boolean = true
    ): List<VirtualArchiveEntry> {
        val cleanCur = currentPath.replace('\\', '/').trim('/')
        val q = query.trim().lowercase(Locale.ROOT)
        val filtered = ArrayList<VirtualArchiveEntry>()
        if (q.isNotEmpty()) {
            for ((index, entry) in normalizedEntries.withIndex()) {
                if ((index and 0x3FF) == 0 && Thread.currentThread().isInterrupted) {
                    throw InterruptedException("压缩包目录搜索已取消")
                }
                if (entry.fullPath.contains(q, ignoreCase = true)) filtered.add(entry)
            }
        } else {
            // Direct-child lookup is O(children in this directory), not O(all archive entries).
            val children = childrenByParent[cleanCur]
            if (children != null) {
                for ((index, entry) in children.withIndex()) {
                    if ((index and 0x3FF) == 0 && Thread.currentThread().isInterrupted) {
                        throw InterruptedException("压缩包目录读取已取消")
                    }
                    filtered.add(entry)
                }
            }
        }
        val baseComp: Comparator<VirtualArchiveEntry> = when (sortField) {
            ArchiveSortField.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            ArchiveSortField.SIZE -> compareBy<VirtualArchiveEntry> { it.size }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            ArchiveSortField.TYPE -> compareBy<VirtualArchiveEntry> {
                it.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        }
        val ordered = if (ascending) baseComp else baseComp.reversed()
        var comparisons = 0
        filtered.sortWith(Comparator { left, right ->
            if ((++comparisons and 0x3FF) == 0 && Thread.currentThread().isInterrupted) {
                throw InterruptedException("压缩包目录排序已取消")
            }
            val directoryOrder = right.isDirectory.compareTo(left.isDirectory)
            if (directoryOrder != 0) directoryOrder else ordered.compare(left, right)
        })
        if (Thread.currentThread().isInterrupted) throw InterruptedException("压缩包目录读取已取消")
        return filtered
    }

    fun parentPath(currentPath: String): String {
        val clean = currentPath.trim('/')
        if (clean.isEmpty()) return ""
        val idx = clean.lastIndexOf('/')
        return if (idx < 0) "" else clean.substring(0, idx)
    }

    /** Return minimal selected paths, preserving directory markers for prefix-based extractors/editors. */
    fun selectedEntryNames(selectedPaths: Collection<String>): List<String> {
        val clean = selectedPaths.asSequence().map { it.replace('\\', '/').trim('/') }
            .filter { it.isNotBlank() }.distinct().toList()
        val selected = clean.toHashSet()
        val minimal = clean.filter { candidate ->
            var parent = candidate.substringBeforeLast('/', "")
            var covered = false
            while (parent.isNotEmpty()) {
                if (parent in selected && parent in directoryPaths) {
                    covered = true
                    break
                }
                parent = parent.substringBeforeLast('/', "")
            }
            !covered
        }
        return minimal.map { path -> if (path in directoryPaths) "$path/" else path }
    }

    fun isDirectory(path: String): Boolean = path.replace('\\', '/').trim('/') in directoryPaths

    /** 将选中的目录或文件路径展开为底层实际文件条目列表。 */
    private fun lowerBoundFilePath(path: String): Int {
        var low = 0
        var high = sortedFilesByPath.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sortedFilesByPath[mid].fullPath < path) low = mid + 1 else high = mid
        }
        return low
    }

    fun expandSelectedFiles(selectedPaths: Collection<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (p in selectedPaths) {
            val clean = p.replace('\\', '/').trim('/')
            val exactIndex = lowerBoundFilePath(clean)
            if (exactIndex < sortedFilesByPath.size && sortedFilesByPath[exactIndex].fullPath == clean) {
                out += sortedFilesByPath[exactIndex].fullPath
                continue
            }
            val prefix = if (clean.isEmpty()) "" else "$clean/"
            var index = lowerBoundFilePath(prefix)
            while (index < sortedFilesByPath.size && sortedFilesByPath[index].fullPath.startsWith(prefix)) {
                out += sortedFilesByPath[index].fullPath
                index++
            }
        }
        return out.toList()
    }
}
