package com.example.videostego

import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import android.app.AlertDialog
import android.app.ProgressDialog
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import com.example.videostego.archive.ZipSelectionPolicy
import com.example.videostego.archive.ZipArchiveEditor
import com.example.videostego.archive.Zip4jArchiveEditor
import com.example.videostego.archive.SevenZipArchiveEditor
import com.example.videostego.security.AppLockManager
import com.example.videostego.security.AppSecurityExtras
import com.example.videostego.security.PrivacyVaultHelper
import com.example.videostego.tools.StorageAnalyzerTools
import com.example.videostego.ui.fm.ArchiveProDialog
import com.example.videostego.ui.fm.BreadcrumbBarController
import com.example.videostego.ui.fm.FileTabsController
import com.example.videostego.ui.fm.ZArchiverPalette
import com.example.videostego.ui.fm.ZArchiverSettingsDialog
import com.example.videostego.ui.fm.ZArchiverTheme
import com.example.videostego.ui.fm.FileManagerCacheHub
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/** Full-featured shared-storage file manager. The original stego MainActivity remains untouched. */
class FileManagerActivity : AppCompatActivity() {
    internal lateinit var root: LinearLayout
    @Volatile internal var uiBuilt = false
    internal lateinit var pathText: TextView
    internal lateinit var pathTitleText: TextView
    internal var mainMenuAnchor: View? = null
    internal var searchExpanded = false
    internal lateinit var storageText: TextView
    internal var storageCardView: LinearLayout? = null
    internal var storagePanelExpanded = false
    // SAF providers may block for a long time. Keep one bounded query worker and explicitly
    // cancel superseded requests; generation checks prevent a late provider result replacing
    // the directory the user is currently browsing.
    internal val safBrowseExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "fm-saf-browser").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    @Volatile internal var safBrowseGeneration = 0
    @Volatile internal var activeSafBrowseTask: java.util.concurrent.FutureTask<Unit>? = null
    @Volatile internal var activeSafBrowseSignal: android.os.CancellationSignal? = null
    // One parse result supplies both the real APK icon and list metadata. This prevents the
    // icon and app-label paths from independently parsing the same package archive.
    private val apkParsedCacheLock = Any()
    // APK icon bitmaps are also referenced by thumbCache. A count-only limit allowed this
    // secondary cache to keep large bitmaps alive after the byte-sized thumbnail LRU evicted
    // them, so bound the additional retained bitmap memory independently.
    private val apkParsedCacheMaxBytes = 8L * 1024L * 1024L
    private val apkParsedCache = object : LinkedHashMap<String, ApkParsedInfo>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ApkParsedInfo>?): Boolean = size > 128
    }

    /** Must be called with apkParsedCacheLock held. */
    private fun trimApkParsedCacheLocked() {
        var retainedBytes = 0L
        apkParsedCache.values.forEach { parsed ->
            val bitmap = parsed.icon
            if (!bitmap.isRecycled) {
                retainedBytes += bitmap.allocationByteCount.toLong()
            }
        }
        val iterator = apkParsedCache.entries.iterator()
        while (retainedBytes > apkParsedCacheMaxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            val bitmap = eldest.value.icon
            if (!bitmap.isRecycled) retainedBytes = (retainedBytes - bitmap.allocationByteCount.toLong()).coerceAtLeast(0L)
            iterator.remove()
        }
    }
    private val apkParsedInFlight = ConcurrentHashMap<String, java.util.concurrent.FutureTask<ApkParsedInfo?>>()
    private val apkMetadataJobs = ConcurrentHashMap.newKeySet<String>()
// 跟踪当前可见行的 APK 元数据任务 key，用于优先处理与取消离屏任务
internal val visibleApkMetadataTasks = ConcurrentHashMap.newKeySet<String>()
    private val apkMetadataTasks = ConcurrentHashMap<String, java.util.concurrent.FutureTask<Unit>>()
    private val apkMetadataExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 3, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(64),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "fm-apk-metadata-$runnable").apply { isDaemon = true }
        },
        java.util.concurrent.RejectedExecutionHandler { command, executor ->
            if (executor.isShutdown) {
                (command as? java.util.concurrent.Future<*>)?.cancel(false)
                return@RejectedExecutionHandler
            }
            (executor.queue.poll() as? java.util.concurrent.Future<*>)?.cancel(false)
            try { executor.execute(command) }
            catch (_: java.util.concurrent.RejectedExecutionException) {
                (command as? java.util.concurrent.Future<*>)?.cancel(false)
            }
        }
    )
    // Duration keys include path + mtime + size. Keep the cache bounded so browsing
    // many unrelated video folders cannot retain an unbounded number of old versions.
    internal val videoDurationCache = LruCache<String, String>(512)
    internal val videoDurationJobs = ConcurrentHashMap.newKeySet<String>()
    internal val videoDurationTasks = ConcurrentHashMap<String, java.util.concurrent.FutureTask<Unit>>()
    // Keep the metadata queue bounded, but explicitly cancel an evicted FutureTask.
    // FutureTask.done() then clears its in-flight key so a later bind can retry the read.
    internal val videoInfoExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 3, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(32),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread({
                // Duration labels are secondary metadata. Keep MediaMetadataRetriever I/O
                // below directory navigation and visible thumbnail work.
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "fm-video-duration-$runnable").apply { isDaemon = true }
        },
        java.util.concurrent.RejectedExecutionHandler { command, executor ->
            if (executor.isShutdown) {
                (command as? java.util.concurrent.Future<*>)?.cancel(false)
                return@RejectedExecutionHandler
            }
            val evicted = executor.queue.poll()
            (evicted as? java.util.concurrent.Future<*>)?.cancel(false)
            if (executor.isShutdown) {
                (command as? java.util.concurrent.Future<*>)?.cancel(false)
            } else {
                try {
                    executor.execute(command)
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    (command as? java.util.concurrent.Future<*>)?.cancel(false)
                }
            }
        }
    )
    internal lateinit var search: EditText
    internal var searchClearButton: TextView? = null
    internal lateinit var fmPalette: ZArchiverPalette
    internal var fmTabs: FileTabsController? = null
    internal var fmBreadcrumb: BreadcrumbBarController? = null
    internal var fabButton: TextView? = null
    internal var multiSelectButton: TextView? = null
    internal var selectionQuickButton: TextView? = null
    private var appLockDialogShowing = false
    internal lateinit var list: RecyclerView
    internal lateinit var adapter: FilesAdapter
    internal var fastScrollOverlay: FileManagerFastScrollOverlay? = null
    internal lateinit var selectionBar: LinearLayout
    internal lateinit var selectionSummaryView: TextView
    internal lateinit var clipboardBar: LinearLayout
    internal lateinit var clipboardInfo: TextView
    internal lateinit var emptyText: TextView
    internal lateinit var sectionText: TextView
    internal lateinit var summaryText: TextView
    internal var shownFolderCount = 0
internal var shownRegularFileCount = 0

// Cross-file extension functions cannot read a lateinit property's backing field;
// expose member-level probes so split UI modules can safely check initialization.
internal fun adapterIsInitialized() = ::adapter.isInitialized
internal fun fmPaletteIsInitialized() = ::fmPalette.isInitialized
internal fun listIsInitialized() = ::list.isInitialized
internal fun selectionBarIsInitialized() = ::selectionBar.isInitialized
internal fun selectionSummaryViewIsInitialized() = ::selectionSummaryView.isInitialized
internal fun clipboardBarIsInitialized() = ::clipboardBar.isInitialized
internal fun clipboardInfoIsInitialized() = ::clipboardInfo.isInitialized
internal fun emptyTextIsInitialized() = ::emptyText.isInitialized
internal fun sectionTextIsInitialized() = ::sectionText.isInitialized
internal fun summaryTextIsInitialized() = ::summaryText.isInitialized

// Single source of truth: every legacy path assignment is routed through this engine.
    internal val navigationEngine = com.example.videostego.ui.fm.FileManagerNavigationEngine(
        Environment.getExternalStorageDirectory()
    )
    internal var current: File
        get() = navigationEngine.currentDirectory
        set(value) {
            val previous = navigationEngine.currentDirectory
            // Property assignment is used by ordinary folder entry, parent navigation,
            // and refresh restoration. It must not create a shortcut-return checkpoint.
            // Explicit shortcut/favorite/recent actions call navigationEngine.jumpTo().
            if (!navigationEngine.navigateTo(value)) {
                DiagnosticLog.w("FileManagerNavigation", "rejected out-of-root target=${value.absolutePath}")
                recordNavigationTrace("路径变更被拒绝", "from=${navigationDiagnosticLabel(previous)}; target=${navigationDiagnosticLabel(value)}; reason=outside-storage-root", "WARN")
            } else if (previous.absolutePath != navigationEngine.currentPath) {
                recordNavigationTrace("统一导航路径变更", "from=${navigationDiagnosticLabel(previous)}; to=${navigationDiagnosticLabel(value)}; historyDepth=${navigationEngine.historySnapshot().size}; mode=${if (pickerMode) "picker" else "browse"}")
            }
        }
    internal var allFiles = emptyList<File>()
    internal var shownFiles = emptyList<File>()
    // Directory identity of the list currently committed to RecyclerView. This is deliberately
    // separate from navigationEngine.currentPath: the two can diverge during rapid navigation.
    @Volatile internal var displayedListDirectoryPath: String? = null
    @Volatile internal var displayedListSearchGeneration: Int = 0
    internal val selected = linkedSetOf<File>()
    internal var clipboard = emptyList<File>()
    internal var cutMode = false
    internal val taskHistory by lazy { FileTaskHistory(this) }
    internal val unifiedStorage by lazy { UnifiedStorage(applicationContext) }
    private var activeProgressDialog: ProgressDialog? = null
    private var activeArchiveRuntimeDialog: AlertDialog? = null
    private var archiveRuntimeSubscription: AutoCloseable? = null
    private var archiveRuntimeKeepScreenOn = false
    private var activeBatchProgressDialog: AlertDialog? = null
    private var persistentReconnectObserver: androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>? = null
    private var persistentReconnectLiveData: androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>>? = null
    private val transientLookupDialogs = ConcurrentHashMap.newKeySet<ProgressDialog>()
    internal var grid = false
    internal var compactView = false
    internal var multiSelectMode = false
    internal var pickerMode = false
    internal var pickerAllowMultiple = true
    @Volatile internal var storagePermissionPromptShown = false
    // 权限弹窗防抖：记录上次弹窗时间，避免短时间内重复弹出相同对话框（冷却 30 秒）。
    @Volatile private var lastStoragePromptAtMs = 0L
    // 用户主动点击"稍后再说"后记录，本次会话内不再弹出相同权限对话框。
    @Volatile private var storagePermissionUserDeclined = false
    @Volatile private var storageSettingsLaunchPending = false
    // In-memory selection effects are only a UI aid; durable task outcomes remain in WorkManager.
    private val pendingSelectionMutations = ConcurrentHashMap<String, List<FileManagerSelectionMutation>>()
    internal var restoringSavedDirectory = false
    // Non-picker file-manager entry can optionally return explicitly selected paths.
    internal var returnSelectionTarget = 0
    internal var pickerConfirmButton: TextView? = null
    internal var sortMode = 0 // name, modified, size, type
    internal var descending = false
    internal var storageAccessGrantedOnLastResume = false
    // A severe memory trim may release the active directory metadata map. Rebuild it on
    // the next foreground resume before rows are expected to show accurate size/date data.
    @Volatile private var directoryMetadataNeedsReload = false
    @Volatile private var storageInfoGeneration = 0
    internal var typeFilter = FileTypeFilter.ALL
    internal var showHidden = false
    internal var showExtensions = true
    private var showThumbnails = true
    internal var recursiveSearch = false
    @Volatile internal var searchGeneration = 0
    // Debounce rapid keystrokes so large recursive searches do not queue obsolete work.
    internal val searchDebounceHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal var pendingSearchRunnable: Runnable? = null
    @Volatile internal var directoryLoadGeneration = 0
    // Serialize generation changes with publication into the shared directory-list cache.
    // A worker must not pass its generation check, lose a race to a new navigation, and then
    // overwrite the newer path's cache snapshot.
    internal val directoryGenerationLock = Any()
    internal fun advanceDirectoryLoadGeneration(): Int = synchronized(directoryGenerationLock) {
        ++directoryLoadGeneration
    }
    @Volatile internal var directoryScanInProgress = false
    @Volatile internal var directoryScannedCount = 0
    @Volatile internal var directoryScanFailed = false
    @Volatile internal var directoryScanFailureMessage: String? = null
    @Volatile internal var directoryScanThread: Thread? = null
    @Volatile internal var directoryScanConflictRetryPath: String? = null
    @Volatile internal var directoryScanConflictRetryCount = 0
    internal var automaticDirectoryScanRetry = false
