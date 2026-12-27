package com.example.videostego

import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.WindowCompat
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import com.example.videostego.archive.ZipSelectionPolicy
import com.example.videostego.archive.ZipArchiveEditor
import com.example.videostego.archive.Zip4jArchiveEditor
import com.example.videostego.archive.SevenZipArchiveEditor
import com.example.videostego.security.AppLockManager
import com.example.videostego.security.AppSecurityExtras
import com.example.videostego.security.PrivacyVaultHelper
import com.example.videostego.ui.fm.ArchiveBrowseSession
import com.example.videostego.ui.fm.ArchiveVirtualBrowserDialog
import com.example.videostego.ui.fm.VirtualArchiveEntry
import com.example.videostego.tools.StorageAnalyzerTools
import com.example.videostego.ui.fm.ArchiveProDialog
import com.example.videostego.ui.fm.BreadcrumbBarController
import com.example.videostego.ui.fm.FileTabsController
import com.example.videostego.ui.fm.ZArchiverPalette
import com.example.videostego.ui.fm.ZArchiverSettingsDialog
import com.example.videostego.ui.fm.ZArchiverTheme
import com.example.videostego.ui.fm.FileManagerCacheHub
import com.example.videostego.ui.fm.FileManagerStableSort
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread



/** Directory scan and presentation workers; Activity retains state ownership and entry points. */
internal fun FileManagerActivity.loadDirectoryContent() {
        if (!adapterIsInitialized()) return
        if (!hasDirectStorageAccess()) {
            recordNavigationTrace("目录读取未启动", "target=${navigationDiagnosticLabel(current)}; reason=storage-access-not-granted; mode=${if (pickerMode) "picker" else "browse"}", "WARN")
            showStoragePermissionRequired()
            // Keep the app's own browser visible in both browse and selection modes.
            // A missing broad-storage grant must never silently replace this UI with
            // Android's system document picker.
            // requestStorageAccess owns the prompt-visible guard. Setting the flag here
            // first caused the request to return early, silently suppressing the very
            // first authorization dialog on a fresh FileManager launch.
            requestStorageAccess()
            return
        }
        storagePermissionPromptShown = false
        // Keep completed folder-size snapshots across ordinary navigation/refreshes.
        // Clearing this on every load forced a full recursive walk each time the user
        // re-entered a directory, even when nothing had changed.
        // canonicalPath may perform filesystem I/O (notably on removable/slow storage).
        // Navigation identity is path-based here; canonicalization is reserved for worker-side
        // operations that actually need symlink/containment validation.
        val targetPath = current.absolutePath
        if (automaticDirectoryScanRetry) {
            automaticDirectoryScanRetry = false
            if (directoryScanConflictRetryPath != targetPath) {
                directoryScanConflictRetryPath = targetPath
                directoryScanConflictRetryCount = 0
            }
        } else {
            // A user-initiated refresh/navigation starts a fresh bounded retry budget.
            directoryScanConflictRetryPath = targetPath
            directoryScanConflictRetryCount = 0
        }
        val previousPath = lastLoadedDirectoryPath
        // allFiles is replaced as a whole and is never mutated in place. Retain the
        // completed snapshot by reference for failure fallback instead of copying every
        // File entry on each same-directory refresh (O(n) allocation before scanning).
        val previousSamePathSnapshot = if (previousPath == targetPath) allFiles else null
        val previousSamePathMetadata = if (previousPath == targetPath) directoryMetadataSnapshot else null
        recordNavigationTrace("目录读取开始", "target=${navigationDiagnosticLabel(current)}; previous=${previousPath?.let { navigationDiagnosticLabel(File(it)) } ?: "none"}; generation=${directoryLoadGeneration + 1}; mode=${if (pickerMode) "picker" else "browse"}")
        if (previousPath != targetPath) {
            if (previousPath != null) saveCurrentDirectoryScroll(previousPath)
            pendingScrollRestorePath = targetPath
            lastLoadedDirectoryPath = targetPath
            directoryMetadataSnapshot = emptyMap()
        } else {
            // A manual refresh in the same directory should preserve its current viewport too.
            saveCurrentDirectoryScroll(targetPath)
            pendingScrollRestorePath = targetPath
        }
        // A directory transition supersedes any delayed query for the previous view.
        searchGeneration++
        pendingSearchRunnable?.let(searchDebounceHandler::removeCallbacks)
        pendingSearchRunnable = null
        if (!isSelectionSession()) rememberRecent(current)
        pathText.text = "${current.absolutePath}  ▾"
        pathTitleText.text = if (searchExpanded) "搜索" else current.name.ifBlank { "0" }
        pathText.visibility = if (searchExpanded) View.GONE else View.VISIBLE
        fmBreadcrumb?.update(current)
        fmTabs?.updateActiveDirectory(current)
        updateClipboardBar()
        // Directory browsing does not start recursive folder-size work. Storage totals are
        // queried only when the optional storage panel is visible.
        cancelPendingVideoDurationTasks()
        cancelPendingApkMetadataTasks()
        updateStorageInfo()
        // Keep multi-selection while navigating between folders. The selection is
        // path-based, so items from previously visited directories remain selectable.
        updateSelectionBar()
        if (prefs.getBoolean("remember_last_directory", true)) {
            prefs.edit().putString(lastDirectoryPreferenceKey(), current.absolutePath).apply()
        }
        directoryScanThread?.interrupt()
        // Invalidate the previous directory generation before cancelling queued work.
        // A late Glide failure callback can otherwise enqueue an old-directory fallback
        // in the small window between cancellation and the generation increment.
        val generation = advanceDirectoryLoadGeneration()
        // Drop queued decodes from the previous folder before publishing an empty list.
        // This prevents a fast sequence of folder changes from filling the bounded queue
        // with thumbnails that can no longer be displayed.
        cancelAllPendingThumbnailTasks()
        val target = current
        // Hidden files are retained in allFiles; showFiltered applies showHidden in memory.
        // Capture before enumeration, not after it: invalidating an initially empty cache
        // during the scan must prevent a pre-mutation result from being cached again.
        val scanSnapshotRevision = FileManagerCacheHub.getSnapshotRevision(targetPath)
        directoryScanInProgress = true
        directoryScannedCount = 0
        directoryScanFailed = false
        directoryScanFailureMessage = null
        DiagnosticLog.d("FileManagerNavigation", "open path=$targetPath generation=$generation")
        // 再次进入已访问目录：先展示 L1 列表缓存，避免空白闪烁与“卡住”的感觉。
        val cacheEnabled = prefs.getBoolean("dir_list_cache_enabled", true)
        val cachedDirectorySnapshot = if (cacheEnabled) {
            FileManagerCacheHub.getSnapshot(targetPath)
        } else null
        val cachedList = cachedDirectorySnapshot?.files
        if (cachedList != null) {
            // Restore the attributes captured during the original scan together with the
            // list. A list-only cache hit used to re-stat every row during sort, and the
            // 12k fallback LRU could not cover very large directories.
            directoryMetadataSnapshot = cachedDirectorySnapshot?.metadata ?: emptyMap()
            // Keep the currently rendered surface until the target directory's cached
            // snapshot has been filtered/sorted and can be committed atomically. Clearing
            // the adapter here creates a visible blank frame on every cached navigation.
            allFiles = cachedList
            emptyText.visibility = View.GONE
            sectionText.text = "正在刷新目录…"
            filter(search.text?.toString().orEmpty())
        } else {
            allFiles = emptyList()
            shownFiles = emptyList()
            directoryMetadataSnapshot = emptyMap()
            displayedListDirectoryPath = targetPath
            displayedListSearchGeneration = searchGeneration
            adapter.replaceSnapshot(emptyList(), expectedPath = targetPath, expectedLoadGeneration = generation)
            sectionText.text = "正在读取目录…"
            emptyText.text = "正在读取目录…"
            emptyText.visibility = View.VISIBLE
        }
        directoryScanThread = thread(name = "fm-directory-scan", isDaemon = true) {
            // Directory enumeration and its single-pass metadata snapshot determine when
            // the stable list can be published. Give this I/O-heavy phase a slight
            // scheduling advantage over background thumbnail decoding.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
            // Pre-size for ordinary large folders and throttle progress posts. Posting one
            // UI runnable every few hundred entries can itself become a source of jank.
            val files = ArrayList<File>(1024)
            val scanMetadataByFile = HashMap<File, FileRowMetadata>(1024)
            val lastProgressPostAt = java.util.concurrent.atomic.AtomicLong(0L)
            var failed = false
            var scanFailureMessage: String? = null
            var accessLostDuringScan = false
            var firstBatchTimingRecorded = false
            val scanStartedAt = android.os.SystemClock.elapsedRealtime()
            try {
                val primaryRootPath = Environment.getExternalStorageDirectory().toPath().toAbsolutePath().normalize()
                val targetPathNormalized = target.toPath().toAbsolutePath().normalize()
                val canShowParentEntry = targetPathNormalized.startsWith(primaryRootPath) &&
                    targetPathNormalized != primaryRootPath
                if (prefs.getBoolean("fm_show_parent_entry", true) && canShowParentEntry && target.parentFile != null) {
                    val parentEntry = File(target, "..")
                    val parentMetadata = FileRowMetadata(true, false, 0L, target.parentFile.lastModified())
                    // The active-directory snapshot is the authoritative metadata source
                    // for the list being scanned. Do not also write every entry into the
                    // synchronized LRU; that duplicates one map insertion and lock per row.
                    scanMetadataByFile[parentEntry] = parentMetadata
                    files.add(parentEntry)
                }
                val isRestrictedAndroidDir = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(target.absolutePath)

                fun appendEntryWithProgress(file: File, isDir: Boolean, isRegularFile: Boolean, size: Long, lastModifiedMs: Long): Boolean {
                    val metadata = FileRowMetadata(isDir, isRegularFile, size, lastModifiedMs)
                    // Keep scan metadata in the directory snapshot only. The LRU is a
                    // fallback for cache-only listings and is populated on demand there.
                    scanMetadataByFile[file] = metadata
                    files.add(file)
                    if ((files.size and 255) == 0 &&
                        (generation != directoryLoadGeneration || Thread.currentThread().isInterrupted)) return false
                    if (!firstBatchTimingRecorded) {
                        val elapsedSinceScanStart = android.os.SystemClock.elapsedRealtime() - scanStartedAt
                        if (files.size >= 8 || elapsedSinceScanStart >= 40L) {
                            firstBatchTimingRecorded = true
                        // Record time-to-first-batch for diagnostics, but deliberately do not
                        // publish this unsorted enumeration page to RecyclerView. The user sees
                        // one stable, sorted snapshot instead of rows shifting after sort.
                        DiagnosticLog.i(
                            "FileManagerStartup",
                            "first directory batch ready path=${target.absolutePath} entries=${files.size} elapsed=${elapsedSinceScanStart}ms publication=deferred-until-sorted-snapshot"
                        )
                        }
                    }
                    if (files.size > 0 && files.size % 512 == 0) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val previousPost = lastProgressPostAt.get()
                        if (now - previousPost >= 750L && lastProgressPostAt.compareAndSet(previousPost, now)) {
                            val scanned = files.size
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && generation == directoryLoadGeneration && directoryScanInProgress) {
                                    directoryScannedCount = scanned
                                    if (summaryTextIsInitialized()) {
                                        summaryText.text = "已读取 $scanned 项 · 正在扫描目录…"
                                    }
                                    if (emptyTextIsInitialized() && shownFiles.isEmpty()) {
                                        emptyText.text = "正在扫描目录…已读取 $scanned 项"
                                    }
                                }
                            }
                        }
                    }
                    return true
                }

                fun loadViaShizuku() {
                    when (val result = com.example.videostego.storage.PrivilegedStorageBridge.listDirectory(
                        target.absolutePath,
                        true
                    )) {
                        is com.example.videostego.storage.PrivilegedStorageBridge.ListResult.Success -> {
                            recordNavigationTrace("Shizuku读取目录成功", "target=${navigationDiagnosticLabel(target)}; entries=${result.entries.size}; generation=$generation")
                            for (entry in result.entries) {
                                if (generation != directoryLoadGeneration || Thread.currentThread().isInterrupted) return
                                if (!appendEntryWithProgress(
                                    entry.file,
                                    entry.isDirectory,
                                    entry.isRegularFile,
                                    entry.size,
                                    entry.lastModifiedMs
                                )) return
                            }
                        }
                        is com.example.videostego.storage.PrivilegedStorageBridge.ListResult.Failure -> {
                            throw java.io.IOException("Shizuku 读取失败：${result.message}")
                        }
                    }
                }

                if (isRestrictedAndroidDir && com.example.videostego.storage.PrivilegedStorageBridge.isShizukuReady()) {
                    loadViaShizuku()
                } else {
                    try {
                        java.nio.file.Files.newDirectoryStream(target.toPath()).use { stream ->
                            for (entry in stream) {
                                if (generation != directoryLoadGeneration || Thread.currentThread().isInterrupted) return@thread
                                val file = entry.toFile()
                                val attrs = try {
                                    java.nio.file.Files.readAttributes(
                                        entry,
                                        java.nio.file.attribute.BasicFileAttributes::class.java,
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS
                                    )
                                } catch (_: Exception) { continue }
                                if (attrs.isDirectory || attrs.isRegularFile) {
                                    if (!appendEntryWithProgress(
                                        file,
                                        attrs.isDirectory,
                                        attrs.isRegularFile,
                                        attrs.size().coerceAtLeast(0L),
                                        attrs.lastModifiedTime().toMillis()
                                    )) return@thread
                                }
                            }
                        }
                    } catch (nioError: Exception) {
                        if (isRestrictedAndroidDir) {
                            if (com.example.videostego.storage.PrivilegedStorageBridge.isShizukuReady()) {
                                loadViaShizuku()
                            } else {
                                throw java.io.IOException("此目录受 Android 系统限制，请先在「设置 → Root 权限」中启动并授权 Shizuku", nioError)
                            }
                        } else {
                            throw nioError
                        }
                    }
                }
            } catch (interrupted: InterruptedException) {
                recordNavigationTrace("目录读取已取消", "target=${navigationDiagnosticLabel(target)}; generation=$generation; currentGeneration=$directoryLoadGeneration; reason=interrupted", "WARN")
                Thread.currentThread().interrupt()
                return@thread
            } catch (error: Exception) {
                failed = true
                accessLostDuringScan = !hasDirectStorageAccess()
                scanFailureMessage = error.javaClass.simpleName + ": " + (error.message ?: "目录读取失败")
                DiagnosticLog.e("FileManagerNavigation", "directory scan failed path=${target.absolutePath} generation=$generation accessLost=$accessLostDuringScan", error)
                recordNavigationTrace("目录读取失败", "target=${navigationDiagnosticLabel(target)}; generation=$generation; accessLost=$accessLostDuringScan", "ERROR", error)
            }
            if (generation != directoryLoadGeneration || Thread.currentThread().isInterrupted) {
                recordNavigationTrace("目录扫描结果已过期", "target=${navigationDiagnosticLabel(target)}; generation=$generation; currentGeneration=$directoryLoadGeneration; interrupted=${Thread.currentThread().isInterrupted}", "WARN")
                return@thread
            }
            // If a transient provider/filesystem error interrupts a refresh, keep the last
            // known listing for this exact path instead of replacing it with an empty page.
            // The current path is never reset to the storage home as a side effect of failure.
            val fallbackDirectorySnapshot = if (failed) {
                cachedDirectorySnapshot
                    ?: FileManagerCacheHub.getSnapshot(target.absolutePath)
            } else null
            val fallbackSnapshot = if (failed) {
                fallbackDirectorySnapshot?.files ?: previousSamePathSnapshot
            } else null
            // A partially enumerated directory is not a valid replacement snapshot.
            // Publish only the last complete same-path listing, or an empty failure state.
            // Both sources are immutable after this point: the scan worker will not append
            // to `files` again, and cached/previous snapshots are replaced rather than edited.
            // Keep the existing list reference to avoid a second O(n) copy of large folders.
            var completedFiles: List<File> = fallbackSnapshot ?: if (failed) emptyList() else files
            var completedMetadata: Map<File, FileRowMetadata> = when {
                !failed -> scanMetadataByFile
                fallbackSnapshot != null && previousSamePathMetadata != null -> previousSamePathMetadata
                fallbackSnapshot != null -> fallbackDirectorySnapshot?.metadata ?: emptyMap()
                else -> emptyMap()
            }
            // Compare potentially large snapshots before entering the navigation lock.
            // The previous implementation held directoryGenerationLock while walking the
            // entire metadata map, so a main-thread folder change could wait behind O(n)
            // equality work even though the scan itself was already complete.
            val expectedCachedSnapshot = if (!failed) {
                FileManagerCacheHub.getSnapshot(target.absolutePath)
            } else null
            val canReuseCachedSnapshot = !failed && FileManagerCacheHub.isEquivalentSnapshot(
                expectedCachedSnapshot, completedFiles, completedMetadata
            )
            // Keep only the final generation check and short cache commit in one critical
            // section. An obsolete scan cannot replace a newer directory snapshot.
            var scanCommitAccepted = true
            var committedSnapshotRevision: FileManagerCacheHub.SnapshotRevision? = null
            val generationStillCurrent = synchronized(directoryGenerationLock) {
                if (generation != directoryLoadGeneration || Thread.currentThread().isInterrupted) {
                    false
                } else {
                    if (!failed) {
                        val commit = FileManagerCacheHub.commitSnapshotIfExpected(
                            target.absolutePath,
                            expectedCachedSnapshot,
                            completedFiles,
                            completedMetadata,
                            canReuseCachedSnapshot,
                            scanSnapshotRevision
                        )
                        scanCommitAccepted = commit.accepted
                        if (commit.accepted) {
                            completedFiles = commit.snapshot.files
                            completedMetadata = commit.snapshot.metadata
                            committedSnapshotRevision = commit.revision
                        }
                    }
                    true
                }
            }
            if (!generationStillCurrent) {
                recordNavigationTrace("目录缓存发布已取消", "target=${navigationDiagnosticLabel(target)}; generation=$generation; currentGeneration=$directoryLoadGeneration", "WARN")
                return@thread
            }
            if (!failed && !scanCommitAccepted) {
                // A file mutation/invalidation or competing snapshot replacement happened
                // after enumeration began. Never publish that potentially stale scan to the
                // adapter; retry from a fresh revision, with a hard cap to avoid a mutation
                // storm creating an endless scan loop.
                val retryAllowed = directoryScanConflictRetryPath == target.absolutePath &&
                    directoryScanConflictRetryCount < 2
                if (retryAllowed) directoryScanConflictRetryCount++
                recordNavigationTrace(
                    "目录扫描检测到并发变更",
                    "target=${navigationDiagnosticLabel(target)}; generation=$generation; retry=${if (retryAllowed) directoryScanConflictRetryCount else "exhausted"}",
                    "WARN"
                )
                if (retryAllowed) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == directoryLoadGeneration &&
                            current.absolutePath == target.absolutePath) {
                            automaticDirectoryScanRetry = true
                            loadDirectory()
                        }
                    }
                } else {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && generation == directoryLoadGeneration &&
                            current.absolutePath == target.absolutePath) {
                            directoryScanInProgress = false
                            directoryScanFailed = true
                            directoryScanFailureMessage = "directory changed repeatedly during scan"
                            sectionText.text = "目录正在变化，已暂停自动刷新"
                            if (shownFiles.isEmpty()) {
                                emptyText.text = "目录内容正在变化，请稍后手动刷新"
                                emptyText.visibility = View.VISIBLE
                            }
                        }
                    }
                }
                return@thread
            }
            DiagnosticLog.i(
                "FileManagerStartup",
                "directory scan finished path=${target.absolutePath} entries=${completedFiles.size} elapsed=${android.os.SystemClock.elapsedRealtime() - scanStartedAt}ms failed=$failed snapshotReused=${!failed && completedFiles !== files}"
            )
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != directoryLoadGeneration || current.absolutePath != target.absolutePath) {
                    recordNavigationTrace("目录结果未发布", "target=${navigationDiagnosticLabel(target)}; generation=$generation; currentGeneration=$directoryLoadGeneration; currentPath=${navigationDiagnosticLabel(current)}; finishing=$isFinishing; destroyed=$isDestroyed", "WARN")
                    return@runOnUiThread
                }
                if (!failed && committedSnapshotRevision != null &&
                    FileManagerCacheHub.getSnapshotRevision(target.absolutePath) != committedSnapshotRevision) {
                    // A mutation can land after the worker's cache commit but before this UI
                    // callback. Recheck the revision here so the just-invalidated snapshot is
                    // not briefly rendered as current. The retry budget is reset only after
                    // this final publication gate succeeds.
                    val retryAllowed = directoryScanConflictRetryPath == target.absolutePath &&
                        directoryScanConflictRetryCount < 2
                    if (retryAllowed) directoryScanConflictRetryCount++
                    recordNavigationTrace(
                        "目录发布前检测到文件变更",
                        "target=${navigationDiagnosticLabel(target)}; generation=$generation; retry=${if (retryAllowed) directoryScanConflictRetryCount else "exhausted"}",
                        "WARN"
                    )
                    if (retryAllowed) {
                        automaticDirectoryScanRetry = true
                        loadDirectory()
                    } else {
                        directoryScanInProgress = false
                        directoryScanFailed = true
                        directoryScanFailureMessage = "directory changed repeatedly before publication"
                        sectionText.text = "目录正在变化，已暂停自动刷新"
                        if (shownFiles.isEmpty()) {
                            emptyText.text = "目录内容正在变化，请稍后手动刷新"
                            emptyText.visibility = View.VISIBLE
                        }
                    }
                    return@runOnUiThread
                }
                if (!failed) {
                    directoryScanConflictRetryPath = target.absolutePath
                    directoryScanConflictRetryCount = 0
                }
                // A permission revocation is not evidence that the saved directory is
                // invalid. Keep the user's navigation path and show the permission state;
                // never silently reset to storage root for an access-control failure.
                if (accessLostDuringScan) {
                    restoringSavedDirectory = false
                    storageAccessGrantedOnLastResume = false
                    storagePermissionPromptShown = true
                    directoryScanInProgress = false
                    directoryScanFailed = true
                    showStoragePermissionRequired()
                    DiagnosticLog.w("FileManagerNavigation", "scan interrupted by permission loss; retained path=${target.absolutePath}")
                    recordNavigationTrace("目录扫描期间权限丢失", "target=${navigationDiagnosticLabel(target)}; pathRetained=true", "ERROR")
                    return@runOnUiThread
                }
                if (failed && restoringSavedDirectory) {
                    // A failed read does not prove that the saved path is invalid. Retain it
                    // and its same-path cached snapshot; never silently redirect to storage home.
                    restoringSavedDirectory = false
                    DiagnosticLog.w(
                        "FileManagerNavigation",
                        "saved directory could not be read; retained path=${target.absolutePath}; cachedFallback=${fallbackSnapshot != null}"
                    )
                } else if (!failed) {
                    restoringSavedDirectory = false
                }
                directoryScanInProgress = false
                directoryScannedCount = completedFiles.size
                directoryScanFailed = failed
                directoryScanFailureMessage = scanFailureMessage
                directoryMetadataSnapshot = completedMetadata
                allFiles = completedFiles
                recordNavigationTrace(if (failed) "目录读取完成但失败" else "目录读取成功", "target=${navigationDiagnosticLabel(target)}; entries=${completedFiles.size}; generation=$generation; elapsedMs=${android.os.SystemClock.elapsedRealtime() - scanStartedAt}; cachedFallback=${fallbackSnapshot != null}", if (failed) "WARN" else "INFO")
                if (failed) {
                    val detail = scanFailureMessage.orEmpty()
                    DiagnosticLog.w("FileManagerNavigation", "keep path=${target.absolutePath}; cachedFallback=${fallbackSnapshot != null}; reason=$detail")
                    if (completedFiles.isEmpty()) {
                        val message = if (detail.contains("Shizuku") || detail.contains("系统限制")) {
                            detail.substringAfter("IOException: ", detail)
                        } else {
                            "无法读取此目录，当前路径未改变；请检查权限或目录状态"
                        }
                        toast(message)
                    }
                    else toast("目录刷新失败，已保留上次读取的内容")
                } else {
                    DiagnosticLog.d("FileManagerNavigation", "loaded path=${target.absolutePath} entries=${completedFiles.size}")
                }
                filter(search.text?.toString().orEmpty())
            }
        }
    }

