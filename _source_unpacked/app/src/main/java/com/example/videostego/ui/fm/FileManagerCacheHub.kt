package com.example.videostego.ui.fm

import com.example.videostego.FileRowMetadata
import java.io.File
import java.util.LinkedHashMap

/**
 * 四层缓存统一入口（文件管理器浏览侧，与隐写核心无关）：
 * L1 当前目录列表与排序快照
 * L2 文件元数据（由 Activity 侧有界快照/LruCache 持有）
 * L3 缩略图 / APK 图标位图（由 Activity 侧 LruCache 持有）
 *
 * 目标：变化后精准失效，避免“每次进目录清空一切”或“过期数据盖住新目录”。
 */
internal object FileManagerCacheHub {
    data class DirectorySnapshot(
        val files: List<File>,
        val metadata: Map<File, FileRowMetadata>
    )
    data class SortedDirectorySnapshot(
        val sourceFiles: List<File>,
        val files: List<File>,
        val folderCount: Int
    )
    private data class SortedSnapshotKey(val path: String, val sortMode: Int, val descending: Boolean)
    private const val LIST_CACHE_MAX = 12
    // Bound by item count as well as directory count. A count-only LRU could retain
    // 12 very large folders and pin hundreds of thousands of File objects in memory.
    private const val LIST_CACHE_MAX_ITEMS_PER_DIRECTORY = 16_000
    private const val LIST_CACHE_MAX_TOTAL_ITEMS = 48_000
    // Per-directory revisions avoid invalidating an unrelated in-flight scan whenever
    // another folder is refreshed. The map is bounded; a rare overflow advances the
    // global epoch, safely invalidating every outstanding token before clearing it.
    private const val DIRECTORY_REVISION_MAX = 1024

    data class SnapshotRevision internal constructor(val epoch: Long, val directory: Long)
    data class SnapshotCommitResult(
        val snapshot: DirectorySnapshot,
        val accepted: Boolean,
        val revision: SnapshotRevision? = null
    )

    private val listLock = Any()
    private val listCache = LinkedHashMap<String, DirectorySnapshot>(16, 0.75f, true)
    private val sortedListCache = LinkedHashMap<SortedSnapshotKey, SortedDirectorySnapshot>(16, 0.75f, true)
    private var cachedListItemCount = 0
    private var cachedSortedItemCount = 0
    // The global epoch is reserved for whole-cache resets/revision-map rollover. Normal
    // writes and invalidations advance only the affected directory (and, for child
    // mutations, its parent), so unrelated folders do not cancel each other's cache work.
    private var snapshotEpoch = 0L
    private val directorySnapshotRevisions = LinkedHashMap<String, Long>(16, 0.75f, true)

    fun getSnapshotRevision(path: String): SnapshotRevision = synchronized(listLock) {
        SnapshotRevision(snapshotEpoch, directorySnapshotRevisions[path] ?: 0L)
    }

    private fun bumpDirectoryRevisionLocked(path: String) {
        if (!directorySnapshotRevisions.containsKey(path) &&
            directorySnapshotRevisions.size >= DIRECTORY_REVISION_MAX) {
            // Do not evict a revision independently: an active scan may still hold it.
            // Advancing the epoch makes every outstanding token stale before reset.
            snapshotEpoch++
            directorySnapshotRevisions.clear()
        }
        directorySnapshotRevisions[path] = (directorySnapshotRevisions[path] ?: 0L) + 1L
    }

    fun getSnapshot(path: String): DirectorySnapshot? = synchronized(listLock) { listCache[path] }

    fun getList(path: String): List<File>? = getSnapshot(path)?.files

    fun getSortedSnapshot(
        path: String,
        sourceFiles: List<File>,
        sortMode: Int,
        descending: Boolean
    ): SortedDirectorySnapshot? = synchronized(listLock) {
        val key = SortedSnapshotKey(path, sortMode, descending)
        val cached = sortedListCache[key] ?: return@synchronized null
        if (cached.sourceFiles !== sourceFiles) {
            sortedListCache.remove(key)
            cachedSortedItemCount -= cached.files.size
            return@synchronized null
        }
        cached
    }

    fun putSortedSnapshot(
        path: String,
        sourceFiles: List<File>,
        sortedFiles: List<File>,
        folderCount: Int,
        sortMode: Int,
        descending: Boolean
    ) {
        if (sourceFiles.size != sortedFiles.size || sortedFiles.size > LIST_CACHE_MAX_ITEMS_PER_DIRECTORY) return
        synchronized(listLock) {
            val key = SortedSnapshotKey(path, sortMode, descending)
            sortedListCache.remove(key)?.let { cachedSortedItemCount -= it.files.size }
            sortedListCache[key] = SortedDirectorySnapshot(sourceFiles, sortedFiles, folderCount)
            cachedSortedItemCount += sortedFiles.size
            while (sortedListCache.size > 8 || cachedSortedItemCount > 24_000) {
                val iterator = sortedListCache.entries.iterator()
                if (!iterator.hasNext()) break
                val eldest = iterator.next()
                cachedSortedItemCount -= eldest.value.files.size
                iterator.remove()
            }
        }
    }