// 扫描完成但 RecyclerView 尚未就绪时，缓存扫描结果；buildUi() 完成后在 commitPendingScan() 中提交。
internal var directoryScanPendingSnapshot: Pair<List<File>, Map<File, FileRowMetadata>>? = null
    internal val thumbnailJobs = ConcurrentHashMap.newKeySet<String>()
    // Keep the actual queued decode task so RecyclerView can discard work for rows
    // that have scrolled off-screen instead of letting stale thumbnails occupy the queue.
    internal val thumbnailTasks = ConcurrentHashMap<String, java.util.concurrent.FutureTask<Unit>>()
    // Keep the original path separately; parsing it back out of a cache key is unsafe because
    // valid filesystem names may themselves contain the key delimiter character.
    internal val thumbnailTaskPaths = ConcurrentHashMap<String, String>()
    internal val thumbnailTaskGenerations = ConcurrentHashMap<String, Int>()
    // Remember the directory generation as well as the path: an evicted row from an old
    // directory must never be retried against a newer adapter snapshot.
    private val thumbnailQueueEvictedPaths = ConcurrentHashMap<String, Int>()
    // A holder can be recycled and rebound to the same file while its decode is already
    // running. The new holder must be rebound after that shared decode populates thumbCache.
    private val thumbnailAwaitingCompletionPaths = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var thumbnailTasksTrimmedForBackground = false
    // Separate from directoryLoadGeneration: memory trimming must invalidate background
    // prefetch without invalidating the currently displayed directory snapshot.
    @Volatile private var thumbnailPrefetchGeneration = 0
    internal val prefs by lazy { getSharedPreferences("professional_file_manager", MODE_PRIVATE) }
    internal val pendingPasteBatchPreferenceKey = "pending_paste_batch_v1"
    private var pendingPasteObserverAttached = false

    /**
     * Cancel thumbnail work that no longer belongs to the visible directory/view.
     * FutureTask.cancel() does not run its callable's finally block when a queued task
     * never starts, so remove both bookkeeping entries explicitly here.
     */
    internal fun cancelThumbnailTask(key: String) {
        val task = thumbnailTasks.remove(key)
        if (task != null) {
            task.cancel(true)
            thumbExecutor.remove(task)
        }
        thumbnailTaskPaths.remove(key)
        thumbnailTaskGenerations.remove(key)
        thumbnailJobs.remove(key)
    }

    internal fun cancelAllPendingThumbnailTasks() {
        thumbnailQueueEvictedPaths.clear()
        thumbnailAwaitingCompletionPaths.clear()
        thumbnailTasks.entries.toList().forEach { (key, task) ->
            if (thumbnailTasks.remove(key, task)) {
                task.cancel(true)
                thumbExecutor.remove(task)
                thumbnailTaskPaths.remove(key)
                thumbnailTaskGenerations.remove(key)
                thumbnailJobs.remove(key)
            }
        }
        // The task map is authoritative for queued/running work. Clear any orphaned
        // in-flight keys left by a rejection/cancellation race so a later bind in this
        // directory can never mistake a task that no longer exists for active work.
        thumbnailJobs.clear()
        thumbnailTaskPaths.clear()
        thumbnailTaskGenerations.clear()
        thumbnailPrefetchGeneration++
        thumbnailPrefetcher.cancelAll()
    }

    /**
     * Drop only a thumbnail task that is still waiting in the queue when its row is recycled.
     * Running decodes are deliberately allowed to finish and warm the memory/disk cache. This
     * keeps off-screen work from occupying the bounded queue without causing cancel/re-enqueue
     * churn for a decode that has already started.
     */
    private fun cancelQueuedThumbnailTask(key: String) {
        val task = thumbnailTasks[key] ?: return
        if (thumbExecutor.remove(task)) {
            if (thumbnailTasks.remove(key, task)) {
                val path = thumbnailTaskPaths.remove(key).orEmpty()
                val generation = thumbnailTaskGenerations.remove(key)
                task.cancel(false)
                thumbnailJobs.remove(key)
                // A second holder may have registered while this queued task was being
                // shared. Once the queued owner is removed, wake that waiter so it can
                // acquire a fresh task instead of waiting for a finally block that will
                // never run for a FutureTask removed before execution.
                if (path.isNotBlank() && generation != null) {
                    rebindThumbnailPathIfWaiting(path, generation)
                }
            }
        }
    }

    /**
     * Rebind only a row that arrived while another holder already owned this thumbnail job.
     * The retry happens after a successful cache publication, so failed decodes cannot create
     * an endless notify/retry loop. The generation check prevents old-directory waiters leaking.
     */
    internal fun deferThumbnailRowUntilDecodeCompletes(key: String, path: String, generation: Int) {
        val waiterId = "$generation|$path"
        thumbnailAwaitingCompletionPaths.add(waiterId)
        // Close the race where the worker completed between add(key) returning false and
        // recording this waiter. Its finally block may already have drained the waiter set.
        if (!thumbnailJobs.contains(key)) {
            rebindThumbnailPathIfWaiting(path, generation)
        }
    }

    internal fun rebindThumbnailPathIfWaiting(path: String, generation: Int) {
        val waiterId = "$generation|$path"
        if (generation != directoryLoadGeneration) {
            thumbnailAwaitingCompletionPaths.remove(waiterId)
            return
        }
        if (!thumbnailAwaitingCompletionPaths.remove(waiterId)) return
        postAdapterUpdate {
            if (generation != directoryLoadGeneration) return@postAdapterUpdate
            val currentAdapter = list.adapter as? FilesAdapter ?: return@postAdapterUpdate
            val retryPosition = currentAdapter.snapshot().indexOfFirst { it.absolutePath == path }
            if (retryPosition >= 0) currentAdapter.notifyItemChanged(retryPosition)
        }
    }

    /** Retry only rows evicted from this exact directory generation. Both SDK and Glide
     * fallback workers call this on completion, so an evicted row cannot remain stranded
     * merely because the last active worker happened to be a fallback task. */
    private fun rememberEvictedThumbnailPath(path: String, generation: Int) {
        if (path.isBlank()) return
        synchronized(thumbnailQueueEvictedPaths) {
            thumbnailQueueEvictedPaths[path] = generation
            // A stalled decoder must not let rapid scrolling accumulate one retry record
            // for every file in a huge folder. Rows dropped from this small retry window
            // will be scheduled again naturally when they are rebound while visible.
            while (thumbnailQueueEvictedPaths.size > MAX_EVICTED_THUMBNAIL_RETRY_PATHS) {
                val discard = thumbnailQueueEvictedPaths.keys.firstOrNull { it != path } ?: break
                thumbnailQueueEvictedPaths.remove(discard)
            }
        }
    }

    internal fun retryEvictedThumbnailRows(generation: Int) {
        thumbnailQueueEvictedPaths.entries.toList().forEach { entry ->
            val path = entry.key
            val evictedGeneration = entry.value
            if (evictedGeneration != generation) {
                if (evictedGeneration < directoryLoadGeneration) {
                    thumbnailQueueEvictedPaths.remove(path, evictedGeneration)
                }
                return@forEach
            }
            if (!thumbnailQueueEvictedPaths.remove(path, evictedGeneration)) return@forEach
            postAdapterUpdate {
                if (generation != directoryLoadGeneration) return@postAdapterUpdate
                val currentAdapter = list.adapter as? FilesAdapter ?: return@postAdapterUpdate
                val retryPosition = currentAdapter.snapshot().indexOfFirst { it.absolutePath == path }
                if (retryPosition >= 0) currentAdapter.notifyItemChanged(retryPosition)
            }
        }
    }

    /**
     * Glide is the primary image/video loader. If a provider or OEM decoder rejects a file,
     * retry once through the existing bounded Android-SDK decoder queue instead of leaving
     * the row permanently on its generic placeholder.
     */
    internal fun enqueueGlideThumbnailFallback(
        file: File,
        metadata: FileRowMetadata,
        key: String,
        iconView: ImageView,
        expectedDirectoryGeneration: Int
    ) {
        // Glide callbacks may arrive after navigation has already moved to another
        // directory. Reject them before they can occupy the bounded SDK-decode queue.
        if (isFinishing || isDestroyed ||
            directoryLoadGeneration != expectedDirectoryGeneration || iconView.tag != key) return
        if (!thumbnailJobs.add(key)) {
            deferThumbnailRowUntilDecodeCompletes(key, file.absolutePath, expectedDirectoryGeneration)
            return
        }
        var fallbackDecodeSucceeded = false
        lateinit var task: java.util.concurrent.FutureTask<Unit>
        task = java.util.concurrent.FutureTask {
            try {
                if (Thread.currentThread().isInterrupted || task.isCancelled ||
                    directoryLoadGeneration != expectedDirectoryGeneration) return@FutureTask
                // Validate the source once after decoding, immediately before publishing.
                // A pre-decode stat duplicated the post-decode stat for every fallback and
                // contended with directory enumeration on slow/shared storage. The final
                // check still prevents a stale bitmap from reaching either cache or row.
                val diskCached = loadDiskThumbnail(key)
                val bitmap = diskCached ?: decodeConfiguredThumbnail(file)
                if (bitmap == null || bitmap.isRecycled || Thread.currentThread().isInterrupted || task.isCancelled ||
                    directoryLoadGeneration != expectedDirectoryGeneration) {
                    if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                    DiagnosticLog.wThrottled("FileManagerThumb", "fallback-failed:${file.extension.lowercase(Locale.ROOT)}", message = "Glide and SDK fallback both failed ext=${file.extension.lowercase(Locale.ROOT)}")
                    return@FutureTask
                }
                if (directoryLoadGeneration != expectedDirectoryGeneration ||
                    !FileSnapshotValidator.matchesRegularFile(file, metadata.length, metadata.modified)) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    return@FutureTask
                }
                thumbCache.put(key, bitmap)
                fallbackDecodeSucceeded = true
                if (diskCached == null) saveDiskThumbnail(key, bitmap)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && !task.isCancelled &&
                        directoryLoadGeneration == expectedDirectoryGeneration && iconView.tag == key && !bitmap.isRecycled) {
                        iconView.scaleType = if (prefs.getBoolean("square_thumbnails", false)) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                        iconView.setPadding(0, 0, 0, 0)
                        iconView.setImageBitmap(bitmap)
                    }
                }
            } catch (error: Exception) {
                if (!Thread.currentThread().isInterrupted) {
                    DiagnosticLog.wThrottled("FileManagerThumb", "fallback-task-failed:${file.extension.lowercase(Locale.ROOT)}", message = "Glide fallback task failed ext=${file.extension.lowercase(Locale.ROOT)} type=${error.javaClass.simpleName}", error = error)
                }
            } finally {
                if (thumbnailTasks.remove(key, task)) {
                    thumbnailTaskPaths.remove(key)
                    thumbnailTaskGenerations.remove(key)
                    thumbnailJobs.remove(key)
                }
                if (fallbackDecodeSucceeded) {
                    rebindThumbnailPathIfWaiting(file.absolutePath, expectedDirectoryGeneration)
                }
                retryEvictedThumbnailRows(expectedDirectoryGeneration)
            }
        }
        thumbnailTasks[key] = task
        thumbnailTaskPaths[key] = file.absolutePath
        thumbnailTaskGenerations[key] = expectedDirectoryGeneration
        enqueueThumbnailTask(key, task)
    }

    /**
     * Keep the thumbnail queue bounded without silently dropping the item currently being
     * bound. When full, evict one oldest queued decode (normally already off-screen), clear
     * its bookkeeping, then enqueue the newest visible row.
     */
    internal fun enqueueThumbnailTask(key: String, task: java.util.concurrent.FutureTask<Unit>): Boolean {
        try {
            thumbExecutor.execute(task)
            return true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Shutdown rejection is a lifecycle event, not queue pressure. Do not evict
            // an unrelated valid thumbnail merely because the Activity is being destroyed.
            if (thumbExecutor.isShutdown || thumbExecutor.isTerminating || isFinishing || isDestroyed) {
                thumbnailTasks.remove(key, task)
                thumbnailTaskPaths.remove(key)
                thumbnailTaskGenerations.remove(key)
                thumbnailJobs.remove(key)
                task.cancel(false)
                return false
            }
            val evicted = thumbExecutor.queue.poll()
            if (evicted != null) {
                val entry = thumbnailTasks.entries.firstOrNull { it.value === evicted }
                if (entry != null && thumbnailTasks.remove(entry.key, entry.value)) {
                    val evictedPath = thumbnailTaskPaths.remove(entry.key).orEmpty()
                    val evictedGeneration = thumbnailTaskGenerations.remove(entry.key)
                    if (evictedPath.isNotBlank() && evictedGeneration != null) {
                        rememberEvictedThumbnailPath(evictedPath, evictedGeneration)
                    }
                    entry.value.cancel(false)
                    thumbnailJobs.remove(entry.key)
                } else {
                    (evicted as? java.util.concurrent.Future<*>)?.cancel(true)
                }
                return try {
                    thumbExecutor.execute(task)
                    true
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    thumbnailTasks.remove(key, task)
                    thumbnailTaskPaths.remove(key)
                    thumbnailTaskGenerations.remove(key)
                    thumbnailJobs.remove(key)
                    task.cancel(true)
                    DiagnosticLog.wThrottled("FileManagerThumb", "queue-rejected", message = "thumbnail queue rejected visible item; active=${thumbExecutor.activeCount}, queued=${thumbExecutor.queue.size}")
                    false
                }
            }
            thumbnailTasks.remove(key, task)
            thumbnailTaskPaths.remove(key)
            thumbnailTaskGenerations.remove(key)
            thumbnailJobs.remove(key)
            task.cancel(true)
            DiagnosticLog.wThrottled("FileManagerThumb", "queue-saturated", message = "thumbnail queue saturated; no queued task available")
            return false
        }
    }
    // Bound queued thumbnail work: a directory with thousands of media files must not
    // create an unbounded executor backlog while the user scrolls quickly.
    private val thumbExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(48),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread({
                // Thumbnails are visible, latency-sensitive UI work, but decoding must never
                // run on the main thread. Use a slightly favorable worker priority (not
                // BACKGROUND): the previous background priority could starve previews on
                // devices that aggressively defer background threads while the directory scan
                // and folder-size traversal were also accessing shared storage.
                // Keep thumbnail decoding at normal priority so it cannot outrank the
                // active directory enumeration on slower/shared storage.
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
                runnable.run()
            }, "fm-thumbnail").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    // Scroll-idle warm-up for rows beside the visible window. Separate executor so warm-up
    // never competes with the visible row decodes; best-effort and generation-guarded.
    private val thumbnailPrefetchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(8),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, "fm-thumb-prefetch").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val thumbnailPrefetcher by lazy {
        ThumbnailPrefetcher(
            executor = thumbnailPrefetchExecutor,
            isCurrentGeneration = { generation -> !isFinishing && !isDestroyed && generation == thumbnailPrefetchGeneration },
            isKeyInFlight = { key -> thumbnailJobs.contains(key) },
            loadCached = { key -> loadDiskThumbnail(key) },
            decode = { file -> decodeConfiguredThumbnail(file) },
            sourceStillMatches = { file, length, modified -> FileSnapshotValidator.matchesRegularFile(file, length, modified) },
            putMemory = { key, bitmap -> thumbCache.put(key, bitmap) },
            putDisk = { key, bitmap -> saveDiskThumbnail(key, bitmap) }
        )
    }

    /**
     * Warm thumbnail caches for the positions around the visible window (Phase 2.2/3.3).
     * Caller supplies the scroll position; the window math lives in [ThumbnailPrefetchPolicy]
     * so it stays unit-testable without Android.
     */
    internal fun prefetchThumbnailsAround(
        firstVisible: Int,
        visibleCount: Int,
        distance: Int = ThumbnailPrefetchPolicy.DEFAULT_DISTANCE,
        maxItems: Int = ThumbnailPrefetchPolicy.DEFAULT_MAX_ITEMS
    ) {
        if (isFinishing || isDestroyed) return
        // 目录正在扫描时快照仍可能被替换；预取可能读到即将失效的旧快照，跳过本轮。
        if (directoryScanInProgress) return
        val files = adapter.snapshot()
        if (files.isEmpty()) return
        val indices = ThumbnailPrefetchPolicy.indices(
            ThumbnailPrefetchPolicy.Request(firstVisible, visibleCount, files.size, distance, maxItems)
        )
        if (indices.isEmpty()) return
        val requests = ArrayList<PrefetchThumbnailRequest>(indices.size)
        for (index in indices) {
            val file = files.getOrNull(index) ?: continue
            if (!shouldUseThumbnail(file, file.isDirectory)) continue
            val metadata = metadataForBinding(file)
            requests.add(
                PrefetchThumbnailRequest(
                    file = file,
                    key = "thumb-v9|${file.absolutePath}|${metadata.modified}|${metadata.length}",
                    length = metadata.length,
                    modified = metadata.modified
                )
            )
        }
        thumbnailPrefetcher.warmup(requests, thumbnailPrefetchGeneration, maxItems)
    }
    internal val sortExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val searchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    // 缩略图缓存按设备堆上限动态分配，但设置硬上限，避免高内存手机也被缓存长期占用过多堆空间。
    private val thumbCacheLimitKb = ((Runtime.getRuntime().maxMemory() / 1024L) * 0.10)
        .toInt().coerceIn(8 * 1024, 96 * 1024)
    internal val thumbCache = object : LruCache<String, Bitmap>(thumbCacheLimitKb) {
        // byteCount is the logical pixel payload; allocationByteCount reflects the actual
        // backing allocation retained by the bitmap (which can be larger after reuse/scaling).
        // Round up so many small thumbnails cannot collectively exceed the configured budget.
        override fun sizeOf(key: String, value: Bitmap): Int =
            ThumbnailCacheSizing.kilobytes(value.allocationByteCount)
    }
    internal val fileIconCache = LruCache<String, Bitmap>(64)
    internal val thumbnailDiskWritesSinceTrim = java.util.concurrent.atomic.AtomicInteger(0)
    internal val THUMBNAIL_DISK_CACHE_TOUCH_INTERVAL_MS = 6L * 60L * 60L * 1000L
    internal val thumbnailDiskTrimLock = Any()
    // Directory enumeration already obtains BasicFileAttributes. Retain a bounded snapshot so
    // RecyclerView binding and DiffUtil never repeat stat() for every visible row.
    private val rowMetadataCache = object : LruCache<String, FileRowMetadata>(12_000) {}
    // Retain metadata for the active directory independently of the small LRU. On folders
    // larger than 12,000 entries, the old LRU evicted early scan results before sorting,
    // forcing a second stat() pass over those same entries.
    @Volatile internal var directoryMetadataSnapshot: Map<File, FileRowMetadata> = emptyMap()
    // Per-directory viewport memory. Persisted so returning to a folder after Activity
    // recreation does not unexpectedly reset a long file list to its beginning.
    internal var lastLoadedDirectoryPath: String? = null
    internal var pendingScrollRestorePath: String? = null
    internal var pendingCenterFolderPath: String? = null
    // Monotonic timestamp used to suppress repeated root-boundary Back hints.
    @Volatile private var lastRootBackHintAtMs: Long = 0L

    private fun cacheMetadata(file: File, metadata: FileRowMetadata) {
        synchronized(rowMetadataCache) { rowMetadataCache.put(file.absolutePath, metadata) }
    }

    /** RecyclerView binding must never fall back to filesystem stat() on the main thread. */
    internal fun metadataForBinding(file: File): FileRowMetadata =
        directoryMetadataSnapshot[file]
            ?: synchronized(rowMetadataCache) { rowMetadataCache.get(file.absolutePath) }
            ?: FileRowMetadata(false, false, 0L, 0L)

    internal fun metadataFor(file: File): FileRowMetadata =
        metadataFor(file, directoryMetadataSnapshot)

    /** Resolve metadata against the immutable snapshot owned by the caller's directory task. */
    internal fun metadataFor(
        file: File,
        directorySnapshot: Map<File, FileRowMetadata>
    ): FileRowMetadata {
        directorySnapshot[file]?.let { return it }
        synchronized(rowMetadataCache) { rowMetadataCache.get(file.absolutePath) }?.let { return it }
        val loaded = try {
            val attrs = java.nio.file.Files.readAttributes(
                file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
            FileRowMetadata(attrs.isDirectory, attrs.isRegularFile, attrs.size().coerceAtLeast(0L), attrs.lastModifiedTime().toMillis())
        } catch (_: Exception) {
            FileRowMetadata(false, false, 0L, 0L)
        }
        cacheMetadata(file, loaded)
        return loaded
    }

    @androidx.media3.common.util.UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Own every system Back gesture while this Activity is alive. This prevents the
        // Activity fallback from finishing FileManagerActivity and revealing MainActivity.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleFileManagerBack("system")
            }
        })
        SecurityPrivacyPolicy.applyWindowSecurity(this)
        showHidden = prefs.getBoolean("show_hidden", false)
        grid = prefs.getBoolean("grid", false)
        compactView = prefs.getBoolean("compact_view", false)
        if (grid) compactView = false
        // browse_mode=true 时强制完整浏览，忽略可能残留的 picker / return_selection。
        val browseMode = intent.getBooleanExtra("browse_mode", false)
        pickerMode = if (browseMode) false else intent.getBooleanExtra("picker_mode", false)
        pickerAllowMultiple = intent.getBooleanExtra("picker_allow_multiple", true)
        returnSelectionTarget = if (browseMode) 0 else intent.getIntExtra("return_selection_target", 0).coerceIn(0, 3)
        DiagnosticLog.i("FileManagerNavigation", "create mode=${if (pickerMode) "picker" else "browse"} target=$returnSelectionTarget path=${current.absolutePath}")
        recordNavigationTrace("文件管理器 onCreate", "pid=${android.os.Process.myPid()}; taskId=$taskId; savedState=${savedInstanceState != null}; intentAction=${intent.action}; mode=${if (pickerMode) "picker" else "browse"}; path=${navigationDiagnosticLabel(current)}")
        showExtensions = prefs.getBoolean("extensions", true)
        showThumbnails = prefs.getBoolean("thumbnails", true)
        recursiveSearch = prefs.getBoolean("recursive_search", false)
        // Keep the in-app copy/cut clipboard across Activity recreation and process death.
        // Only existing readable paths are restored; stale entries are discarded safely.
        clipboard = prefs.getString("clipboard_paths", "").orEmpty()
            .lineSequence().filter { it.isNotBlank() }.map(::File)
            .filter { it.exists() && it.canRead() }.toList()
        cutMode = clipboard.isNotEmpty() && prefs.getBoolean("clipboard_cut_mode", false)
        // Keep the original clipboard snapshot while a durable paste batch is pending;
        // its manifest needs it to decide whether reconciliation may update the clipboard.
        if (clipboard.isEmpty() && prefs.getString(pendingPasteBatchPreferenceKey, null).isNullOrBlank()) {
            clearPersistedClipboard()
        }
        sortMode = prefs.getInt("sort_mode", 0).coerceIn(0, 3)
        descending = prefs.getBoolean("descending", false)
        typeFilter = FileTypeFilter.normalize(prefs.getString("type_filter", FileTypeFilter.ALL))
        if (prefs.getBoolean("remember_last_directory", true)) {
            val savedPath = prefs.getString(lastDirectoryPreferenceKey(), null)
            // Restoring the last path is a UI-startup operation: canonicalFile/isDirectory/
            // canRead may touch slow or removable storage. Normalize the lexical path only;
            // loadDirectory() performs the actual access asynchronously and reports failures.
            val primaryRootPath = Environment.getExternalStorageDirectory().absoluteFile.toPath().normalize()
            val savedDirectory = savedPath?.let {
                runCatching { File(it).absoluteFile.toPath().normalize().toFile() }.getOrNull()
            }
            val savedPathNormalized = savedDirectory?.toPath()?.toAbsolutePath()?.normalize()
            // Never restore the process filesystem root ("/") or a directory above the
            // shared-storage root. Such a stale preference can leave the browser on an
            // unreadable path; Back then has no parent and appears completely broken.
            val savedPathIsBrowseable = savedPathNormalized != null &&
                savedPathNormalized.startsWith(primaryRootPath) &&
                savedPathNormalized != java.io.File(java.io.File.separator).toPath().toAbsolutePath().normalize()
            if (savedDirectory != null && savedPathIsBrowseable) {
                navigationEngine.restoreTo(savedDirectory)
                restoringSavedDirectory = true
            } else if (!savedPath.isNullOrBlank()) {
                current = Environment.getExternalStorageDirectory()
                prefs.edit().putString(lastDirectoryPreferenceKey(), current.absolutePath).apply()
                DiagnosticLog.w("FileManagerNavigation", "discard invalid restored path=$savedPath; fallback=${current.absolutePath}")
            }
        }
        // Recovering task history performs preference I/O and JSON rewriting; defer it off the UI thread.
        // Queue/history recovery reads and rewrites persisted preference data. Keep all of
        // that disk work off the UI thread so opening the file manager can render its first frame.
        thread(name = "fm-startup-recovery") {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runCatching { ArchiveTaskForegroundService.resumeQueued(applicationContext) }
            val protectedHistoryIds = TaskHistoryProtection.protectedIds(this@FileManagerActivity)
            runCatching { taskHistory.recoverOrphanedTasks(protectedHistoryIds) }
        }
        // Present a lightweight first frame before inflating the large file-manager view tree.
        val loadingPalette = ZArchiverTheme.current(this)
        setContentView(TextView(this).apply {
            text = "正在打开文件管理…"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(loadingPalette.ink)
            setBackgroundColor(loadingPalette.canvas)
        })
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            // Build the permission-aware surface first. loadDirectoryContent() is a no-op
            // before the adapter exists, so scanning here only creates a misleading early
            // request and can race the storage-authorization prompt.
            if (!uiBuilt) buildUi()
            if (!isFinishing && !isDestroyed && ::list.isInitialized) {
                // onResume can run before this deferred UI construction completes. Reattach
                // durable task observers here as well, otherwise a task already running when
                // the Activity is created may remain invisible until the next resume cycle.
                val archiveSnapshotAfterBuild = ArchiveTaskRuntime.currentSnapshot()
                if (archiveSnapshotAfterBuild.running && activeArchiveRuntimeDialog == null) {
                    showArchiveRuntimeProgressDialog(archiveSnapshotAfterBuild.historyId)
                }
                reconnectPersistentFileTasksOnResume()
                resumePendingPasteBatch()
                val grantedAfterBuild = hasDirectStorageAccess()
                storageAccessGrantedOnLastResume = grantedAfterBuild
                if (grantedAfterBuild && directoryMetadataNeedsReload) {
                    directoryMetadataNeedsReload = false
                    loadDirectory()
                }
            }
            val shouldOpenTaskCenter = intent.getBooleanExtra("open_task_center", false)
            if (shouldOpenTaskCenter) {
                setIntent(Intent(intent).apply { removeExtra("open_task_center") })
                root.post { if (!isFinishing && !isDestroyed) showTaskHistory() }
            }
            storageAccessGrantedOnLastResume = hasDirectStorageAccess()
            // API 29 still requires the legacy read permission at runtime. Its scoped-storage
            // model does not grant broad arbitrary-folder access, so SAF remains the supported
            // fallback for directories outside the app's directly readable shared-media view.
            if (Build.VERSION.SDK_INT == 29) {
                if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), REQUEST_API29_READ_STORAGE_PERMISSION)
                    return@post
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                showStoragePermissionRequired()
                requestStorageAccess()
                return@post
            }
            // Ask for optional notifications only after the essential file-access flow
            // has settled. Two system permission surfaces requested in the same frame
            // caused the storage authorization dialog to appear late on some ROMs.
            if (!pickerMode && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_TASK_NOTIFICATION_PERMISSION)
            }
            loadDirectory()
        }
    }

    /**
     * Defensive handling for callers that explicitly deliver a new intent to this instance.
     * The manifest now uses standard launch mode so normal browse and picker launches receive
     * separate Activity instances and cannot inherit one another's mode or selection state.
     */
    @androidx.media3.common.util.UnstableApi
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        recordNavigationTrace("文件管理器收到新 Intent", "browse=${intent.getBooleanExtra("browse_mode", false)}; picker=${intent.getBooleanExtra("picker_mode", false)}; current=${navigationDiagnosticLabel(current)}")
        val incomingBrowseMode = intent.getBooleanExtra("browse_mode", false)
        val incomingPickerMode = !incomingBrowseMode && intent.getBooleanExtra("picker_mode", false)
        if (pickerMode && incomingBrowseMode) {
            // A notification/task-center browse request must never convert an active
            // startActivityForResult picker into a browser. Open an isolated browser task;
            // keep the picker instance, selection and caller result channel untouched.
            val isolatedBrowseIntent = Intent(this, FileManagerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                putExtra("browse_mode", true)
                putExtra("picker_mode", false)
                putExtra("return_selection_target", 0)
                putExtra("open_task_center", intent.getBooleanExtra("open_task_center", false))
            }
            DiagnosticLog.i("FileManagerNavigation", "isolating browse request from active picker instance")
            startActivity(isolatedBrowseIntent)
            return
        }
        // A standard-launch picker request should arrive as a fresh Activity. If a caller
        // ever attempts to reuse a browse instance as a picker, reject that cross-mode reuse.
        if (!pickerMode && incomingPickerMode) {
            DiagnosticLog.w("FileManagerNavigation", "ignored picker-mode reuse of browse instance")
            return
        }
        setIntent(intent)
        val shouldOpenTaskCenter = intent.getBooleanExtra("open_task_center", false)
        if (shouldOpenTaskCenter) {
            setIntent(Intent(intent).apply { removeExtra("open_task_center") })
        }
        val browseMode = intent.getBooleanExtra("browse_mode", false)
        pickerMode = if (browseMode) false else intent.getBooleanExtra("picker_mode", false)
        pickerAllowMultiple = intent.getBooleanExtra("picker_allow_multiple", true)
        returnSelectionTarget = if (browseMode || !pickerMode) 0 else
            intent.getIntExtra("return_selection_target", 0).coerceIn(0, 3)
        val primaryRootPath = Environment.getExternalStorageDirectory().toPath().toAbsolutePath().normalize()
        val currentPath = runCatching { current.toPath().toAbsolutePath().normalize() }.getOrNull()
        if (currentPath == null || !currentPath.startsWith(primaryRootPath)) {
            navigationEngine.resetToStorageRoot()
            prefs.edit().putString(lastDirectoryPreferenceKey(), current.absolutePath).apply()
            restoringSavedDirectory = false
        } else {
            restoringSavedDirectory = currentPath != primaryRootPath
        }
        selected.clear()
        multiSelectMode = false
        advanceDirectoryLoadGeneration()
        directoryScanThread?.interrupt()
        cancelAllPendingThumbnailTasks()
        DiagnosticLog.i(
            "FileManagerNavigation",
            "newIntent mode=${if (pickerMode) "picker" else "browse"} target=$returnSelectionTarget path=${current.absolutePath}"
        )
        if (!isFinishing && !isDestroyed) {
            // Accepted onNewIntent requests stay within the same mode (cross-mode reuse is
            // rejected above). Rebuilding the entire view tree here caused a visible white
            // flash and discarded the current RecyclerView surface on notification taps.
            if (!uiBuilt) buildUi() else updateSelectionBar()
            if (shouldOpenTaskCenter) {
                root.post { if (!isFinishing && !isDestroyed) showTaskHistory() }
            }
            if (hasDirectStorageAccess()) {
                loadDirectory()
            } else {
                showStoragePermissionRequired()
                requestStorageAccess()
            }
        }
    }

    internal fun hasDirectStorageAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT == 29 -> checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        else -> checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    internal fun showStoragePermissionRequired() {
        // A permission transition invalidates any scan already in flight. Without advancing
        // the generation, a slow directory enumeration can publish its old result after the
        // permission screen has been shown and make the browser appear to recover randomly.
        advanceDirectoryLoadGeneration()
        directoryScanThread?.interrupt()
        directoryScanThread = null
        directoryScanInProgress = false
        if (!::emptyText.isInitialized || !::sectionText.isInitialized) return
        emptyText.text = "尚未获得共享存储访问权限\n请先授权后再浏览目录"
        emptyText.visibility = View.VISIBLE
        sectionText.text = "等待存储权限"
        // 保留最后一次的列表缓存，不再清空 allFiles/adapter，避免权限拒绝后列表瞬间空白。
        // 用户尝试打开文件时会进行权限检查，此时再做最终拦截。
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // UI_HIDDEN is the common callback when the user leaves this Activity. Do not
        // wait for BACKGROUND (40): Android may keep the process at UI_HIDDEN (20) for a
        // long time, during which directory snapshots and aggregate caches otherwise stay
        // resident despite no visible file-browser UI.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            FileManagerCacheHub.trimForMemoryPressure()
            synchronized(rowMetadataCache) { rowMetadataCache.evictAll() }
            // Keep ordinary folders warm, but do not pin a very large active-directory
            // metadata map while the app is hidden. onResume rebuilds it before display.
            if (DirectoryMetadataRetentionPolicy.shouldReleaseOnUiHidden(directoryMetadataSnapshot.size)) {
                directoryMetadataSnapshot = emptyMap()
                directoryMetadataNeedsReload = true
            }
            cancelAllPendingThumbnailTasks()
            cancelPendingApkMetadataTasks()
            cancelPendingVideoDurationTasks()
            thumbnailTasksTrimmedForBackground = true
            synchronized(apkParsedCacheLock) { apkParsedCache.clear() }
            videoDurationCache.evictAll()
            thumbCache.evictAll()
        }
        // COMPLETE means the process is under severe pressure. The active directory's
        // metadata snapshot is normally retained across UI_HIDDEN to avoid a foreground
        // stat burst, but at this level even that potentially large map must be released.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            directoryMetadataSnapshot = emptyMap()
            directoryMetadataNeedsReload = true
        }
        // Keep thumbnails useful while browsing, but release cached pixel memory promptly
        // when Android reports pressure or the activity is no longer visible.
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                cancelAllPendingThumbnailTasks()
                synchronized(apkParsedCacheLock) { apkParsedCache.clear() }
                thumbCache.evictAll()
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                cancelAllPendingThumbnailTasks()
                cancelPendingApkMetadataTasks()
                cancelPendingVideoDurationTasks()
                synchronized(apkParsedCacheLock) { apkParsedCache.clear() }
                thumbCache.trimToSize((thumbCache.maxSize() / 3).coerceAtLeast(2 * 1024))
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                cancelAllPendingThumbnailTasks()
                cancelPendingApkMetadataTasks()
                cancelPendingVideoDurationTasks()
                thumbnailTasksTrimmedForBackground = true
                thumbCache.evictAll()
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                synchronized(apkParsedCacheLock) { apkParsedCache.clear() }
                thumbCache.trimToSize((thumbCache.maxSize() * 3 / 4).coerceAtLeast(4 * 1024))
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        cancelAllPendingThumbnailTasks()
        cancelPendingApkMetadataTasks()
        cancelPendingVideoDurationTasks()
        FileManagerCacheHub.trimForMemoryPressure()
        synchronized(rowMetadataCache) { rowMetadataCache.evictAll() }
        synchronized(apkParsedCacheLock) { apkParsedCache.clear() }
        videoDurationCache.evictAll()
        thumbCache.evictAll()
        if (directoryMetadataSnapshot.isNotEmpty()) {
            directoryMetadataSnapshot = emptyMap()
            directoryMetadataNeedsReload = true
        }
        thumbnailTasksTrimmedForBackground = true
    }

    internal fun cancelPendingApkMetadataTasks() {
        apkMetadataTasks.entries.toList().forEach { (key, task) ->
            if (apkMetadataTasks.remove(key, task)) task.cancel(true)
        }
        apkMetadataJobs.clear()
        apkParsedInFlight.values.forEach { it.cancel(true) }
        apkParsedInFlight.clear()
        apkMetadataExecutor.purge()
    }

    internal fun cancelPendingVideoDurationTasks() {
        videoDurationTasks.entries.toList().forEach { (key, task) ->
            if (videoDurationTasks.remove(key, task)) task.cancel(true)
        }
        videoDurationJobs.clear()
        videoInfoExecutor.purge()
    }

    /**
     * Recycled rows no longer need queued decorative metadata work. Remove only tasks
     * that have not started; running tasks may still warm their caches, but their UI
     * publication is guarded by the holder's current binding identity.
     */
    private fun cancelQueuedRowMetadataTasks(rowPath: String) {
        if (rowPath.isBlank()) return
        val keyPrefix = "$rowPath|"
        videoDurationTasks.entries.toList().forEach { (key, task) ->
            if (key.startsWith(keyPrefix) && videoInfoExecutor.remove(task)) {
                task.cancel(false)
            }
        }
        apkMetadataTasks.entries.toList().forEach { (key, task) ->
            if (key.startsWith(keyPrefix) && apkMetadataExecutor.remove(task)) {
                task.cancel(false)
            }
        }
    }

    override fun onUserLeaveHint() {
        // Record the hand-off point without cancelling durable file work. WorkManager
        // owns ordinary file-operation execution and will continue independently of this UI.
        val running = runCatching {
            PersistentFileTaskWorker.observe(applicationContext).value.orEmpty()
                .count { it.state == androidx.work.WorkInfo.State.RUNNING }
        }.getOrDefault(0)
        recordNavigationTrace("文件管理器即将进入后台", "runningPersistentTasks=$running; archiveRunning=${ArchiveTaskRuntime.currentSnapshot().running}")
        super.onUserLeaveHint()
    }

    override fun onPause() {
        persistentReconnectObserver?.let { observer ->
            persistentReconnectLiveData?.removeObserver(observer)
        }
        persistentReconnectObserver = null
        persistentReconnectLiveData = null
        // Persist the live viewport when the user leaves the app. Navigation and manual
        // refresh already save their outgoing directory, but without this lifecycle save
        // a process reclaimed in the background could reopen at an older scroll position.
        if (::list.isInitialized) {
            runCatching { saveCurrentDirectoryScroll(current.absolutePath) }
        }
        recordNavigationTrace("文件管理器 onPause", "pid=${android.os.Process.myPid()}; taskId=$taskId; path=${navigationDiagnosticLabel(current)}; displayed=${displayedListDirectoryPath?.let { navigationDiagnosticLabel(File(it)) } ?: "none"}; finishing=$isFinishing; changingConfigurations=$isChangingConfigurations")
        super.onPause()
    }

    override fun onDestroy() {
        persistentReconnectObserver?.let { observer -> persistentReconnectLiveData?.removeObserver(observer) }
        persistentReconnectObserver = null
        persistentReconnectLiveData = null
        recordNavigationTrace("文件管理器 onDestroy", "finishing=$isFinishing; changingConfigurations=$isChangingConfigurations; path=${navigationDiagnosticLabel(current)}; mode=${if (pickerMode) "picker" else "browse"}", if (isFinishing && !isChangingConfigurations) "WARN" else "INFO")
        // Invalidate callbacks before stopping workers so recycled/destroyed views are never updated.
        advanceDirectoryLoadGeneration()
        searchGeneration++
        pendingSearchRunnable?.let(searchDebounceHandler::removeCallbacks)
        pendingSearchRunnable = null
        directoryScanThread?.interrupt()
        directoryScanThread = null
        sortExecutor.shutdownNow()
        searchExecutor.shutdownNow()
        cancelPendingVideoDurationTasks()
        videoInfoExecutor.shutdownNow()
        safBrowseGeneration++
        runCatching { activeSafBrowseSignal?.cancel() }
        activeSafBrowseTask?.cancel(true)
        activeSafBrowseTask = null
        activeSafBrowseSignal = null
        safBrowseExecutor.shutdownNow()
        cancelPendingApkMetadataTasks()
        apkMetadataExecutor.shutdownNow()
        if (apkInstallerDelegate.isInitialized()) apkInstaller.shutdown()
        transientLookupDialogs.toList().forEach { dialog -> runCatching { dialog.dismiss() } }
        transientLookupDialogs.clear()
        // Thumbnail executors own Activity-scoped caches/callbacks. Cancel their queued
        // work and shut both pools down on destruction; leaving core workers alive would
        // retain idle threads (and potentially finish stale disk writes) after navigation.
        cancelAllPendingThumbnailTasks()
        thumbExecutor.shutdownNow()
        thumbnailPrefetchExecutor.shutdownNow()
        runCatching { activeProgressDialog?.dismiss() }
        activeProgressDialog = null
        runCatching { activeArchiveRuntimeDialog?.dismiss() }
        activeArchiveRuntimeDialog = null
        archiveRuntimeSubscription?.close()
        archiveRuntimeSubscription = null
        if (archiveRuntimeKeepScreenOn) window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { activeBatchProgressDialog?.dismiss() }
        activeBatchProgressDialog = null
        fastScrollOverlay?.dispose()
        fastScrollOverlay = null
        super.onDestroy()
    }

    private companion object {
        private const val MAX_EVICTED_THUMBNAIL_RETRY_PATHS = 256
        private const val REQUEST_TASK_NOTIFICATION_PERMISSION = 73105
        private const val REQUEST_API29_READ_STORAGE_PERMISSION = 73110
        private const val REQUEST_SAF_TREE = 73106
        private const val REQUEST_SAF_FILE_PICKER = 73107
        private const val REQUEST_UI_BACKGROUND = 73108
        const val SELECTION_PAYLOAD = "selection_state_only"
        private const val EXTENSION_PAYLOAD = "extension_visibility_only"
    }

    /** APK installation workflow is isolated from the browser's navigation and selection state. */
    private val apkInstallerDelegate = lazy(LazyThreadSafetyMode.NONE) { FileManagerApkInstaller(this) }
    private val apkInstaller by apkInstallerDelegate

    @androidx.media3.common.util.UnstableApi
    private fun buildUi() {
        buildFileManagerUi()
    }

    /** Use Android's scoped document picker instead of requiring all-files access just to choose inputs. */
    private fun launchSafFilePicker() {
        val intent = UnifiedPickerIntents.openDocuments(pickerAllowMultiple)
        runCatching { startActivityForResult(intent, REQUEST_SAF_FILE_PICKER) }
            .onFailure {
                toast("无法打开系统文件选择器：${it.message ?: "未知错误"}")
                if (pickerMode || returnSelectionTarget > 0) {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
    }

    internal fun pickSafDirectory() {
        runCatching { startActivityForResult(UnifiedPickerIntents.openDirectory(), REQUEST_SAF_TREE) }
            .onFailure { toast("无法打开系统目录授权：${it.message}") }
    }

    @SuppressLint("WrongConstant") // The flags are explicitly masked to READ/WRITE grants before persistence.
    @Deprecated("Use the system document picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SAF_FILE_PICKER) {
            // 仅「选文件回传」模式结束本页；完整文件浏览绝不能因系统选择器结果被关掉。
            if (pickerMode || returnSelectionTarget > 0) {
                if (resultCode == RESULT_OK && data != null) {
                    setResult(RESULT_OK, data)
                } else setResult(RESULT_CANCELED)
                finish()
            } else {
                toast(if (resultCode == RESULT_OK) "已在系统选择器中选中文件（浏览模式不自动返回）" else "已取消系统文件选择")
            }
            return
        }
        if (requestCode == REQUEST_UI_BACKGROUND) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                runCatching {
                    val grantedFlags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    if (grantedFlags != 0) contentResolver.takePersistableUriPermission(uri, grantedFlags)
                }
                prefs.edit().putString("ui_background_uri", uri.toString()).apply()
                recreate()
            }
            return
        }
        if (requestCode == FileManagerApkInstaller.REQUEST_INSTALL_UNKNOWN_APPS) {
            apkInstaller.onPermissionSettingsResult()
            return
        }
        if (requestCode != REQUEST_SAF_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val granted = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            unifiedStorage.rememberTree(uri, granted)
            toast("SAF 目录授权已保存")
            // On Android 10, SAF is the reliable route to arbitrary user-selected folders
            // under scoped storage. Open the selected tree immediately instead of returning
            // to a filesystem-path view that may not be able to enumerate it.
            if (Build.VERSION.SDK_INT == 29 && (granted and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                showSafBrowserContent(uri, uri, unifiedStorage.tree(uri)?.name ?: "授权目录")
            }
        } catch (error: Exception) {
            toast("保存目录授权失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    internal fun isPersistentTaskFailure(info: androidx.work.WorkInfo): Boolean =
        info.state == androidx.work.WorkInfo.State.FAILED ||
            info.outputData.getString(PersistentFileTaskWorker.KEY_TASK_STATE) == PersistentFileTaskWorker.TASK_FAILED

    /** Fallback diagnostics for failures that happen before doWork() can return outputData,
     * e.g. WorkManager cannot promote SystemForegroundService on Android 14+. */
    internal fun workInfoFailureDiagnostic(info: androidx.work.WorkInfo): String {
        info.outputData.getString(PersistentFileTaskWorker.KEY_ERROR)?.takeIf { it.isNotBlank() }?.let { return it }
        val progressDetail = info.progress.getString(PersistentFileTaskWorker.KEY_DETAIL).orEmpty()
        val journal = PersistentTaskDiagnosticJournal.read(applicationContext, info.id)
        val stopReason = runCatching {
            info.javaClass.getMethod("getStopReason").invoke(info)?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "当前 WorkManager 未提供 stopReason"
        val notifications = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val allFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        val requested = runCatching {
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val baseFgs = android.Manifest.permission.FOREGROUND_SERVICE in requested
        val dataSyncFgs = Build.VERSION.SDK_INT < 34 || "android.permission.FOREGROUND_SERVICE_DATA_SYNC" in requested
        return buildString {
            append("任务在 Worker 返回详细结果前失败。\n")
            if (journal.isNotBlank()) {
                append("本地任务生命周期记录：\n").append(journal).append('\n')
            } else {
                append("本地任务生命周期记录：无（Worker 可能尚未进入 doWork，或系统在记录前终止进程）。\n")
            }
            append("WorkManager 状态：").append(info.state).append("；重试次数：").append(info.runAttemptCount).append('\n')
            append("任务标签：").append(info.tags.joinToString(", ").ifBlank { "无" }).append('\n')
            append("系统停止原因：").append(stopReason).append('\n')
            if (progressDetail.isNotBlank()) append("最后进度阶段：").append(progressDetail).append('\n')
            append("前台服务权限声明：FOREGROUND_SERVICE=").append(baseFgs)
                .append("；FOREGROUND_SERVICE_DATA_SYNC=").append(dataSyncFgs).append('\n')
            append("通知权限：").append(if (notifications) "已允许" else "未允许（不等于禁止启动前台服务）").append('\n')
            append("所有文件访问权限：").append(if (allFiles) "已允许" else "未允许；请以 SAF 授权或逐项文件访问测试为准").append('\n')
            append("判断提示：若记录停在‘开始提升前台服务’，优先检查前台服务启动；若出现‘前台服务提升调用成功’，则继续检查 ZIP 源文件读取、目标目录写入和压缩引擎。\n")
            append("请复制此诊断并连同构建版本发送。")
        }
    }


    /** Adds a non-blocking keep-screen-awake toggle to foreground progress dialogs. */
    private fun attachKeepScreenToggle(dialog: ProgressDialog) {
        var keepAwake = false
        dialog.getButton(ProgressDialog.BUTTON_NEUTRAL)?.setOnClickListener { button ->
            keepAwake = !keepAwake
            if (keepAwake) {
                dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                dialog.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            (button as? android.widget.Button)?.text = if (keepAwake) "取消亮屏" else "保持亮屏"
        }
    }

    /**
     * Run a legacy Activity-owned file job on a worker thread with an immediate progress dialog.
     * This is process-local execution: it is NOT durable across process death. New operations
     * that have a matching PersistentFileTaskWorker contract should be enqueued there instead;
     * do not route transactional operations blindly until their cancellation/rollback semantics
     * and result-to-selection handling have been verified against the worker implementation.
     */
    internal fun runForegroundJob(
        title: String,
        initialMessage: String,
        clearSelectionOnFinish: Boolean = true,
        onSuccess: (() -> Unit)? = null,
        work: (
            cancelled: java.util.concurrent.atomic.AtomicBoolean,
            progress: (percent: Int, detail: String) -> Unit
        ) -> String
    ) {
        // One diagnostic id spans every Activity-owned file operation, including legacy
        // hide/unhide, ZIP create/extract, copy/move/delete and metadata jobs.
        val diagnosticTaskId = java.util.UUID.randomUUID().toString()
        val diagnosticStartedAt = android.os.SystemClock.elapsedRealtime()
        val diagnosticOperation = title.substringBefore("：").substringBefore(" ").ifBlank { "文件操作" }
        var diagnosticLastStage = initialMessage
        var diagnosticLastStageAt = 0L
        DiagnosticCenter.taskStart(applicationContext, diagnosticTaskId, diagnosticOperation, "execution=activity-worker")
        DiagnosticCenter.taskStage(applicationContext, diagnosticTaskId, diagnosticOperation, "准备", initialMessage)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val workerThread = arrayOfNulls<Thread>(1)
        val dialog = ProgressDialog(this).apply {
            setTitle(title)
            setMessage(initialMessage)
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            progress = 0
            setCancelable(false)
            setButton(ProgressDialog.BUTTON_NEGATIVE, "取消") { _, _ ->
                val requestCancel = {
                    cancelled.set(true)
                    workerThread[0]?.interrupt()
                    toast("正在取消…")
                }
                if (prefs.getBoolean("confirm_abort", true)) {
                    AlertDialog.Builder(this@FileManagerActivity)
                        .setTitle("确认中止操作")
                        .setMessage("当前文件操作尚未完成，确定要中止吗？")
                        .setNegativeButton("继续操作", null)
                        .setPositiveButton("确认中止") { _, _ -> requestCancel() }
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
                } else requestCancel()
            }
            setButton(ProgressDialog.BUTTON_NEUTRAL, "保持亮屏", null as android.content.DialogInterface.OnClickListener?)
            show()
        }
        attachKeepScreenToggle(dialog)
        activeProgressDialog = dialog
        workerThread[0] = thread(name = "fg-$title") {
            try {
                var lastProgressAt = 0L
                var lastProgressPercent = -1
                val progressCb: (Int, String) -> Unit = { percent, detail ->
                    if (cancelled.get() || Thread.currentThread().isInterrupted) {
                        throw InterruptedException("已取消")
                    }
                    if (detail.isNotBlank() && detail != diagnosticLastStage &&
                        (android.os.SystemClock.elapsedRealtime() - diagnosticLastStageAt >= 500L || percent >= 100)) {
                        diagnosticLastStage = detail.take(120)
                        diagnosticLastStageAt = android.os.SystemClock.elapsedRealtime()
                        DiagnosticCenter.taskStage(applicationContext, diagnosticTaskId, diagnosticOperation, diagnosticLastStage, "percent=$percent")
                    }
                    val now = android.os.SystemClock.elapsedRealtime()
                    val shouldPost = percent >= 100 || lastProgressPercent < 0 ||
                        now - lastProgressAt >= 100L || percent != lastProgressPercent
                    if (shouldPost) {
                        lastProgressAt = now
                        lastProgressPercent = percent
                        runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        dialog.isIndeterminate = percent <= 0
                        dialog.max = 100
                        if (percent > 0) dialog.progress = percent.coerceIn(0, 100)
                        dialog.setMessage(detail)
                        }
                    }
                }
                val resultMessage = work(cancelled, progressCb)
                val terminal = when {
                    cancelled.get() -> "取消"
                    resultMessage.contains("失败") || resultMessage.contains("错误") -> "部分失败"
                    else -> "成功"
                }
                DiagnosticCenter.taskFinish(applicationContext, diagnosticTaskId, diagnosticOperation, terminal, diagnosticStartedAt)
                runOnUiThread {
                    if (activeProgressDialog === dialog) activeProgressDialog = null
                    if (dialog.isShowing) dialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (cancelled.get()) {
                        if (clearSelectionOnFinish) clearSelection()
                        invalidateFolderSizeCache(current)
                        loadDirectory()
                        toast("已取消")
                    } else {
                        if (clearSelectionOnFinish) clearSelection()
                        // 文件增删改后精准失效当前目录及上级的大小缓存，避免显示过期合计。
                        invalidateFolderSizeCache(current)
                        loadDirectory()
                        toast(resultMessage)
                        onSuccess?.invoke()
                    }
                }
            } catch (error: InterruptedException) {
                DiagnosticCenter.taskFinish(applicationContext, diagnosticTaskId, diagnosticOperation, "取消", diagnosticStartedAt, error)
                runOnUiThread {
                    if (activeProgressDialog === dialog) activeProgressDialog = null
                    if (dialog.isShowing) dialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (clearSelectionOnFinish) clearSelection()
                    invalidateFolderSizeCache(current)
                    loadDirectory()
                    toast("已取消")
                }
            } catch (error: Exception) {
                DiagnosticCenter.taskFinish(applicationContext, diagnosticTaskId, diagnosticOperation, "失败", diagnosticStartedAt, error)
                runOnUiThread {
                    if (activeProgressDialog === dialog) activeProgressDialog = null
                    if (dialog.isShowing) dialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    // Some batch operations can complete earlier items before a later
                    // item throws. Callers that reconcile per-item results can preserve
                    // the remaining selection; legacy all-or-nothing actions clear it.
                    if (clearSelectionOnFinish) clearSelection()
                    invalidateFolderSizeCache(current)
                    loadDirectory()
                    AlertDialog.Builder(this)
                        .setTitle("${title}失败")
                        .setMessage(error.message ?: error.javaClass.simpleName)
                        .setPositiveButton("知道了", null)
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
                }
            }
        }
    }

    /** Observe durable queue work without creating a blocking Activity-owned progress dialog.
     * The WorkManager request and foreground notification own execution/progress; this
     * observer only refreshes the file list and reports terminal outcomes.
     */
    internal fun showPersistentQueueDialog() {
        showPersistentQueueDialogContent()
    }

    internal fun showTaskHistory() {
        showTaskHistoryDialog()
    }

    internal fun action(label: String, size: Int = 13, click: () -> Unit) = TextView(this).apply {
        val palette = if (::fmPalette.isInitialized) fmPalette else ZArchiverTheme.current(this@FileManagerActivity)
        text = label; textSize = size.toFloat(); gravity = Gravity.CENTER
        setTextColor(palette.accent); setPadding(dp(9), 0, dp(9), 0)
        background = panel(palette.accentSoft, 8)
        isClickable = true; isFocusable = true
        setOnClickListener { click() }
    }

    internal fun formatLiveByteRate(bytesPerSecond: Long): String {
        val value = bytesPerSecond.toDouble()
        return when {
            value >= 1024.0 * 1024.0 -> String.format(Locale.ROOT, "%.1f MB/s", value / (1024.0 * 1024.0))
            value >= 1024.0 -> String.format(Locale.ROOT, "%.0f KB/s", value / 1024.0)
            else -> "$bytesPerSecond B/s"
        }
    }

    private fun archiveBufferSize(): Int = when (prefs.getInt("archive_buffer", 2).coerceIn(0, 3)) {
        0 -> 512 * 1024
        1 -> 1024 * 1024
        2 -> 2 * 1024 * 1024
        else -> 8 * 1024 * 1024
    }

    internal fun requestStorageAccess(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            storagePermissionPromptShown = false
            return
        }
        if (isFinishing || isDestroyed || storagePermissionPromptShown) return
        if (storagePermissionUserDeclined && !force) return
        val ctx = this@FileManagerActivity
        val dialogPalette = if (::fmPalette.isInitialized) fmPalette else ZArchiverTheme.current(ctx)
        val dontAsk = android.widget.CheckBox(ctx).apply {
            text = "本次会话内不再提示"
            setTextColor(dialogPalette.muted)
        }
        val content = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(12))
            val msg = android.widget.TextView(ctx).apply {
                text = "此文件管理器需要“管理所有文件”权限，才能浏览共享存储中的目录并执行复制、移动、删除和压缩操作。授权由 Android 系统页面完成；你可以稍后再授权。拒绝后仍可留在文件管理器，部分目录可能无法读取。"
                textSize = 15f
                setTextColor(dialogPalette.ink)
            }
            addView(msg)
            addView(dontAsk)
        }
        storagePermissionPromptShown = true
        lastStoragePromptAtMs = android.os.SystemClock.elapsedRealtime()
        val dialog = AlertDialog.Builder(ctx).setTitle("需要文件访问权限")
            .setView(content)
            .setPositiveButton("前往系统授权", null)
            .setNegativeButton("稍后再说", null)
            .setNeutralButton("查看权限说明", null)
            .create()
        dialog.setOnShowListener {
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this@FileManagerActivity)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                storageSettingsLaunchPending = true
                val launched = openAllFilesAccessSettings()
                if (!launched) storageSettingsLaunchPending = false
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                storagePermissionUserDeclined = dontAsk.isChecked
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("权限用途")
                    .setMessage("权限仅用于用户主动访问的共享存储文件操作。应用不会自动上传文件。若拒绝授权，部分目录将无法浏览或修改。")
                    .setPositiveButton("知道了", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
            }
        }
        dialog.setOnDismissListener { storagePermissionPromptShown = false }
        dialog.show()
    }

    private fun openAllFilesAccessSettings(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
        val globalIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        return try {
            when {
                appIntent.resolveActivity(packageManager) != null -> { startActivity(appIntent); true }
                globalIntent.resolveActivity(packageManager) != null -> { startActivity(globalIntent); true }
                else -> { toast("当前系统没有提供文件访问授权页面"); false }
            }
        } catch (_: Exception) {
            runCatching { startActivity(globalIntent); true }
                .getOrElse { toast("无法打开系统授权页面，请到系统设置中手动授予文件访问权限"); false }
        }
    }

    private fun showStorageDiagnostics() {
        val managerGranted = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        val stat = runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath) }.getOrNull()
        val total = stat?.totalBytes ?: 0L
        val free = stat?.availableBytes ?: 0L
        val records = taskHistory.records()
        val running = records.count { it.state == FileTaskHistory.State.RUNNING }
        val queued = records.count { it.state == FileTaskHistory.State.QUEUED }
        val version = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "未知"
        }.getOrDefault("未知")
        val message = buildString {
            append("应用版本：").append(version).append('\n')
            append("Android：").append(Build.VERSION.RELEASE).append("（API ").append(Build.VERSION.SDK_INT).append("）\n")
            append("共享存储权限：").append(if (managerGranted) "已授权" else "未授权").append('\n')
            append("内部共享存储：").append(if (total > 0L) "总量 ${formatSize(total)}，可用 ${formatSize(free)}" else "暂不可读取").append('\n')
            append("任务记录：").append(records.size).append(" 项；运行中 ").append(running).append("；排队中 ").append(queued).append('\n')
            append("缩略图缓存：").append(thumbCache.size()).append(" KB")
        }
        val builder = AlertDialog.Builder(this).setTitle("权限与存储诊断").setMessage(message).setPositiveButton("关闭", null)
        if (!managerGranted) builder.setNegativeButton("去授权") { _, _ -> openAllFilesAccessSettings() }
        builder.setNeutralButton("刷新诊断") { _, _ -> showStorageDiagnostics() }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_API29_READ_STORAGE_PERMISSION) return
        val granted = grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            storagePermissionPromptShown = false
            loadDirectory()
        } else {
            // Keep the Activity in its permission-required state. Calling loadDirectory()
            // from the negative button would immediately retry the same denied path and
            // leave the user with a blank/error listing instead of a stable browser screen.
            storagePermissionPromptShown = true
            showStoragePermissionRequired()
            AlertDialog.Builder(this)
                .setTitle("需要选择访问目录")
                .setMessage("Android 10 使用分区存储。未授予读取权限时，文件管理器不能直接读取共享媒体；即使授予读取权限，也不代表可访问所有任意目录。你可以通过系统 SAF 选择器授权需要浏览的文件夹。")
                .setPositiveButton("选择目录") { _, _ -> showSafTransferDialogContent() }
                .setNegativeButton("稍后再说", null)
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
        }
    }

    override fun onResume() {
        super.onResume()
        recordNavigationTrace("文件管理器 onResume", "pid=${android.os.Process.myPid()}; taskId=$taskId; path=${navigationDiagnosticLabel(current)}; displayed=${displayedListDirectoryPath?.let { navigationDiagnosticLabel(File(it)) } ?: "none"}; finishing=$isFinishing; destroyed=$isDestroyed")
        SecurityPrivacyPolicy.applyWindowSecurity(this)
        if (!pickerMode && !appLockDialogShowing && AppLockManager.isEnabled(this) && !AppLockManager.isCurrentlyUnlocked()) {
            appLockDialogShowing = true
            AppLockManager.promptVerify(this, "请输入应用锁 PIN 解锁文件管理器") {
                appLockDialogShowing = false
            }
        }
        if (!::list.isInitialized) return
        val archiveSnapshot = ArchiveTaskRuntime.currentSnapshot()
        if (archiveSnapshot.running && activeArchiveRuntimeDialog == null) {
            showArchiveRuntimeProgressDialog(archiveSnapshot.historyId)
        }
        reconnectPersistentFileTasksOnResume()
        // Check both MANAGE_EXTERNAL_STORAGE (Android 11+) and READ_EXTERNAL_STORAGE
        // (Android 10). The old API-29 early return missed permission revocation while the
        // Activity was paused, leaving stale rows visible and allowing a failed rescan.
        val grantedNow = hasDirectStorageAccess()
        val wasGranted = storageAccessGrantedOnLastResume
        storageAccessGrantedOnLastResume = grantedNow
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val promptCooled = nowMs - lastStoragePromptAtMs >= 30_000L
        when {
            grantedNow -> {
                storagePermissionPromptShown = false
                storagePermissionUserDeclined = false
                storageSettingsLaunchPending = false
                if (!wasGranted || directoryMetadataNeedsReload) {
                    directoryMetadataNeedsReload = false
                    DiagnosticLog.i("FileManagerNavigation", "storage access restored; reload path=${current.absolutePath}")
                    recordNavigationTrace("存储权限恢复", "path=${navigationDiagnosticLabel(current)}")
                    loadDirectory()
                }
            }
            storageSettingsLaunchPending -> {
                // The user returned from Android's all-files settings without granting access.
                // Re-present the explanation once, but never send them back to Settings silently.
                storageSettingsLaunchPending = false
                if (!storagePermissionUserDeclined) {
                    showStoragePermissionRequired()
                    requestStorageAccess(force = true)
                }
            }
            !grantedNow && wasGranted -> {
                DiagnosticLog.w("FileManagerNavigation", "storage access revoked; suspend path=${current.absolutePath}")
                recordNavigationTrace("存储权限被撤销", "path=${navigationDiagnosticLabel(current)}", "ERROR")
                showStoragePermissionRequired()
                if (!storagePermissionUserDeclined && promptCooled) requestStorageAccess(force = true)
            }
        }
        if (grantedNow && wasGranted && directoryMetadataNeedsReload) {
            directoryMetadataNeedsReload = false
            recordNavigationTrace("内存回收后重建目录元数据", "path=${navigationDiagnosticLabel(current)}")
            loadDirectory()
        }
        // Reattach to a paste batch after Activity recreation or process restart.
        resumePendingPasteBatch()
        if (grantedNow && thumbnailTasksTrimmedForBackground) {
            thumbnailTasksTrimmedForBackground = false
            list.post {
                if (isFinishing || isDestroyed || !::adapter.isInitialized) return@post
                val visiblePositions = (0 until list.childCount).mapNotNull { childIndex ->
                    list.getChildAdapterPosition(list.getChildAt(childIndex))
                        .takeIf { it != RecyclerView.NO_POSITION }
                }.distinct()
                visiblePositions.forEach { position -> adapter.notifyItemChanged(position) }
            }
        }
    }

    private fun directoryScrollPreferenceKey(path: String): String? {
        if (path.isBlank() || path.length > DirectoryScrollPreferencePolicy.MAX_PATH_LENGTH) return null
        val encoded = android.util.Base64.encodeToString(
            path.toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )
        return "directory_scroll_$encoded"
    }

    internal fun saveCurrentDirectoryScroll(path: String) {
        if (!::list.isInitialized || !::search.isInitialized) return
        // The adapter can briefly continue showing the previous directory while a new
        // navigation is being prepared. Never persist that old snapshot under the new path,
        // and do not let a transient search-results viewport replace the directory viewport.
        if (!DirectoryScrollSavePolicy.shouldSave(path, displayedListDirectoryPath, !search.text.isNullOrBlank())) return
        val manager = list.layoutManager as? LinearLayoutManager ?: return
        val position = manager.findFirstVisibleItemPosition()
        if (position == RecyclerView.NO_POSITION) return
        val offset = manager.findViewByPosition(position)?.top ?: 0
        // Persist the visible row identity as well as its old adapter position. Positions
        // are only hints: directory contents can change between visits and otherwise restore
        // the viewport onto an unrelated file after sorting/filtering.
        val anchorPath = adapter.snapshot().getOrNull(position)?.absolutePath
        val encodedState = DirectoryScrollStateCodec.encode(anchorPath, position, offset) ?: return
        val key = directoryScrollPreferenceKey(path) ?: return
        val update = DirectoryScrollPreferencePolicy.touch(
            key = key,
            persistedOrder = prefs.getString("directory_scroll_key_order_v2", null),
            legacyKeys = prefs.getStringSet("directory_scroll_keys", emptySet())
        ) ?: return
        val encodedOrder = DirectoryScrollPreferencePolicy.encodeOrder(update.orderedKeys) ?: return
        // Remove expired state and persist the ordered index in one editor transaction.
        // StringSet iteration order is unspecified, so it must never be used as an LRU list.
        val editor = prefs.edit().putString(key, encodedState)
            .putString("directory_scroll_key_order_v2", encodedOrder)
            .putStringSet("directory_scroll_keys", update.orderedKeys.toSet())
        update.evictedKeys.forEach(editor::remove)
        editor.apply()
    }

    internal fun restoreCurrentDirectoryScroll(path: String) {
        val key = directoryScrollPreferenceKey(path) ?: return
        val state = DirectoryScrollStateCodec.decode(prefs.getString(key, null)) ?: return
        val anchorPath = state.anchorPath
        val position = state.position
        val offset = state.offset
        if (shownFiles.isEmpty()) return
        val expectedLoadGeneration = directoryLoadGeneration
        val expectedSearchGeneration = searchGeneration
        list.post {
            // A delayed restore from an earlier visit must not override a newer navigation,
            // even if the user has returned to the same path in the meantime.
            if (isFinishing || isDestroyed || current.absolutePath != path ||
                directoryLoadGeneration != expectedLoadGeneration ||
                searchGeneration != expectedSearchGeneration || !search.text.isNullOrBlank()) return@post
            val manager = list.layoutManager as? LinearLayoutManager ?: return@post
            if (shownFiles.isNotEmpty()) {
                val anchorPosition = anchorPath?.let { wanted ->
                    shownFiles.indexOfFirst { it.absolutePath == wanted }.takeIf { it >= 0 }
                } ?: position
                manager.scrollToPositionWithOffset(anchorPosition.coerceIn(0, shownFiles.lastIndex), offset)
            }
        }
    }

    internal fun loadDirectory() {
        loadDirectoryContent()
    }


    /**
     * True only for the primary shared-storage root (e.g. /storage/emulated/0).
     * Ordinary subfolders must still compute size; mis-identifying them as root is forbidden.
     */
    internal fun invalidateFolderSizeCache(directory: File?) {
        if (directory == null) return
        val changedPrefix = directory.absolutePath.trimEnd(File.separatorChar) + File.separator
        synchronized(rowMetadataCache) {
            rowMetadataCache.snapshot().keys
                .filter { it == directory.absolutePath || it.startsWith(changedPrefix) }
                .forEach { rowMetadataCache.remove(it) }
        }
        synchronized(apkParsedCacheLock) {
            apkParsedCache.keys.filter { it.startsWith("${directory.absolutePath}|") || it.startsWith(changedPrefix) }
                .forEach { apkParsedCache.remove(it) }
        }
        FileManagerCacheHub.invalidateAfterMutation(directory)
    }

    /** Folder-size totals are intentionally not calculated during browsing.
     * Recursive traversal of large media folders competes with directory listing and thumbnails.
     * Explicit selected-size actions still use the bounded worker path below.
     */
    /** Selected-size summaries are explicit user actions, so their bounded scan yields
     * to visible thumbnail work rather than competing with normal browsing.
     */
    internal fun yieldFolderSizeToThumbnails() {
        if (thumbExecutor.activeCount <= 0 && thumbExecutor.queue.isEmpty()) return
        try {
            Thread.sleep(4L)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    internal fun updateStorageInfo() {
        // Storage totals are only useful while the pull-down panel is visible.
        // Avoid creating a new StatFs worker for every directory navigation.
        if (!storagePanelExpanded || !::storageText.isInitialized) return
        val generation = ++storageInfoGeneration
        val storagePath = Environment.getExternalStorageDirectory().absolutePath
        data class StorageSnapshot(val total: Long, val free: Long, val memoryTotal: Long, val memoryFree: Long, val folderType: String)
        // StatFs may block on emulated/removable storage. Query it away from the UI thread.
        thread(name = "fm-storage-stat", isDaemon = true) {
            val result = runCatching {
                val stat = StatFs(storagePath)
                val total = stat.totalBytes.coerceAtLeast(0L)
                val free = stat.availableBytes.coerceAtLeast(0L)
                val memory = android.app.ActivityManager.MemoryInfo()
                (getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.getMemoryInfo(memory)
                val folder = current
                val folderType = when {
                    folder.absolutePath == storagePath -> "内部存储根目录"
                    folder.absolutePath.startsWith(File(storagePath, "Android").absolutePath) -> "Android 应用数据目录"
                    folder.name.equals("Download", true) -> "下载目录"
                    folder.name.equals("DCIM", true) || folder.name.equals("Pictures", true) -> "媒体目录"
                    folder.name.equals("Movies", true) || folder.name.equals("Music", true) -> "影音目录"
                    else -> "普通文件夹"
                }
                StorageSnapshot(total, free, memory.totalMem.coerceAtLeast(0L), memory.availMem.coerceAtLeast(0L), folderType)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != storageInfoGeneration) return@runOnUiThread
                val values = result.getOrNull()
                if (values == null || values.total <= 0L) {
                    storageText.text = "存储空间：暂时无法读取\n内存信息：暂时无法读取\n文件夹类型：${if (current.absolutePath == storagePath) "内部存储根目录" else "普通文件夹"}"
                } else {
                    val fmt = { bytes: Long -> android.text.format.Formatter.formatFileSize(this, bytes) }
                    storageText.text = "存储空间：可用 ${fmt(values.free)} / 总计 ${fmt(values.total)}\n内存：可用 ${fmt(values.memoryFree)} / 总计 ${fmt(values.memoryTotal)}\n文件夹类型：${values.folderType}"
                }
            }
        }
    }

    internal fun filter(query: String) {
        val generation = ++searchGeneration
        if (query.isNotBlank() && recursiveSearch) {
            val start = current
            try {
                searchExecutor.execute {
                    val result = FileManagerRecursiveSearchEngine.search(start, query) {
                        generation != searchGeneration || Thread.currentThread().isInterrupted || isFinishing || isDestroyed
                    }
                    if (generation != searchGeneration || Thread.currentThread().isInterrupted) return@execute
                    result.metadata.forEach { (file, metadata) -> cacheMetadata(file, metadata) }
                    runOnUiThread {
                        if (generation == searchGeneration && current.absolutePath == start.absolutePath && !isFinishing && !isDestroyed) {
                            val visible = if (showHidden) result.matches else result.matches.filterNot { it.name.startsWith(".") }
                            showFiltered(visible)
                            if (result.truncated) toast("搜索结果已达到安全上限，已显示前 ${result.matches.size} 项")
                            else if (result.inaccessibleDirectories > 0) toast("部分受限目录无法读取，已显示可访问结果")
                            DiagnosticLog.i(
                                "FileManagerSearch",
                                "root=${start.absolutePath}; dirs=${result.directoriesVisited}; entries=${result.entriesVisited}; matches=${result.matches.size}; inaccessible=${result.inaccessibleDirectories}; truncated=${result.truncated}"
                            )
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // 页面关闭时不再接受搜索任务。
            }
        } else {
            // Pass the snapshot directly; name/type filtering is performed by the sort worker.
            showFiltered(if (showHidden) allFiles else allFiles.filter { !it.name.startsWith(".") }, query)
        }
    }

    private fun showFiltered(matching: List<File>, query: String = "") {
        showFilteredContent(matching, query)
    }

    /** All non-structural RecyclerView notifications are serialized outside layout. */
    private fun postAdapterUpdate(action: () -> Unit) {
        if (!::list.isInitialized || isFinishing || isDestroyed) return
        val applyUpdate = Runnable {
            if (isFinishing || isDestroyed || !::list.isInitialized) return@Runnable
            if (list.isComputingLayout) {
                list.post { postAdapterUpdate(action) }
            } else {
                action()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyUpdate.run() else list.post(applyUpdate)
    }

    private fun updateLayoutManager() {
        // Keep the first visible file identity and its pixel offset when switching modes.
        // A numeric position alone can point at another file if the snapshot changes while
        // the new LayoutManager is being installed.
        val oldManager = list.layoutManager as? LinearLayoutManager
        val anchorPosition = oldManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val anchorView = if (anchorPosition != RecyclerView.NO_POSITION)
            oldManager?.findViewByPosition(anchorPosition) else null
        val anchorOffset = anchorView?.top ?: 0
        val anchorPath = adapter.snapshot().getOrNull(anchorPosition)?.absolutePath
        val expectedPath = current.absolutePath
        val expectedLoadGeneration = directoryLoadGeneration
        val expectedSearchGeneration = searchGeneration
        list.stopScroll()
        list.layoutManager = if (grid) GridLayoutManager(this, 3) else LinearLayoutManager(this)
        val retainedSnapshot = shownFiles.toList()
        adapter = FilesAdapter()
        list.adapter = adapter
        adapter.replaceSnapshot(
            retainedSnapshot,
            expectedPath = expectedPath,
            expectedSearchGeneration = expectedSearchGeneration,
            expectedLoadGeneration = expectedLoadGeneration
        )
        if (anchorPosition != RecyclerView.NO_POSITION && retainedSnapshot.isNotEmpty()) {
            list.post {
                if (isFinishing || isDestroyed || current.absolutePath != expectedPath ||
                    directoryLoadGeneration != expectedLoadGeneration ||
                    searchGeneration != expectedSearchGeneration) return@post
                val manager = list.layoutManager as? LinearLayoutManager ?: return@post
                val restoredPosition = anchorPath?.let { wanted ->
                    shownFiles.indexOfFirst { it.absolutePath == wanted }.takeIf { it >= 0 }
                } ?: anchorPosition
                if (shownFiles.isNotEmpty()) {
                    manager.scrollToPositionWithOffset(restoredPosition.coerceIn(0, shownFiles.lastIndex), anchorOffset)
                }
            }
        }
    }

    /**
     * Decode percent-encoded UTF-8 names for display only. The underlying File path and
     * actual on-disk name are never changed, so rename/delete/open operations stay exact.
     */
    internal fun displayFileName(file: File, includeExtension: Boolean = true): String {
        val raw = if (includeExtension) file.name else file.nameWithoutExtension
        if (!FileManagerFileTypeIndex.ENCODED_FILE_NAME_PATTERN.containsMatchIn(raw)) return raw
        return runCatching {
            val decoded = java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
            if (decoded == raw || decoded.any { it == '\uFFFD' || it.isISOControl() }) raw else decoded
        }.getOrDefault(raw)
    }

    /**
     * ZArchiver-style draggable fast scroller. The thumb maps directly to RecyclerView's
     * vertical scroll metrics; while dragging, a compact preview shows the current filename
     * and item index. It is an overlay, so it never changes row width or item measurements.
     */

    internal inner class FilesAdapter : RecyclerView.Adapter<FilesAdapter.Holder>() {
        init { setHasStableIds(true) }

        // Snapshot ownership is separated from row rendering. RecyclerView may ask for
        // positions while a new directory result is being prepared, so this holder keeps
        // the last immutable list and its committed directory identity together.
        private val snapshotState = FileManagerAdapterSnapshot()
        private val items: List<File> get() = snapshotState.items
        private val committedDirectoryPath: String? get() = snapshotState.directoryPath
        fun snapshot(): List<File> = snapshotState.items
        fun snapshotDirectoryPath(): String? = snapshotState.directoryPath
        fun replaceSnapshot(
            newItems: List<File>,
            diff: DiffUtil.DiffResult? = null,
            expectedPath: String? = null,
            expectedSearchGeneration: Int? = null,
            expectedLoadGeneration: Int? = null
        ) {
            // Callers pass a completed snapshot that is never mutated after submission.
            // Retaining that reference avoids a second O(n) array copy for very large folders.
            val next = newItems
            val commit = Runnable {
                if (isFinishing || isDestroyed || !::list.isInitialized || list.adapter !== this) return@Runnable
                if (expectedPath != null && current.absolutePath != expectedPath) return@Runnable
                if (expectedSearchGeneration != null && searchGeneration != expectedSearchGeneration) return@Runnable
                if (expectedLoadGeneration != null && directoryLoadGeneration != expectedLoadGeneration) return@Runnable
                if (list.isComputingLayout) {
                    // Preserve every generation token across deferred retries. A same-path
                    // navigation can otherwise let an older snapshot commit after a newer load.
                    list.post {
                        replaceSnapshot(next, diff, expectedPath, expectedSearchGeneration, expectedLoadGeneration)
                    }
                    return@Runnable
                }
                // A reused immutable snapshot needs no adapter notification at all. In
                // particular, do not turn a cache hit into notifyDataSetChanged(), which
                // would rebind every visible row and restart avoidable thumbnail work.
                val sameSnapshot = items === next
                snapshotState.replace(next, expectedPath)
                if (!sameSnapshot) {
                    if (diff != null) diff.dispatchUpdatesTo(this) else notifyDataSetChanged()
                }
                list.post { fastScrollOverlay?.refresh() }
                val committedCount = items.size
                recordNavigationTrace("Adapter快照提交", "new=$committedCount; diff=${diff != null}; recyclerCount=${list.childCount}; path=${navigationDiagnosticLabel(current)}")
            }
            if (Looper.myLooper() == Looper.getMainLooper()) commit.run() else list.post(commit)
        }
        override fun getItemCount(): Int = items.size
        override fun getItemId(position: Int): Long = FileManagerAdapterSnapshot.stableId(items[position].absolutePath)
        inner class Holder(
            val row: LinearLayout,
            val icon: ImageView,
            val title: TextView,
            val detail: TextView,
            val date: TextView,
            val more: TextView
        ) : RecyclerView.ViewHolder(row)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val itemSizeScale = when (prefs.getInt("ui_list_item_size", 1).coerceIn(0, 2)) { 0 -> 0.88f; 2 -> 1.14f; else -> 1f }
            val fontScale = when (prefs.getInt("ui_font_size", 1).coerceIn(0, 2)) { 0 -> 0.9f; 2 -> 1.16f; else -> 1f }
            val paletteReady = ::fmPalette.isInitialized
            val views = FileManagerRowViewFactory.create(
                context = this@FileManagerActivity,
                grid = grid,
                compactView = compactView,
                itemSizeScale = itemSizeScale,
                fontScale = fontScale,
                canvasColor = if (paletteReady) fmPalette.canvas else Color.WHITE,
                surfaceColor = if (paletteReady) fmPalette.surface else Color.WHITE,
                inkColor = if (paletteReady) fmPalette.ink else color(0xFF101010),
                mutedColor = if (paletteReady) fmPalette.muted else color(0xFF4F5057),
                gridBackground = panel(if (paletteReady) fmPalette.surface else Color.WHITE, 8)
            )
            return Holder(views.row, views.icon, views.title, views.detail, views.date, views.more)
        }

        // Selection changes use a lightweight payload so RecyclerView does not redo
        // file metadata reads, icon generation, thumbnail scheduling, or folder-size work.
        override fun onBindViewHolder(h: Holder, position: Int, payloads: MutableList<Any>) {
            // These payloads only change row decoration/title text. Avoid a full bind,
            // which would repeat metadata formatting and icon/thumbnail scheduling.
            if (payloads.isNotEmpty() && payloads.all {
                    it == SELECTION_PAYLOAD || it == EXTENSION_PAYLOAD
                }) {
                val file = items.getOrNull(position) ?: return
                val isSelected = selected.contains(file)
                if (SELECTION_PAYLOAD in payloads) {
                    h.row.background = android.graphics.drawable.ColorDrawable(
                        if (isSelected) (if (::fmPalette.isInitialized) fmPalette.accentSoft else color(0xFFE6F0FF))
                        else (if (::fmPalette.isInitialized) fmPalette.canvas else color(0xFFFFFFFF))
                    )
                }
                val isDirectory = metadataForBinding(file).isDirectory
                val displayName = displayFileName(file, isDirectory || showExtensions || file.extension.isBlank())
                h.title.text = if (isSelected) "✓  $displayName" else displayName
                h.title.setTextColor(if (isSelected) (if (::fmPalette.isInitialized) fmPalette.accent else color(0xFF2468B8)) else (if (::fmPalette.isInitialized) fmPalette.ink else color(0xFF1D2939)))
                return
            }
            super.onBindViewHolder(h, position, payloads)
        }

        @androidx.media3.common.util.UnstableApi
        override fun onBindViewHolder(h: Holder, position: Int) {
            this@FileManagerActivity.bindFileManagerRow(h, position)
        }

        override fun onViewRecycled(holder: Holder) {
            // Fast scrolling can recycle a row while its secondary APK/video metadata
            // request is still waiting in a single-thread queue. Drop only queued work
            // for this path so visible rows do not wait behind off-screen items.
            cancelQueuedRowMetadataTasks(holder.row.tag as? String ?: "")
            val recycledThumbnailKey = holder.icon.tag as? String
            if (recycledThumbnailKey?.startsWith("thumb-v9|") == true) {
                cancelQueuedThumbnailTask(recycledThumbnailKey)
            }
            GlideThumbnailLoader.clear(holder.icon)
            // Invalidate the view identity while allowing already-running decodes to warm caches.
            // Without clearing this tag, a task finishing between recycle and rebind could
            // publish into an off-screen holder that still carries the old file's key.
            holder.icon.tag = null
            // Only queued work was eligible for cancellation above. A decode that has already
            // started is intentionally allowed to finish and warm the LRU/disk cache; its result
            // cannot touch this recycled holder because the view tag is invalidated below.
            holder.icon.setImageDrawable(null)
            super.onViewRecycled(holder)
        }
    }

    /** Single-file actions follow the fast, vertical context list used by professional archive managers. */
    @androidx.media3.common.util.UnstableApi
    internal fun showFileContextMenu(file: File) {
        // Classification is filename-only here. ArchiveRegistry.detect() reads the source file
        // and is deliberately deferred until the user actually opens/tests the archive.
        val metadata = metadataForBinding(file)
        val isDirectory = metadata.isDirectory
        val archive = !isDirectory && FileManagerArchiveActions.isArchiveByDisplayName(file)

        fun selectOne(action: () -> Unit) {
            selected.clear()
            selected.add(file)
            multiSelectMode = false
            updateSelectionBar()
            action()
        }

        val groups = mutableListOf<Pair<String, List<Triple<String, String, () -> Unit>>>>()
        if (returnSelectionTarget > 0 && !isDirectory) {
            groups += "选择" to listOf(
                Triple("✓", "选择并返回") {
                    selected.clear()
                    selected.add(file)
                    finishSelectionForCaller()
                }
            )
        }

        if (file.extension.equals("apk", ignoreCase = true)) {
            groups += "安装包" to listOf(
                Triple("⇧", "安装") { apkInstaller.installWithPermissionCheck(file) },
                Triple("ⓘ", "查看 APK 信息") { StorageAnalyzerTools.showApkInfoDialog(this, file) }
            )
        }

        if (archive) {
            groups += "压缩包" to listOf(
                Triple("▣", "浏览压缩包") { openArchiveDirect(file) },
                Triple("⬇", "解压到当前目录") {
                    selectOne { startArchiveExtraction(file, current, directToDirectory = true) }
                },
                Triple("⬇", "解压到 ./${file.nameWithoutExtension}/") {
                    selectOne { startArchiveExtraction(file, current, directToDirectory = false) }
                },
                Triple("…", "解压…") {
                    selectOne { chooseArchiveExtractionTarget(file) }
                },
                Triple("✓", "测试压缩包") { testArchiveForContext(file) }
            )
        } else if (!file.extension.equals("apk", ignoreCase = true)) {
            groups += (if (isDirectory) "文件夹" else "打开") to listOf(
                Triple(if (isDirectory) "📁" else "◉", if (isDirectory) "打开文件夹" else "查看 / 打开") {
                    if (isDirectory) navigateDirectoryEntry(file) else openFile(file)
                }
            )
            if (!isDirectory) {
                groups += "压缩包识别" to listOf(
                    Triple("▣", "尝试作为压缩包打开") { openArchiveDirect(file) }
                )
            }
        }

        groups += "压缩" to listOf(
            Triple("ZIP", "压缩到 *.zip") { selectOne { createZip("zip") } },
            Triple("7Z", "压缩到 *.7z") { selectOne { createZip("7z") } },
            Triple("＋", "压缩…（选择格式与参数）") { selectOne { showCompressionFormatMenu() } }
        )

        val isFavorite = prefs.getStringSet("favorites", emptySet())?.contains(file.absolutePath) == true
        groups += "文件操作" to buildList {
            add(Triple("▣", "复制") { selectOne { copySelected(false) } })
            add(Triple("✂", "剪切") { selectOne { copySelected(true) } })
            add(Triple("✎", "重命名") { selectOne { renameSelected() } })
            add(Triple("ⓘ", "属性") { selectOne { showProperties() } })
            add(Triple("➦", "分享") { selectOne { shareSelected() } })
            add(Triple("☆", if (isFavorite) "取消收藏" else "加入收藏") { toggleFavoriteFile(file) })
            if (!isDirectory && !archive && !file.name.endsWith(".parts.json", true)) {
                add(Triple("⇥", "拆分大文件") { showFileSplitDialog(file) })
            }
            if (!isDirectory && file.name.endsWith(".parts.json", true)) {
                add(Triple("⇤", "合并文件分卷") { showFileMergeDialog(file) })
            }
            add(Triple("⌫", "删除") { selectOne { deleteSelected() } })
        }

        groups += "隐私与高级工具" to listOf(
            Triple("🔒", "移入隐私保险箱") {
                PrivacyVaultHelper.moveIntoVault(this, file) { loadDirectory() }
            },
            Triple("＃", "校验值（CRC32 / MD5 / SHA-1 / SHA-256）") {
                ArchiveProDialog.showMultiHashDialog(this, file)
            },
            Triple("☠", "安全粉碎删除") {
                AlertDialog.Builder(this)
                    .setTitle("安全粉碎确认")
                    .setMessage("将对「${file.name}」执行随机覆写后永久删除，不可恢复。")
                    .setPositiveButton("粉碎删除") { _, _ ->
                        thread(name = "fm-shred") {
                            val ok = AppSecurityExtras.shredFile(file, passes = 1)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    toast(if (ok) "已完成安全粉碎删除" else "粉碎删除失败")
                                    loadDirectory()
                                }
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
            }
        )

        showZaContextActionSheet(file.name.ifBlank { file.absolutePath }, groups)
    }

    /** Bottom action list styled after ZA's one-column file/archive context sheet. */

    private fun testArchiveForContext(file: File) {
        when {
            file.extension.equals("zip", true) -> testZipIntegrity(file)
            file.extension.equals("7z", true) || FileManagerArchiveActions.isSevenZipVolume(file) ->
                promptSevenZipPassword(file) { password -> testSevenZipIntegrity(file, password) }
            file.extension.equals("rar", true) -> promptRarPasswordAndTest(file)
            FileManagerArchiveActions.isTarArchive(file) -> testTarIntegrity(file)
            else -> toast("当前格式暂不支持完整性测试")
        }
    }

    /** Multi-select actions use the same one-column action sheet as single-file ZA-style menus. */
    private fun showOperationSheet(
        title: String,
        groups: List<Pair<String, List<Triple<String, String, () -> Unit>>>>
    ) {
        showZaContextActionSheet(title, groups)
    }

    private fun toggleFavoriteFile(file: File) {
        val set = prefs.getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!set.add(file.absolutePath)) {
            set.remove(file.absolutePath)
            toast("已从收藏夹移除：${file.name}")
        } else toast("已加入收藏夹：${file.name}")
        prefs.edit().putStringSet("favorites", set).apply()
    }

    /** Three explicit extraction targets: merge into current/chosen directory, or create an archive-named folder. */
    private fun chooseArchiveExtractionTarget(file: File) {
        val options = arrayOf("解压到当前目录", "选择目标目录…", "新建同名文件夹")
        AlertDialog.Builder(this)
            .setTitle("选择解压方式")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startArchiveExtraction(file, current, directToDirectory = true)
                    1 -> chooseArchiveDestination(file, current, onChosen = { base ->
                        startArchiveExtraction(file, base, directToDirectory = true)
                    })
                    2 -> startArchiveExtraction(file, current, directToDirectory = false)
                }
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun startArchiveExtraction(file: File, base: File, directToDirectory: Boolean) {
        if (!base.isDirectory || !base.canWrite() || java.nio.file.Files.isSymbolicLink(base.toPath())) {
            return toast("解压目标目录不可写或不安全：${base.path}")
        }
        val ext = if (FileManagerArchiveActions.isSevenZipVolume(file)) "7z" else file.extension.lowercase(Locale.ROOT)
        when {
            FileManagerArchiveActions.isTarArchive(file) -> extractTar(file, base, directToDirectory = directToDirectory)
            ext == "zip" -> withZipPassword(file) { password ->
                val destination = if (directToDirectory) createArchiveExtractionStage(base, file)
                    else File(base, file.nameWithoutExtension)
                enqueueZipExtraction(file, destination, password, null, if (directToDirectory) base else null)
            }
            ext == "7z" -> promptSevenZipPassword(file) { password ->
                val destination = if (directToDirectory) createArchiveExtractionStage(base, file)
                    else File(base, file.nameWithoutExtension)
                enqueueSevenZipExtraction(file, destination, password, null, if (directToDirectory) base else null)
            }
            ext == "rar" -> promptRarPasswordForTarget(file, base, directToDirectory)
            else -> toast("暂不支持此压缩格式")
        }
    }

    private fun promptRarPasswordForTarget(file: File, base: File, directToDirectory: Boolean) {
        val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            hint = "无密码请留空"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("解压 RAR")
            .setMessage("支持常见 RAR/RAR5、加密条目和分卷（需要同目录中的后续分卷）。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始解压") { _, _ ->
                val password = input.text.toString()
                input.text?.clear()
                extractRar(file, password, baseDirectory = base, directToDirectory = directToDirectory)
            }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun createArchiveExtractionStage(base: File, archive: File): File {
        if (!base.isDirectory || !base.canWrite()) throw IOException("解压目标目录不可写：${base.path}")
        return File(base, ".${archive.name}.extracting-${java.util.UUID.randomUUID()}")
    }

    /** Publishes staged top-level entries without overwriting existing files; collisions get a numbered name. */
    private fun publishArchiveExtractionStage(stage: File, targetDirectory: File): Int =
        ArchiveExtractionPublisher.publish(stage, targetDirectory)

    /** Shared directory picker for archive extraction; the chosen folder is the parent of the archive-named output. */
    private fun chooseArchiveDestination(
        archive: File,
        initial: File,
        onChosen: (File) -> Unit,
        onCancelled: () -> Unit = {}
    ) {
        val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
        fun showAt(directory: File) {
            val safe = runCatching { directory.canonicalFile }.getOrDefault(storageRoot)
            if (safe.path != storageRoot.path && !safe.path.startsWith(storageRoot.path + File.separator))
                return toast("不能选择共享存储范围之外的目录")
            val dirs = ArrayList<File>()
            runCatching {
                java.nio.file.Files.newDirectoryStream(safe.toPath()).use { stream ->
                    for (path in stream) {
                        val child = path.toFile()
                        if (!java.nio.file.Files.isSymbolicLink(path) && child.isDirectory && !child.isHidden) dirs += child
                    }
                }
            }
            dirs.sortBy { it.name.lowercase(Locale.ROOT) }
            val labels = arrayListOf("📁 选择当前目录：${safe.name.ifBlank { "内部存储" }}", "⬆ 返回上一级")
            dirs.forEach { labels.add("📁 ${it.name}") }
            val formatLabel = if (FileManagerArchiveActions.isSevenZipVolume(archive)) "7Z" else archive.extension.uppercase(Locale.ROOT)
            val dialog = AlertDialog.Builder(this).setTitle("选择 $formatLabel 解压位置\n${safe.absolutePath}")
                .setItems(labels.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> onChosen(safe)
                        1 -> {
                            val parent = safe.parentFile?.canonicalFile
                            if (parent != null && (parent.path == storageRoot.path || parent.path.startsWith(storageRoot.path + File.separator))) showAt(parent)
                            else toast("已经到达存储根目录")
                        }
                        else -> showAt(dirs[which - 2])
                    }
                }.setNegativeButton("取消", null).create()
            dialog.setOnCancelListener { onCancelled() }
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { onCancelled(); dialog.dismiss() }
            }
            dialog.show()
        }
        showAt(initial)
    }

    /** All entry points use the same format-aware archive dialog and foreground queue. */
    internal fun showCompressionFormatMenu() {
        if (selected.isEmpty()) return toast("请先选择要压缩的文件或文件夹")
        com.example.videostego.ui.fm.ArchiveCreateSheet.show(this, selected.size) { presetId ->
            when (presetId) {
                0 -> createZip()
                1 -> createSevenZip()
                2 -> createTarArchive(PersistentFileTaskWorker.FORMAT_TAR)
                3 -> createTarArchive(PersistentFileTaskWorker.FORMAT_TAR_GZIP)
                4 -> createTarArchive(PersistentFileTaskWorker.FORMAT_TAR_BZIP2)
                5 -> createTarArchive(PersistentFileTaskWorker.FORMAT_TAR_XZ)
            }
        }
    }

    private fun createTarArchive(format: String, suggestedName: String = "") {
        // TAR variants deliberately share the exact same validated creation sheet as ZIP/7Z.
        // This keeps naming, destination, overwrite checks and task submission consistent.
        createZipContent(forcedFormat = format)
    }


    private fun isAudioFile(file: File): Boolean = file.extension.lowercase(Locale.ROOT) in FileManagerFileTypeIndex.AUDIO_FILE_EXTENSIONS

    /** Type-specific thumbnail gates are evaluated on the UI thread; decoding remains on thumbExecutor. */
    internal fun shouldUseThumbnail(file: File, isDirectory: Boolean): Boolean {
        if (!showThumbnails || isDirectory) return false
        return when {
            isImage(file) -> true
            isVideo(file) -> prefs.getBoolean("video_thumbnails", true)
            file.extension.equals("pdf", true) -> prefs.getBoolean("pdf_thumbnails", true)
            isAudioFile(file) -> prefs.getBoolean("audio_album_art", true)
            file.extension.equals("apk", true) -> prefs.getBoolean("apk_icons", true)
            else -> false
        }
    }

    /** Uses Android SDK thumbnail providers only: no added third-party dependency. */
    internal fun decodeConfiguredThumbnail(file: File): Bitmap? = when {
        isImage(file) -> decodeThumbnail(file)
        isVideo(file) -> videoThumbnail(file)
        file.extension.equals("pdf", true) -> FileManagerMediaThumbnailDecoder.decodePdf(file)
        isAudioFile(file) -> FileManagerMediaThumbnailDecoder.decodeAudioArtwork(file)
        file.extension.equals("apk", true) -> decodeApkIcon(file)
        else -> null
    }

    private fun apkMetadataKey(file: File, metadata: FileRowMetadata): String =
        "${file.absolutePath}|${metadata.length}|${metadata.modified}"

    /**
     * Directory entries returned by Shizuku use `stat -c %Y`, whose timestamp
     * precision is one second. Do not reject an unchanged APK merely because
     * File.lastModified() exposes the millisecond remainder. Keep exact matching
     * for millisecond-precision metadata and allow same-second matching only when
     * the captured directory timestamp is explicitly second-aligned.
     */
    private fun isApkSourceSnapshotCurrent(file: File, expectedLength: Long, expectedModified: Long): Boolean {
        if (!file.isFile || file.length() != expectedLength) return false
        val actualModified = file.lastModified()
        if (actualModified == expectedModified) return true
        return expectedModified > 0L && expectedModified % 1000L == 0L &&
            actualModified / 1000L == expectedModified / 1000L
    }

    internal fun scheduleApkDisplayMetadata(
        file: File,
        metadata: FileRowMetadata,
        holder: FilesAdapter.Holder,
        baseDetail: String
    ) {
        val key = apkMetadataKey(file, metadata)
        val iconKey = "thumb-v9|${file.absolutePath}|${metadata.modified}|${metadata.length}"
        fun publish(parsed: ApkParsedInfo) {
            if (DiagnosticCenter.isApkIconTraceEnabled(this)) {
                DiagnosticCenter.record(this, "图标", "APK 图标发布检查", "file=${file.name}; keyMatched=${holder.icon.tag == iconKey}; rowMatched=${holder.row.tag == file.absolutePath}; parsed=true")
            }
            val position = holder.bindingAdapterPosition
            if (!isFinishing && !isDestroyed &&
                holder.row.tag == file.absolutePath &&
                holder.icon.tag == iconKey &&
                position != RecyclerView.NO_POSITION &&
                shownFiles.getOrNull(position) == file) {
                val prefix = baseDetail.takeIf { it.isNotBlank() }
                holder.detail.text = listOfNotNull(
                    prefix,
                    "${parsed.metadata.appName} · ${parsed.metadata.versionName}",
                    parsed.metadata.packageName
                ).joinToString("  ·  ")
                // Metadata parsing already produced the APK icon. Publish that same bitmap
                // into the thumbnail LRU so the icon row does not wait for a second decode job.
                thumbCache.put(iconKey, parsed.icon)
                if (holder.icon.tag == iconKey && !parsed.icon.isRecycled) {
                    GlideThumbnailLoader.clear(holder.icon)
                    holder.icon.scaleType = ImageView.ScaleType.FIT_CENTER
                    holder.icon.setPadding(dp(4), dp(4), dp(4), dp(4))
                    holder.icon.setImageBitmap(parsed.icon)
                    if (DiagnosticCenter.isApkIconTraceEnabled(this)) DiagnosticCenter.record(this, "图标", "APK 真实图标已显示", "file=${file.name}; cache=parsed")
                } else if (DiagnosticCenter.isApkIconTraceEnabled(this)) {
                    DiagnosticCenter.record(this, "图标", "APK 图标发布跳过", "file=${file.name}; reason=ImageView 标识不匹配或位图已回收", severity = "WARN")
                }
            } else if (DiagnosticCenter.isApkIconTraceEnabled(this)) {
                DiagnosticCenter.record(this, "图标", "APK 行绑定已变化", "file=${file.name}; reason=RecyclerView holder 已复用", severity = "WARN")
            }
        }
        val cached = synchronized(apkParsedCacheLock) { apkParsedCache[key] }
        if (cached != null) {
            if (DiagnosticCenter.isApkIconTraceEnabled(this)) DiagnosticCenter.record(this, "图标", "APK 图标缓存命中", "file=${file.name}")
            publish(cached)
            return
        }
        if (!apkMetadataJobs.add(key)) {
            if (DiagnosticCenter.isApkIconTraceEnabled(this)) DiagnosticCenter.record(this, "图标", "APK 解析任务已存在", "file=${file.name}")
            return
        }
        visibleApkMetadataTasks.add(key)
        if (DiagnosticCenter.isApkIconTraceEnabled(this)) DiagnosticCenter.record(this, "图标", "APK 解析任务已提交", "file=${file.name}; size=${metadata.length}")
        val apkQueuedAt = android.os.SystemClock.elapsedRealtime()
        lateinit var task: java.util.concurrent.FutureTask<Unit>
        task = object : java.util.concurrent.FutureTask<Unit>({
            val apkParseStartedAt = android.os.SystemClock.elapsedRealtime()
            val apkQueueWaitMs = (apkParseStartedAt - apkQueuedAt).coerceAtLeast(0L)
            val traceApk = DiagnosticCenter.isApkIconTraceEnabled(this@FileManagerActivity)
            if (traceApk) DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 解析任务开始",
                "file=${file.name}; size=${metadata.length}; queueWaitMs=$apkQueueWaitMs; queueRemaining=${apkMetadataExecutor.queue.size}")
            try {
                val sourceMatchesBeforeParse = !Thread.currentThread().isInterrupted &&
                    isApkSourceSnapshotCurrent(file, metadata.length, metadata.modified)
                if (sourceMatchesBeforeParse) {
                    if (traceApk) DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 解析器调用前",
                        "file=${file.name}; parser=PackageManager.getPackageArchiveInfo; size=${metadata.length}")
                    val parsed = loadApkParsedInfo(file)
                    val parseElapsedMs = android.os.SystemClock.elapsedRealtime() - apkParseStartedAt
                    if (traceApk) DiagnosticCenter.record(this@FileManagerActivity, "图标", if (parsed == null) "APK 解析失败" else "APK 解析成功",
                        "file=${file.name}; size=${metadata.length}; queueWaitMs=$apkQueueWaitMs; parseElapsedMs=$parseElapsedMs; bitmap=${parsed?.icon?.width ?: 0}x${parsed?.icon?.height ?: 0}",
                        severity = if (parsed == null) "WARN" else "INFO")
                    val sourceMatchesAfterParse = !task.isCancelled &&
                        !Thread.currentThread().isInterrupted &&
                        isApkSourceSnapshotCurrent(file, metadata.length, metadata.modified)
                    if (parsed != null && sourceMatchesAfterParse) {
                        if (traceApk) DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 图标等待主线程发布",
                            "file=${file.name}; cancelled=${task.isCancelled}; sourceStable=true")
                        runOnUiThread {
                            if (!task.isCancelled) publish(parsed)
                            else if (traceApk) DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 图标主线程发布取消", "file=${file.name}; reason=task_cancelled", severity = "WARN")
                        }
                    } else if (traceApk) {
                        DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 解析结果未发布",
                            "file=${file.name}; parsed=${parsed != null}; cancelled=${task.isCancelled}; interrupted=${Thread.currentThread().isInterrupted}; sourceStable=${isApkSourceSnapshotCurrent(file, metadata.length, metadata.modified)}", severity = "WARN")
                    }
                } else if (traceApk) {
                    DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 解析前源文件校验失败",
                        "file=${file.name}; exists=${file.isFile}; expected=${metadata.length}/${metadata.modified}; actual=${file.length()}/${file.lastModified()}; interrupted=${Thread.currentThread().isInterrupted}", severity = "WARN")
                }
            } catch (error: Exception) {
                if (DiagnosticCenter.isApkIconTraceEnabled(this@FileManagerActivity)) {
                    DiagnosticCenter.record(this@FileManagerActivity, "图标", "APK 解析任务异常",
                        "file=${file.name}; queueWaitMs=$apkQueueWaitMs; elapsedMs=${android.os.SystemClock.elapsedRealtime() - apkParseStartedAt}",
                        error, "WARN")
                }
                // Damaged/unsupported APKs keep the normal APK type label and icon fallback.
            }
        }) {
            override fun done() {
                apkMetadataJobs.remove(key)
                apkMetadataTasks.remove(key, this)
                visibleApkMetadataTasks.remove(key)
                if (DiagnosticCenter.isApkIconTraceEnabled(this@FileManagerActivity)) {
                    DiagnosticCenter.record(this@FileManagerActivity, "图标",
                        if (isCancelled) "APK 解析任务已取消" else "APK 解析任务执行结束",
                        "file=${file.name}; cancelled=$isCancelled; done=$isDone; queueRemaining=${apkMetadataExecutor.queue.size}",
                        severity = if (isCancelled) "WARN" else "INFO")
                }
            }
        }
        apkMetadataTasks[key] = task
        try { apkMetadataExecutor.execute(task) }
        catch (error: java.util.concurrent.RejectedExecutionException) {
            if (DiagnosticCenter.isApkIconTraceEnabled(this)) DiagnosticCenter.record(this, "图标", "APK 解析队列拒绝任务", "file=${file.name}; queue=${apkMetadataExecutor.queue.size}", error, "WARN")
            task.cancel(false)
        }
    }

    private fun loadApkParsedInfo(file: File): ApkParsedInfo? {
        if (Thread.currentThread().isInterrupted || !file.isFile) return null
        val length = file.length()
        val modified = file.lastModified()
        val key = "${file.absolutePath}|$length|$modified"
        val cached = synchronized(apkParsedCacheLock) {
            apkParsedCache[key].also {
                apkParsedCache.keys.filter { oldKey -> oldKey.startsWith("${file.absolutePath}|") && oldKey != key }
                    .forEach { oldKey -> apkParsedCache.remove(oldKey) }
            }
        }
        if (cached != null) return cached

        // Keep the cache lock out of PackageManager parsing and bitmap rendering. The
        // in-flight FutureTask coalesces concurrent icon/metadata requests without making
        // RecyclerView binding or memory-trim callbacks wait behind a slow APK parse.
        val created = java.util.concurrent.FutureTask<ApkParsedInfo?> {
            parseApkParsedInfoUncached(file, length, modified)
        }
        val existing = apkParsedInFlight.putIfAbsent(key, created)
        val task = existing ?: created
        if (existing == null) created.run()
        val parsed = try {
            task.get()
        } catch (_: java.util.concurrent.CancellationException) {
            null
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } finally {
            if (existing == null) apkParsedInFlight.remove(key, created)
        }
        if (parsed == null || Thread.currentThread().isInterrupted) return null
        return synchronized(apkParsedCacheLock) {
            apkParsedCache[key] ?: parsed.also {
                apkParsedCache[key] = it
                trimApkParsedCacheLocked()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun parseApkParsedInfoUncached(file: File, length: Long, modified: Long): ApkParsedInfo? {
        if (Thread.currentThread().isInterrupted || !file.isFile ||
            file.length() != length || file.lastModified() != modified) return null
        val archiveFlags = android.content.pm.PackageManager.GET_ACTIVITIES or
            android.content.pm.PackageManager.GET_META_DATA
        val parserStartedAt = android.os.SystemClock.elapsedRealtime()
        val traceApk = DiagnosticCenter.isApkIconTraceEnabled(this)
        val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageArchiveInfo(
                file.absolutePath,
                android.content.pm.PackageManager.PackageInfoFlags.of(archiveFlags.toLong())
            )
        } else {
            packageManager.getPackageArchiveInfo(file.absolutePath, archiveFlags)
        }
        if (traceApk) DiagnosticCenter.record(this, "图标", if (packageInfo == null) "APK 包信息解析返回空" else "APK 包信息解析完成",
            "file=${file.name}; elapsedMs=${android.os.SystemClock.elapsedRealtime() - parserStartedAt}; package=${packageInfo?.packageName.orEmpty()}",
            severity = if (packageInfo == null) "WARN" else "INFO")
        packageInfo ?: return null
        if (Thread.currentThread().isInterrupted) return null
        val appInfo = packageInfo.applicationInfo
        if (appInfo == null) {
            if (traceApk) DiagnosticCenter.record(this, "图标", "APK 缺少 ApplicationInfo", "file=${file.name}; package=${packageInfo.packageName}", severity = "WARN")
            return null
        }
        appInfo.sourceDir = file.absolutePath
        appInfo.publicSourceDir = file.absolutePath
        val appName = runCatching { appInfo.loadLabel(packageManager).toString() }
            .getOrDefault(file.nameWithoutExtension).ifBlank { file.nameWithoutExtension }
        val archiveResources = runCatching { packageManager.getResourcesForApplication(appInfo) }.getOrNull()
        val activityWithIcon = packageInfo.activities?.firstOrNull { it.icon != 0 }
        val declaredIconResource = appInfo.icon.takeIf { it != 0 } ?: activityWithIcon?.icon
        val resourceDrawable = declaredIconResource?.let { resourceId ->
            runCatching { archiveResources?.getDrawable(resourceId, null) }.getOrNull()
        }
        // ActivityInfo.loadIcon() resolves activity-specific/adaptive icons in APKs whose
        // application-level icon is absent or only a generic placeholder.
        val activityDrawable = activityWithIcon?.let { activity ->
            runCatching {
                activity.applicationInfo?.sourceDir = file.absolutePath
                activity.applicationInfo?.publicSourceDir = file.absolutePath
                activity.loadIcon(packageManager)
            }.getOrNull()
        }
        val unbadgedDrawable = runCatching { appInfo.loadUnbadgedIcon(packageManager) }.getOrNull()
        val appDrawable = runCatching { appInfo.loadIcon(packageManager) }.getOrNull()
        val drawableSource = when {
            resourceDrawable != null -> "application_resource"
            activityDrawable != null -> "activity_resource"
            unbadgedDrawable != null -> "application_unbadged"
            appDrawable != null -> "application_icon"
            else -> "system_default"
        }
        val drawable = resourceDrawable ?: activityDrawable ?: unbadgedDrawable
            ?: appDrawable ?: packageManager.defaultActivityIcon
        if (traceApk) DiagnosticCenter.record(this, "图标", "APK 图标 Drawable 已解析",
            "file=${file.name}; appIcon=${appInfo.icon}; activityIcon=${activityWithIcon?.icon ?: 0}; source=$drawableSource; intrinsic=${drawable.intrinsicWidth}x${drawable.intrinsicHeight}")
        val width = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(256) ?: 96
        val height = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(256) ?: 96
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        if (Thread.currentThread().isInterrupted || !file.isFile ||
            file.length() != length || file.lastModified() != modified) {
            bitmap.recycle()
            return null
        }
        if (traceApk) DiagnosticCenter.record(this, "图标", "APK 图标 Bitmap 已生成",
            "file=${file.name}; bitmap=${bitmap.width}x${bitmap.height}; source=$drawableSource")
        return ApkParsedInfo(
            ApkDisplayMetadata(
                appName,
                packageInfo.packageName.orEmpty().ifBlank { "包名未知" },
                packageInfo.versionName.orEmpty().ifBlank { "版本未知" }
            ),
            bitmap
        )
    }

    private fun decodeApkIcon(file: File): Bitmap? = loadApkParsedInfo(file)?.icon

    private fun decodeThumbnail(f: File): Bitmap? = FileThumbnailDecoder.image(f, 360, 360)

    private fun videoThumbnail(f: File): Bitmap? = FileThumbnailDecoder.video(f, 360, 360, applicationContext)


    internal fun toggleSelected(file: File) {
        if (!selected.add(file)) selected.remove(file)
        if (!pickerMode && returnSelectionTarget <= 0) multiSelectMode = selected.isNotEmpty()
        val position = shownFiles.indexOf(file)
        if (position >= 0) postAdapterUpdate { adapter.notifyItemChanged(position, SELECTION_PAYLOAD) }
        updateSelectionBar()
    }

    internal fun updateMultiSelectMode(enabled: Boolean) {
        if (pickerMode || returnSelectionTarget > 0) return
        multiSelectMode = enabled
        if (!enabled) selected.clear()
        notifySelectionRowsChanged()
        updateSelectionBar()
        if (enabled) toast("已进入多选模式，点击文件或图标选择")
    }

    internal fun clearSelection() {
        selected.clear()
        multiSelectMode = false
        notifySelectionRowsChanged()
        updateSelectionBar()
    }

    internal fun updateSelectionBar() {
        multiSelectButton?.text = if (multiSelectMode) "✓" else "☑"
        multiSelectButton?.contentDescription = if (multiSelectMode) "退出多选模式" else "进入多选模式"
        multiSelectButton?.isSelected = multiSelectMode
        // Normal browsing no longer reserves a cramped horizontal action rail.
        // Selection commands are opened from the dedicated grid shortcut in the toolbar.
        val showPickerActions = !pickerMode && returnSelectionTarget > 0 && selected.isNotEmpty()
        selectionBar.visibility = if (showPickerActions) View.VISIBLE else View.GONE
        (selectionBar.parent as? View)?.visibility = if (showPickerActions) View.VISIBLE else View.GONE
        selectionQuickButton?.visibility = if (!pickerMode && returnSelectionTarget <= 0 && multiSelectMode) View.VISIBLE else View.GONE
        fabButton?.visibility = if (pickerMode || showPickerActions || !ZArchiverTheme.isFabEnabled(this)) View.GONE else View.VISIBLE
        val allVisibleSelected = shownFiles.isNotEmpty() && shownFiles.all { selected.contains(it) }
        selectionBar.findViewWithTag<TextView>("selection_action_全选")?.text =
            if (allVisibleSelected) "取消全选" else "全选"
        // Selection summaries are refreshed during directory navigation. Do not call
        // exists()/isFile()/isDirectory()/length() here: each can issue filesystem I/O
        // on the UI thread, especially painful when a large cross-folder selection exists.
        // Directory enumeration has already populated this bounded metadata snapshot.
        var selectedFileCount = 0
        var selectedFolders = 0
        var selectedUnknownCount = 0
        var selectedBytes = 0L
        for (file in selected) {
            val metadata = metadataForBinding(file)
            when {
                metadata.isDirectory -> selectedFolders++
                metadata.isRegularFile -> {
                    selectedFileCount++
                    selectedBytes = FileManagerFileMetrics.measureSizeSaturated(selectedBytes, metadata.length)
                }
                else -> selectedUnknownCount++
            }
        }
        // Metadata for an older selection may have left the bounded LRU. Keep the
        // action available in that case; the final operation performs its own validation.
        val selectableFileCount = selectedFileCount + selectedUnknownCount
        if (::selectionSummaryView.isInitialized) {
            selectionSummaryView.text = if (returnSelectionTarget > 0) {
                "已选 ${selected.size} 项\n点“确认选择”返回"
            } else {
                "已选 ${selected.size} 项\n${selectedFileCount + selectedUnknownCount} 文件 · $selectedFolders 文件夹"
            }
            selectionSummaryView.contentDescription = "已选择 ${selected.size} 项，文件 $selectedFileCount 个，文件夹 $selectedFolders 个，文件总大小 ${formatSize(selectedBytes)}"
        }
        pickerConfirmButton?.text = when (returnSelectionTarget) {
            2 -> if (selectableFileCount == 0) "选好并隐藏（0）" else "选好并隐藏 ${selectableFileCount} 项"
            3 -> if (selectableFileCount == 0) "选好并提取（0）" else "选好并提取 ${selectableFileCount} 项"
            else -> if (selectableFileCount == 0) "选择已选文件（0）" else "确认 ${selectableFileCount} 项 · ${formatSize(selectedBytes)}"
        }
        pickerConfirmButton?.isEnabled = selectableFileCount > 0
        if (::summaryText.isInitialized) {
            val selectionSummary = if (selected.isNotEmpty()) " · 已选 ${selected.size} 项" else ""
            summaryText.text = "${shownFiles.size} 项  ·  文件 $shownRegularFileCount  ·  文件夹 $shownFolderCount$selectionSummary"
        }
    }

    internal fun finishSelectionForCaller() {
        if (returnSelectionTarget <= 0) return
        val chosen = selected.filter { it.exists() && it.isFile && it.canRead() }
        if (chosen.isEmpty()) return toast("请先选择可读取的文件")
        val result = Intent().putStringArrayListExtra("selected_paths", ArrayList(chosen.map { it.absolutePath }))
            .putExtra("return_selection_target", returnSelectionTarget)
        setResult(RESULT_OK, result)
        finish()
    }

    internal fun finishPickerSelection() {
        if (!pickerMode) return
        val chosen = selected.filter { it.exists() && it.isFile && it.canRead() }
        if (chosen.isEmpty()) return toast("请先选择可读取的文件")
        if (!pickerAllowMultiple && chosen.size > 1) return toast("当前仅允许选择一个文件")
        val result = Intent().putStringArrayListExtra("selected_paths", ArrayList(chosen.map { it.absolutePath }))
            .putExtra("return_selection_target", returnSelectionTarget)
            .putExtra("quick_batch_action", returnSelectionTarget == 2 || returnSelectionTarget == 3)
        setResult(RESULT_OK, result)
        finish()
    }
    internal fun selectAll() {
        if (shownFiles.isEmpty()) return
        val allVisibleSelected = shownFiles.all { selected.contains(it) }
        if (allVisibleSelected) shownFiles.forEach { selected.remove(it) }
        else selected.addAll(shownFiles)
        if (!pickerMode && returnSelectionTarget <= 0) multiSelectMode = selected.isNotEmpty()
        notifySelectionRowsChanged()
        updateSelectionBar()
    }
    internal fun invertSelection() {
        shownFiles.forEach { file -> if (!selected.add(file)) selected.remove(file) }
        if (!pickerMode && returnSelectionTarget <= 0) multiSelectMode = selected.isNotEmpty()
        notifySelectionRowsChanged()
        updateSelectionBar()
    }

    // A payload refreshes only the selection background on currently attached rows.
    // It avoids a full bind of every file when selecting all / inverting a large list.
    internal fun notifySelectionRowsChanged() {
        if (shownFiles.isNotEmpty()) {
            postAdapterUpdate { adapter.notifyItemRangeChanged(0, adapter.itemCount, SELECTION_PAYLOAD) }
        }
    }

    @androidx.media3.common.util.UnstableApi
    internal fun showMainMenu() {
        val anchor = mainMenuAnchor ?: return
        val popup = android.widget.PopupMenu(this, anchor)
        val selectItem = popup.menu.add(0, 1, 0, if (multiSelectMode) "取消多选" else "多选")
            .setIcon(android.R.drawable.checkbox_on_background)
        val create = popup.menu.addSubMenu(0, 2, 1, "创建")
        create.item.setIcon(android.R.drawable.ic_menu_add)
        create.add(0, 21, 0, "文件夹").setIcon(android.R.drawable.ic_menu_add)
        create.add(0, 22, 1, "文本文件").setIcon(android.R.drawable.ic_menu_edit)
        create.add(0, 23, 2, "压缩包…").setIcon(android.R.drawable.ic_menu_save)
        val refreshItem = popup.menu.add(0, 6, 2, "刷新当前目录").setIcon(android.R.drawable.ic_popup_sync)
        val jumpItem = popup.menu.add(0, 8, 3, "转到路径…").setIcon(android.R.drawable.ic_menu_directions)
        val sizeItem = popup.menu.add(0, 9, 4, "统计选中大小").setIcon(android.R.drawable.ic_menu_info_details)
        val favoritesItem = popup.menu.add(0, 7, 5, "收藏夹").setIcon(android.R.drawable.btn_star_big_on)
        val settingsItem = popup.menu.add(0, 3, 6, "设置").setIcon(android.R.drawable.ic_menu_preferences)
        val aboutItem = popup.menu.add(0, 4, 7, "关于").setIcon(android.R.drawable.ic_menu_info_details)
        val exitItem = popup.menu.add(0, 5, 8, "退出").setIcon(android.R.drawable.ic_lock_power_off)
        val moreToolsItem = popup.menu.add(0, 10, 9, "更多文件工具…").setIcon(android.R.drawable.ic_menu_manage)
        val storageAnalysisItem = popup.menu.add(0, 11, 10, "存储分析与清理…").setIcon(android.R.drawable.ic_menu_info_details)
        // Android's PopupMenu hides item icons by default; force display to match the
        // reference menu, while retaining the native submenu and touch behaviour.
        runCatching {
            val method = popup.javaClass.getDeclaredMethod("setForceShowIcon", Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(popup, true)
        }
        listOf(selectItem, refreshItem, jumpItem, sizeItem, favoritesItem, settingsItem, aboutItem, exitItem, moreToolsItem, storageAnalysisItem).forEach { it.isEnabled = true }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    updateMultiSelectMode(!multiSelectMode)
                    true
                }
                21 -> { createFolder(); true }
                22 -> { createTextFile(); true }
                23 -> { showCompressionFormatMenu(); true }
                6 -> { loadDirectory(); true }
                8 -> { jumpToPathDialog(); true }
                9 -> { showSelectedSizeSummary(); true }
                7 -> { showFavorites(); true }
                3 -> { showSettings(); true }
                4 -> { showAboutDialog(); true }
                5 -> { confirmExitFileManager(); true }
                10 -> { showMoreMenu(); true }
                11 -> { showStorageAnalyzerMenu(); true }
                else -> false
            }
        }
        popup.show()
    }

    /** Explicit menu exit is separate from system Back and requires confirmation. */
    private fun confirmExitFileManager() {
        AlertDialog.Builder(this)
            .setTitle("退出文件管理")
            .setMessage("确定关闭文件管理器并返回上一个页面吗？")
            .setNegativeButton("继续浏览", null)
            .setPositiveButton("退出") { _, _ ->
                if (pickerMode || returnSelectionTarget > 0) setResult(RESULT_CANCELED)
                finish()
            }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    internal fun showViewMenu() {
        val palette = if (::fmPalette.isInitialized) fmPalette else ZArchiverTheme.current(this)
        val panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(10), dp(13), dp(12))
            background = panel(palette.surface, 6)
            elevation = dp(12).toFloat()
        }
        fun heading(text: String) = TextView(this).apply {
            this.text = text; textSize = 17f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(palette.ink); setPadding(dp(2), dp(3), 0, dp(7))
        }
        fun makeChoice(glyph: String, title: String, selectedChoice: Boolean, click: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(4)); minimumHeight = dp(76)
                background = panel(if (selectedChoice) palette.accentSoft else palette.surfaceRaised, 7)
                addView(TextView(this@FileManagerActivity).apply {
                    text = glyph; textSize = 25f; gravity = Gravity.CENTER
                    setTextColor(palette.accent); includeFontPadding = false
                }, LinearLayout.LayoutParams(-1, dp(36)))
                addView(TextView(this@FileManagerActivity).apply {
                    text = title; textSize = 12f; gravity = Gravity.CENTER
                    setTextColor(palette.ink); setTypeface(null, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(-1, dp(25)))
                isClickable = true; isFocusable = true; setOnClickListener { click() }
            }
        }
        panelView.addView(heading("查看"))
        val viewRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        lateinit var popup: android.widget.PopupWindow
        val modes = listOf(
            Triple("▤", "详细", !grid && !compactView),
            Triple("≡", "紧凑", !grid && compactView),
            Triple("▦", "网格", grid)
        )
        modes.forEachIndexed { index, item ->
            val choice = makeChoice(item.first, item.second, item.third) {
                grid = index == 2
                compactView = index == 1
                prefs.edit().putBoolean("grid", grid).putBoolean("compact_view", compactView).apply()
                updateLayoutManager()
                popup.dismiss()
            }
            viewRow.addView(choice, LinearLayout.LayoutParams(0, dp(78), 1f).apply {
                if (index > 0) leftMargin = dp(3)
                if (index < 3) rightMargin = dp(3)
            })
        }
        val hiddenChoice = makeChoice("◧", "隐藏", showHidden) {
            showHidden = !showHidden
            prefs.edit().putBoolean("show_hidden", showHidden).apply()
            loadDirectory()
            popup.dismiss()
        }
        viewRow.addView(hiddenChoice, LinearLayout.LayoutParams(0, dp(78), 1f).apply { leftMargin = dp(3) })
        panelView.addView(viewRow)
        panelView.addView(heading("排序").apply { setPadding(dp(2), dp(10), 0, dp(6)) })
        val sortRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val sorts = listOf("AŽ" to "名称", "☰" to "大小", "▣" to "日期", "▤" to "类型")
        sorts.forEachIndexed { index, pair ->
            sortRow.addView(makeChoice(pair.first, pair.second, sortMode == when (index) { 0 -> 0; 1 -> 2; 2 -> 1; else -> 3 }) {
                sortMode = when (index) { 0 -> 0; 1 -> 2; 2 -> 1; else -> 3 }
                prefs.edit().putInt("sort_mode", sortMode).apply()
                filter(search.text?.toString().orEmpty())
                popup.dismiss()
            }, LinearLayout.LayoutParams(0, dp(72), 1f).apply {
                if (index > 0) leftMargin = dp(2)
                if (index < 3) rightMargin = dp(2)
            })
        }
        panelView.addView(sortRow)
        val direction = TextView(this).apply {
            text = if (descending) "↓  降序" else "↑  升序"
            textSize = 13f; setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER; setTextColor(palette.ink)
            background = panel(palette.accentSoft, 7)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener {
                descending = !descending
                prefs.edit().putBoolean("descending", descending).apply()
                filter(search.text?.toString().orEmpty())
                text = if (descending) "↓  降序" else "↑  升序"
            }
        }
        panelView.addView(direction, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(7) })
        val popupWidth = minOf(dp(355), (resources.displayMetrics.widthPixels - dp(20)).coerceAtLeast(dp(280)))
        popup = android.widget.PopupWindow(panelView, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(palette.surface))
            isOutsideTouchable = true; elevation = dp(12).toFloat()
        }
        popup.showAtLocation(root, Gravity.TOP or Gravity.END, dp(9), dp(65))
    }

    /**
     * 所有从文件管理器返回隐写工作区的入口共用此导航逻辑。
     * 工作区打开的文件页必须 finish 回原 Activity，不能新建空白 MainActivity。
     */
    /**
     * 退出文件管理器只能由可见的显式 UI 动作触发；系统返回和工具栏返回不会调用此方法。
     * Picker 模式取消时返回 RESULT_CANCELED，普通浏览则回到原工作区。
     */
    internal fun navigateToStegoWorkspace() {
        if (returnSelectionTarget > 0 || pickerMode) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        // Prefer returning to the existing caller; only a task-root browser needs to
        // explicitly launch the workspace Activity.
        if (!isTaskRoot) {
            finish()
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
        finish()
    }

    @androidx.media3.common.util.UnstableApi
    private fun showMoreMenu() {
        val items = arrayOf(
            "返回上级目录", "刷新", "主页 / 快捷入口", "收藏当前目录", "收藏夹", "最近访问",
            "显示 / 隐藏隐藏文件", "显示 / 隐藏扩展名", "排序设置", "复制当前路径",
            "转到指定路径…", "统计选中项大小", "复制选中项路径",
            "递归搜索：${if (recursiveSearch) "开启" else "关闭"}", "文件类型筛选：$typeFilter",
            "SAF 目录授权", "SAF 文件传输", "任务记录", "视频隐写工具", "应用内回收站", "Root / Shizuku 权限状态",
            "存储分析与清理（大文件 / 重复文件 / 空文件夹）"
        )
        AlertDialog.Builder(this).setTitle("更多功能").setItems(items) { _, index -> when (index) {
            0 -> handleFileManagerBack("more-menu")
            1 -> loadDirectory()
            2 -> showHome()
            3 -> toggleFavorite()
            4 -> showFavorites()
            5 -> showRecent()
            6 -> { showHidden = !showHidden; prefs.edit().putBoolean("show_hidden", showHidden).apply(); filter(search.text?.toString().orEmpty()) }
            7 -> { showExtensions = !showExtensions; prefs.edit().putBoolean("extensions", showExtensions).apply(); postAdapterUpdate { adapter.notifyItemRangeChanged(0, adapter.itemCount, EXTENSION_PAYLOAD) } }
            8 -> showSortMenu()
            9 -> copyPath()
            10 -> jumpToPathDialog()
            11 -> showSelectedSizeSummary()
            12 -> copySelectedPaths()
            13 -> { recursiveSearch = !recursiveSearch; prefs.edit().putBoolean("recursive_search", recursiveSearch).apply(); search.hint = if (recursiveSearch) "递归搜索所有子目录" else "搜索当前目录"; filter(search.text.toString()) }
            14 -> showTypeFilterMenu()
            15 -> pickSafDirectory()
            16 -> showSafTransferDialogContent()
            17 -> showTaskHistory()
            18 -> navigateToStegoWorkspace()
            19 -> com.example.videostego.ui.fm.RecycleBinHelper.showDialog(this) { loadDirectory() }
            20 -> com.example.videostego.storage.PrivilegedStorageBridge.showStatusDialog(this)
            21 -> showStorageAnalyzerMenu()
        } }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun showStorageAnalyzerMenu() {
        StorageAnalyzerTools.showAnalyzerMenu(
            activity = this,
            currentDir = current,
            onJumpToFile = { file ->
                val parent = file.parentFile
                if (parent != null && parent.isDirectory) {
                    current = parent
                    loadDirectory()
                }
            },
            onRefresh = { loadDirectory() }
        )
    }

    /** 手动输入绝对路径并跳转，便于深层目录定位。 */
    @androidx.media3.common.util.UnstableApi
    private fun jumpToPathDialog() {
        inputDialog("转到路径", "输入绝对路径", current.absolutePath) { raw ->
            val path = raw.trim()
            if (path.isBlank()) return@inputDialog toast("路径不能为空")
            val target = File(path)
            if (!target.exists()) return@inputDialog toast("路径不存在")
            if (target.isDirectory) {
                if (!navigationEngine.jumpTo(target)) return@inputDialog toast("目标目录不在内部共享存储范围内")
                search.setText("")
                loadDirectory()
            } else if (target.isFile) {
                val parent = target.parentFile
                if (parent != null && parent.isDirectory) {
                    if (!navigationEngine.jumpTo(parent)) return@inputDialog toast("目标目录不在内部共享存储范围内")
                    search.setText("")
                    pendingCenterFolderPath = target.absolutePath
                    loadDirectory()
                    toast("已定位到文件所在目录")
                } else openFile(target)
            } else toast("无法打开该路径")
        }
    }

    /** 后台统计选中项总大小（文件夹递归，有时间预算），避免主线程卡顿。 */
    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle("关于隐匿文件管家")
            .setMessage("隐匿文件管家\n文件管理、压缩归档与隐写任务整合工具。\n\n界面与操作采用独立实现，参考常见专业文件管理器的交互习惯。")
            .setPositiveButton("知道了", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun showTypeFilterMenu() {
        val choices = FileTypeFilter.categories.toTypedArray()
        val selectedIndex = choices.indexOf(typeFilter).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("按文件类型筛选")
            .setSingleChoiceItems(choices, selectedIndex) { dialog, which ->
                typeFilter = choices[which]
                prefs.edit().putString("type_filter", typeFilter).apply()
                dialog.dismiss()
                filter(search.text?.toString().orEmpty())
                toast(if (typeFilter == FileTypeFilter.ALL) "已显示全部文件" else "已筛选：$typeFilter")
            }
            .setNeutralButton("清除筛选") { dialog, _ ->
                typeFilter = FileTypeFilter.ALL
                prefs.edit().putString("type_filter", typeFilter).apply()
                dialog.dismiss()
                filter(search.text?.toString().orEmpty())
            }.setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    /** One-tap extraction entry; signature probing runs off the UI thread. */
    internal fun extractSelectedArchiveQuick() {
        val snapshot = selected.toList()
        if (snapshot.isEmpty()) return toast("请先选择一个压缩包")
        if (snapshot.size != 1) return toast("一次只能解压一个压缩包")
        val archive = snapshot.single()
        val pathAtStart = current.absolutePath
        val loadGenerationAtStart = directoryLoadGeneration
        val searchGenerationAtStart = searchGeneration
        toast("正在识别压缩包…")
        thread(name = "fm-archive-detect") {
            // Full signature probing remains available for files with a misleading or missing
            // extension, but it is performed only on this worker and never during row binding.
            val detectResult = runCatching {
                if (archive.isFile && archive.exists() && archive.canRead()) {
                    com.example.videostego.archive.ArchiveRegistry.detect(archive)
                } else null
            }
            val detected = detectResult.getOrNull()
            val detectError = detectResult.exceptionOrNull()?.message
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (current.absolutePath != pathAtStart ||
                    directoryLoadGeneration != loadGenerationAtStart ||
                    searchGeneration != searchGenerationAtStart ||
                    selected.size != 1 || selected.none { it.absolutePath == archive.absolutePath }) {
                    return@runOnUiThread
                }
                when (detected) {
                    com.example.videostego.archive.ArchiveFormat.ZIP -> extractZip(archive)
                    com.example.videostego.archive.ArchiveFormat.SEVEN_ZIP -> extractSevenZip(archive)
                    com.example.videostego.archive.ArchiveFormat.RAR -> promptRarPasswordAndExtract(archive)
                    com.example.videostego.archive.ArchiveFormat.TAR,
                    com.example.videostego.archive.ArchiveFormat.TAR_GZIP,
                    com.example.videostego.archive.ArchiveFormat.TAR_BZIP2,
                    com.example.videostego.archive.ArchiveFormat.TAR_XZ -> chooseTarDestination(archive, current)
                    null -> toast(if (detectError?.isNotBlank() == true) "压缩包识别失败：$detectError" else "所选文件不是受支持的压缩包")
                }
            }
        }
    }

    internal fun showSelectionMenu() {
        if (selected.isEmpty()) return toast("请先选择文件")
        val chosenCount = selected.size
        val groups = listOf(
            "选择管理" to listOf(
                Triple("全", "全选当前列表") { selectAll() },
                Triple("反", "反选当前列表") { invertSelection() },
                Triple("✕", "取消选择") { clearSelection() }
            ),
            "创建归档" to listOf(
                Triple("▣", "压缩所选项目…") { createZip() }
            ),
            "提取归档" to listOf(
                Triple("ZIP", "解压 ZIP") { extractSelectedZip() },
                Triple("7Z", "解压 7Z") { extractSelectedSevenZip() },
                Triple("RAR", "解压 RAR") { extractSelectedRar() },
                Triple("TAR", "解压 TAR 系列") { extractSelectedTar() }
            ),
            "文件管理" to listOf(
                Triple("▣", "复制") { copySelected(false) },
                Triple("✂", "移动") { copySelected(true) },
                Triple("✎", if (chosenCount > 1) "批量重命名" else "重命名") { if (selected.size > 1) batchRenameSelected() else renameSelected() },
                Triple("⌫", "删除") { deleteSelected() },
                Triple("➦", "分享") { shareSelected() },
                Triple("ⓘ", "属性") { showProperties() },
                Triple("#", "计算 SHA-256") { calculateSelectedSha256() },
                Triple("☷", "复制路径") { copySelectedPaths() }
            ),
            "高级操作" to listOf(
                Triple("＋", "添加到 ZIP") { addSelectedFilesToZip() },
                Triple("＋", "添加到 7Z") { addSelectedFilesToSevenZip() },
                Triple("🙈", "隐藏所选") { setSelectedHidden(true) },
                Triple("👁", "取消隐藏") { setSelectedHidden(false) },
                Triple("编号", "批量重命名") { batchRenameSelected() }
            )
        )
        val selectedBytes = selected.fold(0L) { total, file ->
            FileManagerFileMetrics.measureSizeSaturated(total, metadataForBinding(file).takeIf { it.isRegularFile }?.length ?: 0L)
        }
        showOperationSheet("已选择 $chosenCount 项 · ${formatSize(selectedBytes)}", groups)
    }

    private fun addSelectedFilesToZip() {
        val archives = selected.filter { it.isFile && it.extension.equals("zip", true) }
        if (archives.size != 1) return toast("请同时选择且只选择一个 ZIP 压缩包")
        val archive = archives.single()
        val additions = selected.filter { it != archive }
        if (additions.isEmpty()) return toast("请再选择要添加到 ZIP 的文件")
        AlertDialog.Builder(this)
            .setTitle("添加文件到 ZIP")
            .setMessage("将 ${additions.size} 个文件/文件夹添加到 ${archive.name}。文件夹会递归加入；如果条目名称重复或与现有目录结构冲突，将取消更新并保留原压缩包。")
            .setNegativeButton("取消", null)
            .setPositiveButton("添加并更新") { _, _ -> runZipArchiveEdit(archive, addFiles = additions) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun addSelectedFilesToSevenZip() {
        val archives = selected.filter { it.isFile && it.extension.equals("7z", true) && !FileManagerArchiveActions.isSevenZipVolume(it) }
        if (archives.size != 1) return toast("请同时选择且只选择一个单卷 7Z 压缩包")
        val archive = archives.single()
        val additions = selected.filter { it != archive }
        if (additions.isEmpty()) return toast("请再选择要添加到 7Z 的文件或文件夹")
        promptSevenZipPassword(archive) { password ->
            AlertDialog.Builder(this)
                .setTitle("添加文件到 7Z")
                .setMessage("将 ${additions.size} 个文件/文件夹递归添加到 ${archive.name}。保留原条目及目录结构；如遇重名、路径冲突、符号链接或文件变化，将取消更新并保留原压缩包。")
                .setNegativeButton("取消", null)
                .setPositiveButton("添加并更新") { _, _ -> runSevenZipArchiveEdit(archive, password, addFiles = additions) }
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
        }
    }

    private fun extractSelectedZip() {
        val zipFiles = selected.filter { it.isFile && it.extension.equals("zip", ignoreCase = true) }
        if (zipFiles.isEmpty()) {
            toast("请先选择一个 ZIP 文件")
            return
        }
        if (zipFiles.size > 1) {
            toast("一次只能解压一个 ZIP 文件")
            return
        }
        val archive = zipFiles.first()
        val destination = File(current, archive.nameWithoutExtension)
        startArchiveExtractionDialog(
            archive, destination,
            PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP,
            "正在解压 ZIP"
        )
    }

    private fun extractSelectedGzip() {
        val gzFiles = selected.filter { it.isFile && FileManagerArchiveActions.isGzipArchive(it) }
        if (gzFiles.isEmpty()) {
            toast("请先选择一个 GZ 文件")
            return
        }
        if (gzFiles.size > 1) {
            toast("一次只能解压一个 GZ 文件")
            return
        }
        val archive = gzFiles.first()
        val suffix = if (archive.name.lowercase().endsWith(".gz")) ".gz" else ""
        val destination = File(current, archive.name.removeSuffix(suffix))
        startArchiveExtractionDialog(
            archive, destination,
            PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_GZIP,
            "正在解压 GZIP"
        )
    }

    private fun extractSelectedBzip2() {
        val bz2Files = selected.filter { it.isFile && FileManagerArchiveActions.isBzip2Archive(it) }
        if (bz2Files.isEmpty()) {
            toast("请先选择一个 BZ2 文件")
            return
        }
        if (bz2Files.size > 1) {
            toast("一次只能解压一个 BZ2 文件")
            return
        }
        val archive = bz2Files.first()
        val suffix = if (archive.name.lowercase().endsWith(".bz2")) ".bz2" else ""
        val destination = File(current, archive.name.removeSuffix(suffix))
        startArchiveExtractionDialog(
            archive, destination,
            PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_BZIP2,
            "正在解压 BZIP2"
        )
    }

    private fun extractSelectedXz() {
        val xzFiles = selected.filter { it.isFile && FileManagerArchiveActions.isXzArchive(it) }
        if (xzFiles.isEmpty()) {
            toast("请先选择一个 XZ 文件")
            return
        }
        if (xzFiles.size > 1) {
            toast("一次只能解压一个 XZ 文件")
            return
        }
        val archive = xzFiles.first()
        val suffix = if (archive.name.lowercase().endsWith(".xz")) ".xz" else ""
        val destination = File(current, archive.name.removeSuffix(suffix))
        startArchiveExtractionDialog(
            archive, destination,
            PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_XZ,
            "正在解压 XZ"
        )
    }

    private fun extractSelectedTar() {
        val files = selected.filter { it.isFile && FileManagerArchiveActions.isTarArchive(it) }
        if (files.isEmpty()) return toast("请选择 TAR、TGZ、TBZ2 或 TXZ 文件")
        if (files.size > 1) return toast("一次只能解压一个 TAR 压缩包")
        extractTar(files.first(), current)
    }

    /** Directory picker with explicit parent navigation; the chosen directory is the extraction base. */
    private fun chooseTarDestination(archive: File, initial: File) {
        val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
        fun showAt(directory: File) {
            val safeDirectory = try { directory.canonicalFile } catch (_: Exception) { storageRoot }
            if (safeDirectory.path != storageRoot.path && !safeDirectory.path.startsWith(storageRoot.path + File.separator)) return toast("不能选择共享存储范围之外的目录")
            val dirs = ArrayList<File>()
            runCatching {
                java.nio.file.Files.newDirectoryStream(safeDirectory.toPath()).use { stream ->
                    for (path in stream) {
                        val child = path.toFile()
                        if (!java.nio.file.Files.isSymbolicLink(path) && child.isDirectory && !child.isHidden) dirs += child
                    }
                }
            }
            dirs.sortBy { it.name.lowercase(Locale.ROOT) }
            val labels = ArrayList<String>()
            labels.add("📁 选择当前目录：${safeDirectory.name.ifBlank { "内部存储" }}")
            labels.add("⬆ 返回上一级")
            dirs.forEach { labels.add("📁 ${it.name}") }
            AlertDialog.Builder(this).setTitle("选择解压位置\n${safeDirectory.absolutePath}")
                .setItems(labels.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> extractTar(archive, safeDirectory)
                        1 -> {
                            val parent = safeDirectory.parentFile?.canonicalFile
                            if (parent != null && (parent.path == storageRoot.path || parent.path.startsWith(storageRoot.path + File.separator))) showAt(parent)
                            else toast("已经到达存储根目录")
                        }
                        else -> showAt(dirs[which - 2])
                    }
                }
                .setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
        }
        showAt(initial)
    }

    private fun tarOutputFolderName(file: File): String {
        val n = file.name
        val lower = n.lowercase(Locale.ROOT)
        val suffixes = listOf(".tar.bz2", ".tar.xz", ".tar.gz", ".tbz2", ".tbz", ".txz", ".tgz", ".tar")
        val suffix = suffixes.firstOrNull { lower.endsWith(it) }
        return (if (suffix == null) file.nameWithoutExtension else n.dropLast(suffix.length)).ifBlank { "解压文件" }
    }

    /** Validate source readability and destination writability before direct archive execution. */
    private fun archiveTaskPreflight(sources: List<File>, output: File): String? {
        val details = mutableListOf<String>()
        // These new archive requests run in an Activity-owned worker thread and do not
        // promote WorkManager's SystemForegroundService. Keep storage preflight focused
        // on the actual source/target handles instead of blocking direct execution on
        // unrelated WorkManager foreground-service manifest metadata.
        val notificationAllowed = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        details += if (notificationAllowed) "通知权限：已允许。" else "通知权限：未允许；直接弹窗执行不依赖通知栏展示。"
        val allFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        details += "所有文件访问权限：${if (allFiles) "已允许" else "未允许（SAF/应用私有目录仍可用，以下逐项文件探测为准）"}。"

        sources.forEachIndexed { index, source ->
            try {
                if (!source.isAbsolute || !source.exists()) throw IOException("路径不存在或不是绝对路径")
                if (!source.canRead()) throw SecurityException("系统拒绝读取")
                if (source.isDirectory) {
                    // Probe enumeration without materializing every child name.
                    java.nio.file.Files.newDirectoryStream(source.toPath()).use { entries ->
                        entries.iterator().hasNext()
                    }
                } else {
                    FileInputStream(source).use { input ->
                        if (source.length() > 0L && input.read() < 0) throw IOException("文件打开成功但无法读取内容")
                    }
                }
                details += "源文件${index + 1}：可读取 · ${source.name}"
            } catch (error: Exception) {
                details += "源文件${index + 1}不可访问：${source.absolutePath}\n${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
                return details.joinToString("\n")
            }
        }

        val parent = output.parentFile
        if (parent == null || !parent.exists() || !parent.isDirectory) {
            details += "目标目录不存在或不是目录：${parent?.absolutePath ?: "<null>"}"
            return details.joinToString("\n")
        }
        val probe = File(parent, ".archive_preflight_${System.nanoTime()}.tmp")
        try {
            if (!parent.canWrite()) throw SecurityException("File.canWrite() 返回 false")
            FileOutputStream(probe, false).use { stream ->
                stream.write(byteArrayOf(0x41, 0x52, 0x43))
                stream.flush()
                stream.fd.sync()
            }
            details += "目标目录：写入测试通过 · ${parent.absolutePath}"
        } catch (error: Exception) {
            details += "目标目录不可写：${parent.absolutePath}\n${error.javaClass.simpleName}: ${error.message ?: "无详细信息"}"
            return details.joinToString("\n")
        } finally {
            if (probe.exists()) probe.delete()
        }
        val free = runCatching { StatFs(parent.absolutePath).availableBytes }.getOrNull()
        if (free != null) details += "目标磁盘可用空间：${formatSize(free)}（压缩后大小取决于内容，无法仅凭源大小保证足够）。"
        return null
    }

    /**
     * Run storage/source preflight away from the UI thread. The reference flow presents
     * the operation dialog only after the target is known to be usable; filesystem probes
     * (exists/list/canRead/StatFs/write test) must not freeze that dialog or the browser.
     */
    internal fun runArchivePreflightAsync(
        sources: List<File>,
        output: File,
        createMissingParent: Boolean,
        rejectExistingOutput: Boolean = false,
        onResult: (String?) -> Unit
    ) {
        thread(name = "fm-archive-preflight") {
            val error = try {
                if (rejectExistingOutput && output.exists()) {
                    "目标已存在：${output.name}"
                } else {
                    val parent = output.parentFile
                    if (createMissingParent && parent != null && !parent.exists() && !parent.mkdirs()) {
                        "无法创建压缩文件保存目录：${parent.absolutePath}"
                    } else {
                        archiveTaskPreflight(sources, output)
                    }
                }
            } catch (failure: Exception) {
                "压缩前检查异常：${failure.javaClass.simpleName}: ${failure.message ?: "无详细信息"}"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                onResult(error)
            }
        }
    }

    /** Execute every archive format through the same Activity-owned progress dialog.
     * The engines still run on a dedicated worker thread; WorkManager remains available
     * for legacy persisted tasks but is no longer used for newly submitted archive UI jobs.
     */

    internal fun startArchiveCreateDialog(
        title: String,
        spec: PersistentFileTaskSpec,
        deleteSourcesAfterSuccess: Boolean = false,
        encryptionMode: Int = 4
    ) {
        startArchiveCreateDialogContent(title, spec, deleteSourcesAfterSuccess, encryptionMode)
    }

    private fun startArchiveExtractionDialog(
        archive: File,
        destination: File,
        operation: String,
        title: String,
        password: CharArray? = null,
        selectedNames: List<String>? = null,
        publishToParent: File? = null,
        zipCharsetName: String = prefs.getString("zip_filename_charset", "AUTO") ?: "AUTO",
        bestEffortRecovery: Boolean = false
    ) {
        val spec = PersistentFileTaskSpec(
            operation = operation,
            source = archive,
            target = destination,
            secret = password,
            selectedNames = selectedNames,
            zipCharsetName = zipCharsetName,
            bestEffortRecovery = bestEffortRecovery,
            publishToParent = publishToParent
        )
        runArchivePreflightAsync(
            listOf(archive), destination,
            createMissingParent = false,
            rejectExistingOutput = true
        ) { preflight ->
            if (preflight != null) {
                password?.fill('\u0000')
                if (preflight.startsWith("目标已存在：")) toast(preflight)
                else AlertDialog.Builder(this).setTitle("解压前检查未通过").setMessage(preflight)
                    .setPositiveButton("知道了", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
                return@runArchivePreflightAsync
            }
            runForegroundArchiveSpec(title, spec, "${title}完成")
        }
    }

    /**
     * Build the validated input contract consumed by ArchiveTaskExecutor. Ordinary create/
     * extract jobs are serialized into the durable foreground-service queue; file and
     * directory source deletion is committed by the durable batch gate after every task succeeds.
     * Password material is
     * encrypted with the existing Android Keystore helper and wiped after submission/use.
     */
    internal fun runForegroundArchiveSpec(
        title: String,
        spec: PersistentFileTaskSpec,
        successMessage: String,
        afterSuccess: (() -> String?)? = null,
        deleteBatchSources: List<File>? = null
    ) {
        val target = spec.target
        if (target == null || !target.isAbsolute || !spec.source.isAbsolute) {
            spec.secret?.fill('\u0000')
            return toast("归档任务路径无效")
        }

        // Source deletion uses the durable queue gate for files and complete directory trees.
        // The Activity-owned fallback remains only for callers that still supply afterSuccess.
        if (afterSuccess != null) {
            try {
                runForegroundJob(title, "正在准备 ${spec.source.name}") { cancelled, progress ->
                    var encryptedSecret: ByteArray? = null
                    try {
                        val input = buildArchiveTaskInput(
                            spec, target, encryptedSecretHolder = { encryptedSecret = it }
                        )
                        val outcome = ArchiveTaskExecutor.execute(
                            context = applicationContext, input = input,
                            isCancelled = { cancelled.get() || Thread.currentThread().isInterrupted },
                            onProgress = { percent, detail, _, _ -> progress(percent, detail) }
                        )
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("归档任务已取消")
                        }
                        afterSuccess.invoke() ?: "$successMessage（${outcome.entryCount} 项，${formatSize(outcome.bytes)}）"
                    } finally {
                        spec.secret?.fill('\u0000')
                        encryptedSecret?.fill(0)
                        invalidateFolderSizeCache(target)
                    }
                }
            } catch (error: Throwable) {
                spec.secret?.fill('\u0000')
                toast("归档任务无法启动：${error.message ?: error.javaClass.simpleName}")
            }
            return
        }

        // Ordinary archive create/extract tasks are committed to the durable service queue.
        // Clear transient row selection immediately, before submission leaves the UI thread;
        // this prevents a late enqueue callback from clearing a newer user selection.
        clearSelection()
        // Closing this Activity or choosing “后台运行” only dismisses UI; the foreground
        // service owns execution, progress and cancellation independently of this Activity.
        val taskId = java.util.UUID.randomUUID()
        try {
            thread(name = "archive-queue-submit") {
            var encryptedSecret: ByteArray? = null
            var input: androidx.work.Data? = null
            try {
                val historyId = if (deleteBatchSources != null) {
                    val ids = PersistentFileTaskWorker.enqueueBatch(
                        applicationContext, listOf(spec), deleteSourceBatchSources = deleteBatchSources
                    )
                    ArchiveDirectQueueStore.findByTaskId(applicationContext, ids.single().toString())?.historyId
                        ?: throw IOException("归档批次已提交，但任务历史记录无法读取")
                } else {
                    val builtInput = buildArchiveTaskInput(
                        spec, target, encryptedSecretHolder = { encryptedSecret = it }
                    )
                    input = builtInput
                    ArchiveTaskForegroundService.enqueue(applicationContext, taskId, builtInput, startService = true)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    invalidateFolderSizeCache(target)
                    showArchiveRuntimeProgressDialog(historyId)
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        clearSelection()
                        AlertDialog.Builder(this)
                            .setTitle("归档任务提交失败")
                            .setMessage(error.message ?: error.javaClass.simpleName)
                            .setPositiveButton("知道了", null)
                            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
                    }
                }
            } finally {
                spec.secret?.fill('\u0000')
                encryptedSecret?.fill(0)
                // Queue serialization completes synchronously before enqueue returns.
                // Clear the in-memory Data copy so password material is not retained here.
                // Password ciphertext is held as an immutable Base64 String in WorkManager Data.
            }
            }
        } catch (error: Throwable) {
            spec.secret?.fill('\u0000')
            toast("归档任务无法提交：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun buildArchiveTaskInput(
        spec: PersistentFileTaskSpec,
        target: File,
        encryptedSecretHolder: ((ByteArray) -> Unit)? = null
    ): androidx.work.Data {
        val builder = androidx.work.Data.Builder()
            .putString(PersistentFileTaskWorker.KEY_OPERATION, spec.operation)
            .putString(PersistentFileTaskWorker.KEY_SOURCE, spec.source.absolutePath)
            .putString(PersistentFileTaskWorker.KEY_TARGET, target.absolutePath)
            .putString(PersistentFileTaskWorker.KEY_FORMAT, spec.format)
            .putInt(PersistentFileTaskWorker.KEY_COMPRESSION_LEVEL, spec.compressionLevel)
            .putLong(PersistentFileTaskWorker.KEY_SPLIT_SIZE, spec.splitSizeBytes ?: -1L)
            .putBoolean(PersistentFileTaskWorker.KEY_BEST_EFFORT_RECOVERY, spec.bestEffortRecovery)
            .putString(PersistentFileTaskWorker.KEY_ZIP_CHARSET, spec.zipCharsetName)
            .putInt(PersistentFileTaskWorker.KEY_ZIP_ENCRYPTION_MODE, spec.zipEncryptionMode.coerceIn(1, 4))
            .putBoolean(PersistentFileTaskWorker.KEY_OVERWRITE, spec.overwriteTarget)
        spec.publishToParent?.let { parent -> builder.putString(PersistentFileTaskWorker.KEY_PUBLISH_TO_PARENT, parent.absolutePath) }
        val sourcePaths = spec.sources.map { it.absolutePath }
        val encodedSourceBytes = sourcePaths.sumOf { it.toByteArray(Charsets.UTF_8).size + 4 }
        if (encodedSourceBytes > 6 * 1024) {
            val manifest = ArchiveSourceManifestStore.write(applicationContext, spec.sources)
            builder.putString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST, manifest)
        } else {
            builder.putStringArray(PersistentFileTaskWorker.KEY_SOURCES, sourcePaths.map { it as String? }.toTypedArray())
        }
        if (spec.addFiles.isNotEmpty()) {
            val addPaths = spec.addFiles.map { it.absolutePath }
            val addBytes = addPaths.sumOf { it.toByteArray(Charsets.UTF_8).size + 4 }
            if (addBytes > 6 * 1024) throw IllegalArgumentException("归档编辑所选文件过多，请分批添加")
            builder.putStringArray(PersistentFileTaskWorker.KEY_ADD_FILES, addPaths.map { it as String? }.toTypedArray())
        }
        if (spec.removeNames.isNotEmpty()) builder.putStringArray(
            PersistentFileTaskWorker.KEY_REMOVE_NAMES, spec.removeNames.map { it as String? }.toTypedArray()
        )
        spec.renameOldName?.let { builder.putString(PersistentFileTaskWorker.KEY_RENAME_OLD, it) }
        spec.renameNewName?.let { builder.putString(PersistentFileTaskWorker.KEY_RENAME_NEW, it) }
        builder.putBoolean(PersistentFileTaskWorker.KEY_RENAME_DIRECTORY, spec.renameDirectory)
        spec.selectedNames?.let { names ->
            builder.putStringArray(PersistentFileTaskWorker.KEY_SELECTED_NAMES, names.map { it as String? }.toTypedArray())
        }
        spec.secret?.let { password ->
            try {
                val encrypted = PersistentTaskSecret.encrypt(password)
                try {
                    encryptedSecretHolder?.invoke(encrypted.copyOf())
                    PersistentTaskSecret.putEncryptedBytes(builder, encrypted)
                } finally {
                    encrypted.fill(0)
                }
            } finally {
                password.fill('\u0000')
            }
        } ?: spec.encryptedSecret?.let { encrypted ->
            try {
                PersistentTaskSecret.putEncryptedBytes(builder, encrypted)
            } finally {
                encrypted.fill(0)
            }
        }
        return builder.build()
    }

    private fun showArchiveRuntimeProgressDialog(historyId: Long) {
        if (isFinishing || isDestroyed) return
        activeArchiveRuntimeDialog?.dismiss()
        archiveRuntimeSubscription?.close()
        val palette = com.example.videostego.ui.fm.FmDialogFactory.palette(this)
        val titleColor = com.example.videostego.ui.fm.FmDialogFactory.titleColor(palette)
        val bodyColor = com.example.videostego.ui.fm.FmDialogFactory.bodyColor(palette)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(10))
            setBackgroundColor(palette.surface)
        }
        val title = TextView(this).apply { textSize = 16f; setTextColor(titleColor); text = "压缩 / 解压" }
        val detail = TextView(this).apply { textSize = 12f; setTextColor(bodyColor); setPadding(0, dp(7), 0, dp(10)) }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accent)
                progressTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            }
        }
        val stats = TextView(this).apply { textSize = 11f; setTextColor(bodyColor); setPadding(0, dp(8), 0, dp(4)) }
        val keepScreen = CheckBox(this).apply {
            text = "保持屏幕常亮"
            textSize = 12f
            setTextColor(titleColor)
            isChecked = archiveRuntimeKeepScreenOn
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                buttonTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            }
        }
        keepScreen.setOnCheckedChangeListener { _, checked ->
            archiveRuntimeKeepScreenOn = checked
            if (checked) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (archiveRuntimeKeepScreenOn) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        body.addView(title)
        body.addView(detail)
        body.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
        body.addView(stats)
        body.addView(keepScreen)
        val dialog = AlertDialog.Builder(this)
            .setTitle("归档任务正在运行")
            .setView(body)
            .setPositiveButton("后台运行", null)
            .setNegativeButton("取消任务", null)
            .create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        val dialogShownAt = android.os.SystemClock.elapsedRealtime()
        val elapsedHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val elapsedTicker = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || isFinishing || isDestroyed) return
                val seconds = ((android.os.SystemClock.elapsedRealtime() - dialogShownAt) / 1000L).coerceAtLeast(0L)
                val previous = stats.text.toString().substringAfter(" · ", "")
                stats.text = "已用 ${seconds / 60}分${seconds % 60}秒" + if (previous.isNotBlank()) " · $previous" else ""
                elapsedHandler.postDelayed(this, 1000L)
            }
        }
        dialog.setOnShowListener {
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { dialog.dismiss() }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
                val confirmDialog = AlertDialog.Builder(this)
                    .setTitle("确认取消")
                    .setMessage("任务将安全停止并保留已存在的源文件。")
                    .setNegativeButton("继续运行", null)
                    .setPositiveButton("确认取消") { _, _ -> ArchiveTaskForegroundService.cancel(applicationContext, historyId) }
                    .create()
                confirmDialog.show()
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(confirmDialog, this@FileManagerActivity)
            }
        }
        dialog.setOnDismissListener {
            elapsedHandler.removeCallbacks(elapsedTicker)
            archiveRuntimeSubscription?.close()
            archiveRuntimeSubscription = null
            if (activeArchiveRuntimeDialog === dialog) activeArchiveRuntimeDialog = null
            if (!archiveRuntimeKeepScreenOn) window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        activeArchiveRuntimeDialog = dialog
        dialog.show()
        elapsedHandler.postDelayed(elapsedTicker, 1000L)
        val render: (ArchiveTaskRuntime.Snapshot) -> Unit = { snapshot ->
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                title.text = snapshot.title
                detail.text = snapshot.detail
                progress.isIndeterminate = snapshot.indeterminate
                if (!snapshot.indeterminate) progress.progress = snapshot.percent
                val rate = if (snapshot.bytesPerSecond > 0L) " · 当前速度 ${formatSize(snapshot.bytesPerSecond)}/秒" else " · 速度采样中"
                val referenceMbps = getSharedPreferences("professional_file_manager", android.content.Context.MODE_PRIVATE)
                    .getFloat("za_reference_speed_mbps", 0f)
                val comparison = if (snapshot.bytesPerSecond > 0L && referenceMbps > 0f) {
                    val ratio = snapshot.bytesPerSecond / (referenceMbps * 1024.0 * 1024.0)
                    " · ZA参考比 ${String.format(java.util.Locale.ROOT, "%.2f×", ratio)}"
                } else ""
                val elapsedSeconds = ((android.os.SystemClock.elapsedRealtime() - dialogShownAt) / 1000L).coerceAtLeast(0L)
                val elapsedLabel = "已用 ${elapsedSeconds / 60}分${elapsedSeconds % 60}秒"
                stats.text = when {
                    snapshot.byteTotal > 0L ->
                        "$elapsedLabel · ${formatSize(snapshot.byteProgress)} / ${formatSize(snapshot.byteTotal)}（${snapshot.percent}%）$rate$comparison"
                    snapshot.byteProgress > 0L ->
                        "$elapsedLabel · 已处理 ${formatSize(snapshot.byteProgress)}（总量未知）$rate"
                    else -> "$elapsedLabel · 正在准备 / 扫描…$rate"
                }
                if (snapshot.terminal) {
                    dialog.dismiss()
                    if (snapshot.success) toast("归档任务完成")
                    else if (snapshot.cancelled) toast("归档任务已取消")
                    else toast(snapshot.detail)
                    invalidateFolderSizeCache(current)
                    loadDirectory()
                }
            }
        }
        archiveRuntimeSubscription = ArchiveTaskRuntime.addListener { snapshot ->
            if (snapshot.historyId == historyId) render(snapshot)
        }
    }

    private fun extractTar(
        file: File,
        baseDirectory: File,
        selectedNames: List<String>? = null,
        directToDirectory: Boolean = false
    ) {
        val destination = if (directToDirectory && selectedNames == null) createArchiveExtractionStage(baseDirectory, file)
            else File(baseDirectory, tarOutputFolderName(file) + if (selectedNames == null) "" else "_所选")
        startArchiveExtractionDialog(file, destination, PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR,
            if (selectedNames == null) "正在解压 TAR" else "正在提取 TAR", selectedNames = selectedNames,
            publishToParent = baseDirectory.takeIf { directToDirectory && selectedNames == null })
    }

    private fun extractSelectedRar() {
        val rarFiles = selected.filter { it.isFile && it.extension.equals("rar", ignoreCase = true) }
        if (rarFiles.isEmpty()) return toast("请先选择一个 RAR 文件")
        if (rarFiles.size > 1) return toast("一次只能解压一个 RAR 文件")
        promptRarPasswordAndExtract(rarFiles.first())
    }

    private fun promptRarPasswordAndExtract(file: File, chooseDestination: Boolean = false) {
        val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            hint = "无密码请留空"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("解压 RAR")
            .setMessage("支持常见 RAR/RAR5、加密条目和分卷（需要同目录中的后续分卷）。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始解压") { _, _ ->
                val password = input.text.toString()
                if (chooseDestination) chooseArchiveDestination(file, current, onChosen = { base -> extractRar(file, password, null, base) })
                else extractRar(file, password)
            }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun extractRar(
        file: File,
        password: String,
        selectedNames: List<String>? = null,
        baseDirectory: File = current,
        directToDirectory: Boolean = false
    ) {
        val destination = if (directToDirectory && selectedNames == null) createArchiveExtractionStage(baseDirectory, file)
            else File(baseDirectory, file.nameWithoutExtension + if (selectedNames == null) "" else "_所选")
        val secret = password.takeIf { it.isNotEmpty() }?.toCharArray()
        startArchiveExtractionDialog(file, destination, PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR,
            if (selectedNames == null) "正在解压 RAR" else "正在提取 RAR", password = secret,
            selectedNames = selectedNames, publishToParent = baseDirectory.takeIf { directToDirectory && selectedNames == null })
    }

    internal fun showSortMenu() {
        val names = arrayOf("名称", "修改时间", "大小", "文件类型")
        val currentLabel = names.getOrNull(sortMode) ?: names[0]
        AlertDialog.Builder(this).setTitle("排序方式 · 当前：$currentLabel")
            .setSingleChoiceItems(names, sortMode) { dialog, which ->
                sortMode = which
                prefs.edit().putInt("sort_mode", sortMode).apply()
                dialog.dismiss()
                filter(search.text?.toString().orEmpty())
                showSortDirection()
            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }
    private fun showSortDirection() {
        AlertDialog.Builder(this).setTitle("排序顺序").setItems(arrayOf("升序", "降序")) { _, i -> descending = i == 1; prefs.edit().putInt("sort_mode", sortMode).putBoolean("descending", descending).apply(); filter(search.text.toString()) }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun inputDialog(title: String, hint: String, initial: String = "", done: (String) -> Unit) {
        val input = com.example.videostego.ui.fm.FmDialogFactory.themedInput(this, hint, initial).apply {
            setSelection(text.length)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(6))
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val dlg = AlertDialog.Builder(this)
            .setCustomTitle(com.example.videostego.ui.fm.FmDialogFactory.themedHeader(this, title))
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> done(input.text.toString().trim()) }
            .create()
        dlg.setOnShowListener { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dlg, this) }
        dlg.show()
    }
    internal fun createFolder() = inputDialog("新建文件夹", "文件夹名称") { name ->
        if (name.isNotBlank() && !name.contains("/")) {
            val target = File(current, name)
            if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(target.absolutePath)) {
                thread(name = "shizuku-mkdir") {
                    val res = com.example.videostego.storage.PrivilegedStorageBridge.createDirectory(target.absolutePath)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (res) {
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Success -> {
                                toast(res.message)
                                invalidateFolderSizeCache(current)
                                loadDirectory()
                            }
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Failure -> toast(res.message)
                        }
                    }
                }
                return@inputDialog
            }
            val ok = target.mkdir()
            toast(if (ok) "文件夹创建成功" else "创建失败：名称已存在或无权限")
            if (ok) invalidateFolderSizeCache(current)
            loadDirectory()
        }
    }
    internal fun createTextFile() = inputDialog("新建文本文件", "文件名，例如 note.txt") { name ->
        if (name.isNotBlank() && !name.contains("/")) {
            val file = File(current, name)
            if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath)) {
                thread(name = "shizuku-mkfile") {
                    val res = com.example.videostego.storage.PrivilegedStorageBridge.createEmptyFile(file.absolutePath)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (res) {
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Success -> {
                                toast(res.message)
                                invalidateFolderSizeCache(current)
                                loadDirectory()
                            }
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Failure -> toast(res.message)
                        }
                    }
                }
                return@inputDialog
            }
            try {
                if (file.createNewFile()) {
                    toast("文件创建成功")
                    invalidateFolderSizeCache(current)
                } else toast("文件已存在")
                loadDirectory()
            } catch (error: Exception) { toast("创建失败：${error.message}") }
        }
    }
    private fun renameSelected() {
        if (selected.size > 1) {
            batchRenameSelected()
            return
        }
        val file = selected.singleOrNull() ?: return toast("请只选择一个文件或文件夹；多个项目请使用批量重命名")
        inputDialog("重命名", "输入新名称", file.name) { name ->
            if (name.isBlank() || name.contains("/") || name.contains("\\")) return@inputDialog toast("名称无效")
            val parent = file.parentFile ?: return@inputDialog toast("不能重命名存储根目录")
            val target = File(parent, name)
            if (target.absoluteFile.toPath().normalize() == file.absoluteFile.toPath().normalize()) {
                return@inputDialog toast("新名称与原名称相同")
            }
            if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath) ||
                com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(target.absolutePath)) {
                thread(name = "shizuku-rename") {
                    val res = com.example.videostego.storage.PrivilegedStorageBridge.renamePath(
                        file.absolutePath,
                        target.absolutePath
                    )
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when (res) {
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Success -> {
                                toast(res.message)
                                selected.remove(file)
                                invalidateFolderSizeCache(parent)
                                loadDirectory()
                            }
                            is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Failure -> toast(res.message)
                        }
                    }
                }
                return@inputDialog
            }
            // Enqueue the rename as a durable Worker operation. The Worker revalidates
            // both paths immediately before the same-directory atomic rename; UI state
            // is only refreshed after the persisted task reaches a terminal state.
            try {
                val ids = PersistentFileTaskWorker.enqueueBatch(
                    applicationContext,
                    listOf(PersistentFileTaskSpec(
                        operation = PersistentFileTaskWorker.OP_RENAME,
                        source = file.absoluteFile,
                        target = target.absoluteFile
                    ))
                )
                watchPersistentFileTasks(ids, "重命名")
                toast("已加入重命名任务，可在任务中心查看进度")
            } catch (error: Throwable) {
                com.example.videostego.DiagnosticCenter.record(this@FileManagerActivity, "文件操作", "重命名入队失败",
                    "source=${file.absolutePath}; target=${target.absolutePath}; error=${error.javaClass.simpleName}: ${error.message ?: "无消息"}")
                toast("无法加入重命名任务：${error.message ?: "未知错误"}")
            }
        }
        }  // 关闭 renameSelected 函数体

    private fun batchRenameSelected() {
        val snapshot = selected.toList()
        if (snapshot.isEmpty()) return toast("请先选择项目")
        runForegroundJob("批量重命名", "正在整理重命名项目…") { cancelled, progress ->
            val files = runCatching { FileManagerSelectionOperations.topLevelSelectedFiles(snapshot).sortedBy { it.name.lowercase(Locale.ROOT) } }
                .getOrElse {
                    runOnUiThread { if (!isFinishing && !isDestroyed) toast("无法整理所选项目：路径读取失败") }
                    return@runForegroundJob "路径读取失败"
                }
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
            var succeeded = 0
            var failed = 0
            for ((index, file) in files.withIndex()) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                progress((index * 100 / files.size.coerceAtLeast(1)).toInt(), "重命名 ${file.name}")
                val targetName = file.nameWithoutExtension + " (${index + 1})" + file.extension
                val target = File(file.parentFile, targetName)
                if (target.absoluteFile.toPath().normalize() == file.absoluteFile.toPath().normalize()) {
                    failed++
                    continue
                }
                if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath) ||
                    com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(target.absolutePath)) {
                    val res = com.example.videostego.storage.PrivilegedStorageBridge.renamePath(
                        file.absolutePath,
                        target.absolutePath
                    )
                    when (res) {
                        is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Success -> {
                            succeeded++
                        }
                        is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Failure -> {
                            failed++
                            runOnUiThread { if (!isFinishing && !isDestroyed) toast("重命名失败：${res.message}") }
                        }
                    }
                } else {
                    if (file.renameTo(target)) {
                        succeeded++
                    } else {
                        failed++
                    }
                }
            }
            "批量重命名完成：${succeeded} 成功，${failed} 失败"
        }
    }

    private fun showBatchRenameDialog(files: List<File>) {
        if (files.size == 1) return renameSelected()
        val prefixInput = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity)));  setSingleLine(true); hint = "前缀（可空）"; setText("") }
        val startInput = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            setSingleLine(true); hint = "起始编号"; setText("1")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(TextView(this@FileManagerActivity).apply { text = "将按「前缀 + 编号 + 原扩展名」重命名 ${files.size} 项"; setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))) })
            addView(prefixInput, LinearLayout.LayoutParams(-1, dp(48)))
            addView(startInput, LinearLayout.LayoutParams(-1, dp(48)))
        }
        AlertDialog.Builder(this).setTitle("批量重命名").setView(content)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始") { _, _ ->
                val prefix = prefixInput.text?.toString().orEmpty()
                if (prefix.contains('/') || prefix.contains('\\')) {
                    toast("前缀不能包含路径分隔符 / 或 \\")
                    return@setPositiveButton
                }
                val startNum = startInput.text?.toString()?.toLongOrNull()
                if (startNum == null || startNum < 0L || startNum > Long.MAX_VALUE - (files.size - 1L)) {
                    toast("起始编号无效或超出编号范围")
                    return@setPositiveButton
                }
                val plans = ArrayList<Pair<File, File>>()
                files.forEachIndexed { index, source ->
                    val ext = if (source.isFile && source.name.contains('.')) "." + source.extension else ""
                    val target = File(source.parentFile, "$prefix${startNum + index.toLong()}$ext")
                    if (target.name == "." || target.name == ".." || target.name.isBlank()) {
                        toast("生成的文件名无效")
                        return@setPositiveButton
                    }
                    plans.add(source to target)
                }
                val sourcePaths = plans.mapTo(HashSet()) { it.first.absoluteFile.toPath().normalize().toString() }
                val targetPaths = plans.map { it.second.absoluteFile.toPath().normalize().toString() }
                if (targetPaths.distinct().size != targetPaths.size) {
                    toast("批量重命名目标名称重复，已取消")
                    return@setPositiveButton
                }
                val conflict = plans.firstOrNull { (_, target) ->
                    target.exists() && target.absoluteFile.toPath().normalize().toString() !in sourcePaths
                }
                if (conflict != null) {
                    toast("目标已被未选中的项目占用：${conflict.second.name}")
                    return@setPositiveButton
                }
                runCatching {
                    PersistentFileTaskWorker.enqueueBatchRename(applicationContext, plans)
                }.onSuccess { ids ->
                    ids.firstOrNull()?.let { id ->
                        pendingSelectionMutations[id.toString()] = plans.map { (source, target) ->
                            FileManagerSelectionMutation(source, target, source.isDirectory)
                        }
                    }
                    watchPersistentFileTasks(ids, "批量重命名")
                    showPersistentBatchProgressDialog(ids, "批量重命名", plans.map { it.first })
                    toast("批量重命名已加入持久任务队列")
                }.onFailure { error ->
                    toast("无法加入批量重命名任务：${error.message ?: "未知错误"}")
                }
            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    internal fun deleteSelected() {
        if (selected.isEmpty()) return toast("请先长按选择文件")
        val snapshot = selected.toList()
        // Do not call canonicalFile(), exists(), isDirectory() or length() here:
        // selection planning and size estimation are performed by the delete worker.
        val executeDelete = { startDeleteTask(snapshot) }
        if (prefs.getBoolean("confirm_delete", true)) {
            AlertDialog.Builder(this).setTitle("确认删除")
                .setMessage("确定删除所选的 ${snapshot.size} 项？\n文件夹及文件大小将在后台处理。此操作无法撤销。")
                .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ -> executeDelete() }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity, accentNegativeAsDanger = true) }
        } else executeDelete()
    }

    private fun showBatchResult(title: String, success: Int, failed: List<File>, retry: (() -> Unit)? = null) {
        val message = "成功：$success 项\n失败：${failed.size} 项" +
            if (failed.isNotEmpty()) "\n\n失败项目：\n" + failed.take(8).joinToString("\n") { it.name } else ""
        val builder = AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("知道了", null)
        if (failed.isNotEmpty() && retry != null) builder.setNeutralButton("重试失败项") { _, _ -> retry() }
        builder.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun startDeleteTask(selectionSnapshot: List<File>) {
        if (selectionSnapshot.isEmpty()) return
        val hasRestricted = selectionSnapshot.any {
            com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(it.absolutePath)
        }
        if (hasRestricted) {
            runForegroundJob("正在通过 Shizuku 删除", "${selectionSnapshot.size} 项") { cancelled, progress ->
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                val targets = FileManagerSelectionOperations.topLevelSelectedFiles(selectionSnapshot)
                if (targets.isEmpty()) throw IOException("所选项目已不可用")
                progress(30, "正在删除 ${targets.size} 项…")
                val report = com.example.videostego.storage.PrivilegedStorageBridge.deletePathsWithReport(targets.map { it.absolutePath })
                val successfulEffects = report.succeededPaths.map { path ->
                    FileManagerSelectionMutation(File(path), null, path in report.succeededDirectoryPaths)
                }
                report.succeededDirectoryPaths.forEach { FileManagerCacheHub.invalidateSubtree(File(it)) }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val reconciled = FileManagerSelectionResultPolicy.reconcile(selected.toList(), successfulEffects)
                        selected.clear()
                        reconciled.forEach(selected::add)
                        if (selected.isEmpty()) multiSelectMode = false
                        notifySelectionRowsChanged()
                        updateSelectionBar()
                        invalidateFolderSizeCache(current)
                        if (report.failedPaths.isEmpty()) toast("已删除 ${report.succeededPaths.size} 项")
                        else {
                            val failedItems = report.failedPaths.keys.map(::File)
                            showBatchResult("Shizuku 删除结果", report.succeededPaths.size, failedItems) {
                                startDeleteTask(failedItems)
                            }
                        }
                        loadDirectory()
                    }
                }
                progress(100, if (report.failedPaths.isEmpty()) "完成" else "部分完成")
                "删除完成：成功 ${report.succeededPaths.size} 项，失败 ${report.failedPaths.size} 项"
            }
            return
        }
        // Planning stays off the main thread. Actual deletion is handed to the existing
        // WorkManager queue so it survives Activity recreation and process death.
        runForegroundJob("正在准备删除任务", "正在整理所选项目…") { cancelled, progress ->
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
            val targets = FileManagerSelectionOperations.topLevelSelectedFiles(selectionSnapshot)
            if (targets.isEmpty()) throw IOException("所选项目已不可用")
            val specs = targets.mapIndexed { index, target ->
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                progress(((index * 100) / targets.size).coerceIn(1, 99), "加入删除队列：${target.name}")
                PersistentFileTaskSpec(
                    operation = PersistentFileTaskWorker.OP_DELETE,
                    source = target
                )
            }
            val ids = PersistentFileTaskWorker.enqueueBatch(applicationContext, specs)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    watchPersistentFileTasks(ids, "删除")
                    showPersistentBatchProgressDialog(ids, "删除", targets)
                }
            }
            progress(100, "删除任务已加入持久队列")
            "已加入后台删除队列：${ids.size} 项，可在任务中心查看进度"
        }
    }

    /** Reattaches the task UI to durable ordinary file work after Activity recreation/background return. */
    private fun reconnectPersistentFileTasksOnResume() {
        if (isFinishing || isDestroyed || activeBatchProgressDialog != null || persistentReconnectObserver != null) return
        val liveData = PersistentFileTaskWorker.observe(applicationContext)
        val observer = object : androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> {
            override fun onChanged(infos: List<androidx.work.WorkInfo>) {
                if (isFinishing || isDestroyed) {
                    liveData.removeObserver(this)
                    persistentReconnectObserver = null
                    persistentReconnectLiveData = null
                    return
                }
                val candidates = infos.map { info ->
                    val state = when (info.state) {
                        androidx.work.WorkInfo.State.RUNNING -> PersistentFileTaskReconnectPolicy.State.RUNNING
                        androidx.work.WorkInfo.State.ENQUEUED -> PersistentFileTaskReconnectPolicy.State.ENQUEUED
                        androidx.work.WorkInfo.State.BLOCKED -> PersistentFileTaskReconnectPolicy.State.BLOCKED
                        androidx.work.WorkInfo.State.SUCCEEDED -> PersistentFileTaskReconnectPolicy.State.SUCCEEDED
                        androidx.work.WorkInfo.State.FAILED -> PersistentFileTaskReconnectPolicy.State.FAILED
                        androidx.work.WorkInfo.State.CANCELLED -> PersistentFileTaskReconnectPolicy.State.CANCELLED
                    }
                    val data = persistentTaskData(info)
                    PersistentFileTaskReconnectPolicy.Candidate(
                        id = info.id,
                        state = state,
                        operation = data.getString(PersistentFileTaskWorker.KEY_OPERATION).orEmpty(),
                        sourcePath = data.getString(PersistentFileTaskWorker.KEY_SOURCE)
                    )
                }
                val batch = PersistentFileTaskReconnectPolicy.build(candidates) ?: return
                liveData.removeObserver(this)
                persistentReconnectObserver = null
                persistentReconnectLiveData = null
                if (activeBatchProgressDialog != null) return
                // Preserve positional alignment even when a durable task lost optional source metadata.
                val sources = batch.sourcePaths.map { it?.let(::File) ?: File("") }
                showPersistentBatchProgressDialog(batch.ids, batch.operationLabel, sources)
                recordNavigationTrace("重新连接后台文件任务", "count=${batch.ids.size}; operation=${batch.operationLabel}")
            }
        }
        persistentReconnectObserver = observer
        persistentReconnectLiveData = liveData
        liveData.observe(this, observer)
    }

    /** Refreshes the visible directory when a durable file-operation batch reaches terminal states. */
    private fun watchPersistentFileTasks(ids: List<java.util.UUID>, operationLabel: String) {
        if (ids.isEmpty() || isFinishing || isDestroyed) return
        val expected = ids.mapTo(LinkedHashSet<String>()) { it.toString() }
        // Batch-rename manifests live outside the operated directory; retain the enqueue-time
        // directory only as a compatibility fallback for that manifest-based operation.
        val enqueueDirectory = current.absoluteFile
        val liveData = PersistentFileTaskWorker.observe(applicationContext)
        val observer = object : androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> {
            override fun onChanged(infos: List<androidx.work.WorkInfo>) {
                val matching = infos.filter { it.id.toString() in expected }
                if (matching.size < expected.size) return
                val terminal = matching.filter {
                    it.state == androidx.work.WorkInfo.State.SUCCEEDED ||
                        it.state == androidx.work.WorkInfo.State.FAILED ||
                        it.state == androidx.work.WorkInfo.State.CANCELLED
                }
                if (terminal.size != expected.size) return
                liveData.removeObserver(this)
                if (isFinishing || isDestroyed) return

                val changedDirectories = LinkedHashMap<String, File>()
                val refreshExact = LinkedHashSet<String>()
                val refreshSubtrees = LinkedHashSet<String>()
                val successfulSelectionMutations = ArrayList<FileManagerSelectionMutation>()
                terminal.forEach { info ->
                    val data = persistentTaskData(info)
                    val operation = data.getString(PersistentFileTaskWorker.KEY_OPERATION).orEmpty()
                    val sourcePath = data.getString(PersistentFileTaskWorker.KEY_SOURCE)
                    val targetPath = data.getString(PersistentFileTaskWorker.KEY_TARGET)
                    val sourceIsDirectory = data.getBoolean(PersistentFileTaskWorker.KEY_SOURCE_IS_DIRECTORY, false)
                    fun recordPath(path: String?, isDirectory: Boolean) {
                        if (path.isNullOrBlank()) return
                        val item = File(path)
                        item.parentFile?.let { parent ->
                            changedDirectories[parent.absolutePath] = parent
                            refreshExact.add(parent.absolutePath)
                        }
                        if (isDirectory) {
                            changedDirectories[item.absolutePath] = item
                            refreshSubtrees.add(item.absolutePath)
                        }
                    }
                    val operationSucceeded = info.state == androidx.work.WorkInfo.State.SUCCEEDED && !isPersistentTaskFailure(info)
                    if (operationSucceeded && (sourceIsDirectory || operation == PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR)) {
                        when (operation) {
                            PersistentFileTaskWorker.OP_DELETE,
                            PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR,
                            PersistentFileTaskWorker.OP_MOVE,
                            PersistentFileTaskWorker.OP_RENAME -> sourcePath?.let { FileManagerCacheHub.invalidateSubtree(File(it)) }
                        }
                        if (operation == PersistentFileTaskWorker.OP_MOVE || operation == PersistentFileTaskWorker.OP_RENAME ||
                            operation == PersistentFileTaskWorker.OP_COPY) {
                            targetPath?.let { FileManagerCacheHub.invalidateSubtree(File(it)) }
                        }
                    }
                    if (operationSucceeded) {
                        val plannedMutations = pendingSelectionMutations.remove(info.id.toString())
                        if (!plannedMutations.isNullOrEmpty()) {
                            successfulSelectionMutations.addAll(plannedMutations)
                        } else if (operation == PersistentFileTaskWorker.OP_RENAME && !sourcePath.isNullOrBlank() && !targetPath.isNullOrBlank()) {
                            successfulSelectionMutations.add(FileManagerSelectionMutation(File(sourcePath), File(targetPath), sourceIsDirectory))
                        } else if (operation == PersistentFileTaskWorker.OP_DELETE || operation == PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR) {
                            if (!sourcePath.isNullOrBlank()) {
                                successfulSelectionMutations.add(FileManagerSelectionMutation(File(sourcePath), null, sourceIsDirectory || operation == PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR))
                            }
                        } else if (operation == PersistentFileTaskWorker.OP_MOVE && !sourcePath.isNullOrBlank() && !targetPath.isNullOrBlank()) {
                            successfulSelectionMutations.add(FileManagerSelectionMutation(File(sourcePath), File(targetPath), sourceIsDirectory))
                        }
                    } else {
                        pendingSelectionMutations.remove(info.id.toString())
                    }
                    when (operation) {
                        PersistentFileTaskWorker.OP_RENAME_BATCH -> {
                            changedDirectories[enqueueDirectory.absolutePath] = enqueueDirectory
                            refreshExact.add(enqueueDirectory.absolutePath)
                        }
                        PersistentFileTaskWorker.OP_DELETE -> recordPath(sourcePath, sourceIsDirectory)
                        PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR -> recordPath(sourcePath, true)
                        PersistentFileTaskWorker.OP_RENAME -> {
                            recordPath(sourcePath, sourceIsDirectory)
                            recordPath(targetPath, sourceIsDirectory)
                        }
                        PersistentFileTaskWorker.OP_COPY, PersistentFileTaskWorker.OP_MOVE -> {
                            recordPath(sourcePath, sourceIsDirectory)
                            recordPath(targetPath, sourceIsDirectory)
                        }
                    }
                }
                changedDirectories.values.forEach(::invalidateFolderSizeCache)

                if (successfulSelectionMutations.isNotEmpty()) {
                    val reconciled = FileManagerSelectionResultPolicy.reconcile(selected.toList(), successfulSelectionMutations)
                    selected.clear()
                    reconciled.forEach(selected::add)
                    if (selected.isEmpty()) multiSelectMode = false
                    notifySelectionRowsChanged()
                    updateSelectionBar()
                }

                val currentPath = current.absolutePath
                val currentAffected = currentPath in refreshExact || refreshSubtrees.any { changed ->
                    currentPath == changed || currentPath.startsWith(changed.trimEnd(File.separatorChar) + File.separator)
                }
                if (currentAffected) loadDirectory()
                val success = matching.count { it.state == androidx.work.WorkInfo.State.SUCCEEDED && !isPersistentTaskFailure(it) }
                val failed = expected.size - success
                toast(if (failed == 0) "${operationLabel}完成：$success 项" else "${operationLabel}结束：成功 $success 项，失败/取消 $failed 项；详情见任务中心")
            }
        }
        liveData.observe(this, observer)
    }

    /**
     * Delegates to the extracted, theme-aware FmTaskProgressDialog module.
     */
    internal fun showPersistentBatchProgressDialog(
        ids: List<java.util.UUID>,
        operationLabel: String,
        sources: List<File>,
        uniqueQueueName: String? = null
    ) {
        runCatching { activeBatchProgressDialog?.dismiss() }
        activeBatchProgressDialog = null
        com.example.videostego.ui.fm.FmTaskProgressDialog.show(
            activity = this,
            lifecycleOwner = this,
            ids = ids,
            operationLabel = operationLabel,
            sources = sources,
            confirmAbort = prefs.getBoolean("confirm_abort", true),
            uniqueQueueName = uniqueQueueName,
            onDialogChanged = { dialog -> activeBatchProgressDialog = dialog }
        )
    }

    /**
     * Delete a selected tree without following symbolic links. Cancellation is checked
     * before every node and before unlinking it, so a large directory can stop promptly.
     * Failures are collected per path while sibling entries continue to be processed.
     */
    internal fun persistClipboard() {
        prefs.edit()
            .putString("clipboard_paths", clipboard.joinToString("\n") { it.absolutePath })
            .putBoolean("clipboard_cut_mode", cutMode)
            .apply()
    }

    private fun clearPersistedClipboard() {
        prefs.edit().remove("clipboard_paths").remove("clipboard_cut_mode").apply()
    }

    internal fun clearClipboard() {
        clipboard = emptyList()
        cutMode = false
        clearPersistedClipboard()
        updateClipboardBar()
    }

    internal fun copySelected(cut: Boolean) {
        if (selected.isEmpty()) return toast("请先长按选择文件")
        clipboard = selected.toList(); cutMode = cut
        persistClipboard()
        selected.clear()
        multiSelectMode = false
        notifySelectionRowsChanged()
        updateSelectionBar()
        updateClipboardBar()
        toast(if (cut) "已选择移动项目：浏览到目标文件夹后点击“粘贴到此处”" else "已复制：浏览到目标文件夹后点击“粘贴到此处”")
    }

    internal fun updateClipboardBar() {
        if (!::clipboardBar.isInitialized) return
        val active = clipboard.isNotEmpty()
        clipboardBar.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            val total = clipboard.size
            clipboardInfo.text = "${if (cutMode) "移动中" else "复制中"}：$total 项\n目标：${current.absolutePath}"
        }
    }

    internal fun pasteFiles() {
        if (clipboard.isEmpty()) return toast("剪贴板为空")
        val sources = clipboard.toList()
        val moving = cutMode
        val destination = current
        val choices = arrayOf("跳过冲突", "覆盖同名项目", "自动改名（推荐）")
        fun executeConflictChoice(which: Int) {
            if (which == 1 && prefs.getBoolean("confirm_overwrite", true)) {
                AlertDialog.Builder(this)
                    .setTitle("确认覆盖")
                    .setMessage("目标位置存在同名文件或文件夹。确认后将先安全备份原目标，再替换为新内容。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认覆盖") { _, _ -> startPasteTask(sources, moving, destination, which) }
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
            } else startPasteTask(sources, moving, destination, which)
        }
        if (prefs.getBoolean("interactive_paste", true)) {
            AlertDialog.Builder(this).setTitle("目标文件冲突处理")
                .setSingleChoiceItems(choices, 2) { dialog, which ->
                    dialog.dismiss()
                    executeConflictChoice(which)
                }
                .setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
        } else executeConflictChoice(2)
    }

    private fun startPasteTask(sources: List<File>, moving: Boolean, destination: File, conflictMode: Int) {
        val involvesRestricted = com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(destination.absolutePath) ||
            sources.any { com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(it.absolutePath) }
        if (involvesRestricted) {
            val opName = if (moving) "移动" else "复制"
            runForegroundJob("正在通过 Shizuku $opName", "${sources.size} 项") { cancelled, progress ->
                var okCount = 0
                val failedItems = ArrayList<File>()
                val successfulDirectoryTargets = ArrayList<Pair<File, File>>()
                val total = sources.size.coerceAtLeast(1)
                sources.forEachIndexed { index, source ->
                    if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                    progress(((index * 100) / total).coerceIn(1, 99), "$opName：${source.name}")
                    val targetPath = when (conflictMode) {
                        2 -> com.example.videostego.storage.PrivilegedStorageBridge.resolveUniqueTarget(destination.absolutePath, source.name)
                        else -> File(destination, source.name).absolutePath
                    }
                    if (conflictMode == 0 && com.example.videostego.storage.PrivilegedStorageBridge.exists(targetPath)) {
                        // A skipped conflict is not a successful cut; retain it for retry.
                        failedItems.add(source)
                        return@forEachIndexed
                    }
                    val overwrite = conflictMode == 1
                    val sourceIsDirectory = source.isDirectory
                    val target = File(targetPath)
                    val res = if (moving) {
                        com.example.videostego.storage.PrivilegedStorageBridge.movePath(source.absolutePath, targetPath, overwrite)
                    } else {
                        com.example.videostego.storage.PrivilegedStorageBridge.copyPath(source.absolutePath, targetPath, overwrite)
                    }
                    if (res is com.example.videostego.storage.PrivilegedStorageBridge.OpResult.Success) {
                        okCount++
                        if (sourceIsDirectory) successfulDirectoryTargets += source to target
                    } else {
                        failedItems.add(source)
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        if (moving) {
                            // Reconcile cut clipboard per item: successful moves are consumed,
                            // while failed/skipped sources remain available for a retry.
                            val remaining = failedItems.distinctBy { it.absolutePath }

                            clipboard = remaining
                            cutMode = true
                            if (remaining.isEmpty()) clearClipboard()
                            else { persistClipboard(); updateClipboardBar() }
                        }
                        successfulDirectoryTargets.forEach { (source, target) ->
                            if (moving) FileManagerCacheHub.invalidateSubtree(source)
                            FileManagerCacheHub.invalidateSubtree(target)
                        }
                        invalidateFolderSizeCache(destination)
                        loadDirectory()
                        if (failedItems.isEmpty()) toast("已${opName} $okCount 项")
                        else showBatchResult("Shizuku ${opName}结果", okCount, failedItems)
                    }
                }
                progress(100, "完成")
                "${opName}完成：成功 $okCount 项，失败 ${failedItems.size} 项"
            }
            return
        }
        // Ordinary copy/move work is committed to the durable WorkManager queue below.
        // The Activity thread is used only for planning and enqueue-time reconciliation;
        // the Worker owns execution, cancellation, staging and process-death recovery.
        startPersistentPasteTask(sources, moving, destination, conflictMode)
    }

    private fun startPersistentPasteTask(sources: List<File>, moving: Boolean, destination: File, conflictMode: Int) {
        if (!prefs.getString(pendingPasteBatchPreferenceKey, null).isNullOrBlank()) {
            toast("上一次粘贴任务仍在处理，请等待任务结束")
            return
        }
        val originalClipboardRaw = prefs.getString("clipboard_paths", "").orEmpty()
        val originalClipboardCut = prefs.getBoolean("clipboard_cut_mode", false)
        val title = if (moving) "正在移动" else "正在复制"
        runForegroundJob(title, "正在检查 ${sources.size} 项…") { cancelled, progress ->
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
            val plan = FileOperationPlanner.plan(sources, destination, conflictMode)
            val rejected = ArrayList(plan.rejected)
            val items = plan.plans
            if (items.isEmpty()) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val remaining = rejected.distinctBy { it.absolutePath }
                        clipboard = remaining
                        cutMode = moving
                        if (remaining.isEmpty()) clearClipboard() else { persistClipboard(); updateClipboardBar() }
                        toast("${if (moving) "移动" else "复制"}任务结束：0 项加入队列，${remaining.size} 项跳过")
                    }
                }
                return@runForegroundJob "没有可执行的文件操作"
            }
            progress(20, "正在加入持久任务队列…")
            val specs = items.map { item ->
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                PersistentFileTaskSpec(
                    operation = if (moving) PersistentFileTaskWorker.OP_MOVE else PersistentFileTaskWorker.OP_COPY,
                    source = item.source,
                    target = item.target,
                    overwriteTarget = item.overwrite
                )
            }
            // Capture source kinds before enqueueing: a MOVE worker may remove the source
            // immediately, so querying File.isDirectory while building the manifest after
            // enqueue would race with the operation and misclassify moved directories.
            val sourceIsDirectory = items.map { it.source.isDirectory }
            val ids = PersistentFileTaskWorker.enqueueBatch(applicationContext, specs)
            val pending = org.json.JSONObject().apply {
                put("version", 2)
                put("moving", moving)
                put("destination", destination.absolutePath)
                put("originalClipboardRaw", originalClipboardRaw)
                put("originalClipboardCut", originalClipboardCut)
                put("rejected", org.json.JSONArray().apply { rejected.forEach { put(it.absolutePath) } })
                put("tasks", org.json.JSONArray().apply {
                    ids.forEachIndexed { index, id ->
                        put(org.json.JSONObject().apply {
                            put("id", id.toString())
                            put("source", items[index].source.absolutePath)
                            put("target", items[index].target.absolutePath)
                            put("directory", sourceIsDirectory[index])
                        })
                    }
                })
            }
            // Persist the reconciliation manifest immediately after WorkManager accepts
            // the requests. It is independent of this Activity's lifetime.
            prefs.edit().putString(pendingPasteBatchPreferenceKey, pending.toString()).commit()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val opLabel = if (moving) "移动" else "复制"
                    toast("已加入持久${opLabel}队列：${ids.size} 项")
                    observePendingPasteBatch()
                    showPersistentBatchProgressDialog(ids, opLabel, items.map { it.source })
                }
            }
            progress(100, "任务已加入持久队列")
            "已加入后台${if (moving) "移动" else "复制"}队列：${ids.size} 项"
        }
    }

    private fun resumePendingPasteBatch() {
        if (prefs.getString(pendingPasteBatchPreferenceKey, null).isNullOrBlank()) return
        observePendingPasteBatch()
    }

    private fun observePendingPasteBatch() {
        if (isFinishing || isDestroyed || pendingPasteObserverAttached) return
        val raw = prefs.getString(pendingPasteBatchPreferenceKey, null) ?: return
        val manifest = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: run {
            prefs.edit().remove(pendingPasteBatchPreferenceKey).apply()
            toast("粘贴任务恢复记录损坏，已保留当前剪贴板")
            return
        }
        val tasks = manifest.optJSONArray("tasks") ?: return
        val expected = LinkedHashMap<String, String>()
        for (i in 0 until tasks.length()) {
            val item = tasks.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            expected[id] = item.optString("source")
        }
        if (expected.isEmpty()) {
            prefs.edit().remove(pendingPasteBatchPreferenceKey).apply()
            return
        }
        val liveData = PersistentFileTaskWorker.observe(applicationContext)
        val observer = object : androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> {
            override fun onChanged(infos: List<androidx.work.WorkInfo>) {
                val matching = infos.filter { it.id.toString() in expected.keys }
                if (matching.size != expected.size) return
                val terminal = matching.filter {
                    it.state == androidx.work.WorkInfo.State.SUCCEEDED ||
                        it.state == androidx.work.WorkInfo.State.FAILED ||
                        it.state == androidx.work.WorkInfo.State.CANCELLED
                }
                if (terminal.size != expected.size) return
                liveData.removeObserver(this)
                pendingPasteObserverAttached = false
                if (isFinishing || isDestroyed) return
                reconcilePendingPasteBatchContent(manifest, expected, matching)
            }
        }
        pendingPasteObserverAttached = true
        liveData.observe(this, observer)
    }

    internal fun shareSelected() {
        if (selected.isEmpty()) return toast("请先选择文件")
        val files = selected.filter { metadataForBinding(it).isRegularFile || it.isFile }
        if (files.isEmpty()) return toast("没有可分享的文件")
        val hasRestricted = files.any {
            com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(it.absolutePath)
        }
        if (hasRestricted) {
            toast("正在通过 Shizuku 读取文件以供分享…")
            thread(name = "shizuku-share-stage") {
                val staged = ArrayList<File>(files.size)
                for (f in files) {
                    if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(f.absolutePath)) {
                        val meta = metadataForBinding(f)
                        val s = com.example.videostego.storage.PrivilegedStorageBridge.stageToCache(
                            applicationContext, f.absolutePath, meta.length, meta.modified
                        )
                        if (s != null) staged.add(s)
                    } else if (f.isFile) {
                        staged.add(f)
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (staged.isEmpty()) {
                        toast("无法读取受限文件，请确认 Shizuku 已授权")
                        return@runOnUiThread
                    }
                    try {
                        val uris = ArrayList<Uri>()
                        staged.forEach { uris.add(androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", it)) }
                        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).apply { type = "*/*"; putExtra(Intent.EXTRA_STREAM, uris[0]) }
                        else Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "*/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        val clip = ClipData.newUri(contentResolver, "files", uris[0])
                        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                        intent.clipData = clip
                        startActivity(Intent.createChooser(intent, "分享文件"))
                    } catch (e: Exception) { toast("分享失败：${e.message}") }
                }
            }
            return
        }
        try {
            val uris = ArrayList<Uri>()
            files.forEach { uris.add(androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", it)) }
            val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).apply { type = "*/*"; putExtra(Intent.EXTRA_STREAM, uris[0]) }
            else Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "*/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uris.isNotEmpty()) { val clip = ClipData.newUri(contentResolver, "files", uris[0]); for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i])); intent.clipData = clip }
            startActivity(Intent.createChooser(intent, "分享文件"))
        } catch (e: Exception) { toast("分享失败：${e.message}") }
    }

    internal fun showBreadcrumbMenu() {
        val rootPath = Environment.getExternalStorageDirectory().canonicalFile
        val here = runCatching { current.canonicalFile }.getOrDefault(current.absoluteFile)
        val ancestors = ArrayList<File>()
        var cursor: File? = here
        while (cursor != null) {
            ancestors.add(cursor)
            if (cursor == rootPath) break
            cursor = cursor.parentFile
        }
        if (ancestors.isEmpty()) return copyPath()
        ancestors.reverse()
        val labels = ancestors.mapIndexed { index, file ->
            if (index == 0) "内部存储" else file.name.ifBlank { file.absolutePath }
        }
        AlertDialog.Builder(this).setTitle("路径导航")
            .setItems(labels.toTypedArray()) { _, index ->
                val target = ancestors[index]
                if (target.isDirectory && target.canRead()) {
                    current = target
                    search.setText("")
                    loadDirectory()
                } else toast("无法打开该目录")
            }
            .setNeutralButton("复制完整路径") { _, _ -> copyPath() }
            .setNegativeButton("关闭", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    internal fun copyPath() { val text = current.absolutePath; val clipboardManager = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager; clipboardManager.setPrimaryClip(ClipData.newPlainText("path", text)); toast("路径已复制") }
    private fun copySelectedPaths() { val text = selected.joinToString("\n") { it.absolutePath }; if (text.isBlank()) return toast("没有选择项目"); (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("paths", text)); toast("已复制 ${selected.size} 条路径") }

    internal fun setSelectedHidden(hide: Boolean) {
        if (selected.isEmpty()) return toast("请先选择文件或文件夹")
        // Snapshot on the UI thread. Canonical paths, parent filtering and exists checks
        // are intentionally deferred to the worker to avoid main-thread filesystem IO.
        val snapshot = selected.toList()
        runForegroundJob(if (hide) "正在隐藏" else "正在取消隐藏", "正在检查 ${snapshot.size} 项") { cancelled, progress ->
            data class RenamePlan(val source: File, val target: File)
            fun checkCancelled() {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    throw InterruptedException("隐藏操作已取消")
                }
            }
            data class Candidate(val file: File, val path: java.nio.file.Path, val isDirectory: Boolean, val order: Int)
            val distinct = snapshot.mapIndexed { index, file ->
                checkCancelled()
                val canonical = runCatching { file.canonicalFile.toPath().normalize() }
                    .getOrElse { throw IOException("无法解析路径：${file.name}", it) }
                Candidate(file, canonical, file.isDirectory, index)
            }.distinctBy { it.path.toString() }
            val sorted = distinct.sortedBy { it.path.toString() }
            val rootPaths = HashSet<String>()
            val roots = ArrayList<Candidate>()
            sorted.forEach { candidate ->
                checkCancelled()
                var parent = candidate.path.parent
                var covered = false
                while (parent != null) {
                    if (parent.toString() in rootPaths) { covered = true; break }
                    parent = parent.parent
                }
                if (!covered) {
                    roots.add(candidate)
                    if (candidate.isDirectory) rootPaths.add(candidate.path.toString())
                }
            }
            val planned = ArrayList<RenamePlan>(roots.size)
            var skipped = 0
            roots.sortedBy { it.order }.forEachIndexed { index, candidate ->
                val source = candidate.file
                checkCancelled()
                if (!source.exists() || java.nio.file.Files.isSymbolicLink(source.toPath())) {
                    skipped++
                    return@forEachIndexed
                }
                val name = source.name
                val targetName = if (hide) {
                    if (name.startsWith(".")) { skipped++; return@forEachIndexed }
                    ".$name"
                } else {
                    if (!name.startsWith(".")) { skipped++; return@forEachIndexed }
                    name.removePrefix(".").ifBlank { skipped++; return@forEachIndexed; "" }
                }
                val target = File(source.parentFile, targetName)
                val targetOccupied = java.nio.file.Files.exists(
                    target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
                if (targetOccupied) skipped++ else planned.add(RenamePlan(source, target))
                if (index == 0 || index % 64 == 0) progress(0, "正在检查文件：${index + 1}/${roots.size}")
            }
            if (planned.isEmpty()) return@runForegroundJob "${if (hide) "隐藏" else "取消隐藏" }完成：0 项，跳过 $skipped 项"

            val completed = ArrayList<RenamePlan>(planned.size)
            var lastPercent = -1
            var lastUpdateAt = 0L
            fun emitProgress(percent: Int, detail: String) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (percent != lastPercent || now - lastUpdateAt >= 100L) {
                    lastPercent = percent
                    lastUpdateAt = now
                    progress(percent, detail)
                }
            }
            try {
                planned.forEachIndexed { index, plan ->
                    checkCancelled()
                    // Re-check at commit time to close the preflight/rename race.
                    val targetOccupied = java.nio.file.Files.exists(
                        plan.target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS
                    )
                    if (targetOccupied) {
                        skipped++
                    } else {
                        try {
                            // Source and target share the same parent: move is a same-filesystem
                            // rename and, without REPLACE_EXISTING, cannot overwrite a racing target.
                            java.nio.file.Files.move(plan.source.toPath(), plan.target.toPath())
                            completed.add(plan)
                        } catch (error: java.nio.file.FileAlreadyExistsException) {
                            skipped++
                        } catch (error: Exception) {
                            throw IOException("重命名失败：${plan.source.name}（${error.message ?: error.javaClass.simpleName}）", error)
                        }
                    }
                    val percent = ((index + 1) * 100 / planned.size).coerceIn(1, 99)
                    emitProgress(percent, "${if (hide) "隐藏" else "取消隐藏"}：${plan.source.name}")
                }
            } catch (error: Throwable) {
                var rollbackFailures = 0
                completed.asReversed().forEach { plan ->
                    val restored = runCatching {
                        java.nio.file.Files.move(plan.target.toPath(), plan.source.toPath())
                    }.isSuccess
                    if (!restored) rollbackFailures++
                }
                if (rollbackFailures > 0) {
                    throw IOException("操作失败，且有 $rollbackFailures 项回滚失败；请检查文件名和目录权限", error)
                }
                throw error
            }
            progress(100, "完成")
            "${if (hide) "隐藏" else "取消隐藏"}完成：${completed.size} 项，跳过 $skipped 项"
        }
    }

    /** One-screen 7Z setup keeps output name, volume size and AES options together. */
    private fun createSevenZip(suggestedName: String = "archive") {
        val sources = selected.filter { it.exists() && it.canRead() }.toList()
        if (sources.isEmpty()) return toast("请先选择可读取的文件或文件夹")
        val splitLabels = arrayOf("不分卷", "100 MiB/卷", "500 MiB/卷", "1 GiB/卷", "2 GiB/卷")
        val splitValues = arrayOf<Long?>(null, 100L * 1024 * 1024, 500L * 1024 * 1024,
            1024L * 1024 * 1024, 2L * 1024 * 1024 * 1024)
        val nameInput = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity)));  setSingleLine(true); hint = "压缩包名称（不含扩展名）"; setText(suggestedName); selectAll() }
        val splitSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@FileManagerActivity, android.R.layout.simple_spinner_dropdown_item, splitLabels)
            setSelection(prefs.getInt("archive_7z_split_index", 0).coerceIn(0, splitLabels.lastIndex))
        }
        val encrypt = CheckBox(this).apply {
            text = "启用 AES-256 文件内容加密"
            isChecked = prefs.getBoolean("archive_7z_encrypt", false)
        }
        val passwordInput = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            hint = "设置密码"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            visibility = View.GONE
        }
        passwordInput.visibility = if (encrypt.isChecked) View.VISIBLE else View.GONE
        encrypt.setOnCheckedChangeListener { _, checked ->
            passwordInput.visibility = if (checked) View.VISIBLE else View.GONE
        }
        val passwordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val eye = ImageButton(this@FileManagerActivity).apply {
                setImageResource(R.drawable.ic_password_visibility)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))
                )
                scaleType = android.widget.ImageView.ScaleType.CENTER
                minimumWidth = dp(56); minimumHeight = dp(48)
                isClickable = true; isFocusable = true; isEnabled = true
                contentDescription = "显示密码"
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener {
                    val showing = passwordInput.transformationMethod !is android.text.method.PasswordTransformationMethod
                    val cursor = passwordInput.selectionStart.coerceAtLeast(0)
                    passwordInput.transformationMethod = if (showing)
                        android.text.method.PasswordTransformationMethod.getInstance()
                    else android.text.method.HideReturnsTransformationMethod.getInstance()
                    passwordInput.setSelection(cursor.coerceAtMost(passwordInput.text?.length ?: 0))
                    setImageResource(if (showing) R.drawable.ic_password_visibility else R.drawable.ic_password_visibility_off)
                    contentDescription = if (showing) "显示密码" else "隐藏密码"
                }
            }
            addView(passwordInput, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(eye, LinearLayout.LayoutParams(dp(56), dp(48)))
        }
        val sourceBytes = sources.filter { it.isFile }.sumOf { it.length().coerceAtLeast(0L) }
        val summary = TextView(this).apply {
            text = "已选 ${sources.size} 项 · 文件数据 ${formatSize(sourceBytes)}\n保存位置：${current.absolutePath}"
            textSize = 12f; setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setPadding(0, dp(4), 0, dp(8))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(summary)
            addView(nameInput, LinearLayout.LayoutParams(-1, dp(48)))
            addView(TextView(this@FileManagerActivity).apply { text = "分卷大小"; setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setPadding(0, dp(10), 0, dp(2)) })
            addView(splitSpinner)
            addView(encrypt)
            addView(passwordRow, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("创建 7Z 压缩包")
            .setView(ScrollView(this).apply { isFillViewport = true; addView(content) })
            .setNegativeButton("取消", null)
            .setPositiveButton("开始创建", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text?.toString()?.trim()?.removeSuffix(".7z")?.removeSuffix(".7Z")?.trim().orEmpty()
                if (name.isBlank() || name == "." || name == ".." || name.contains("/") || name.contains("\\")) {
                    nameInput.error = "名称无效，请勿包含路径分隔符"; return@setOnClickListener
                }
                val output = File(current, "$name.7z")
                if (output.exists() || FileManagerArchiveActions.hasSevenZipVolumeFiles(output)) {
                    nameInput.error = "同名 7Z 文件或分卷已存在"; return@setOnClickListener
                }
                val password = if (encrypt.isChecked) {
                    val first = passwordInput.text?.toString().orEmpty()
                    if (first.isEmpty()) { passwordInput.error = "请输入密码"; return@setOnClickListener }
                    first.toCharArray()
                } else null
                val splitIndex = splitSpinner.selectedItemPosition.coerceIn(splitValues.indices)
                val splitSize = splitValues[splitIndex]
                prefs.edit()
                    .putInt("archive_7z_split_index", splitIndex)
                    .putBoolean("archive_7z_encrypt", encrypt.isChecked)
                    .apply()
                passwordInput.text?.clear(); nameInput.text?.clear()
                dialog.dismiss()
                val passwordCopy = password
                val splitCopy = splitSize
                startArchiveCreateDialog("正在创建 7Z", PersistentFileTaskSpec(
                    operation = PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z,
                    source = sources.first(), target = output, sources = sources,
                    secret = passwordCopy, splitSizeBytes = splitCopy
                ))
            }
        }
        dialog.show()
    }

    private fun promptSevenZipPassword(file: File, action: (String) -> Unit) {
        val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            hint = "无密码请留空"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val passwordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
            val eye = ImageButton(this@FileManagerActivity).apply {
                setImageResource(R.drawable.ic_password_visibility)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))
                )
                contentDescription = "显示密码"
                isClickable = true; isFocusable = true; isEnabled = true
                minimumWidth = dp(56); minimumHeight = dp(48)
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener {
                    val showing = input.transformationMethod !is android.text.method.PasswordTransformationMethod
                    val cursor = input.selectionStart.coerceAtLeast(0)
                    input.transformationMethod = if (showing) android.text.method.PasswordTransformationMethod.getInstance()
                        else android.text.method.HideReturnsTransformationMethod.getInstance()
                    input.setSelection(cursor.coerceAtMost(input.text?.length ?: 0))
                    setImageResource(if (showing) R.drawable.ic_password_visibility else R.drawable.ic_password_visibility_off)
                    contentDescription = if (showing) "隐藏密码" else "显示密码"
                }
            }
            addView(eye, LinearLayout.LayoutParams(dp(56), dp(48)))
        }
        AlertDialog.Builder(this).setTitle("7Z 密码：${file.name}")
            .setMessage("如压缩包已加密，请输入密码；普通压缩包直接留空继续。")
            .setView(passwordRow)
            .setNegativeButton("取消", null)
            .setPositiveButton("继续") { _, _ -> action(input.text.toString()) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun extractSelectedSevenZip() {
        val archives = selected.filter { it.isFile && (it.extension.equals("7z", true) || FileManagerArchiveActions.isSevenZipVolume(it)) }
        if (archives.isEmpty()) return toast("请先选择 7Z 文件")
        if (archives.size > 1) return toast("请一次选择一个 7Z 文件")
        extractSevenZip(archives.first())
    }

    private fun extractSevenZip(archive: File) = promptSevenZipPassword(archive) { password ->
        extractSevenZip(archive, current, password)
    }

    private fun extractSevenZip(archive: File, password: String) = chooseSevenZipDestination(archive, current, password)

    /** 7Z 解压目标目录选择器：可进入子目录、返回上一级并明确选择当前目录。 */
    private fun chooseSevenZipDestination(archive: File, initial: File, password: String) {
        val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
        fun showAt(directory: File) {
            val safeDirectory = try { directory.canonicalFile } catch (_: Exception) { storageRoot }
            if (safeDirectory.path != storageRoot.path &&
                !safeDirectory.path.startsWith(storageRoot.path + File.separator)) {
                return toast("不能选择共享存储范围之外的目录")
            }
            val dirs = ArrayList<File>()
            runCatching {
                java.nio.file.Files.newDirectoryStream(safeDirectory.toPath()).use { stream ->
                    for (path in stream) {
                        val child = path.toFile()
                        if (!java.nio.file.Files.isSymbolicLink(path) && child.isDirectory && !child.isHidden) dirs += child
                    }
                }
            }
            dirs.sortBy { it.name.lowercase(Locale.ROOT) }
            val labels = ArrayList<String>()
            labels.add("📁 选择当前目录：${safeDirectory.name.ifBlank { "内部存储" }}")
            labels.add("⬆ 返回上一级")
            dirs.forEach { labels.add("📁 ${it.name}") }
            AlertDialog.Builder(this)
                .setTitle("选择 7Z 解压位置\n${safeDirectory.absolutePath}")
                .setItems(labels.toTypedArray()) { _, which ->
                    when (which) {
                        0 -> extractSevenZip(archive, safeDirectory, password)
                        1 -> {
                            val parent = safeDirectory.parentFile?.canonicalFile
                            if (parent != null && (parent.path == storageRoot.path ||
                                parent.path.startsWith(storageRoot.path + File.separator))) {
                                showAt(parent)
                            } else toast("已经到达存储根目录")
                        }
                        else -> showAt(dirs[which - 2])
                    }
                }
                .setNegativeButton("取消", null)
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
        }
        showAt(initial)
    }

    private fun extractSevenZip(archive: File, baseDirectory: File, password: String) {
        val destination = File(baseDirectory, archive.nameWithoutExtension)
        enqueueSevenZipExtraction(archive, destination, password, null)
    }

    private fun enqueueSevenZipExtraction(
        archive: File,
        destination: File,
        password: String,
        selectedNames: List<String>?,
        publishToParent: File? = null
    ) {
        val secret = password.takeIf { it.isNotEmpty() }?.toCharArray()
        startArchiveExtractionDialog(archive, destination, PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z,
            if (selectedNames == null) "正在解压 7Z" else "正在提取 7Z", password = secret,
            selectedNames = selectedNames, publishToParent = publishToParent)
    }


    internal fun createZip(forcedFormat: String? = null) {
        createZipContent(forcedFormat)
    }

    /** Removes a ZIP main file and its standard Zip4j split-volume siblings. */
    internal fun deleteZipOutputSet(output: File) {
        val parent = output.absoluteFile.parentFile ?: return
        val volumePattern = Regex("^${Regex.escape(output.nameWithoutExtension)}\\.z[0-9]{2,}$", RegexOption.IGNORE_CASE)
        runCatching {
            java.nio.file.Files.newDirectoryStream(parent.toPath()).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name == output.name || volumePattern.matches(name)) {
                        runCatching {
                            if (java.nio.file.Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                                // Output-set members are files; never recursively follow a
                                // directory that merely has a matching volume-like name.
                                false
                            } else java.nio.file.Files.deleteIfExists(entry)
                        }
                    }
                }
            }
        }
    }

    /**
     * All ZIP create modes (plain / password / split) run on a foreground thread with an
     * immediate progress dialog. WorkManager is not used here because it fails to start
     * reliably on the current device builds.
     */
    internal fun startForegroundZip(
        files: List<File>,
        output: File,
        level: Int = 0,
        password: CharArray? = null,
        splitSizeBytes: Long? = null,
        oneArchivePerItem: Boolean = false,
        deleteSourcesAfterSuccess: Boolean = false,
        encryptionMode: Int = 4
    ) {
        startForegroundZipContent(files, output, level, password, splitSizeBytes, oneArchivePerItem, deleteSourcesAfterSuccess, encryptionMode)
    }

    /** Legacy entry; always routes to foreground. */
    private fun refreshExtractedMediaAsync(directory: File) {
        // Extraction has already committed at this point. Invalidate both the extracted
        // directory snapshot and its parent listing before asynchronous MediaStore indexing;
        // the scanner callback must never be the event that makes the file-manager cache fresh.
        invalidateFolderSizeCache(directory)
        thread(name = "zip-media-index") {
            val batch = ArrayList<String>(200)
            fun submitBatch() {
                if (batch.isEmpty()) return
                val paths = batch.toTypedArray()
                batch.clear()
                android.media.MediaScannerConnection.scanFile(
                    applicationContext, paths, null, null
                )
            }
            runCatching {
                if (directory.isDirectory) {
                    directory.walkTopDown().forEach { file ->
                        if (file.isFile && file.extension.lowercase(Locale.ROOT) in FileManagerFileTypeIndex.EXTRACTED_MEDIA_INDEX_EXTENSIONS) {
                            batch.add(file.absolutePath)
                            if (batch.size >= 200) submitBatch()
                        }
                    }
                }
                submitBatch()
            }
        }
    }

    internal fun withZipPassword(file: File, onReady: (CharArray?) -> Unit) {
        // Reading the ZIP central directory can touch many disk blocks. Do not do it
        // synchronously from the click handler / main thread.
        thread(name = "zip-password-check") {
            val encrypted = runCatching {
                com.example.videostego.archive.Zip4jArchiveReader.hasEncryptedEntries(file)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (encrypted.isFailure) {
                    toast("无法读取 ZIP 目录：${encrypted.exceptionOrNull()?.message ?: "未知错误"}")
                    return@runOnUiThread
                }
                if (encrypted.getOrDefault(false).not()) {
                    onReady(null)
                    return@runOnUiThread
                }
                val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
                    hint = "请输入 ZIP 密码"
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val passwordRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(4), dp(20), dp(4))
                    addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
                    val eye = ImageButton(this@FileManagerActivity).apply {
                        setImageResource(R.drawable.ic_password_visibility)
                        imageTintList = android.content.res.ColorStateList.valueOf(
                            com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))
                        )
                        contentDescription = "显示密码"
                        isClickable = true; isFocusable = true; isEnabled = true
                        minimumWidth = dp(56); minimumHeight = dp(48)
                        setBackgroundResource(android.R.drawable.list_selector_background)
                        setOnClickListener {
                            val showing = input.transformationMethod !is android.text.method.PasswordTransformationMethod
                            val cursor = input.selectionStart.coerceAtLeast(0)
                            input.transformationMethod = if (showing) android.text.method.PasswordTransformationMethod.getInstance()
                                else android.text.method.HideReturnsTransformationMethod.getInstance()
                            input.setSelection(cursor.coerceAtMost(input.text?.length ?: 0))
                            setImageResource(if (showing) R.drawable.ic_password_visibility else R.drawable.ic_password_visibility_off)
                            contentDescription = if (showing) "隐藏密码" else "显示密码"
                        }
                    }
                    addView(eye, LinearLayout.LayoutParams(dp(56), dp(48)))
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle("ZIP 密码：${file.name}")
                    .setMessage("检测到 AES/加密条目，请输入密码。")
                    .setView(passwordRow)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", null)
                    .create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val value = input.text
                        if (value.isNullOrEmpty()) {
                            input.error = "请输入密码"
                        } else {
                            val password = CharArray(value.length) { index -> value[index] }
                            value.clear()
                            dialog.dismiss()
                            onReady(password)
                        }
                    }
                }
                dialog.show()
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this@FileManagerActivity)
            }
        }
    }

    internal fun hasSplitZipParts(file: File): Boolean {
        return runCatching { com.example.videostego.archive.Zip4jArchiveReader.isSplitArchive(file) }
            .getOrElse {
                val base = file.nameWithoutExtension
                File(file.parentFile, "$base.z01").isFile || File(file.parentFile, "$base.z001").isFile
            }
    }

    internal fun extractZip(file: File) {
        withZipPassword(file) { password -> extractZipWithPassword(file, password) }
    }

    private fun extractZipWithPassword(file: File, password: CharArray?) {
        val destination = File(current, file.nameWithoutExtension)
        enqueueZipExtraction(file, destination, password, null)
    }

    private fun enqueueZipExtraction(
        file: File,
        destination: File,
        password: CharArray?,
        selectedNames: List<String>?,
        publishToParent: File? = null,
        bestEffortRecovery: Boolean = false
    ) {
        val charset = prefs.getString("zip_filename_charset", "AUTO") ?: "AUTO"
        if (!bestEffortRecovery) {
            startArchiveExtractionDialog(
                archive = file,
                destination = destination,
                operation = PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP,
                title = "正在解压 ZIP",
                password = password,
                selectedNames = selectedNames,
                publishToParent = publishToParent,
                zipCharsetName = charset
            )
            return
        }
        runForegroundJob("正在恢复 ZIP", "正在检查 ${file.name}") { cancelled, progress ->
            fun checkCancelled() {
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 解压已取消")
            }
            var extractionAttemptStarted = false
            var extractionMutationPublished = false
            try {
                checkCancelled()
                if (!file.isFile || !file.canRead()) throw IOException("ZIP 文件不可读取：${file.path}")
                if (destination.exists()) throw IOException("目标目录已存在：${destination.name}")
                val parent = destination.absoluteFile.parentFile
                    ?: throw IOException("解压目标目录无效")
                if (!parent.isDirectory || !parent.canWrite()) throw IOException("解压目标目录不可写：${parent.path}")
                extractionAttemptStarted = true
                val selection = selectedNames?.toSet()
                val resultText: String
                if (bestEffortRecovery) {
                    val result = com.example.videostego.archive.Zip4jArchiveReader.extractBestEffort(
                        archive = file,
                        destination = destination,
                        password = password,
                        charsetName = charset
                    ) { percent, name, bytes ->
                        checkCancelled()
                        progress(percent, "$name · ${formatSize(bytes)}")
                    }
                    checkCancelled()
                    val published = if (publishToParent != null) publishArchiveExtractionStage(destination, publishToParent)
                        else result.entryCount
                    if (publishToParent == null) refreshExtractedMediaAsync(destination)
                    else invalidateFolderSizeCache(publishToParent)
                    extractionMutationPublished = true
                    resultText = "ZIP 恢复完成：$published 项，${formatSize(result.bytesRead)}；跳过损坏条目 ${result.failedEntries.size} 项"
                } else {
                    val result = com.example.videostego.archive.Zip4jArchiveReader.extract(
                        archive = file,
                        destination = destination,
                        password = password,
                        selectedNames = selection,
                        charsetName = charset
                    ) { percent, name, bytes ->
                        checkCancelled()
                        progress(percent, "$name · ${formatSize(bytes)}")
                    }
                    checkCancelled()
                    val published = if (publishToParent != null) publishArchiveExtractionStage(destination, publishToParent)
                        else result.entryCount
                    if (publishToParent == null) refreshExtractedMediaAsync(destination)
                    else invalidateFolderSizeCache(publishToParent)
                    extractionMutationPublished = true
                    resultText = "ZIP 解压完成：$published 项，${formatSize(result.bytesRead)}"
                }
                progress(100, resultText)
                resultText
            } finally {
                if (extractionAttemptStarted && !extractionMutationPublished) {
                    // A failed/cancelled extraction can still leave partial filesystem
                    // changes. Invalidate the real target even when the UI is elsewhere.
                    invalidateFolderSizeCache(destination)
                }
                password?.fill('\u0000')
            }
        }
    }

    /** ZIP 内部浏览器：按目录层级导航，支持跨目录多选、提取和条目管理。 */
    internal fun browseZip(file: File) {
        browseZipContent(file)
    }

    internal fun showZipEntryManagement(file: File, selectedNames: List<String>) {
        if (hasSplitZipParts(file)) return toast("标准分卷 ZIP 暂不支持内部编辑；请先提取文件")
        val actions = arrayOf("删除所选条目", "重命名单个条目")
        AlertDialog.Builder(this).setTitle("ZIP 条目管理（${selectedNames.size} 项）")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this).setTitle("确认删除")
                        .setMessage("将从 ZIP 中删除所选条目${if (selectedNames.size > 1) "及所选目录中的全部子项" else ""}。原文件会在安全重建完成后替换。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除并更新") { _, _ -> runZipArchiveEdit(file, removeNames = selectedNames.toSet()) }
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity, accentNegativeAsDanger = true) }
                    1 -> {
                        if (selectedNames.size != 1) return@setItems toast("重命名一次只能选择一个文件或目录")
                        val oldName = selectedNames.single()
                        val entry = try {
                            com.example.videostego.archive.Zip4jArchiveReader.list(file, prefs.getString("zip_filename_charset", "AUTO") ?: "AUTO").firstOrNull {
                                it.name.trimEnd('/') == oldName.trimEnd('/')
                            }
                        } catch (_: Exception) { null } ?: return@setItems toast("找不到所选 ZIP 条目")
                        inputDialog("重命名 ZIP 条目", "输入新的相对路径", oldName.trimEnd('/')) { newName ->
                            try {
                                ZipSelectionPolicy.safeRelativePath(newName, entry.directory)
                                runZipArchiveEdit(file, rename = ZipArchiveEditor.Rename(oldName, newName, entry.directory))
                            } catch (e: Exception) { toast("名称无效：${e.message}") }
                        }
                    }
                }
            }.setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun runZipArchiveEdit(
        file: File,
        removeNames: Set<String> = emptySet(),
        rename: ZipArchiveEditor.Rename? = null,
        addFiles: List<File> = emptyList(),
        password: CharArray? = null
    ) {
        if (hasSplitZipParts(file)) {
            password?.fill('\u0000')
            return toast("标准分卷 ZIP 暂不支持内部编辑；请先提取文件")
        }
        val encrypted = runCatching { com.example.videostego.archive.Zip4jArchiveReader.hasEncryptedEntries(file) }
            .getOrElse { password?.fill('\u0000'); return toast("无法读取 ZIP 目录：${it.message}") }
        if (encrypted && password == null) {
            withZipPassword(file) { supplied -> runZipArchiveEdit(file, removeNames, rename, addFiles, supplied) }
            return
        }
        runForegroundJob("正在更新 ZIP", "正在准备 ZIP 内部编辑") { cancelled, progress ->
            try {
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 编辑已取消")
                val result = Zip4jArchiveEditor.rewrite(file, password, removeNames, rename, addFiles) { current, total, name ->
                    if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 编辑已取消")
                    val percent = if (total > 0) ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 99) else 0
                    progress(percent, if (total > 0) "ZIP 条目 $current / $total · $name" else "ZIP 条目 $current · $name")
                }
                "ZIP 更新完成：保留 ${result.keptEntries}，新增 ${result.addedEntries}，删除 ${result.removedEntries}，重命名 ${result.renamedEntries}，重写 ${formatSize(result.bytesCopied)}"
            } finally {
                // Zip4jArchiveEditor also clears the supplied password; this covers pre-entry failures.
                password?.fill('\u0000')
            }
        }
    }

    /** Selectively extracts encrypted, regular or split ZIP entries through Zip4j. */
    internal fun extractZipEntries(file: File, selectedNames: List<String>) {
        withZipPassword(file) { password -> extractZipEntriesWithPassword(file, selectedNames, password) }
    }

    private fun extractZipEntriesWithPassword(file: File, selectedNames: List<String>, password: CharArray?) {
        val destination = File(current, file.nameWithoutExtension + "_所选")
        enqueueZipExtraction(file, destination, password, selectedNames)
    }

    /**
     * Opens a normal 7Z file or the first volume of a standard .7z.001 set.
     * SevenZFile closes the multi-volume channel when the archive is closed.
     */
    private fun openSevenZip(file: File, password: CharArray?): SevenZFile {
        if (FileManagerArchiveActions.isSevenZipVolume(file)) {
            if (!file.name.endsWith(".7z.001", ignoreCase = true)) {
                throw IOException("请打开 7Z 第一卷（.7z.001），不要选择后续分卷")
            }
            val channel = com.example.videostego.archive.SevenZipMultiVolumeChannel.open(file)
            try {
                val builder = SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setMaxMemoryLimitKb(128 * 1024)
                if (password != null && password.isNotEmpty()) builder.setPassword(password)
                return builder.get()
            } catch (error: Exception) {
                runCatching { channel.close() }
                throw error
            }
        }
        return if (password == null || password.isEmpty()) SevenZFile(file) else SevenZFile(file, password)
    }

    private fun browseSevenZip(file: File, password: String) {
        thread(name = "fm-7z-list") {
            val secret = password.takeIf { it.isNotEmpty() }?.toCharArray()
            val entries = try {
                openSevenZip(file, secret).use { archive ->
                    // Enumerate the parsed 7Z header table directly. Calling nextEntry
                    // walks a solid stream and may decompress gigabytes merely to show
                    // filenames. entries is metadata-only and does not consume payloads.
                    val out = ArrayList<Triple<String, Boolean, Long>>()
                    var declaredBytes = 0L
                    for (entry in archive.entries) {
                        ArchiveSafetyPolicy.validateEntryCount(out.size + 1, "7Z 目录")
                        if (!entry.isDirectory) {
                            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 条目")
                            ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredBytes, entry.size, "7Z 压缩包")
                            if (entry.size >= 0L) declaredBytes += entry.size
                        }
                        out.add(Triple(entry.name, entry.isDirectory, entry.size.coerceAtLeast(0L)))
                    }
                    out
                }
            } catch (e: Exception) {
                runOnUiThread { toast("无法读取 7Z 目录：${e.message}") }
                return@thread
            } finally {
                secret?.fill('\u0000')
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showHierarchicalArchiveBrowser(file, entries,
                    onExtractSelected = { names -> extractSevenZipEntries(file, names, password) },
                    onExtractAll = { extractSevenZip(file, password) },
                    onPreviewSelected = if (!FileManagerArchiveActions.isSevenZipVolume(file)) ({ names: List<String> ->
                        if (names.size != 1) toast("请只选择一个文件进行预览")
                        else previewNonZipArchiveEntry(file, names.single(), "7Z", password)
                    }) else null,
                    onManageSelected = if (!FileManagerArchiveActions.isSevenZipVolume(file)) ({ names: List<String> ->
                        val kinds = entries.associate { it.first to it.second }
                        showSevenZipEntryManagement(file, names, password, kinds)
                    }) else null,
                    onUseAsPayload = if (returnSelectionTarget == 2 && !FileManagerArchiveActions.isSevenZipVolume(file)) ({ names ->
                        importArchiveEntriesAsPayload(file, names, password.takeIf { it.isNotEmpty() }?.toCharArray())
                    }) else null)
            }
        }
    }

    /** Shared hierarchical archive browser for ZIP/RAR/7Z/TAR; directory selections include descendants. */
    internal fun showHierarchicalArchiveBrowser(
        file: File,
        entries: List<Triple<String, Boolean, Long>>,
        onExtractSelected: (List<String>) -> Unit,
        onExtractAll: () -> Unit,
        onManageSelected: ((List<String>) -> Unit)? = null,
        onPreviewSelected: ((List<String>) -> Unit)? = null,
        onConfigure: (() -> Unit)? = null,
        onUseAsPayload: ((List<String>) -> Unit)? = null
    ) {
        showHierarchicalArchiveBrowserContent(
            file, entries, onExtractSelected, onExtractAll, onManageSelected, onPreviewSelected, onConfigure, onUseAsPayload
        )
    }

    private fun showSevenZipEntryManagement(file: File, selectedNames: List<String>, password: String, entryKinds: Map<String, Boolean>) {
        if (FileManagerArchiveActions.isSevenZipVolume(file)) return toast("标准分卷 7Z 暂不支持内部编辑；请先提取文件")
        val actions = arrayOf("删除所选条目", "重命名单个条目")
        AlertDialog.Builder(this).setTitle("7Z 条目管理（${selectedNames.size} 项）")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this).setTitle("确认删除")
                        .setMessage("将从 7Z 中删除所选条目及所选目录中的全部子项。原文件会在安全重建完成后替换。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除并更新") { _, _ -> runSevenZipArchiveEdit(file, password, removeNames = selectedNames.toSet()) }
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity, accentNegativeAsDanger = true) }
                    1 -> {
                        if (selectedNames.size != 1) return@setItems toast("重命名一次只能选择一个文件或目录")
                        val oldName = selectedNames.single()
                        val directory = entryKinds[oldName] ?: oldName.endsWith("/")
                        inputDialog("重命名 7Z 条目", "输入新的相对路径", oldName.trimEnd('/')) { newName ->
                            try {
                                ZipSelectionPolicy.safeRelativePath(newName, directory)
                                runSevenZipArchiveEdit(file, password, rename = com.example.videostego.archive.SevenZipArchiveEditor.Rename(oldName, newName, directory))
                            } catch (e: Exception) { toast("名称无效：${e.message}") }
                        }
                    }
                }
            }.setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun runSevenZipArchiveEdit(
        file: File,
        password: String,
        removeNames: Set<String> = emptySet(),
        rename: SevenZipArchiveEditor.Rename? = null,
        addFiles: List<File> = emptyList()
    ) {
        val secret = password.takeIf { it.isNotEmpty() }?.toCharArray()
        runForegroundJob("正在更新 7Z", "正在准备 7Z 内部编辑") { cancelled, progress ->
            try {
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("7Z 编辑已取消")
                val result = SevenZipArchiveEditor.rewrite(file, secret, removeNames, rename, addFiles) { current, total, name ->
                    if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("7Z 编辑已取消")
                    val percent = if (total > 0) ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 99) else 0
                    progress(percent, if (total > 0) "7Z 条目 $current / $total · $name" else "7Z 条目 $current · $name")
                }
                "7Z 更新完成：保留 ${result.keptEntries}，新增 ${result.addedEntries}，删除 ${result.removedEntries}，重命名 ${result.renamedEntries}，重写 ${formatSize(result.bytesCopied)}"
            } finally {
                secret?.fill('\u0000')
            }
        }
    }

    /** Sequential 7Z selective extraction; unselected entries are streamed to a discard buffer. */
    private fun extractSevenZipEntries(file: File, selectedNames: List<String>, password: String) {
        val destination = File(current, file.nameWithoutExtension + "_所选")
        enqueueSevenZipExtraction(file, destination, password, selectedNames)
    }

    internal fun importArchiveEntriesAsPayload(file: File, selectedNames: List<String>, password: CharArray?) {
        if (returnSelectionTarget != 2) {
            password?.fill('\u0000')
            return toast("当前入口不支持将压缩包条目返回为待藏文件")
        }
        if (selectedNames.isEmpty()) {
            password?.fill('\u0000')
            return toast("请先选择压缩包内的文件或文件夹")
        }
        val taskDir = File(noBackupFilesDir, "stego_archive_payloads/${java.util.UUID.randomUUID()}")
        var expectedExtractedBytes = -1L
        runForegroundJob(
            title = "导入压缩包条目",
            initialMessage = "正在将选中条目提取为待藏文件…",
            clearSelectionOnFinish = false,
            onSuccess = {
                val rootPath = runCatching { taskDir.canonicalPath + File.separator }.getOrNull()
                val files = taskDir.walkTopDown().filter { candidate ->
                    candidate.isFile && !java.nio.file.Files.isSymbolicLink(candidate.toPath()) &&
                        rootPath != null && runCatching { candidate.canonicalPath.startsWith(rootPath) }.getOrDefault(false)
                }.toList()
                val actualBytes = files.fold(0L) { total, item -> Math.addExact(total, item.length()) }
                if (files.isEmpty() || files.size > ArchiveSafetyPolicy.MAX_ENTRIES || actualBytes <= 0L ||
                    (expectedExtractedBytes >= 0L && actualBytes != expectedExtractedBytes)) {
                    taskDir.deleteRecursively()
                    toast("所选条目没有可用的普通文件，或提取结果与校验字节数不一致")
                    return@runForegroundJob
                }
                val result = Intent().putStringArrayListExtra("selected_paths", ArrayList(files.map { it.absolutePath }))
                    .putExtra("return_selection_target", 2)
                    .putExtra("quick_batch_action", true)
                setResult(RESULT_OK, result)
                finish()
            }
        ) { cancelled, progress ->
            try {
                val payloadRoot = taskDir.parentFile ?: throw IOException("待藏文件暂存路径无效")
                if (!payloadRoot.exists() && !payloadRoot.mkdirs()) throw IOException("无法创建待藏文件暂存目录")
                if (taskDir.exists()) throw IOException("待藏文件暂存目录已存在")
                val archiveFormat = com.example.videostego.archive.ArchiveRegistry.detect(file)
                    ?: throw IOException("压缩包格式无法识别")
                val result = com.example.videostego.archive.ArchiveStorageBridge.extractToDirectory(
                    context = applicationContext,
                    source = StorageRef.Path(file),
                    stagingDirectory = cacheDir,
                    destination = taskDir,
                    password = password,
                    selectedNames = selectedNames.toSet(),
                    bufferSize = archiveBufferSize(),
                    isCancelled = { cancelled.get() || Thread.currentThread().isInterrupted },
                    onProgress = { countOrPercent, bytes, name ->
                        val displayPercent = if (archiveFormat == com.example.videostego.archive.ArchiveFormat.ZIP) {
                            countOrPercent.coerceIn(0, 100)
                        } else 0 // 7Z/RAR/TAR 回调提供条目计数，不冒充百分比。
                        progress(displayPercent, "提取 $name · ${formatSize(bytes)}")
                    }
                )
                if (result.entryCount <= 0 || result.bytesWritten <= 0L) throw IOException("所选条目没有提取出有效数据")
                expectedExtractedBytes = result.bytesWritten
                if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("归档条目导入已取消")
                "已导入 ${result.entryCount} 个归档条目，共 ${formatSize(result.bytesWritten)}；正在返回待藏文件列表"
            } catch (error: Exception) {
                taskDir.deleteRecursively()
                throw error
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    private fun promptRarPasswordAndBrowse(file: File) {
        val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); 
            hint = "无密码请留空"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("浏览 RAR")
            .setMessage("如果压缩包文件名已加密，请输入密码；普通加密条目也可直接浏览目录。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("浏览") { _, _ -> browseRar(file, input.text.toString()) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    private fun browseRar(file: File, password: String) {
        thread(name = "fm-rar-list") {
            val entries = try {
                com.github.junrar.Archive(file, password).use { archive ->
                    val headers = archive.fileHeaders
                    ArchiveSafetyPolicy.validateEntryCount(headers.size, "RAR 目录")
                    ArchiveSafetyPolicy.validateDeclaredEntries(headers.asSequence().filterNot { it.isDirectory }.map { it.fullUnpackSize }.asIterable(), "RAR 压缩包")
                    headers.map { header -> Triple(header.fileName, header.isDirectory, header.fullUnpackSize.coerceAtLeast(0L)) }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("无法读取 RAR 目录：${e.message}") }
                return@thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showHierarchicalArchiveBrowser(file, entries,
                    onExtractSelected = { names -> extractRar(file, password, names) },
                    onExtractAll = { extractRar(file, password) },
                    onPreviewSelected = { names ->
                        if (names.size != 1) toast("请只选择一个文件进行预览")
                        else previewNonZipArchiveEntry(file, names.single(), "RAR", password)
                    },
                    onUseAsPayload = if (returnSelectionTarget == 2) ({ names ->
                        importArchiveEntriesAsPayload(file, names, password.takeIf { it.isNotEmpty() }?.toCharArray())
                    }) else null)
            }
        }
    }

    private fun browseTar(file: File) {
        thread(name = "fm-tar-list") {
            val entries = try {
                val lower = file.name.lowercase(Locale.ROOT)
                val bufferSize = archiveBufferSize()
                val raw = java.io.BufferedInputStream(FileInputStream(file), bufferSize)
                val decoded: java.io.InputStream = when {
                    lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> GZIPInputStream(raw, bufferSize)
                    lower.endsWith(".tar.bz2") || lower.endsWith(".tbz") || lower.endsWith(".tbz2") -> BZip2CompressorInputStream(raw, true)
                    lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> XZInputStream(raw)
                    lower.endsWith(".tar") -> raw
                    else -> throw IllegalArgumentException("不支持的 TAR 压缩格式")
                }
                decoded.use { stream -> TarArchiveInputStream(stream).use { archive ->
                    val out = ArrayList<Triple<String, Boolean, Long>>()
                    var entry = archive.nextTarEntry
                    var declaredBytes = 0L
                    while (entry != null) {
                        ArchiveSafetyPolicy.validateEntryCount(out.size + 1, "TAR 目录")
                        if (entry.isFile) {
                            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "TAR 条目")
                            ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredBytes, entry.size, "TAR 压缩包")
                            if (entry.size >= 0L) declaredBytes += entry.size
                        }
                        out.add(Triple(entry.name, entry.isDirectory, entry.size.coerceAtLeast(0L)))
                        entry = archive.nextTarEntry
                    }
                    out
                } }
            } catch (e: Exception) {
                runOnUiThread { toast("无法读取 TAR 目录：${e.message}") }
                return@thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showHierarchicalArchiveBrowser(file, entries,
                    onExtractSelected = { names -> extractTar(file, current, names) },
                    onExtractAll = { chooseTarDestination(file, current) },
                    onPreviewSelected = { names ->
                        if (names.size != 1) toast("请只选择一个文件进行预览")
                        else previewNonZipArchiveEntry(file, names.single(), "TAR")
                    },
                    onUseAsPayload = if (returnSelectionTarget == 2) ({ names ->
                        importArchiveEntriesAsPayload(file, names, null)
                    }) else null)
            }
        }
    }

    private fun withStagedRestrictedFile(file: File, action: (File) -> Unit) {
        if (!com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath)) {
            action(file)
            return
        }
        if (!com.example.videostego.storage.PrivilegedStorageBridge.isShizukuReady()) {
            toast("此文件位于受限目录，请先在「设置 → Root 权限」中启动并授权 Shizuku")
            return
        }
        toast("正在通过 Shizuku 读取文件…")
        val meta = metadataForBinding(file)
        thread(name = "shizuku-open-stage") {
            val staged = com.example.videostego.storage.PrivilegedStorageBridge.stageToCache(
                applicationContext,
                file.absolutePath,
                meta.length,
                meta.modified
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (staged == null) {
                    toast("Shizuku 读取文件失败，请检查权限或存储空间")
                } else {
                    action(staged)
                }
            }
        }
    }

    @androidx.media3.common.util.UnstableApi
    internal fun openArchiveDirect(file: File) {
        if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath)) {
            withStagedRestrictedFile(file) { staged -> openArchiveDirect(staged) }
            return
        }
        // ArchiveRegistry.detect() reads the source header. Keep that blocking storage access
        // off the main thread so a slow flash/SAF-backed path cannot freeze list interaction.
        thread(name = "fm-archive-open-detect") {
            val detected = runCatching {
                com.example.videostego.archive.ArchiveRegistry.detect(file)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (detected == null) {
                    if (FileManagerArchiveActions.isTarArchive(file)) browseTar(file) else openFile(file)
                    return@runOnUiThread
                }
                val browse = { openDetectedArchiveInBrowser(file, detected) }
                val isZip = detected == com.example.videostego.archive.ArchiveFormat.ZIP
                val isTar = detected == com.example.videostego.archive.ArchiveFormat.TAR ||
                    detected == com.example.videostego.archive.ArchiveFormat.TAR_GZIP ||
                    detected == com.example.videostego.archive.ArchiveFormat.TAR_BZIP2 ||
                    detected == com.example.videostego.archive.ArchiveFormat.TAR_XZ
                if (prefs.getBoolean("archive_action_menu", true)) {
                    ArchiveProDialog.showArchiveActionSheet(
                        activity = this,
                        file = file,
                        isTar = isTar,
                        isZip = isZip,
                        onBrowse = browse,
                        onExtractHere = { startArchiveExtraction(file, current, directToDirectory = true) },
                        onExtractToFolder = { startArchiveExtraction(file, current, directToDirectory = false) },
                        onExtractChoose = {
                            chooseArchiveDestination(file, current, onChosen = { base ->
                                startArchiveExtraction(file, base, directToDirectory = true)
                            })
                        },
                        onTest = { testArchiveForContext(file) },
                        onRecoverZip = if (isZip) ({
                            withZipPassword(file) { password ->
                                val stage = createArchiveExtractionStage(current, file)
                                enqueueZipExtraction(file, stage, password, null, current, bestEffortRecovery = true)
                            }
                        }) else null,
                        onHash = { ArchiveProDialog.showMultiHashDialog(this, file) },
                        onShare = { shareArchiveFile(file) },
                        onProperties = { showArchiveProperties(file) }
                    )
                } else browse()
            }
        }
    }

    private fun openDetectedArchiveInBrowser(
        file: File,
        detected: com.example.videostego.archive.ArchiveFormat
    ) {
        when (detected) {
            com.example.videostego.archive.ArchiveFormat.ZIP -> browseZip(file)
            com.example.videostego.archive.ArchiveFormat.SEVEN_ZIP -> promptSevenZipPassword(file) { browseSevenZip(file, it) }
            com.example.videostego.archive.ArchiveFormat.RAR -> promptRarPasswordAndBrowse(file)
            com.example.videostego.archive.ArchiveFormat.TAR,
            com.example.videostego.archive.ArchiveFormat.TAR_GZIP,
            com.example.videostego.archive.ArchiveFormat.TAR_BZIP2,
            com.example.videostego.archive.ArchiveFormat.TAR_XZ -> browseTar(file)
        }
    }

    private fun shareArchiveFile(file: File) {
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享压缩包"))
        }.onFailure { toast("分享失败：${it.message}") }
    }

    private fun showArchiveProperties(file: File) {
        val size = runCatching { file.length() }.getOrDefault(0L)
        val modified = runCatching { java.util.Date(file.lastModified()) }.getOrDefault(java.util.Date(0L))
        AlertDialog.Builder(this)
            .setTitle("压缩包属性")
            .setMessage("名称：${file.name}\n路径：${file.absolutePath}\n大小：${formatSize(size)}（${size} B）\n修改时间：$modified")
            .setPositiveButton("确定", null)
            .setNeutralButton("校验值") { _, _ -> ArchiveProDialog.showMultiHashDialog(this, file) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    @androidx.media3.common.util.UnstableApi
    internal fun openFile(file: File) {
        if (com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath)) {
            withStagedRestrictedFile(file) { staged -> openFile(staged) }
            return
        }
        if (ApkBundleInstaller.isApkBundle(file)) {
            ApkBundleInstaller.promptAndInstall(this, file)
            return
        }
        if (file.isFile && file.extension.equals("apk", ignoreCase = true)) {
            apkInstaller.showChooser(file)
            return
        }
        val ext = file.extension.lowercase(Locale.ROOT)
        val internalPreview = ext in FileManagerFileTypeIndex.IMAGE_FILE_EXTENSIONS ||
            ext in FileManagerFileTypeIndex.VIDEO_FILE_EXTENSIONS ||
            ext == "pdf" || ext in FileManagerFileTypeIndex.ZIP_PREVIEW_TEXT_EXTENSIONS
        if (internalPreview && prefs.getBoolean("internal_media_preview", true)) {
            runCatching {
                startActivity(Intent(this, MediaViewerActivity::class.java)
                    .putExtra(MediaViewerActivity.EXTRA_PATH, file.absolutePath))
                rememberRecent(file)
            }.onFailure { toast("无法打开内部查看器：${it.message}") }
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "打开文件"))
            rememberRecent(file)
        } catch (_: Exception) { toast("没有可用应用打开此文件") }
    }

    private fun toggleFavorite() {
        val set = prefs.getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!set.add(current.absolutePath)) { set.remove(current.absolutePath); toast("已从收藏夹移除") } else toast("已加入收藏夹")
        prefs.edit().putStringSet("favorites", set).apply()
    }
    /** Resolve persisted paths away from the UI thread; removable storage and providers may be slow. */
    private fun resolveExistingPaths(
        paths: List<String>,
        directoriesOnly: Boolean = false,
        limit: Int = Int.MAX_VALUE,
        onResolved: (List<File>) -> Unit
    ) {
        if (paths.isEmpty()) return onResolved(emptyList())
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val progress = ProgressDialog(this).apply {
            setMessage("正在读取文件位置…")
            setCancelable(true)
            setOnCancelListener { cancelled.set(true) }
            show()
        }
        transientLookupDialogs.add(progress)
        progress.setOnDismissListener { transientLookupDialogs.remove(progress) }
        thread(name = "fm-resolve-paths") {
            val resolved = ArrayList<File>(minOf(paths.size, limit.coerceAtLeast(0)))
            for (path in paths) {
                if (cancelled.get() || Thread.currentThread().isInterrupted || resolved.size >= limit) break
                val file = File(path)
                val exists = runCatching { file.exists() && (!directoriesOnly || file.isDirectory) }.getOrDefault(false)
                if (exists) resolved.add(file)
            }
            runOnUiThread {
                if (progress.isShowing) progress.dismiss()
                if (cancelled.get() || isFinishing || isDestroyed) return@runOnUiThread
                onResolved(resolved)
            }
        }
    }

    @androidx.media3.common.util.UnstableApi
    internal fun showFavorites() {
        val paths = prefs.getStringSet("favorites", emptySet())?.toList().orEmpty().sorted()
        resolveExistingPaths(paths) { files -> showPathPicker("收藏夹", files.map { it.absolutePath }) }
    }
    internal fun isSelectionSession(): Boolean = pickerMode || returnSelectionTarget > 0

    /** Keep picker/selection navigation persistence separate from ordinary browsing. */
    internal fun lastDirectoryPreferenceKey(): String = when {
        pickerMode -> "picker_last_directory"
        returnSelectionTarget > 0 -> "selection_last_directory_$returnSelectionTarget"
        else -> "last_directory"
    }

    internal fun rememberRecent(file: File) {
        if (isSelectionSession()) return
        val paths = prefs.getString("recent", "")!!.split("\n").filter { it.isNotBlank() && it != file.absolutePath }.toMutableList()
        paths.add(0, file.absolutePath); prefs.edit().putString("recent", paths.take(40).joinToString("\n")).apply()
    }
    @androidx.media3.common.util.UnstableApi
    private fun showRecent() {
        val paths = prefs.getString("recent", "").orEmpty().split("\n").filter { it.isNotBlank() }
        resolveExistingPaths(paths) { files -> showPathPicker("最近访问", files.map { it.absolutePath }) }
    }
    @androidx.media3.common.util.UnstableApi
    private fun showPathPicker(title: String, paths: List<String>) {
        if (paths.isEmpty()) return toast("暂无记录")
        AlertDialog.Builder(this).setTitle(title).setItems(paths.map { File(it).name.ifBlank { it } }.toTypedArray()) { _, i ->
            val file = File(paths[i])
            if (file.isDirectory) {
                if (!navigationEngine.jumpTo(file)) return@setItems toast("目标目录不在内部共享存储范围内")
                search.setText("")
                loadDirectory()
            } else if (pickerMode) {
                if (pickerAllowMultiple) toggleSelected(file)
                else {
                    selected.clear()
                    selected.add(file)
                    finishPickerSelection()
                }
            } else openFile(file)
        }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }
    @androidx.media3.common.util.UnstableApi
    private fun showHome() {
        val base = Environment.getExternalStorageDirectory()
        val shortcutSpecs = listOf(
            Triple("↓", "下载", "Download"), Triple("▧", "图片", "Pictures"),
            Triple("▶", "视频", "Movies"), Triple("♫", "音乐", "Music"),
            Triple("▤", "文档", "Documents"), Triple("▣", "相机", "DCIM"),
            Triple("◉", "Android", "Android")
        )
        val favoritePaths = prefs.getStringSet("favorites", emptySet())?.toList().orEmpty()
        val recentPaths = prefs.getString("recent", "").orEmpty().lineSequence()
            .filter { it.isNotBlank() }.toList()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val progress = ProgressDialog(this).apply {
            setMessage("正在读取常用位置…")
            setCancelable(true)
            setOnCancelListener { cancelled.set(true) }
            show()
        }
        transientLookupDialogs.add(progress)
        progress.setOnDismissListener { transientLookupDialogs.remove(progress) }
        thread(name = "fm-home-index") {
            val shortcuts = shortcutSpecs.mapNotNull { (glyph, label, folder) ->
                if (cancelled.get()) return@mapNotNull null
                val directory = File(base, folder)
                directory.takeIf { runCatching { directory.exists() && directory.isDirectory }.getOrDefault(false) }
                    ?.let { Triple(glyph, label, it) }
            }
            val favorites = favoritePaths.asSequence().map(::File)
                .filter { !cancelled.get() && runCatching { it.exists() && it.isDirectory }.getOrDefault(false) }
                .distinctBy { it.absolutePath }.toList()
            val recent = recentPaths.asSequence().map(::File)
                .filter { !cancelled.get() && runCatching { it.exists() }.getOrDefault(false) }
                .distinctBy { it.absolutePath }.take(6).toList()
            runOnUiThread {
                if (progress.isShowing) progress.dismiss()
                if (cancelled.get() || isFinishing || isDestroyed) return@runOnUiThread
                showHomeContentContent(shortcuts, favorites, recent)
            }
        }
    }

    private fun showSettings() {
        ZArchiverSettingsDialog.showMainCategories(
            activity = this,
            currentDir = current,
            onRecreate = { recreate() },
            onReload = {
                showHidden = prefs.getBoolean("show_hidden", false)
                showExtensions = prefs.getBoolean("extensions", true)
                showThumbnails = prefs.getBoolean("thumbnails", true)
                sortMode = prefs.getInt("sort_mode", 0).coerceIn(0, 3)
                descending = prefs.getBoolean("descending", false)
                grid = prefs.getBoolean("grid", false)
                compactView = prefs.getBoolean("compact_view", false)
                recursiveSearch = prefs.getBoolean("recursive_search", false)
                updateLayoutManager()
                loadDirectory()
            },
            onOpenArchiveDefaults = { showArchiveDefaultsDialog() },
            onOpenDiagnostics = { startActivity(Intent(this, DiagnosticsActivity::class.java)) },
            onClearThumbs = {
                thumbCache.evictAll()
                try { File(cacheDir, "file_thumbnails").deleteRecursively() } catch (e: Exception) { DiagnosticLog.w("FileManagerCache", "clear thumbnail cache failed", e) }
                toast("缩略图缓存已清理")
            },
            onJumpToFile = { target ->
                target.parentFile?.let { parent ->
                    current = parent
                    search.setText("")
                    loadDirectory()
                }
                selected.clear()
                selected.add(target)
                updateSelectionBar()
                notifySelectionRowsChanged()
            }
        )
    }

    private fun showArchiveDefaultsDialog() {
        val formats = arrayOf("ZIP", "7Z", "TAR", "TAR.GZ", "TAR.BZ2", "TAR.XZ")
        val storedFormat = if (prefs.getBoolean("archive_default_format_v2", false)) {
            prefs.getInt("archive_default_format", 0)
        } else {
            val old = prefs.getInt("archive_default_format", 0)
            val migrated = when (old) { 0 -> 0; 1 -> 1; 2 -> 0; 3 -> 2; 4 -> 3; 5 -> 4; 6 -> 5; else -> 0 }
            prefs.edit().putBoolean("archive_default_format_v2", true).putInt("archive_default_format", migrated).apply()
            migrated
        }
        val format = Spinner(this).apply {
            adapter = ArrayAdapter(this@FileManagerActivity, android.R.layout.simple_spinner_dropdown_item, formats)
            setSelection(storedFormat.coerceIn(0, formats.lastIndex))
        }
        val zipMethods = arrayOf(
            "快速（仅存储）",
            "标准（预压缩文件智能存储）",
            "最大（全部 DEFLATE）",
            "极速（预压缩文件智能存储）"
        )
        val method = Spinner(this).apply {
            adapter = ArrayAdapter(this@FileManagerActivity, android.R.layout.simple_spinner_dropdown_item, zipMethods)
            setSelection(prefs.getInt("archive_zip_level", 0).coerceIn(0, zipMethods.lastIndex))
        }
        val zipEncrypt = CheckBox(this).apply {
            text = "ZIP 默认启用 AES-256 加密"
            isChecked = prefs.getBoolean("archive_zip_encrypt", false)
        }
        val splitLabels = arrayOf("不分卷", "100 MB", "500 MB", "1 GB")
        val split = Spinner(this).apply {
            adapter = ArrayAdapter(this@FileManagerActivity, android.R.layout.simple_spinner_dropdown_item, splitLabels)
            setSelection(prefs.getInt("archive_zip_split_index", 0).coerceIn(0, splitLabels.lastIndex))
        }
        val sevenSplitLabels = arrayOf("不分卷", "100 MiB/卷", "500 MiB/卷", "1 GiB/卷", "2 GiB/卷")
        val sevenSplit = Spinner(this).apply {
            adapter = ArrayAdapter(this@FileManagerActivity, android.R.layout.simple_spinner_dropdown_item, sevenSplitLabels)
            setSelection(prefs.getInt("archive_7z_split_index", 0).coerceIn(0, sevenSplitLabels.lastIndex))
        }
        val sevenEncrypt = CheckBox(this).apply {
            text = "7Z 默认启用 AES-256 文件内容加密"
            isChecked = prefs.getBoolean("archive_7z_encrypt", false)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            fun caption(value: String) = TextView(this@FileManagerActivity).apply {
                text = value; textSize = 12f; setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@FileManagerActivity))); setPadding(0, dp(8), 0, dp(2))
            }
            addView(caption("默认压缩格式")); addView(format)
            addView(caption("ZIP 压缩方式")); addView(method)
            addView(zipEncrypt); addView(caption("ZIP 分卷大小")); addView(split)
            addView(sevenEncrypt); addView(caption("7Z 分卷大小")); addView(sevenSplit)
            addView(caption("密码不会保存；每次创建加密包时都需要重新输入。"))
        }
        AlertDialog.Builder(this).setTitle("压缩默认参数")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putBoolean("archive_default_format_v2", true)
                    .putInt("archive_default_format", format.selectedItemPosition)
                    .putInt("archive_zip_level", method.selectedItemPosition)
                    .putBoolean("archive_zip_encrypt", zipEncrypt.isChecked)
                    .putInt("archive_zip_split_index", split.selectedItemPosition)
                    .putBoolean("archive_7z_encrypt", sevenEncrypt.isChecked)
                    .putInt("archive_7z_split_index", sevenSplit.selectedItemPosition)
                    .apply()
                toast("压缩默认参数已保存")
            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@FileManagerActivity) }
    }

    internal fun navigateDirectoryEntry(file: File) {
        val isParentEntry = file.name == ".."
        recordNavigationTrace("目录点击", "entry=${if (isParentEntry) ".." else navigationDiagnosticLabel(file)}; from=${navigationDiagnosticLabel(current)}; mode=${if (pickerMode) "picker" else "browse"}")
        if (!isParentEntry) {
            val knownDirectory = metadataForBinding(file).isDirectory
            if (!knownDirectory) {
                DiagnosticLog.w("FileManagerNavigation", "ignored non-directory tap path=${file.absolutePath}")
                return
            }
        }
        if (isParentEntry) {
            val previous = current
            val parent = navigationEngine.moveToParent()
            if (parent == null) {
                DiagnosticLog.i("FileManagerNavigation", "synthetic parent reached root=${previous.absolutePath}")
                handleFileManagerBack("parent-entry")
                return
            }
            pendingCenterFolderPath = previous.absolutePath
            DiagnosticLog.d("FileManagerNavigation", "navigate parent from=${previous.absolutePath} to=${parent.absolutePath}")
        } else {
            pendingCenterFolderPath = null
            if (!navigationEngine.navigateTo(file)) {
                recordNavigationTrace("目录跳转被拒绝", "target=${navigationDiagnosticLabel(file)}; reason=outside-storage-root", "WARN")
                toast("目标目录不在内部共享存储范围内")
                return
            }
            DiagnosticLog.d("FileManagerNavigation", "navigate from=${current.absolutePath} to=${file.absolutePath}")
            recordNavigationTrace("目录跳转已提交", "target=${navigationDiagnosticLabel(file)}; depth=${navigationEngine.historySnapshot().size}; mode=${if (pickerMode) "picker" else "browse"}")
        }
        search.setText("")
        loadDirectory()
    }

    private fun goUp() {
        val previous = current
        recordNavigationTrace("请求返回父目录", "from=${navigationDiagnosticLabel(previous)}; mode=${if (pickerMode) "picker" else "browse"}")
        val parent = navigationEngine.moveToParent()
        if (parent == null) {
            DiagnosticLog.i(
                "FileManagerNavigation",
                "parent navigation blocked at root path=${previous.absolutePath}"
            )
            return
        }
        DiagnosticLog.i(
            "FileManagerNavigation",
            "parent navigation from=${previous.absolutePath} to=${parent.absolutePath}"
        )
        recordNavigationTrace("已返回父目录", "from=${navigationDiagnosticLabel(previous)}; to=${navigationDiagnosticLabel(parent)}")
        pendingCenterFolderPath = previous.absolutePath
        search.setText("")
        loadDirectory()
    }

    /**
     * Back first dismisses an active search instead of unexpectedly leaving the folder.
     * The in-app clipboard is intentionally not cleared by Back: copied/cut items remain
     * available while the user navigates to another destination, just like a file manager.
     */
    private fun clearSearchForBack(): Boolean {
        if (!::search.isInitialized) return false
        val hasQuery = !search.text.isNullOrEmpty()
        val hasFocus = search.hasFocus()
        if (!hasQuery && !hasFocus) return false
        if (hasQuery) search.setText("")
        search.clearFocus()
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(search.windowToken, 0)
        }
        return true
    }

    /**
     * Single authoritative Back route for hardware keys, gesture navigation and toolbar
     * integrations that dispatch through OnBackPressedDispatcher.
     *
     * A child directory returns to its parent. At the storage root, Back exits the
     * file-manager page to its caller (or the workspace when this Activity is task root).
     */
    internal fun handleFileManagerBack(source: String = "unknown") {
        val enginePathAtEntry = navigationEngine.currentPath
        val displayedPathAtEntry = displayedListDirectoryPath
        if (!displayedPathAtEntry.isNullOrBlank() && displayedPathAtEntry != enginePathAtEntry) {
            val displayedDirectory = File(displayedPathAtEntry)
            val restored = displayedDirectory.isAbsolute && navigationEngine.navigateTo(displayedDirectory)
            recordNavigationTrace(
                "返回前发现导航与列表路径不一致",
                "source=$source; engine=${navigationDiagnosticLabel(File(enginePathAtEntry))}; displayed=${navigationDiagnosticLabel(displayedDirectory)}; restored=$restored; listGeneration=$displayedListSearchGeneration; loadGeneration=$directoryLoadGeneration",
                "ERROR"
            )
            if (restored) {
                pendingCenterFolderPath = null
                search.setText("")
                loadDirectory()
                return
            }
        }
        recordNavigationTrace("返回事件", "source=$source; path=${navigationDiagnosticLabel(current)}; displayed=${displayedListDirectoryPath?.let { navigationDiagnosticLabel(File(it)) } ?: "none"}; root=${navigationEngine.isAtStorageRoot}; canUp=${navigationEngine.canNavigateUp}; mode=${if (pickerMode) "picker" else "browse"}")
        DiagnosticLog.i(
            "FileManagerNavigation",
            "back event source=$source mode=${if (pickerMode) "picker" else "browse"} " +
                "path=${current.absolutePath} canUp=${navigationEngine.canNavigateUp}"
        )

        if (clearSearchForBack()) return

        if (selected.isNotEmpty() || multiSelectMode) {
            clearSelection()
            return
        }

        val previousDestination = navigationEngine.moveBack()
        if (previousDestination != null) {
            pendingCenterFolderPath = null
            search.setText("")
            DiagnosticLog.i(
                "FileManagerNavigation",
                "back to previous destination=${previousDestination.absolutePath}"
            )
            loadDirectory()
            return
        }

        if (navigationEngine.canNavigateUp) {
            goUp()
            return
        }

        // A root hint is valid only when both the navigation engine and the committed list
        // identify the storage root. A mismatch is handled above and must never be reported
        // as "already at root" while a child directory is still displayed.
        if (displayedListDirectoryPath != null &&
            displayedListDirectoryPath != navigationEngine.storageRoot.absolutePath) {
            recordNavigationTrace("根目录返回提示被抑制", "engine=${navigationDiagnosticLabel(current)}; displayed=${navigationDiagnosticLabel(File(displayedListDirectoryPath!!))}", "ERROR")
            return
        }
        // The shared-storage root is the top of the file-manager navigation stack,
        // not a dead end. Return to the exact caller page; picker sessions report cancel.
        recordNavigationTrace("根目录返回调用页面", "source=$source; mode=${if (pickerMode || returnSelectionTarget > 0) "picker" else "browse"}; taskRoot=$isTaskRoot")
        DiagnosticLog.i("FileManagerNavigation", "root Back -> caller source=$source")
        navigateToStegoWorkspace()
    }
    internal fun navigationDiagnosticLabel(file: File): String {
        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd(File.separatorChar)
        if (file.absolutePath.trimEnd(File.separatorChar) == root) return "内部存储根目录"
        return when (file.name.lowercase(Locale.ROOT)) {
            "download" -> "Download"
            "documents" -> "Documents"
            "pictures" -> "Pictures"
            "movies" -> "Movies"
            "music" -> "Music"
            "dcim" -> "DCIM"
            "android" -> "Android"
            else -> "其他目录"
        }
    }

    internal fun recordNavigationTrace(event: String, detail: String = "", severity: String = "INFO", error: Throwable? = null) {
        DiagnosticCenter.recordNavigation(this, event, detail, severity, error)
    }

    internal fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