internal fun FileManagerActivity.showFilteredContent(matching: List<File>, query: String = "") {
        val generation = ++searchGeneration
        // Drop queued sorts from superseded queries immediately. A running sort checks
        // this generation inside its comparator and DiffUtil callbacks.
        sortExecutor.queue.clear()
        val sourceDirectoryPath = current.absolutePath
        val sourceDirectoryLoadGeneration = directoryLoadGeneration
        // Capture the lightweight list reference and do name/type filtering off the UI thread.
        val activeType = typeFilter
        val mode = sortMode
        val reverse = descending
        val previousSnapshot = adapter.snapshot()
        val previousSnapshotDirectoryPath = adapter.snapshotDirectoryPath()
        // Capture the exact metadata snapshot paired with `matching` before dispatch.
        // Reading the volatile Activity field after the worker starts can pair an old list
        // with a newer directory's metadata when navigation races the executor queue.
        val sourceMetadataSnapshot = directoryMetadataSnapshot
        val previousMetadataSnapshot = sourceMetadataSnapshot
        // A completed, unchanged directory snapshot can reuse its previously sorted
        // presentation. The cache is keyed by path + sort mode + direction and guarded
        // by source-list identity, so a refresh or mutation cannot reuse stale ordering.
        val canReuseSortedPresentation = query.isBlank() && activeType == FileTypeFilter.ALL && matching === allFiles
        val cachedPresentation = if (canReuseSortedPresentation) {
            FileManagerCacheHub.getSortedSnapshot(sourceDirectoryPath, matching, mode, reverse)
        } else null
        try {
            sortExecutor.execute {
            val sortStartedAt = android.os.SystemClock.elapsedRealtime()
            // Read each entry's attributes once on this worker and pass the known directory
            // flag into FileTypeFilter. Its default argument calls File.isDirectory(), which
            // otherwise performs a second filesystem stat for every item even though the
            // directory scan has already cached BasicFileAttributes.
            // A sorted-presentation cache hit bypasses filtering and sorting entirely.
            // Do not reserve an O(n) backing array for a source list that will never be
            // populated; large cached directories otherwise pay a full-size allocation
            // despite reusing the already-sorted immutable list.
            val source = ArrayList<File>(if (cachedPresentation == null) matching.size else 0)
            // A fresh directory scan already produced a complete immutable metadata snapshot.
            // Reuse it directly instead of allocating and filling a second O(n) HashMap for
            // every filter/sort pass. Only cache-hit listings without a metadata snapshot need
            // a temporary map, populated once per file on this worker.
            val scanMetadataSnapshot = sourceMetadataSnapshot
            // Allocate fallback storage only if this result contains entries outside the
            // active-directory snapshot (notably recursive-search matches). A non-empty
            // root snapshot does not imply it covers descendants. Memoizing misses here
            // prevents repeated stat() calls from the comparator and summary pass.
            var fallbackMetadataByFile: HashMap<File, FileRowMetadata>? = null
            fun metadataForSort(file: File): FileRowMetadata {
                scanMetadataSnapshot[file]?.let { return it }
                fallbackMetadataByFile?.get(file)?.let { return it }
                val metadata = metadataFor(file, scanMetadataSnapshot)
                val fallback = fallbackMetadataByFile
                    ?: HashMap<File, FileRowMetadata>(minOf(matching.size, 2_048)).also {
                        fallbackMetadataByFile = it
                    }
                fallback[file] = metadata
                return metadata
            }
            // Extension sorting used to lowercase both extensions inside every comparator
            // invocation (O(n log n) temporary strings). Cache only for that sort mode.
            // Cache basename strings only for smaller folders. On very large directories,
            // sorting directly from File.path avoids retaining a second O(n) HashMap.
            val nameByFile = if (cachedPresentation == null &&
                FileManagerStableSort.shouldCacheSortNames(matching.size)) HashMap<File, String>(matching.size) else null
            if (cachedPresentation == null) {
                for ((index, file) in matching.withIndex()) {
                    if ((index and 0x7F) == 0 &&
                        (generation != searchGeneration || Thread.currentThread().isInterrupted)) return@execute
                    val fileName = file.name
                    if (query.isNotBlank() && !fileName.contains(query, true)) continue
                    val metadata = metadataForSort(file)
                    if (!FileTypeFilter.matches(file, activeType, metadata.isDirectory)) continue
                    source.add(file)
                    nameByFile?.put(file, fileName)
                }
                if (generation != searchGeneration || Thread.currentThread().isInterrupted) return@execute
            }
            // Sort the File list in place instead of allocating a Triple for every entry plus
            // a second mapped list. Metadata is already captured in metadataByFile.
            var comparatorComparisons = 0
            val comparator = Comparator<File> { a, b ->
                comparatorComparisons++
                if ((comparatorComparisons and 0xFF) == 0 &&
                    (generation != searchGeneration || Thread.currentThread().isInterrupted)) {
                    throw java.util.concurrent.CancellationException("stale file-manager sort")
                }
                val aMeta = metadataForSort(a)
                val bMeta = metadataForSort(b)
                // Directories stay grouped first in both sort directions, matching common
                // file-manager behavior. Only the selected key/name order is reversed.
                val dirCompare = (if (aMeta.isDirectory) 0 else 1).compareTo(if (bMeta.isDirectory) 0 else 1)
                if (dirCompare != 0) return@Comparator dirCompare
                val primary = when (mode) {
                    1 -> aMeta.modified.compareTo(bMeta.modified)
                    2 -> aMeta.length.compareTo(bMeta.length)
                    3 -> FileManagerStableSort.comparePathExtensions(a.path, b.path)
                    else -> 0
                }
                val orderedPrimary = if (reverse) -primary.compareTo(0) else primary.compareTo(0)
                if (orderedPrimary != 0) orderedPrimary
                else {
                    if (nameByFile != null) {
                        FileManagerStableSort.compareNames(
                            nameByFile[a] ?: a.name, a.path,
                            nameByFile[b] ?: b.name, b.path,
                            reverse
                        )
                    } else {
                        FileManagerStableSort.comparePaths(a.path, b.path, reverse)
                    }
                }
            }
            if (cachedPresentation == null) {
                try {
                    source.sortWith(comparator)
                } catch (_: java.util.concurrent.CancellationException) {
                    return@execute
                }
            }
            if (generation != searchGeneration || Thread.currentThread().isInterrupted) return@execute
            val sorted: List<File> = cachedPresentation?.files ?: source
            // Keep O(n) summary aggregation off the main thread. On very large directories,
            // counting folders in the UI commit callback caused a second visible pause after
            // sorting had already completed.
            var folderCount = cachedPresentation?.folderCount ?: 0
            if (cachedPresentation == null) {
                for ((index, file) in sorted.withIndex()) {
                    if ((index and 0x1FF) == 0 &&
                        (generation != searchGeneration || Thread.currentThread().isInterrupted)) return@execute
                    if (metadataForSort(file).isDirectory) folderCount++
                }
                if (canReuseSortedPresentation && generation == searchGeneration &&
                    sourceDirectoryLoadGeneration == directoryLoadGeneration) {
                    FileManagerCacheHub.putSortedSnapshot(
                        sourceDirectoryPath, matching, sorted, folderCount, mode, reverse
                    )
                }
            }
            val fileCount = sorted.size - folderCount
            // A sort may finish after the user has already typed another character or
            // opened another folder. Drop it before the comparatively expensive diff.
            if (generation != searchGeneration) return@execute
            // DiffUtil is useful for ordinary folders, but its edit-script calculation can
            // allocate substantial temporary memory for very large directories. For those
            // snapshots, publish one full refresh instead of risking a UI-memory spike.
            // Never diff unrelated directories. Comparing two different folder snapshots
            // makes RecyclerView process a large remove/insert script while the user is
            // navigating, which can look like the whole list briefly shifts or flashes.
            // DiffUtil is reserved for refresh/search updates within the same directory.
            val canDiffWithinCurrentDirectory = previousSnapshotDirectoryPath == sourceDirectoryPath
            // When the adapter already owns this exact immutable list instance, there is
            // nothing to diff. Skipping DiffUtil here avoids an O(n) callback walk on every
            // unchanged directory revisit after the sorted-snapshot cache has hit.
            val diff = if (previousSnapshot === sorted) null else if (canDiffWithinCurrentDirectory &&
                previousSnapshot.size + sorted.size <= 8_000 &&
                maxOf(previousSnapshot.size, sorted.size) <= 5_000) {
                try {
                    DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    private var diffComparisons = 0
                    private fun ensureDiffIsCurrent() {
                        diffComparisons++
                        if ((diffComparisons and 0xFF) == 0 &&
                            (generation != searchGeneration || Thread.currentThread().isInterrupted)) {
                            throw java.util.concurrent.CancellationException("stale file-manager diff")
                        }
                    }
                    override fun getOldListSize(): Int = previousSnapshot.size
                    override fun getNewListSize(): Int = sorted.size
                    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                        ensureDiffIsCurrent()
                        return previousSnapshot[oldItemPosition].absolutePath == sorted[newItemPosition].absolutePath
                    }
                    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                        ensureDiffIsCurrent()
                        val oldFile = previousSnapshot[oldItemPosition]
                        val newFile = sorted[newItemPosition]
                        val oldMeta = previousMetadataSnapshot[oldFile] ?: metadataFor(oldFile, previousMetadataSnapshot)
                        val newMeta = metadataForSort(newFile)
                        return oldMeta.isDirectory == newMeta.isDirectory &&
                            oldMeta.modified == newMeta.modified &&
                            oldMeta.length == newMeta.length && oldFile.name == newFile.name
                    }
                    }, true)
                } catch (_: java.util.concurrent.CancellationException) {
                    return@execute
                }
            } else null
            if (generation != searchGeneration || Thread.currentThread().isInterrupted) return@execute
            if (matching.size >= 8 || directoryScanInProgress) {
                DiagnosticLog.d(
                    "FileManagerStartup",
                    "directory list prepared entries=${sorted.size} elapsed=${android.os.SystemClock.elapsedRealtime() - sortStartedAt}ms scanInProgress=$directoryScanInProgress"
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != searchGeneration ||
                    sourceDirectoryLoadGeneration != directoryLoadGeneration ||
                    sourceDirectoryPath != current.absolutePath) {
                    recordNavigationTrace("列表排序结果已过期", "source=${navigationDiagnosticLabel(File(sourceDirectoryPath))}; current=${navigationDiagnosticLabel(current)}; searchGeneration=$generation; currentSearchGeneration=$searchGeneration; loadGeneration=$sourceDirectoryLoadGeneration; currentLoadGeneration=$directoryLoadGeneration", "WARN")
                    return@runOnUiThread
                }
                shownFiles = sorted
                adapter.replaceSnapshot(sorted, diff, sourceDirectoryPath, generation, sourceDirectoryLoadGeneration)
                // A fresh scan has already populated the full active-directory snapshot.
                // On an L1 list-cache hit without a metadata snapshot, retain the filtered
                // metadata so visible rows still bind without main-thread filesystem calls.
                if (directoryMetadataSnapshot.isEmpty() && !fallbackMetadataByFile.isNullOrEmpty()) {
                    directoryMetadataSnapshot = fallbackMetadataByFile ?: emptyMap()
                }
                displayedListDirectoryPath = sourceDirectoryPath
                displayedListSearchGeneration = generation
                shownFolderCount = folderCount
                shownRegularFileCount = fileCount
                if (sectionTextIsInitialized()) {
                    sectionText.text = if (directoryScanInProgress) "文件与文件夹" else if (directoryScanFailed) "文件与文件夹 · 部分不可访问" else "文件与文件夹"
                }
                if (summaryTextIsInitialized()) {
                    val selectionSummary = if (selected.isNotEmpty()) " · 已选 ${selected.size} 项" else ""
                    summaryText.text = "${sorted.size} 项  ·  文件 $fileCount  ·  文件夹 $folderCount$selectionSummary" +
                        if (directoryScanInProgress) "  ·  扫描中（已读取 ${directoryScannedCount}）" else ""
                }
                val centerPath = pendingCenterFolderPath
                if (centerPath != null && !directoryScanInProgress && search.text.isNullOrBlank()) {
                    pendingCenterFolderPath = null
                    pendingScrollRestorePath = null
                    val centerPosition = sorted.indexOfFirst { it.absolutePath == centerPath }
                    if (centerPosition >= 0) {
                        list.post {
                            if (isFinishing || isDestroyed) return@post
                            val manager = list.layoutManager
                            if (manager is LinearLayoutManager) {
                                val offset = (list.height / 2 - dp(41)).coerceAtLeast(0)
                                manager.scrollToPositionWithOffset(centerPosition, offset)
                            } else {
                                manager?.scrollToPosition(centerPosition)
                            }
                        }
                    }
                } else {
                    val restorePath = pendingScrollRestorePath
                    // A cached snapshot is already a complete displayable list. Restore its
                    // saved viewport immediately instead of waiting for the background refresh;
                    // otherwise users see the cached list at the previous folder's offset and
                    // then experience a second visible jump when scanning finishes.
                    if (restorePath != null && search.text.isNullOrBlank()) {
                        pendingScrollRestorePath = null
                        restoreCurrentDirectoryScroll(restorePath)
                    }
                }
                emptyText.text = when {
                    directoryScanInProgress && search.text.isNullOrBlank() -> "正在扫描目录…已读取 ${directoryScannedCount} 项"
                    directoryScanInProgress -> "正在扫描目录…暂未找到匹配项"
                    directoryScanFailed && shownFiles.isEmpty() -> {
                        val msg = directoryScanFailureMessage.orEmpty()
                        if (msg.isNotBlank()) {
                            if (msg.contains("Shizuku") || msg.contains("系统限制")) {
                                msg.substringAfter("IOException: ", msg)
                            } else {
                                msg
                            }
                        } else {
                            "无法读取此文件夹，请检查存储权限"
                        }
                    }
                    directoryScanFailed -> "目录部分内容无法访问；没有找到匹配项"
                    search.text.isNullOrBlank() -> "此文件夹为空"
                    else -> "没有找到匹配的文件"
                }
                emptyText.visibility = if (shownFiles.isEmpty()) View.VISIBLE else View.GONE
            }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Activity 正在退出时忽略新的排序请求。
        }
    }