    private fun removeSortedSnapshotsLocked(path: String) {
        val iterator = sortedListCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.path == path) {
                cachedSortedItemCount -= entry.value.files.size
                iterator.remove()
            }
        }
    }

    fun putSnapshot(path: String, files: List<File>, metadata: Map<File, FileRowMetadata>) {
        synchronized(listLock) {
            bumpDirectoryRevisionLocked(path)
            removeSortedSnapshotsLocked(path)
            listCache.remove(path)?.let { cachedListItemCount -= it.files.size }
            // Keep the active list in FileManagerActivity, but do not retain a second
            // long-lived list+metadata snapshot for exceptionally large directories.
            if (files.size > LIST_CACHE_MAX_ITEMS_PER_DIRECTORY) return@synchronized
            listCache[path] = DirectorySnapshot(files, metadata)
            cachedListItemCount += files.size
            trimListCacheLocked()
        }
    }

    /**
     * Publish a completed scan without throwing away the previous immutable snapshot when
     * every entry and its captured attributes are unchanged. Keeping the same source-list
     * identity also keeps its sorted presentation cache valid, avoiding a full O(n log n)
     * sort after every ordinary directory revisit.
     */
    /**
     * Compare a completed scan with a previously captured snapshot without holding either
     * cache lock. Directory scans can contain tens of thousands of entries; doing this map
     * equality while holding listLock (or the Activity navigation-generation lock) can
     * stall the main thread when it tries to read the L1 cache or navigate.
     */
    fun isEquivalentSnapshot(
        existing: DirectorySnapshot?,
        files: List<File>,
        metadata: Map<File, FileRowMetadata>
    ): Boolean {
        if (existing == null || files.size != existing.files.size ||
            metadata.size != files.size || existing.metadata.size != existing.files.size) return false
        // Equal map sizes and equal maps prove the same path set only after confirming the
        // scanned list is that same set; a rescan that swaps an entry while keeping the count
        // would otherwise publish the previous list.
        if (!files.all { metadata.containsKey(it) }) return false
        // The scanner constructs one metadata entry per accepted file. Equal map sizes plus
        // map equality verify the complete path set and captured attributes in one pass; a
        // separate files.all { metadata.containsKey(...) } pass only repeated O(n) lookups.
        // Enumeration order is intentionally irrelevant because presentation sorting is deterministic.
        return existing.metadata == metadata
    }

    /**
     * Commit a scan against the exact snapshot that was compared off-lock. The expected
     * identity check prevents a concurrent refresh from being overwritten by a decision
     * based on an older cache entry. A rejected result is explicitly marked so callers do
     * not publish the stale scan to the UI. Accepted results carry the post-commit revision
     * for a second check immediately before main-thread publication.
     */
    fun commitSnapshotIfExpected(
        path: String,
        expectedExisting: DirectorySnapshot?,
        files: List<File>,
        metadata: Map<File, FileRowMetadata>,
        reuseExpected: Boolean,
        expectedRevision: SnapshotRevision? = null
    ): SnapshotCommitResult = synchronized(listLock) {
        val current = listCache[path]
        val currentDirectoryRevision = directorySnapshotRevisions[path] ?: 0L
        if (expectedRevision != null &&
            (snapshotEpoch != expectedRevision.epoch || currentDirectoryRevision != expectedRevision.directory)) {
            // A directory mutation/invalidation occurred after this scan began. Do not
            // resurrect a pre-mutation listing, including when the cache was empty at start.
            return@synchronized SnapshotCommitResult(current ?: DirectorySnapshot(files, metadata), false)
        }
        if (current !== expectedExisting) {
            // The compared snapshot may have been replaced OR invalidated while the scan
            // was comparing it off-lock. In either case this scan no longer owns the cache
            // version it observed. Return the newer cached snapshot when present; if the
            // entry was invalidated/evicted, return this scan's result for the current UI
            // only, without silently republishing data that may predate a filesystem change.
            return@synchronized SnapshotCommitResult(current ?: DirectorySnapshot(files, metadata), false)
        }
        if (reuseExpected && current === expectedExisting && current != null) {
            return@synchronized SnapshotCommitResult(
                current, true, SnapshotRevision(snapshotEpoch, currentDirectoryRevision)
            )
        }

        bumpDirectoryRevisionLocked(path)
        removeSortedSnapshotsLocked(path)
        listCache.remove(path)?.let { cachedListItemCount -= it.files.size }
        val replacement = DirectorySnapshot(files, metadata)
        if (files.size > LIST_CACHE_MAX_ITEMS_PER_DIRECTORY) {
            return@synchronized SnapshotCommitResult(
                replacement, true, SnapshotRevision(snapshotEpoch, directorySnapshotRevisions[path] ?: 0L)
            )
        }
        listCache[path] = replacement
        cachedListItemCount += files.size
        trimListCacheLocked()
        SnapshotCommitResult(
            replacement, true, SnapshotRevision(snapshotEpoch, directorySnapshotRevisions[path] ?: 0L)
        )
    }

    /** Compatibility wrapper for existing callers that only need the resulting snapshot. */
    fun putSnapshotIfExpected(
        path: String,
        expectedExisting: DirectorySnapshot?,
        files: List<File>,
        metadata: Map<File, FileRowMetadata>,
        reuseExpected: Boolean,
        expectedRevision: SnapshotRevision? = null
    ): DirectorySnapshot = commitSnapshotIfExpected(
        path, expectedExisting, files, metadata, reuseExpected, expectedRevision
    ).snapshot

    /** Compatibility entry point for callers that do not need an external generation lock. */
    fun putSnapshotIfChanged(
        path: String,
        files: List<File>,
        metadata: Map<File, FileRowMetadata>
    ): DirectorySnapshot {
        // Capture before reading/comparing the current entry so invalidation of an empty
        // cache during this compatibility path is also visible to the commit.
        val revision = getSnapshotRevision(path)
        val existing = getSnapshot(path)
        val equivalent = isEquivalentSnapshot(existing, files, metadata)
        return commitSnapshotIfExpected(path, existing, files, metadata, equivalent, revision).snapshot
    }

    private fun trimListCacheLocked() {
        while (listCache.size > LIST_CACHE_MAX || cachedListItemCount > LIST_CACHE_MAX_TOTAL_ITEMS) {
            val iterator = listCache.entries.iterator()
            if (!iterator.hasNext()) break
            val eldest = iterator.next()
            cachedListItemCount -= eldest.value.files.size
            removeSortedSnapshotsLocked(eldest.key)
            iterator.remove()
        }
    }

    /** Compatibility wrapper for callers that only have a list snapshot. */
    fun putList(path: String, files: List<File>) = putSnapshot(path, files, emptyMap())

    fun invalidateList(path: String?) {
        if (path.isNullOrBlank()) return
        synchronized(listLock) {
            // Increment even when no snapshot exists: a cold-cache scan may already be
            // enumerating this directory and must observe the intervening mutation.
            bumpDirectoryRevisionLocked(path)
            listCache.remove(path)?.let { cachedListItemCount -= it.files.size }
            removeSortedSnapshotsLocked(path)
            File(path).parentFile?.absolutePath?.let { parent ->
                // A child create/delete/rename changes the parent's immediate listing too.
                bumpDirectoryRevisionLocked(parent)
                listCache.remove(parent)?.let { cachedListItemCount -= it.files.size }
                removeSortedSnapshotsLocked(parent)
            }
        }
    }

    /** 文件增删改后，精确失效目标目录及其父目录的列表/排序快照。 */
    fun invalidateAfterMutation(directory: File?) {
        val path = directory?.absolutePath ?: return
        invalidateList(path)
    }

    /**
     * A directory move/delete/rename invalidates every cached listing below that path,
     * not only the directory's own row list. Bump the cache epoch so an in-flight scan
     * of an uncached descendant cannot republish a snapshot captured before the mutation.
     */
    fun invalidateSubtree(directory: File?) {
        val rawPath = directory?.absoluteFile?.toPath()?.normalize()?.toString() ?: return
        val prefix = rawPath.trimEnd(File.separatorChar) + File.separator
        val parentPath = directory.parentFile?.absolutePath
        synchronized(listLock) {
            snapshotEpoch++
            directorySnapshotRevisions.clear()
            val staleListPaths = listCache.keys.filter { it == rawPath || it.startsWith(prefix) || it == parentPath }
            staleListPaths.forEach { path ->
                listCache.remove(path)?.let { cachedListItemCount -= it.files.size }
            }
            val staleSortedKeys = sortedListCache.keys.filter { it.path == rawPath || it.path.startsWith(prefix) || it.path == parentPath }
            staleSortedKeys.forEach { key ->
                sortedListCache.remove(key)?.let { cachedSortedItemCount -= it.files.size }
            }
            cachedListItemCount = cachedListItemCount.coerceAtLeast(0)
            cachedSortedItemCount = cachedSortedItemCount.coerceAtLeast(0)
        }
    }

    fun trimForMemoryPressure() {
        clearAllLists()
    }

    fun clearAllLists() = synchronized(listLock) {
        snapshotEpoch++
        directorySnapshotRevisions.clear()
        listCache.clear()
        sortedListCache.clear()
        cachedListItemCount = 0
        cachedSortedItemCount = 0
    }
}
