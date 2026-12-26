package com.example.videostego

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.Settings
import android.provider.DocumentsContract
import android.text.InputType
import android.util.TypedValue
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import java.util.UUID
import java.util.Locale
import java.io.*
import kotlin.concurrent.thread
import com.example.videostego.archive.CarrierFormatDetector

class MainActivity : Activity() {

    companion object {
        private const val STATE_CARRIER_PATHS = "workspace_state_carrier_paths"
        private const val STATE_PAYLOAD_PATHS = "workspace_state_payload_paths"
        private const val STATE_EXTRACT_PATHS = "workspace_state_extract_paths"
    }

    // 文件选择器缩略图使用独立的有界队列；解码属于可延后工作，降低线程优先级，
    // 避免大量图片/视频预览与目录导航、触摸响应争抢 CPU。队列满时仍由提交函数淘汰旧任务。
    private val thumbnailExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(48),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread({
                // Visible picker thumbnails should not be deferred as background maintenance.
                // Keep decoding off the UI thread while allowing it to make progress promptly.
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
                runnable.run()
            }, "picker-thumbnail").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    // 目录扫描使用两个工作线程和极短队列；快速连续点击目录时丢弃过期排队任务，
    // 避免用户已经进入新目录，却仍等待旧目录逐个扫描。
    internal val directoryExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(2),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    // 搜索过滤与排序独立放到后台执行；快速输入时只保留最新请求，避免大目录排序卡住界面。
    internal val fileListFilterExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    )
    // 文件夹大小统计限制为 2 个工作线程和 8 个排队任务，避免滚动浏览时大量递归扫描
    // 抢占存储 I/O；队列满时由调用处清理 pending 标记，后续可见时再重试。
    internal val folderSizeExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 20L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(8),
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    internal data class FolderSizeResult(val bytes: Long, val complete: Boolean, val rootModified: Long, val calculatedAt: Long)
    internal val folderSizeSessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    internal val folderSizeCache = java.util.concurrent.ConcurrentHashMap<String, FolderSizeResult>()
    internal val pendingFolderSizes = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val folderSizeCacheMaxEntries = 256

    // 有界缓存：防止用户连续浏览大量目录后，路径和统计结果长期占用内存。
    internal fun cacheFolderSize(path: String, result: FolderSizeResult) {
        folderSizeCache[path] = result
        while (folderSizeCache.size > folderSizeCacheMaxEntries) {
            val oldest = folderSizeCache.entries.minByOrNull { it.value.calculatedAt } ?: break
            folderSizeCache.remove(oldest.key, oldest.value)
        }
    }

    // 统计结果保留 30 秒；自身时间戳变化时立即失效。文件管理器内部的变更仍会主动清缓存。
    internal fun isFolderSizeCacheValid(folder: File, cached: FolderSizeResult): Boolean {
        // RecyclerView 会在滚动时反复绑定同一行；这里不能每次都访问磁盘 stat。
        // 文件管理器自身的增删改操作会主动失效缓存，外部变更最多在 30 秒后刷新。
        val age = System.currentTimeMillis() - cached.calculatedAt
        return age in 0L..30_000L
    }

    // 文件或目录发生变化时，先推进统计代次，再清除其自身、子目录及所有父目录缓存。
    // 仅删除缓存还不够：已经运行中的递归统计可能在删除之后完成，并把旧结果重新写回缓存。
    internal fun invalidateFolderSizeCache(changed: File) {
        folderSizeSessionGeneration.incrementAndGet()
        val path = changed.absoluteFile.toPath().normalize().toString()
        val prefix = if (path.endsWith(File.separator)) path else path + File.separator
        synchronized(folderSizeCache) {
            val keys = folderSizeCache.keys.toList()
            for (key in keys) {
                if (key == path || key.startsWith(prefix) ||
                    path.startsWith(if (key.endsWith(File.separator)) key else key + File.separator)) {
                    folderSizeCache.remove(key)
                }
            }
        }

        // 目录本身及其直接父目录的列表快照可能包含旧名称/旧元数据；
        // 若重命名的是目录，也要丢弃其旧路径下的后代快照。
        val affectedSnapshotPaths = linkedSetOf(path)
        changed.absoluteFile.parentFile?.let { affectedSnapshotPaths.add(it.toPath().toAbsolutePath().normalize().toString()) }
        synchronized(directorySnapshotCache) {
            directorySnapshotGeneration.incrementAndGet()
            val staleSnapshotKeys = directorySnapshotCache.keys.filter { key ->
                val snapshotPath = key.substringBefore("|hidden=")
                affectedSnapshotPaths.any { affected ->
                    snapshotPath == affected || snapshotPath.startsWith(affected.trimEnd(File.separatorChar) + File.separator)
                }
            }
            staleSnapshotKeys.forEach { directorySnapshotCache.remove(it) }
        }
    }

    // 使用 NIO walkFileTree 遍历目录：一次访问同时取得文件属性，避免 listFiles 后再逐项
    // 调用 isDirectory/isFile/length 产生重复文件系统查询；默认不跟随符号链接，避免循环。
    // 不设置条目上限，统计失败时保留 complete=false，绝不把不完整结果冒充准确大小。
    internal fun calculateFolderSize(root: File, shouldCancel: () -> Boolean): FolderSizeResult {
        var total = 0L
        var complete = true
        var cancelled = false
        try {
            java.nio.file.Files.walkFileTree(
                root.toPath(),
                object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(
                        file: java.nio.file.Path,
                        attrs: java.nio.file.attribute.BasicFileAttributes
                    ): java.nio.file.FileVisitResult {
                        if (shouldCancel()) { cancelled = true; return java.nio.file.FileVisitResult.TERMINATE }
                        if (attrs.isRegularFile) {
                            val length = attrs.size().coerceAtLeast(0L)
                            total = if (Long.MAX_VALUE - total < length) Long.MAX_VALUE else total + length
                        }
                        return java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        file: java.nio.file.Path,
                        exc: java.io.IOException
                    ): java.nio.file.FileVisitResult {
                        complete = false
                        return if (shouldCancel()) { cancelled = true; java.nio.file.FileVisitResult.TERMINATE } else java.nio.file.FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: java.nio.file.Path,
                        exc: java.io.IOException?
                    ): java.nio.file.FileVisitResult {
                        if (exc != null) complete = false
                        return if (shouldCancel()) { cancelled = true; java.nio.file.FileVisitResult.TERMINATE } else java.nio.file.FileVisitResult.CONTINUE
                    }
                }
            )
        } catch (_: Exception) {
            complete = false
        }
        if (shouldCancel()) cancelled = true
        return FolderSizeResult(total, complete && !cancelled, root.lastModified(), System.currentTimeMillis())
    }

    // 高内存缓存：按应用实际堆上限动态分配约 22%，上限 128MiB，避免盲目吃满系统 RAM 导致 OOM/系统杀进程。
    private val thumbnailCacheLimitKb = ((Runtime.getRuntime().maxMemory() / 1024L) * 0.22)
        .toInt().coerceIn(16 * 1024, 128 * 1024)
    internal val thumbnailCache = object : LruCache<String, android.graphics.Bitmap>(thumbnailCacheLimitKb) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }
    @Volatile internal var filePickerGeneration = 0
    @Volatile internal var filePickerIsScrolling = false
    internal val pendingThumbnailKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    // Keep the queued Runnable by key so a saturated thumbnail queue can evict stale work
    // without leaving its pending-key marker permanently set.
    internal val pendingThumbnailTasks = java.util.concurrent.ConcurrentHashMap<String, Runnable>()

    /** Submit the newest visible thumbnail even when the bounded queue is saturated. */
    internal fun enqueueMainThumbnailTask(key: String, task: Runnable): Boolean {
        pendingThumbnailTasks[key] = task
        try {
            thumbnailExecutor.execute(task)
            return true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            val evicted = thumbnailExecutor.queue.poll()
            if (evicted != null) {
                val entry = pendingThumbnailTasks.entries.firstOrNull { it.value === evicted }
                if (entry != null && pendingThumbnailTasks.remove(entry.key, entry.value)) {
                    pendingThumbnailKeys.remove(entry.key)
                } else {
                    (evicted as? java.util.concurrent.Future<*>)?.cancel(true)
                }
                return try {
                    thumbnailExecutor.execute(task)
                    true
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    pendingThumbnailTasks.remove(key, task)
                    pendingThumbnailKeys.remove(key)
                    DiagnosticLog.w("FileManagerThumb", "picker thumbnail queue rejected: $key; active=${thumbnailExecutor.activeCount}, queued=${thumbnailExecutor.queue.size}")
                    false
                }
            }
            pendingThumbnailTasks.remove(key, task)
            pendingThumbnailKeys.remove(key)
            DiagnosticLog.w("FileManagerThumb", "picker thumbnail queue saturated: $key")
            return false
        }
    }

    // 目录预热：进入子目录前，后台预读文件清单与元数据；缓存容量有限，避免无限占用堆内存。
    internal data class DirectorySnapshot(
        val files: Array<File>,
        val metadata: HashMap<String, FileRowMetadata>,
        val directoryCount: Int,
        val rootModified: Long,
        val cachedAt: Long
    )
    internal val directorySnapshotCache = java.util.concurrent.ConcurrentHashMap<String, DirectorySnapshot>()
    // Mutations advance this token so an older in-flight prefetch cannot repopulate stale snapshots.
    internal val directorySnapshotGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    internal val pendingDirectoryPrefetch = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    internal val directoryPrefetchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(4),
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val thumbnailDiskTrimLock = Any()
    private var thumbnailDiskWritesSinceTrim = 0
    private val previewableExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff",
        "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "ts", "mts", "wmv", "flv", "mpg", "mpeg"
    )

    // 优先复用目录扫描阶段已经读取的文件属性，避免 RecyclerView 每次绑定都在主线程
    // 额外执行 lastModified()/length() 两次 stat；只有非目录列表调用才走兼容回退。
    // v3：适中封面 256x192，ImageView 使用 FIT_CENTER，始终完整显示、不裁切。
    internal fun thumbnailKey(file: File, modifiedMillis: Long, sizeBytes: Long): String =
        "thumb-v7|${file.absolutePath}|$modifiedMillis|$sizeBytes"

    private fun thumbnailDiskFile(key: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val dir = File(cacheDir, "file_thumbnails")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$digest.jpg")
    }

    // 磁盘缓存保存适配大图封面的预览；再次进入目录时不必重新扫描整张图片或抽取视频帧。
    internal fun loadOrCreateFileThumbnail(file: File, key: String): android.graphics.Bitmap? {
        val cachedFile = thumbnailDiskFile(key)
        if (cachedFile.isFile) {
            val cached = FileThumbnailDecoder.cached(cachedFile, 256, 192)
            if (cached != null) {
                cachedFile.setLastModified(System.currentTimeMillis())
                return cached
            }
            cachedFile.delete()
        }
        val bitmap = createFileThumbnail(file) ?: return null
        try {
            // Use a unique sibling temp file: an Activity can be recreated while an older
            // prefetch is still finishing, so a fixed "name.tmp" can be concurrently truncated.
            // Publish only after the JPEG is complete and synced; never delete a valid cache entry
            // merely because an atomic rename is unavailable on the current filesystem.
            val parent = cachedFile.parentFile ?: return bitmap
            if (!parent.exists() && !parent.mkdirs()) return bitmap
            val temporary = File.createTempFile(cachedFile.nameWithoutExtension + ".", ".tmp", parent)
            try {
                java.io.FileOutputStream(temporary).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) {
                        throw java.io.IOException("缩略图编码失败")
                    }
                    out.flush()
                    out.fd.sync()
                }
                try {
                    java.nio.file.Files.move(
                        temporary.toPath(), cachedFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(
                        temporary.toPath(), cachedFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            // 清理目录需要枚举并按时间排序；每批缩略图写入后再清理，避免每张图都触发全目录扫描。
            if (shouldTrimThumbnailDiskCache()) {
                trimThumbnailDiskCache(256L * 1024L * 1024L)
            }
        } catch (_: Exception) { }
        return bitmap
    }

    private fun shouldTrimThumbnailDiskCache(): Boolean = synchronized(thumbnailDiskTrimLock) {
        thumbnailDiskWritesSinceTrim++
        if (thumbnailDiskWritesSinceTrim >= 12) {
            thumbnailDiskWritesSinceTrim = 0
            true
        } else {
            false
        }
    }

    private fun trimThumbnailDiskCache(maxBytes: Long) {
        try {
            val dir = File(cacheDir, "file_thumbnails")
            val files = ArrayList<Triple<File, Long, Long>>()
            java.nio.file.Files.newDirectoryStream(dir.toPath()).use { stream ->
                for (path in stream) {
                    val file = path.toFile()
                    if (file.isFile && !java.nio.file.Files.isSymbolicLink(path)) {
                        files += Triple(file, file.lastModified(), file.length().coerceAtLeast(0L))
                    }
                }
            }
            files.sortBy { it.second }
            var total = files.fold(0L) { sum, item ->
                if (Long.MAX_VALUE - sum < item.third) Long.MAX_VALUE else sum + item.third
            }
            for ((file, _, size) in files) {
                if (total <= maxBytes) break
                if (file.delete()) total -= size
            }
        } catch (_: Exception) { }
    }

    internal var videoFile: File? = null
    internal var carrierFileList: List<File> = emptyList()
    internal var stegoFile: File? = null
    internal var extractFileList: List<File> = emptyList()
    internal var activeExtractQueueFile: File? = null
    internal var outDirFile: File? = null
    internal var outDirUri: Uri? = null
    @Volatile internal var activeEmbedOutputUri: Uri? = null
    internal var fileList: List<File> = emptyList()
    // 简易串行任务队列：保存「载体 + 待藏文件」，由用户手动开始，避免与当前单任务流程冲突。
    internal data class EmbedQueueItem(val carrier: File, val files: List<File>, val label: String)
    internal val embedQueue = mutableListOf<EmbedQueueItem>()
    // Kept in the durable pending queue until the output-name dialog is confirmed and dispatch begins.
    internal var activeQueueItem: EmbedQueueItem? = null
    internal var queueRunning = false
    internal var queueAwaitingEmbedFinish = false
    // All queue scheduling is serialized on the Activity/UI thread. Keep one retry runnable
    // outstanding so a transient foreground-task handoff cannot silently strand item #2.
    private var queueAdvanceScheduled = false

    internal lateinit var tvVideo: TextView
    internal lateinit var tvFiles: TextView
    internal lateinit var tvStego: TextView
    internal lateinit var tvDir: TextView
    internal lateinit var tvStatus: TextView
    internal lateinit var tvCapacityAdvice: TextView
    private lateinit var btnShowQueue: TextView
    private lateinit var btnRunQueue: TextView
    internal lateinit var btnShowExtractQueue: TextView
    internal lateinit var etPwd: EditText
    internal lateinit var etPwdExtract: EditText
    internal lateinit var progress: ProgressBar

    internal lateinit var scrollView: ScrollView
    internal lateinit var root: LinearLayout

    private val CHANNEL_ID = "file_tasks_foreground"
    // 与 FileTaskForegroundService 使用同一通知 ID，避免同一隐藏任务出现两条通知。
    private val NOTIFICATION_ID = 73106
    private val LEGACY_NOTIFICATION_ID = 1001
    private lateinit var notificationManager: NotificationManager
    internal var isTaskRunning = false
    internal var cancelEmbedButton: TextView? = null
    internal var activeTaskIsExtract = false
    // The foreground service owns execution; this Activity-owned dialog is only its UI.
    internal var stegoProgressDialog: AlertDialog? = null
    internal var stegoProgressDialogText: TextView? = null
    internal var stegoProgressDialogStats: TextView? = null
    internal var stegoProgressDialogBar: ProgressBar? = null
    internal var stegoProgressDialogTitle: String? = null
    internal var stegoProgressDialogDetail: String? = null
    internal var stegoProgressDialogStatsText: String? = null
    internal var stegoProgressCancelPending = false
    internal var suppressStegoProgressDialog = false
    @Volatile private var diagnosticStage: String = "应用启动"

    internal lateinit var prefs: SharedPreferences
    internal var lastEmbedTreeUri: Uri? = null
    internal var cancelExtractRequested = false
    internal var cancelEmbedRequested = false
    internal var magicTag = "VDSTG1"           
    internal var hashIterations = 150000       
    internal var themeId = 0
    // 0省内存 / 1均衡 / 2高速 / 3极限；只调整普通I/O缓冲，不改变加密分块格式。
    @Volatile internal var performanceMode = com.example.videostego.core.DevicePerformanceProfile.MODE_AUTO_MAX

    internal var colorPrimary = "#007AFF"
    internal var colorBg = "#F4F6F8"
    internal var colorCard = "#FFFFFF"
    internal var colorTextMain = "#1A1A1A"
    internal var colorTextSub = "#888888"
    internal var colorInputBg = "#F7F8FA"
    internal var colorInputStroke = "#E5E5EA"
    // 隐写工作台当前页：0=隐藏文件，1=提取文件。记住用户上次使用的操作页。
    internal var stegoWorkspaceMode = 0
    internal var notificationsEnabled = true
    // 1=载体，2=待隐藏文件，3=待提取隐写文件；统一交由内置文件管理器选择。
    private var pendingManagerPickerTarget = 0
    internal val taskHistory by lazy { FileTaskHistory(this) }
    @Volatile internal var activeHistoryTaskId = 0L
    private var taskControlReceiverRegistered = false
    private var stegoRuntimeSubscription: AutoCloseable? = null
    @Volatile internal var activeStegoWorkId: UUID? = null
    @Volatile internal var activeForegroundTaskId: String? = null
    internal var activeStegoWorkObserver: Observer<WorkInfo?>? = null
    internal var activeStegoRecoveryObserver: Observer<List<WorkInfo>>? = null
    private val taskControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AppTaskControl.ACTION_CANCEL_STEGO_TASK) return
            activeStegoWorkId?.let { workId ->
                StegoVstWorkScheduler.cancel(applicationContext, workId)
                uiThread {
                    tvStatus.text = if (activeTaskIsExtract) "任务中心已请求取消后台提取任务…" else "任务中心已请求取消后台隐藏任务…"
                    cancelEmbedButton?.isEnabled = false
                    cancelEmbedButton?.text = "正在取消…"
                }
                return
            }
            if (!StegoTaskRuntime.isRunning()) return
            StegoTaskRuntime.requestCancel()
            if (activeTaskIsExtract) {
                uiThread {
                    tvStatus.text = "任务中心已请求取消提取，正在安全清理…"
                    cancelEmbedButton?.isEnabled = false
                    cancelEmbedButton?.text = "正在安全停止…"
                }
            } else {
                uiThread {
                    tvStatus.text = "任务中心已请求取消隐藏，正在安全清理…"
                    cancelEmbedButton?.isEnabled = false
                    cancelEmbedButton?.text = "正在安全停止…"
                }
            }
        }
    }

    internal fun dp2px(dp: Float): Int {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics).toInt()
    }

    override fun onResume() {
        super.onResume()
        SecurityPrivacyPolicy.applyWindowSecurity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecurityPrivacyPolicy.applyWindowSecurity(this)
        // Recover cache space after process death without scanning or modifying user folders.
        Thread({
            runCatching { com.example.videostego.core.AtomicFileCommit.cleanupExpiredTemps(cacheDir) }
            runCatching { TempCacheCleaner.cleanStaleOrphaned(applicationContext, includeThumbnails = false) }
        }, "stego-stale-output-cleanup").apply { isDaemon = true; start() }
        // Task-history JSON recovery can touch disk; never perform it during first-frame creation.
        thread(name = "task-history-recovery") {
            val protectedHistoryIds = TaskHistoryProtection.protectedIds(applicationContext)
            runCatching { taskHistory.recoverOrphanedTasks(protectedHistoryIds) }
        }
        
        prefs = getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
        // One-time migration: old builds stored the selection toggle in a different
        // preference file from the selected paths. Default to session-only selection
        // and purge stale paths left by an APK upgrade; destination folders are retained.
        if (!prefs.getBoolean("workspace_selection_reset_v1", false)) {
            prefs.edit()
                .putBoolean("persist_workspace_selection", false)
                .remove("workspace_carrier_paths")
                .remove("workspace_payload_paths")
                .remove("workspace_extract_paths")
                .putBoolean("workspace_selection_reset_v1", true)
                .apply()
            getSharedPreferences("professional_file_manager", Context.MODE_PRIVATE)
                .edit().remove("persist_workspace_selection").apply()
        }
        magicTag = prefs.getString("magic_tag", "VDSTG1") ?: "VDSTG1"
        hashIterations = prefs.getInt("hash_iterations", 150000)
        themeId = prefs.getInt("theme_id", 0)
        performanceMode = prefs.getInt("performance_mode", com.example.videostego.core.DevicePerformanceProfile.MODE_AUTO_MAX).coerceIn(0, 4)
        com.example.videostego.core.DevicePerformanceProfile.setMode(this, performanceMode)
        stegoWorkspaceMode = prefs.getInt("stego_workspace_mode", 0).coerceIn(0, 1)
        notificationsEnabled = prefs.getBoolean("task_notifications_enabled", true)
        pendingManagerPickerTarget = prefs.getInt("pending_manager_picker_target", 0).coerceIn(0, 3)

        applyThemeColors()

        window.statusBarColor = Color.parseColor(colorPrimary)
        window.navigationBarColor = Color.parseColor(colorBg)
        
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        val isIncomingShare = intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE
        if (!isIncomingShare) requestPermissions()

        scrollView = ScrollView(this).apply {
            // 主界面长列表滚动更跟手；关闭过度拉伸减少“橡皮筋感”带来的顿挫
            isSmoothScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp2px(12f))
        }
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp2px(16f), dp2px(20f), dp2px(16f), dp2px(24f))
        scrollView.addView(root)

        // Unified in-app shell: the steganography workspace is the launcher/default tab.
        // File browsing, task history and settings remain first-class destinations.
        val appShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(colorBg))
        }
        appShell.addView(scrollView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        appShell.addView(buildMainBottomNavigation(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp2px(58f)
        ))
        setContentView(appShell)
        val taskControlFilter = IntentFilter(AppTaskControl.ACTION_CANCEL_STEGO_TASK)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(taskControlReceiver, taskControlFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(taskControlReceiver, taskControlFilter)
        }
        taskControlReceiverRegistered = true
        // 同步搭建工作区 UI，去掉「正在加载工作区…」整页占位，避免从文件管理返回时闪白。
        if (!isFinishing && !isDestroyed) {
            buildUI()
            restoreWorkspaceSelectionState()
            restorePersistentEmbedQueue()
        }
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            // Keep the current workspace selection across Activity/process recreation while
            // FileManagerActivity is on top. This is transient saved-instance state only:
            // it does not opt the user into restoring selections on a fresh app launch.
            restoreTransientWorkspaceSelectionState(savedInstanceState)
            // Durable pending extraction queue is authoritative over transient selections.
            restorePersistentExtractQueue()
            attachStegoTaskRuntimeListener()
            restoreActiveVstWork()
            handleIncomingShare(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShare(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingShare(source: Intent?) {
        if (source == null) return
        val uris = linkedSetOf<Uri>()
        when (source.action) {
            Intent.ACTION_SEND -> {
                (if (Build.VERSION.SDK_INT >= 33) source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                 else source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val shared = if (Build.VERSION.SDK_INT >= 33) source.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                shared?.let { uris.addAll(it) }
            }
            Intent.ACTION_VIEW -> source.data?.let { uris.add(it) }
        }
        source.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let { uris.add(it) }
        }
        source.data?.let { if (source.action == Intent.ACTION_SEND || source.action == Intent.ACTION_SEND_MULTIPLE) uris.add(it) }
        if (uris.isEmpty()) return
        // 清除一次性分享 Intent，避免 Activity 因旋转或系统回收重建时重复导入。
        setIntent(Intent(this, MainActivity::class.java))
        val items = arrayOf("作为视频载体", "作为待隐藏文件", "作为待提取隐写文件")
        AlertDialog.Builder(this)
            .setTitle(if (uris.size == 1) "导入分享文件" else "导入 ${uris.size} 个分享文件")
            .setItems(items) { _, which ->
                val target = when (which) { 0 -> 1; 1 -> 2; else -> 3 }
                importSharedUris(uris.toList(), target, source.flags)
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@MainActivity) }
    }

    private fun importSharedUris(uris: List<Uri>, target: Int, grantFlags: Int) {
        if (uris.isEmpty()) return
        toast("正在导入 ${uris.size} 个分享文件…")
        thread(name = "shared-file-import") {
            val imported = uris.mapNotNull { uri ->
                com.example.videostego.core.StegoProEngine.Saf.persistReadWritePermission(this, uri, grantFlags)
                copySafUriToCache(uri)
            }
            runOnUiThread {
                if (imported.isEmpty()) {
                    toast("分享文件导入失败")
                    return@runOnUiThread
                }
                when (target) {
                    1 -> {
                        carrierFileList = imported
                        videoFile = imported.first()
                        tvVideo.text = buildCarrierCountSummary(carrierFileList)
                        stegoWorkspaceMode = 0
                        refreshCapacityAdviceViews()
                    }
                    2 -> {
                        fileList = imported
                        tvFiles.text = buildPayloadCountSummary(imported)
                        stegoWorkspaceMode = 0
                        refreshCapacityAdviceViews()
                    }
                    3 -> {
                        extractFileList = imported
                        stegoFile = imported.first()
                        runCatching { persistExtractQueue() }.onFailure { error ->
                            toast("提取队列保存失败：${error.message ?: "存储错误"}")
                        }
                        updateExtractQueueViews()
                        stegoWorkspaceMode = 1
                    }
                }
                prefs.edit().putInt("stego_workspace_mode", stegoWorkspaceMode).apply()
                buildUI()
                toast("已导入 ${imported.size} 个文件")
            }
        }
    }

    /**
     * 将未捕获崩溃写入应用专属外部目录；不需要额外存储权限。
     * APK 独立运行时也能留下日志，方便后续定位大文件处理崩溃。
     */
    internal fun recordDiagnostic(message: String, error: Throwable? = null) {
        diagnosticStage = message
        DiagnosticCenter.record(this, if (message.contains("提取")) "提取" else if (message.contains("隐藏")) "隐藏" else "运行", message, error = error, severity = if (error != null) "ERROR" else "INFO")
    }

    private fun buildMainBottomNavigation(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp2px(6f), dp2px(3f), dp2px(6f), dp2px(3f))
            setBackgroundColor(Color.parseColor(colorCard))
            elevation = dp2px(8f).toFloat()
        }
        val items = listOf(
            Triple("◈\n隐写", true) { },
            Triple("▤\n文件", false) {
                // 底部「文件」是完整文件浏览，不是选载体。选载体请走工作区里的「选择载体文件」。
                val managerIntent = Intent(this, FileManagerActivity::class.java).apply {
                    // 普通浏览使用独立 Activity 实例，不复用可能处于选择器状态的旧实例。
                    putExtra("picker_mode", false)
                    putExtra("return_selection_target", 0)
                    putExtra("browse_mode", true)
                }
                startActivity(managerIntent)
            },
            Triple("☷\n任务", false) {
                startActivity(Intent(this, FileManagerActivity::class.java).apply {
                    putExtra("browse_mode", true)
                    putExtra("picker_mode", false)
                    putExtra("return_selection_target", 0)
                    putExtra("open_task_center", true)
                })
            },
            Triple("⚙\n设置", false) { showSettingsDialog() }
        )
        items.forEach { (label, selected, action) ->
            val item = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 0.95f)
                setTextColor(Color.parseColor(if (selected) colorPrimary else colorTextSub))
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
                if (selected) setTypeface(null, Typeface.BOLD)
            }
            bar.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        return bar
    }

    private fun buildUI() {
        buildMainUiContent()
    }

    internal fun rebuildTheme() {
        applyThemeColors()
        window.statusBarColor = Color.parseColor(colorPrimary)
        window.navigationBarColor = Color.parseColor(colorBg)
        buildUI() 
    }


    internal fun isPreviewableFile(file: File): Boolean {
        return file.extension.lowercase(java.util.Locale.ROOT) in previewableExtensions
    }

    internal fun fileIsImageForPicker(file: File): Boolean = file.extension.lowercase(java.util.Locale.ROOT) in
        setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff")

    internal fun fileIsVideoForPicker(file: File): Boolean = file.extension.lowercase(java.util.Locale.ROOT) in
        setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "ts", "mts", "wmv", "flv", "mpg", "mpeg")

    // 文件管理器与选择器共用同一套有界解码器，避免不同页面对同一格式表现不一致。
    private fun createFileThumbnail(file: File): android.graphics.Bitmap? {
        return if (file.extension.lowercase(java.util.Locale.ROOT) in setOf(
                "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff"
            )) {
            FileThumbnailDecoder.image(file, 256, 192)
        } else {
            FileThumbnailDecoder.video(file, 256, 192, applicationContext)
        }
    }

    /**
     * If Glide cannot decode a picker image/video, retry through the shared bounded SDK
     * decoder. The picker previously hid its type icon immediately and had no error fallback,
     * so a single Glide failure left a permanently blank preview.
     */
    internal fun enqueuePickerGlideFallback(
        file: File,
        cacheKey: String,
        requestTag: String,
        generation: Int,
        expectedLength: Long,
        expectedModified: Long,
        preview: android.widget.ImageView,
        icon: View
    ) {
        if (!pendingThumbnailKeys.add(cacheKey)) return
        lateinit var task: Runnable
        task = Runnable {
            try {
                if (generation != filePickerGeneration || Thread.currentThread().isInterrupted) return@Runnable
                if (!file.isFile ||
                    (expectedLength >= 0L && file.length() != expectedLength) ||
                    (expectedModified >= 0L && file.lastModified() != expectedModified)) {
                    return@Runnable
                }
                var bitmap = thumbnailCache.get(cacheKey)
                if (bitmap == null || bitmap.isRecycled) {
                    bitmap = loadOrCreateFileThumbnail(file, cacheKey)
                    if (bitmap != null && !bitmap.isRecycled) thumbnailCache.put(cacheKey, bitmap)
                }
                val result = bitmap
                if (result != null && !result.isRecycled && !Thread.currentThread().isInterrupted &&
                    generation == filePickerGeneration && file.isFile &&
                    (expectedLength < 0L || file.length() == expectedLength) &&
                    (expectedModified < 0L || file.lastModified() == expectedModified)) {
                    runOnUiThread {
                        if (generation == filePickerGeneration && preview.tag == requestTag &&
                            !isFinishing && !isDestroyed && !result.isRecycled) {
                            preview.setImageBitmap(result)
                            preview.visibility = View.VISIBLE
                            icon.visibility = View.GONE
                        }
                    }
                } else if (result == null && !Thread.currentThread().isInterrupted) {
                    DiagnosticLog.w("FileManagerThumb", "picker Glide fallback returned null: ${file.name}")
                }
            } catch (error: Exception) {
                if (!Thread.currentThread().isInterrupted) {
                    DiagnosticLog.w("FileManagerThumb", "picker Glide fallback failed: ${file.name}", error)
                }
            } finally {
                pendingThumbnailTasks.remove(cacheKey, task)
                pendingThumbnailKeys.remove(cacheKey)
            }
        }
        enqueueMainThumbnailTask(cacheKey, task)
    }

    // 统一彩色类型徽标：压缩包使用同一视觉体系，以格式文字和颜色区分。
    internal fun applyFileTypeBadge(icon: TextView, file: File, isDirectory: Boolean = file.isDirectory) {
        val ext = file.extension.lowercase(java.util.Locale.ROOT)
        if (isDirectory) {
            // 接近系统文件夹观感：暖黄底 + 文件夹符号
            icon.text = "📁"
            icon.textSize = 26f
            icon.setTextColor(Color.parseColor("#C9A227"))
            icon.typeface = Typeface.DEFAULT
            icon.background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFF8E7"))
                cornerRadius = dp2px(14f).toFloat()
                setStroke(dp2px(1f), Color.parseColor("#F0D78C"))
            }
            return
        }
        val (label, color) = when {
            ext == "zip" -> "ZIP" to "#2878D0"
            ext == "rar" -> "RAR" to "#8257C5"
            ext == "7z" -> "7Z" to "#D88728"
            ext == "tar" || ext == "gz" || ext == "tgz" -> "TAR" to "#278A70"
            ext in setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v") -> "▶" to "#247E9D"
            ext in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "tif", "tiff") -> "IMG" to "#268B68"
            ext == "apk" -> "APK" to "#398B55"
            ext == "pdf" -> "PDF" to "#C34D4D"
            ext in setOf("mp3", "wav", "flac", "aac", "m4a") -> "♪" to "#9866B5"
            else -> (ext.uppercase(java.util.Locale.ROOT).take(4).ifBlank { "FILE" }) to "#64748B"
        }
        icon.text = label
        icon.textSize = if (label.length > 3) 11f else 13f
        icon.setTextColor(Color.WHITE)
        icon.typeface = Typeface.create("sans-serif-bold", Typeface.BOLD)
        icon.background = GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp2px(12f).toFloat()
        }
    }

    // ================== 核心：内置文件选择器（修复大文件与排版问题） ==================

    /** 根据载荷体积给出粗略容量与载体建议（非精确隐写上限，仅帮助用户选载体）。 */
    internal fun buildCapacityAdvice(carrier: File?, files: List<File>): String {
        val payload = files.sumOf { it.length() }
        if (files.isEmpty()) return "容量预估：请先选择要隐藏的文件"
        val overhead = (payload * 0.08).toLong() + 256L * 1024L
        val need = payload + overhead
        val base = "载荷约 ${formatSize(payload)}，预估写入需求约 ${formatSize(need)}"
        if (carrier == null) {
            return "$base\n建议：优先更大的 MP4/ZIP；PDF 适合中小附件；未知类型走 VST 封装。"
        }
        val room = carrier.length()
        val ext = carrier.extension.lowercase(java.util.Locale.ROOT)
        val kind = when {
            ext in setOf("mp4", "m4v", "mov", "mkv") -> "视频载体"
            ext == "zip" || ext == "apk" -> "ZIP 类载体"
            ext == "pdf" -> "PDF 载体"
            else -> "通用/VST 载体"
        }
        val fit = when {
            room <= 0L -> "无法读取载体大小"
            need <= room / 50 && ext in setOf("mp4", "m4v", "mov", "mkv") -> "载体充足，视频方案通常较稳妥"
            need <= room / 5 -> "载体偏紧，建议换更大文件降低失败率"
            need > room && ext in setOf("mp4", "m4v", "mov", "mkv") -> "载体偏小，建议换更大视频或改用 ZIP/VST"
            else -> "可尝试当前载体；失败请换更大文件或 ZIP/VST"
        }
        return "$base\n当前$kind「${carrier.name}」${formatSize(room)} — $fit"
    }

    /** 主界面载体统计：展示数量、总容量、格式构成和首个载体，避免多选时信息丢失。 */
    internal fun buildCarrierCountSummary(files: List<File>): String {
        if (files.isEmpty()) return "载体：未选择"
        val sizedFiles = files.map { file -> file to runCatching { file.length().coerceAtLeast(0L) }.getOrDefault(0L) }
        val total = sizedFiles.fold(0L) { sum, item ->
            if (Long.MAX_VALUE - sum < item.second) Long.MAX_VALUE else sum + item.second
        }
        val formats = files.groupingBy { it.extension.ifBlank { "无扩展名" }.uppercase(Locale.ROOT) }
            .eachCount().entries.sortedByDescending { it.value }.take(3)
            .joinToString(" · ") { "${it.key} ${it.value}" }
        val current = files.first().name
        return "载体：${files.size} 个\n总容量：${formatSize(total)}\n格式：$formats\n首个载体：$current"
    }

    /** 待隐藏文件统计：同时呈现总量、格式构成和最大单文件，方便判断容量风险。 */
    internal fun buildPayloadCountSummary(files: List<File>): String {
        if (files.isEmpty()) return "待隐藏文件：未选择"
        val sizedFiles = files.map { file -> file to runCatching { file.length().coerceAtLeast(0L) }.getOrDefault(0L) }
        val total = sizedFiles.fold(0L) { sum, item ->
            if (Long.MAX_VALUE - sum < item.second) Long.MAX_VALUE else sum + item.second
        }
        val formats = files.groupingBy { file ->
            when (file.extension.lowercase(Locale.ROOT)) {
                "mp4", "mkv", "mov", "m4v", "avi", "webm" -> "视频"
                "jpg", "jpeg", "png", "gif", "webp", "bmp" -> "图片"
                "zip", "7z", "rar", "tar", "gz", "bz2", "xz" -> "压缩包"
                "pdf", "doc", "docx", "txt", "rtf", "ppt", "pptx", "xls", "xlsx" -> "文档"
                else -> "其他"
            }
        }.eachCount().entries.sortedByDescending { it.value }.take(4)
            .joinToString(" · ") { "${it.key} ${it.value}" }
        val largest = sizedFiles.maxByOrNull { it.second }
        val largestText = largest?.let { "${it.first.name}（${formatSize(it.second)}）" } ?: "未知"
        return "待隐藏文件：${files.size} 个\n总大小：${formatSize(total)}\n类型构成：$formats\n最大文件：$largestText"
    }

    /**
     * Persist destination folders independently. Carrier/payload selections are session-only
     * by default and are written only after an explicit opt-in in Settings.
     */
    internal fun persistWorkspaceSelectionState() {
        if (!::prefs.isInitialized) return
        val editor = prefs.edit()
        if (prefs.getBoolean("persist_workspace_selection", false)) {
            editor.putStringSet("workspace_carrier_paths", carrierFileList.mapNotNull { file ->
                runCatching { file.canonicalPath }.getOrNull()
            }.toSet())
            editor.putStringSet("workspace_payload_paths", fileList.mapNotNull { file ->
                runCatching { file.canonicalPath }.getOrNull()
            }.toSet())
            editor.putStringSet("workspace_extract_paths", extractFileList.mapNotNull { file ->
                runCatching { file.canonicalPath }.getOrNull()
            }.toSet())
        } else {
            editor.remove("workspace_carrier_paths")
                .remove("workspace_payload_paths")
                .remove("workspace_extract_paths")
        }
        // Output destinations are user preferences, not file selections; keep them across restarts.
        editor.putString("workspace_embed_tree_uri", lastEmbedTreeUri?.toString())
        editor.putString("workspace_extract_tree_uri", outDirUri?.toString())
        editor.putString("workspace_extract_directory", outDirFile?.absolutePath)
        editor.apply()
    }

    private fun restoreTransientWorkspaceSelectionState(state: Bundle?) {
        if (state == null) return
        fun restore(key: String): List<File> = state.getStringArrayList(key).orEmpty()
            .mapNotNull { raw -> runCatching { File(raw).canonicalFile }.getOrNull() }
            .filter { it.exists() && it.isFile && it.canRead() }
            .distinctBy { it.absolutePath }

        val restoredCarriers = restore(STATE_CARRIER_PATHS)
        val restoredPayloads = restore(STATE_PAYLOAD_PATHS)
        val restoredExtracts = restore(STATE_EXTRACT_PATHS)
        // Only replace each selection when that key was actually saved. This keeps
        // compatibility with older saved states and avoids clearing unrelated choices.
        if (state.containsKey(STATE_CARRIER_PATHS)) {
            carrierFileList = restoredCarriers
            videoFile = restoredCarriers.firstOrNull()
        }
        if (state.containsKey(STATE_PAYLOAD_PATHS)) fileList = restoredPayloads
        if (state.containsKey(STATE_EXTRACT_PATHS)) {
            extractFileList = restoredExtracts
            stegoFile = restoredExtracts.firstOrNull()
        }
        if (this::tvVideo.isInitialized) tvVideo.text = buildCarrierCountSummary(carrierFileList)
        if (this::tvFiles.isInitialized) tvFiles.text = buildPayloadCountSummary(fileList)
        if (this::tvStego.isInitialized) tvStego.text = if (stegoFile == null) {
            "未选择隐写文件"
        } else {
            "已选：${stegoFile!!.name} (${formatSize(stegoFile!!.length())})"
        }
        if (this::tvCapacityAdvice.isInitialized) refreshCapacityAdviceViews()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Bundle state survives configuration/process recreation for this task stack,
        // but is not a persistent preference and is discarded on a fresh app launch.
        fun paths(files: List<File>): ArrayList<String> = ArrayList(files.mapNotNull { file ->
            runCatching { file.canonicalPath }.getOrNull()
        })
        outState.putStringArrayList(STATE_CARRIER_PATHS, paths(if (carrierFileList.isNotEmpty()) carrierFileList else listOfNotNull(videoFile)))
        outState.putStringArrayList(STATE_PAYLOAD_PATHS, paths(fileList))
        outState.putStringArrayList(STATE_EXTRACT_PATHS, paths(if (extractFileList.isNotEmpty()) extractFileList else listOfNotNull(stegoFile)))
        super.onSaveInstanceState(outState)
    }

    /** Restore optional file selections and always restore valid output destinations. */
    private fun restoreWorkspaceSelectionState() {
        fun restoreFiles(key: String): List<File> = prefs.getStringSet(key, emptySet()).orEmpty()
            .mapNotNull { raw -> runCatching { File(raw).canonicalFile }.getOrNull() }
            .filter { it.isFile && it.canRead() }
            .distinctBy { it.absolutePath }
        if (prefs.getBoolean("persist_workspace_selection", false)) {
            carrierFileList = restoreFiles("workspace_carrier_paths")
            videoFile = carrierFileList.firstOrNull()
            fileList = restoreFiles("workspace_payload_paths")
            extractFileList = restoreFiles("workspace_extract_paths")
            stegoFile = extractFileList.firstOrNull()
        } else {
            carrierFileList = emptyList()
            videoFile = null
            fileList = emptyList()
            extractFileList = emptyList()
            stegoFile = null
            prefs.edit().remove("workspace_carrier_paths")
                .remove("workspace_payload_paths")
                .remove("workspace_extract_paths").apply()
        }
        lastEmbedTreeUri = prefs.getString("workspace_embed_tree_uri", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        outDirUri = prefs.getString("workspace_extract_tree_uri", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        outDirFile = prefs.getString("workspace_extract_directory", null)?.let { raw -> runCatching { File(raw).takeIf { it.isDirectory } }.getOrNull() }
        // A URI is usable only while Android still retains its read/write grant.
        if (lastEmbedTreeUri != null && !SafTreePermission.hasReadWrite(this, lastEmbedTreeUri!!)) lastEmbedTreeUri = null
        if (outDirUri != null && !SafTreePermission.hasReadWrite(this, outDirUri!!)) outDirUri = null
        if (this::tvVideo.isInitialized) tvVideo.text = buildCarrierCountSummary(carrierFileList)
        if (this::tvFiles.isInitialized) tvFiles.text = buildPayloadCountSummary(fileList)
        if (this::tvStego.isInitialized) tvStego.text = if (stegoFile == null) "未选择隐写文件" else "已选：${stegoFile!!.name} (${formatSize(stegoFile!!.length())})"
        if (this::tvDir.isInitialized) tvDir.text = when {
            outDirUri != null -> "已选择保存文件夹：\n${getSafTreeDisplayPath(outDirUri!!)}"
            outDirFile != null -> "已选择保存文件夹：\n${outDirFile!!.absolutePath}"
            else -> "未选文件夹"
        }
        refreshCapacityAdviceViews()
    }

    internal fun refreshCapacityAdviceViews() {
        if (this::tvCapacityAdvice.isInitialized) {
            tvCapacityAdvice.text = buildCapacityAdvice(videoFile, fileList)
        }
    }

    /** 将 SAF 文档复制到应用私有持久目录，避免 WorkManager 执行期间缓存被系统回收。 */
    internal fun copySafUriToCache(uri: Uri): File? {
        // Retain the original document grant as task provenance; the durable private
        // staged copy remains the worker's recovery source if a provider later revokes it.
        runCatching {
            UnifiedStorage(applicationContext).rememberDocument(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        if (prefs.getBoolean("auto_cleanup_stale_inputs", true)) {
            PersistentTaskInputStore.cleanupExpired(applicationContext)
        }
        return PersistentTaskInputStore.copyFromUri(applicationContext, uri, ioBufferSize())
            ?: run {
                toast("导入 SAF 文件失败：无法创建持久化副本")
                null
            }
    }

    /** Persist selected extraction inputs independently from the optional selection-memory setting. */
    internal fun persistExtractQueue() {
        StegoWorkspaceExtractQueueStore.save(applicationContext.noBackupFilesDir, extractFileList)
    }

    private fun restorePersistentExtractQueue() {
        val root = applicationContext.noBackupFilesDir
        if (!StegoWorkspaceExtractQueueStore.hasRecord(root)) {
            updateExtractQueueViews()
            return
        }
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        extractFileList = restored.files
        stegoFile = extractFileList.firstOrNull()
        updateExtractQueueViews()
        if (this::tvStatus.isInitialized) {
            tvStatus.text = when {
                restored.wasCorrupt -> "上次提取队列记录损坏，已安全清空"
                restored.discardedFiles > 0 -> "已恢复 ${restored.files.size} 个待提取文件，${restored.discardedFiles} 个源文件已变化并移除"
                restored.files.isNotEmpty() -> "已恢复 ${restored.files.size} 个待提取文件；请重新输入密码并手动开始"
                else -> "提取队列为空"
            }
        }
    }

    private fun updateExtractQueueViews() {
        if (this::btnShowExtractQueue.isInitialized) {
            btnShowExtractQueue.text = "查看提取队列（${extractFileList.size}）"
        }
        if (this::tvStego.isInitialized) {
            tvStego.text = when {
                extractFileList.isEmpty() -> "未选隐写文件"
                extractFileList.size == 1 -> "已选：${extractFileList.first().name} (${formatSize(extractFileList.first().length())})"
                else -> "已选 ${extractFileList.size} 个隐写文件（共 ${formatSize(extractFileList.sumOf { it.length() })}）"
            }
        }
    }

    internal fun showExtractQueueDialog() {
        val names = if (extractFileList.isEmpty()) "提取队列为空" else extractFileList.mapIndexed { index, file ->
            "${index + 1}. ${file.name} (${formatSize(file.length())})"
        }.joinToString("\n")
        val builder = AlertDialog.Builder(this)
            .setTitle("提取队列（${extractFileList.size} 个）")
            .setMessage(names)
            .setPositiveButton("关闭", null)
        if (extractFileList.isNotEmpty()) {
            builder.setNeutralButton("清空队列") { _, _ ->
                if (isTaskRunning && activeTaskIsExtract) {
                    toast("提取任务执行期间不能清空队列")
                } else {
                    extractFileList = emptyList()
                    stegoFile = null
                    activeExtractQueueFile = null
                    StegoWorkspaceExtractQueueStore.clear(applicationContext.noBackupFilesDir)
                    updateExtractQueueViews()
                    toast("提取队列已清空")
                }
            }
        }
        builder.show()
    }

    /** Remove a successful item only after its updated queue snapshot is durably committed. */
    internal fun completeExtractQueueItem(success: Boolean): Boolean {
        val active = activeExtractQueueFile
        if (success && active != null && extractFileList.isNotEmpty()) {
            val committedQueue = try {
                StegoWorkspaceExtractQueueStore.commitCompleted(
                    applicationContext.noBackupFilesDir,
                    extractFileList,
                    active
                )
            } catch (error: Exception) {
                // Output publication already succeeded. Keep the old queue in memory and on
                // disk so a failed queue commit cannot silently discard the input record.
                activeExtractQueueFile = null
                stegoFile = extractFileList.firstOrNull()
                updateExtractQueueViews()
                if (this::tvStatus.isInitialized) {
                    tvStatus.text = "文件已提取成功，但队列状态保存失败；原队列已保留，请检查存储空间后再继续：${error.message ?: "存储错误"}"
                }
                return false
            }
            extractFileList = committedQueue
        }
        activeExtractQueueFile = null
        stegoFile = extractFileList.firstOrNull()
        updateExtractQueueViews()
        if (!success && extractFileList.isNotEmpty() && this::tvStatus.isInitialized) {
            tvStatus.text = "当前提取未完成，${extractFileList.size} 个文件仍保留在队列中，可重新输入密码后重试"
        }
        return success && extractFileList.isNotEmpty()
    }

    internal fun refreshQueueButtonLabels() {
        if (this::btnShowQueue.isInitialized) btnShowQueue.text = "查看队列（${embedQueue.size}）"
        if (this::btnRunQueue.isInitialized) {
            btnRunQueue.text = when {
                queueRunning && isTaskRunning -> "停止队列 / 取消当前"
                queueRunning -> "停止队列"
                else -> "开始运行队列"
            }
        }
    }

    /** Persist pending entries plus the item waiting for picker/name confirmation; dispatched work is task-registry owned. */
    @Throws(IOException::class)
    internal fun saveEmbedQueueSnapshot(active: EmbedQueueItem?, pending: List<EmbedQueueItem>) {
        StegoWorkspaceQueueStore.save(
            applicationContext.noBackupFilesDir,
            (listOfNotNull(active) + pending).map { item ->
                StegoWorkspaceQueueStore.Entry(item.carrier, item.files)
            }
        )
    }

    internal fun persistEmbedQueue() {
        // Once the foreground service has accepted the active job, its durable task
        // manifest/registry owns recovery. Persist only not-yet-started jobs so an
        // Activity recreation cannot replay the same APK after the service resumes it.
        val durableActive = activeQueueItem.takeUnless { isTaskRunning || StegoTaskRuntime.isRunning() }
        runCatching { saveEmbedQueueSnapshot(durableActive, embedQueue) }
            .onFailure { error ->
                if (this::tvStatus.isInitialized) tvStatus.text = "隐藏队列保存失败：${error.message ?: "存储错误"}"
            }
    }

    /** Restore pending queue entries without auto-running or restoring any password. */
    private fun restorePersistentEmbedQueue() {
        val restored = StegoWorkspaceQueueStore.load(applicationContext.noBackupFilesDir)
        embedQueue.clear()
        activeQueueItem = null
        restored.entries.forEach { entry ->
            val validated = runCatching {
                StegoWorkspaceInputValidator.validateEmbed(listOf(entry.carrier), entry.payloads)
            }.getOrNull() ?: return@forEach
            val label = "${validated.carriers.first().name} ← ${validated.hiddenFiles.size} 个文件 (${formatSize(validated.hiddenBytes)})"
            embedQueue += EmbedQueueItem(validated.carriers.first(), validated.hiddenFiles, label)
        }
        if (embedQueue.size != restored.entries.size) persistEmbedQueue()
        refreshQueueButtonLabels()
        if (restored.wasCorrupt) {
            if (this::tvStatus.isInitialized) tvStatus.text = "上次隐藏队列记录损坏，已安全清空"
        } else if (restored.discardedEntries > 0 || embedQueue.isNotEmpty()) {
            if (this::tvStatus.isInitialized) {
                tvStatus.text = if (restored.discardedEntries > 0) {
                    "已恢复 ${embedQueue.size} 项待执行任务，${restored.discardedEntries} 项因源文件变化已移除"
                } else "已恢复 ${embedQueue.size} 项待执行隐藏任务（需重新输入密码后手动开始）"
            }
        }
    }

    private fun returnActiveQueueItemToPending(message: String) {
        val current = activeQueueItem ?: return
        activeQueueItem = null
        embedQueue.add(0, current)
        queueAwaitingEmbedFinish = false
        queueRunning = false
        persistEmbedQueue()
        refreshQueueButtonLabels()
        if (this::tvStatus.isInitialized) tvStatus.text = message
    }

    /** Append carrier/payload combinations atomically in memory and persist once. */
    @Throws(IOException::class)
    internal fun appendCarrierJobsToEmbedQueue(carriers: List<File>, payloads: List<File>): Int {
        if (carriers.isEmpty() || payloads.isEmpty()) throw IOException("载体或待隐藏文件为空")
        val existing = listOfNotNull(activeQueueItem) + embedQueue
        val candidates = existing.map { item ->
            StegoWorkspaceQueuePolicy.Candidate(item.carrier, item.files)
        }
        // Re-selecting a combination that is already queued must not abort the Start
        // action. Preserve existing entries and append only genuinely new carrier jobs.
        val expanded = StegoWorkspaceQueuePolicy.appendCarriersSkippingDuplicates(candidates, carriers, payloads)
        val additions = expanded.drop(candidates.size).map { appended ->
            // 当前为 1:1 配对模式时显示具体文件名；若为广播模式（单载体/单文件回退）显示文件数
            val pairingLabel = when {
                carriers.size == payloads.size && carriers.size > 1 && payloads.size > 1 ->
                    "${appended.carrier.name} → ${appended.payloads[0].name}"  // 1:1 具体文件对
                carriers.size == 1 -> "${appended.carrier.name} ← ${appended.payloads.size} 个文件"
                payloads.size == 1 -> "${appended.carrier.name} → ${appended.payloads[0].name}"
                else -> "${appended.carrier.name} ← ${appended.payloads.size} 个文件"
            }
            val itemBytes = appended.payloads.sumOf { it.length().coerceAtLeast(0L) }
            EmbedQueueItem(appended.carrier, appended.payloads, "$pairingLabel ${formatSize(itemBytes)}")
        }
        // Commit the complete proposed queue before changing the in-memory queue. If the
        // durable write fails, the caller receives the error and the visible queue is intact.
        val durableActive = activeQueueItem.takeUnless { isTaskRunning || StegoTaskRuntime.isRunning() }
        saveEmbedQueueSnapshot(durableActive, embedQueue + additions)
        embedQueue.addAll(additions)
        refreshQueueButtonLabels()
        if (additions.isEmpty() && this::tvStatus.isInitialized) {
            tvStatus.text = "所选组合已在隐藏队列中，正在启动已有队列"
        } else if (additions.size < carriers.size && this::tvStatus.isInitialized) {
            tvStatus.text = "已跳过 ${carriers.size - additions.size} 个重复组合，新增 ${additions.size} 项"
        }
        return additions.size
    }

    internal fun startEmbedQueueIfPossible() {
        if (queueRunning) { toast("队列已在运行"); return }
        if (embedQueue.isEmpty()) { toast("队列为空"); return }
        if (isTaskRunning || StegoTaskRuntime.isRunning()) { toast("请等待当前任务结束"); return }
        if (etPwd.text.length < 3) { toast("密码至少3位"); return }
        queueRunning = true
        refreshQueueButtonLabels()
        runNextQueueItem()
    }

    private fun runNextQueueItem() {
        queueAdvanceScheduled = false
        if (!queueRunning) return
        if (embedQueue.isEmpty()) {
            queueRunning = false
            queueAwaitingEmbedFinish = false
            refreshQueueButtonLabels()
            updateProgress("队列全部完成", 100, force = true)
            return
        }
        if (isTaskRunning || StegoTaskRuntime.isRunning()) {
            scheduleQueueAdvance(350L)
            return
        }
        val job = embedQueue.removeAt(0)
        activeQueueItem = job
        persistEmbedQueue()
        refreshQueueButtonLabels()
        videoFile = job.carrier
        fileList = job.files
        refreshCapacityAdviceViews()
        if (this::tvVideo.isInitialized) tvVideo.text = buildCarrierCountSummary(listOf(job.carrier))
        if (this::tvFiles.isInitialized) {
            tvFiles.text = buildPayloadCountSummary(job.files)
        }
        updateProgress("队列任务：${job.label}", 0, force = true)
        queueAwaitingEmbedFinish = true
        val tree = lastEmbedTreeUri
        if (tree != null) {
            // The destination directory is selected once; both single and batch jobs
            // receive collision-resistant names without per-item filename dialogs.
            if (queueRunning) startQueuedEmbedAutomatically(tree) else startSingleEmbedAutomatically(tree)
        } else {
            startActivityForResult(UnifiedPickerIntents.openDirectory(), 4101)
        }
    }

    private fun startQueuedEmbedAutomatically(treeUri: Uri) {
        val job = activeQueueItem ?: run {
            returnActiveQueueItemToPending("队列状态丢失，任务已保留")
            return
        }
        val carrier = job.carrier
        if (!carrier.isFile || carrier.length() <= 0L || !carrier.canRead()) {
            returnActiveQueueItemToPending("载体不可读取：${carrier.name}，任务已保留")
            return
        }
        if (etPwd.text.length < 3) {
            returnActiveQueueItemToPending("密码无效，任务已保留")
            return
        }
        val outputName = buildQueuedEmbedOutputName(carrier)
        try {
            val fullOutputPath = "${getSafTreeDisplayPath(treeUri)}/$outputName"
            // Keep the active item in the durable snapshot until the foreground service has
            // actually accepted the task. Previously it was removed first; startForeground
            // could then reject a transiently busy runtime without notifying this queue.
            val started = doEmbed(treeUri, outputName, fullOutputPath)
            if (!started) {
                returnActiveQueueItemToPending("${carrier.name} 启动失败，任务已放回队列")
                return
            }
            // The foreground task registry now owns this in-flight operation. Persist only
            // remaining jobs so reopening the app cannot replay a task already being recovered.
            // A queue-snapshot write failure after acceptance must NOT put this carrier back
            // into the pending list: its foreground task is already running.
            runCatching { saveEmbedQueueSnapshot(null, embedQueue) }
                .onFailure { error ->
                    if (this::tvStatus.isInitialized) {
                        tvStatus.text = "隐藏任务已启动；剩余队列记录暂时无法更新：${error.message ?: "存储错误"}"
                    }
                }
        } catch (error: Exception) {
            returnActiveQueueItemToPending("批量隐藏启动失败，任务已保留：${error.message ?: error.javaClass.simpleName}")
            toast("批量隐藏启动失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** Start a single-carrier hide operation without an extra filename-confirmation dialog. */
    internal fun startSingleEmbedAutomatically(treeUri: Uri) {
        val carrier = videoFile
        if (carrier == null || !carrier.isFile || carrier.length() <= 0L || !carrier.canRead()) {
            toast("载体不可读取，请重新选择")
            return
        }
        if (fileList.isEmpty()) {
            toast("请先选择要隐藏的文件")
            return
        }
        if (etPwd.text.length < 3) {
            toast("密码至少3位")
            return
        }
        val selection = try {
            StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), fileList)
        } catch (error: IOException) {
            toast(error.message ?: "隐藏文件选择无效")
            return
        }
        videoFile = selection.carriers.first()
        fileList = selection.hiddenFiles
        val outputName = buildQueuedEmbedOutputName(videoFile!!)
        try {
            val outputPath = "${getSafTreeDisplayPath(treeUri)}/$outputName"
            doEmbed(treeUri, outputName, outputPath)
        } catch (error: Exception) {
            toast("隐藏任务启动失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /**
     * Create a filesystem-safe output name for unattended batch jobs.
     * A random suffix avoids same-millisecond collisions between carriers and avoids
     * asking the user to confirm a name for every item in the queue.
     */
    private fun buildQueuedEmbedOutputName(carrier: File): String {
        val extension = preferredOutputExtension(carrier)
        val base = carrier.name.substringBeforeLast('.', carrier.name)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_', '.', '-')
            .take(48)
            .ifBlank { "carrier" }
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        return "${base}_hidden_${System.currentTimeMillis()}_${token}$extension"
    }

    internal fun onEmbedTaskFinishedForQueue() {
        if (!queueAwaitingEmbedFinish) return
        queueAwaitingEmbedFinish = false
        activeQueueItem = null
        persistEmbedQueue()
        if (!queueRunning) return
        scheduleQueueAdvance(350L)
    }

    /** A failed/cancelled carrier is returned to the front instead of being silently lost. */
    internal fun onEmbedQueueTaskFailed(cancelled: Boolean) {
        activeQueueItem?.let { failed -> embedQueue.add(0, failed) }
        activeQueueItem = null
        queueAwaitingEmbedFinish = false
        queueRunning = false
        queueAdvanceScheduled = false
        persistEmbedQueue()
        refreshQueueButtonLabels()
        uiThread {
            toast(if (cancelled) "当前隐藏已取消，载体任务已放回队列" else "当前隐藏失败，载体任务已放回队列")
        }
    }

    /** Retry queue advancement until both UI and process runtime report idle. */
    private fun scheduleQueueAdvance(delayMs: Long) {
        if (!queueRunning || queueAdvanceScheduled) return
        queueAdvanceScheduled = true
        tvStatus.postDelayed({
            queueAdvanceScheduled = false
            if (!queueRunning) return@postDelayed
            if (isTaskRunning || StegoTaskRuntime.isRunning()) {
                scheduleQueueAdvance(350L)
                return@postDelayed
            }
            runNextQueueItem()
        }, delayMs.coerceAtLeast(100L))
    }

    /**
     * Render the foreground task as a normal modal progress window. Execution, recovery,
     * notification updates and cancellation remain owned by FileTaskForegroundService.
     */
    private fun attachStegoTaskRuntimeListener() {
        stegoRuntimeSubscription?.close()
        val pendingSnapshot = java.util.concurrent.atomic.AtomicReference<StegoTaskRuntime.Snapshot?>(null)
        val drainScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
        stegoRuntimeSubscription = StegoTaskRuntime.addListener { incoming ->
            pendingSnapshot.set(incoming)
            if (incoming.terminal || drainScheduled.compareAndSet(false, true)) {
                uiThread {
                    drainScheduled.set(false)
                    val state = pendingSnapshot.getAndSet(null) ?: return@uiThread
                    if (state.running) {
                    updateStegoProgressDialog(state)
                    isTaskRunning = true
                    activeTaskIsExtract = state.isExtract
                    progress.visibility = View.VISIBLE
                    tvStatus.visibility = View.VISIBLE
                    progress.isIndeterminate = state.percent <= 0
                    if (state.percent > 0) progress.progress = state.percent
                    val statusText = if (state.percent > 0) "${state.detail}（${state.percent}%）" else state.detail
                    if (tvStatus.text?.toString() != statusText) tvStatus.text = statusText
                    val cancelPending = StegoTaskRuntime.isCancelRequested()
                    stegoProgressCancelPending = cancelPending
                    cancelEmbedButton?.visibility = View.VISIBLE
                    cancelEmbedButton?.isEnabled = !cancelPending
                    cancelEmbedButton?.text = if (cancelPending) "正在安全停止…"
                        else if (state.isExtract) "取消当前提取任务" else "取消当前隐藏任务"
                } else {
                    if (state.terminal) updateStegoProgressDialog(state)
                    progress.visibility = View.GONE
                    progress.isIndeterminate = false
                    cancelEmbedButton?.visibility = View.GONE
                    cancelEmbedButton?.isEnabled = true
                    cancelEmbedButton?.text = "取消当前任务"
                    if (state.terminal && isTaskRunning && state.taskId.isNotBlank() && state.taskId == activeForegroundTaskId) {
                        if (!state.isExtract && state.success && !state.resultUri.isNullOrBlank()) {
                            activeEmbedOutputUri = Uri.parse(state.resultUri)
                        }
                        val continueExtractQueue = state.isExtract && completeExtractQueueItem(state.success)
                        // The service has already committed the durable history result and
                        // published the terminal runtime snapshot. Do not finish it twice.
                        finishTaskUi(
                            isExtract = state.isExtract,
                            cancelled = state.cancelled,
                            success = state.success,
                            finishRuntime = false,
                            finishHistory = false
                        )
                        // Advance a multi-carrier hide queue only after the runtime publishes
                        // its terminal success and the foreground task has been marked idle.
                        // A 100% progress event is not a completion signal: the worker may
                        // still be committing/closing the output, which used to strand item 2.
                        if (!state.isExtract && state.success && queueAwaitingEmbedFinish) {
                            onEmbedTaskFinishedForQueue()
                        }
                        scheduleStatusReset(
                            state.detail,
                            if (state.success) 100 else state.percent,
                            delayMs = if (state.success) 6000L else 10000L
                        )
                        if (continueExtractQueue) {
                            tvStatus.postDelayed({
                                if (!isTaskRunning && !isFinishing && stegoFile != null) doExtract()
                            }, 500)
                        }
                    } else if (state.detail == "任务已结束") {
                        tvStatus.text = ""
                        tvStatus.visibility = View.GONE
                    }
                    }
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 平时使用较大的缩略图缓存；系统提示内存紧张时主动让出一半，后台状态则清空预热目录快照。
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            thumbnailCache.trimToSize(thumbnailCacheLimitKb / 2)
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            // Prevent an already-running prefetch from repopulating snapshots immediately
            // after the background memory-trim path clears them.
            synchronized(directorySnapshotCache) {
                directorySnapshotGeneration.incrementAndGet()
                directorySnapshotCache.clear()
            }
        }
    }

    /**
     * Keep the task workspace visible while a long-running operation is active.
     * Moving the app to the background leaves the foreground service in control;
     * the Activity only observes the shared task snapshot.
     */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val hasActiveTask = isTaskRunning || activeStegoWorkId != null ||
            StegoTaskRuntime.isRunning() || queueRunning
        if (!hasActiveTask) {
            super.onBackPressed()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("任务正在执行")
            .setMessage(
                "当前隐藏/提取任务仍在运行。返回不会取消任务。\n\n" +
                    "选择“后台运行”可将应用转到后台，任务会继续执行；" +
                    "重新打开应用后可继续查看任务进度。"
            )
            .setCancelable(false)
            .setNegativeButton("留在当前页面", null)
            .setPositiveButton("后台运行") { _, _ ->
                moveTaskToBack(true)
            }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@MainActivity) }
    }

    override fun onDestroy() {
        activeStegoRecoveryObserver?.let { observer ->
            StegoVstWorkScheduler.observeAll(applicationContext).removeObserver(observer)
        }
        activeStegoRecoveryObserver = null
        activeStegoWorkObserver?.let { observer ->
            activeStegoWorkId?.let { workId ->
                StegoVstWorkScheduler.observe(applicationContext, workId).removeObserver(observer)
            }
        }
        activeStegoWorkObserver = null
        if (taskControlReceiverRegistered) {
            runCatching { unregisterReceiver(taskControlReceiver) }
            taskControlReceiverRegistered = false
        }
        stegoRuntimeSubscription?.close()
        stegoRuntimeSubscription = null
        stegoProgressDialog?.dismiss()
        stegoProgressDialog = null
        stegoProgressDialogText = null
        stegoProgressDialogStats = null
        stegoProgressDialogBar = null
        stegoProgressDialogTitle = null
        stegoProgressDialogDetail = null
        stegoProgressDialogStatsText = null
        // Long-running file work is owned by FileTaskForegroundService and is not
        // cancelled when this screen is recreated. The next Activity reconnects to the runtime.
        filePickerGeneration++
        folderSizeSessionGeneration.incrementAndGet()
        pendingThumbnailTasks.entries.toList().forEach { (key, task) ->
            if (pendingThumbnailTasks.remove(key, task)) {
                task.let { thumbnailExecutor.remove(it); (it as? java.util.concurrent.Future<*>)?.cancel(true) }
                pendingThumbnailKeys.remove(key)
            }
        }
        thumbnailExecutor.shutdownNow()
        directoryPrefetchExecutor.shutdownNow()
        directoryExecutor.shutdownNow()
        fileListFilterExecutor.shutdownNow()
        folderSizeExecutor.shutdownNow()
        super.onDestroy()
    }

    internal fun launchManagerPicker(target: Int, allowMultiple: Boolean) {
        pendingManagerPickerTarget = target
        prefs.edit().putInt("pending_manager_picker_target", target).apply()
        val intent = Intent(this, FileManagerActivity::class.java).apply {
            putExtra("browse_mode", false)
            putExtra("picker_mode", true)
            putExtra("picker_allow_multiple", allowMultiple)
            putExtra("return_selection_target", target)
        }
        try {
            startActivityForResult(intent, 4110)
        } catch (e: Exception) {
            pendingManagerPickerTarget = 0
            prefs.edit().remove("pending_manager_picker_target").apply()
            toast("无法打开内置文件管理器：${e.message ?: "未知错误"}")
        }
    }

    private fun applyManagerPickerResult(paths: List<String>, quickBatchAction: Boolean = false) {
        val files = paths.mapNotNull { path ->
            try { File(path).takeIf { it.exists() && it.isFile && it.canRead() } } catch (_: Exception) { null }
        }
        if (files.isEmpty()) {
            pendingManagerPickerTarget = 0
            prefs.edit().remove("pending_manager_picker_target").apply()
            toast("没有可读取的文件")
            return
        }
        when (pendingManagerPickerTarget) {
            1 -> {
                carrierFileList = (carrierFileList + files).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                videoFile = carrierFileList.firstOrNull()
                tvVideo.text = buildCarrierCountSummary(carrierFileList)
                refreshCapacityAdviceViews()
            }
            2 -> {
                fileList = (fileList + files).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                tvFiles.text = buildPayloadCountSummary(fileList)
                refreshCapacityAdviceViews()
            }
            3 -> {
                extractFileList = (extractFileList + files).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                stegoFile = extractFileList.firstOrNull()
                runCatching { persistExtractQueue() }.onFailure { error ->
                    toast("提取队列保存失败：${error.message ?: "存储错误"}")
                }
                updateExtractQueueViews()
            }
        }
        val completedTarget = pendingManagerPickerTarget
        pendingManagerPickerTarget = 0
        prefs.edit().remove("pending_manager_picker_target").apply()
        persistWorkspaceSelectionState()
        if (quickBatchAction && completedTarget in 2..3) startQuickBatchAction(completedTarget)
    }

    /** Continue directly into the selected batch operation when its reusable settings exist. */
    private fun startQuickBatchAction(target: Int) {
        if (target == 3) {
            val carrier = extractFileList.firstOrNull()
            if (carrier == null || !carrier.isFile || !carrier.canRead()) {
                toast("文件已选好；没有可读取的隐写文件")
                return
            }
            if (etPwdExtract.text.length < 3) {
                toast("文件已选好；请先设置至少 3 位提取密码")
                return
            }
            if (outDirUri == null || outDirUri?.scheme != "content") {
                toast("文件已选好；请先选择一次提取保存目录")
                return
            }
            stegoFile = carrier
            doExtract()
            return
        }
        startQuickHideFromSelectedPayloads()
    }

    /**
     * Start the quick-hide action using every configured carrier. A multi-carrier selection
     * becomes durable queue entries; it is appended rather than replacing work the user had
     * already queued. Each carrier receives the same validated payload selection.
     */
    private fun startQuickHideFromSelectedPayloads() {
        DiagnosticCenter.record(this, "隐藏", "用户启动隐藏任务", "载体数量=${carrierFileList.size.coerceAtLeast(if (videoFile != null) 1 else 0)}；待隐藏文件数=${fileList.size}")
        val selectedCarriers = (carrierFileList.ifEmpty { listOfNotNull(videoFile) })
        val tree = lastEmbedTreeUri
        val password = etPwd.text?.toString().orEmpty()
        if (isTaskRunning || StegoTaskRuntime.isRunning()) {
            toast("当前任务正在运行；所选文件已保留，请稍后启动批量隐藏")
            return
        }
        if (fileList.isEmpty()) return toast("没有可隐藏的文件")
        if (selectedCarriers.isEmpty()) {
            toast("文件已选好；请先选择载体，再点击隐藏")
            return
        }
        if (password.length < 3) {
            toast("文件已选好；请先设置至少 3 位密码，再点击隐藏")
            return
        }
        if (tree == null || tree.scheme != "content" ||
            !SafTreePermission.hasReadWrite(this, tree)) {
            toast("文件已选好；请先选择一次输出目录，再点击隐藏")
            return
        }
        val validated = try {
            StegoWorkspaceInputValidator.validateEmbed(selectedCarriers, fileList)
        } catch (error: Exception) {
            recordDiagnostic("隐藏输入检查失败", error)
            toast(error.message ?: "所选文件无法隐藏")
            return
        }
        carrierFileList = validated.carriers
        videoFile = validated.carriers.firstOrNull()
        fileList = validated.hiddenFiles
        refreshCapacityAdviceViews()

        // 当载体数 > 1 且待隐藏文件数 > 1 时，检查是否 1:1 对应，不匹配则提示用户调整后重试
        val carrierCount = validated.carriers.size
        val payloadCount = validated.hiddenFiles.size
        if (carrierCount > 1 && payloadCount > 1 && carrierCount != payloadCount) {
            toast("载体数量（$carrierCount）与待隐藏文件数量（$payloadCount）不一致，请按 1:1 对应后重新选择（或只选 1 个载体隐藏全部文件，或只选 1 个文件隐藏到全部载体）")
            return
        }

        if (validated.carriers.size > 1 || embedQueue.isNotEmpty() || queueRunning) {
            try {
                val added = appendCarrierJobsToEmbedQueue(
                    validated.carriers, validated.hiddenFiles
                )
                if (!queueRunning) startEmbedQueueIfPossible()
                else toast("已追加 $added 个载体到现有隐藏队列")
            } catch (error: IOException) {
                toast(error.message ?: "无法加入隐藏队列")
            }
            return
        }

        startSingleEmbedAutomatically(tree)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 4111) {
            if (resultCode == RESULT_OK) {
                val paths = data?.getStringArrayListExtra("selected_paths").orEmpty()
                if (paths.isNotEmpty()) {
                    pendingManagerPickerTarget = 1
                    applyManagerPickerResult(paths)
                    toast("已将 ${paths.size} 个文件设为载体")
                } else {
                    pendingManagerPickerTarget = 0
                    prefs.edit().remove("pending_manager_picker_target").apply()
                    toast("没有收到有效的载体文件")
                }
            } else {
                pendingManagerPickerTarget = 0
                prefs.edit().remove("pending_manager_picker_target").apply()
            }
            return
        }
        if (requestCode == 4110) {
            if (resultCode == RESULT_OK) {
                val paths = data?.getStringArrayListExtra("selected_paths").orEmpty()
                if (paths.isNotEmpty()) {
                    applyManagerPickerResult(paths, data?.getBooleanExtra("quick_batch_action", false) == true)
                } else {
                    val selection = UnifiedPickerIntents.selection(data)
                    val uris = selection.uris
                    if (uris.isEmpty()) {
                        pendingManagerPickerTarget = 0
                        prefs.edit().remove("pending_manager_picker_target").apply()
                        toast("没有选择文件")
                    } else {
                        val grantFlags = selection.grantedFlags
                        thread(name = "saf-picker-import") {
                            val result = importSafUrisToCache(uris, grantFlags)
                            runOnUiThread {
                                if (result.files.isEmpty()) {
                                    pendingManagerPickerTarget = 0
                                    prefs.edit().remove("pending_manager_picker_target").apply()
                                    toast("无法读取所选文件；失败 ${result.failed} 项")
                                } else {
                                    applyManagerPickerResult(result.files.map { it.absolutePath })
                                    if (result.failed > 0) toast("成功导入 ${result.files.size} 项，失败 ${result.failed} 项")
                                }
                            }
                        }
                    }
                }
            } else {
                pendingManagerPickerTarget = 0
                prefs.edit().remove("pending_manager_picker_target").apply()
            }
            return
        }
        if (requestCode == 4101 && resultCode == RESULT_OK) {
            val uri = data?.data ?: run { returnActiveQueueItemToPending("未选择输出文件夹，任务已保留在队列"); return }
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try { SafTreePermission.persistPickerGrant(this, uri, flags) }
            catch (error: Exception) {
                returnActiveQueueItemToPending("输出目录读写授权失败，任务已保留：${error.message}")
                toast(error.message ?: "输出目录授权失败")
                return
            }
            lastEmbedTreeUri = uri
            persistWorkspaceSelectionState()
            if (queueRunning && activeQueueItem != null) startQueuedEmbedAutomatically(uri)
            else startSingleEmbedAutomatically(uri)
        } else if (requestCode == 4101 && resultCode != RESULT_OK && activeQueueItem != null) {
            returnActiveQueueItemToPending("已取消选择输出文件夹，任务已保留在队列")
        }
        if (requestCode == 4102 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try { SafTreePermission.persistPickerGrant(this, uri, flags) }
            catch (error: Exception) { toast(error.message ?: "输出目录授权失败"); return }
            outDirUri = uri
            outDirFile = null
            persistWorkspaceSelectionState()
            tvDir.text = "已选择保存文件夹：\n${getSafTreeDisplayPath(uri)}"
        }
        if (requestCode == 4103 && resultCode == RESULT_OK) {
            val selection = UnifiedPickerIntents.selection(data)
            val uris = selection.uris
            if (uris.isEmpty()) return
            val grantFlags = selection.grantedFlags
            thread(name = "saf-carrier-import") {
                val result = importSafUrisToCache(uris, grantFlags)
                runOnUiThread {
                    if (result.files.isEmpty()) toast("未能导入载体；失败 ${result.failed} 项") else {
                        carrierFileList = (carrierFileList + result.files).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                        videoFile = carrierFileList.firstOrNull()
                        tvVideo.text = buildCarrierCountSummary(carrierFileList)
                        persistWorkspaceSelectionState()
                        refreshCapacityAdviceViews()
                        toast("已导入 ${result.files.size} 个载体，失败 ${result.failed} 项")
                    }
                }
            }
        }
        if (requestCode == 4104 && resultCode == RESULT_OK) {
            val selection = UnifiedPickerIntents.selection(data)
            val uris = selection.uris
            if (uris.isEmpty()) return
            val grantFlags = selection.grantedFlags
            thread(name = "saf-payload-import") {
                val result = importSafUrisToCache(uris, grantFlags)
                runOnUiThread {
                    if (result.files.isEmpty()) toast("未能导入文件；失败 ${result.failed} 项") else {
                        fileList = (fileList + result.files).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                        tvFiles.text = buildPayloadCountSummary(fileList)
                        persistWorkspaceSelectionState()
                        refreshCapacityAdviceViews()
                        toast("已导入 ${result.files.size} 个待藏文件，失败 ${result.failed} 项")
                    }
                }
            }
        }
    }

    // 将 SAF 文件夹 URI 转成用户可读的实际目录路径；不把 URI 本身误当成本地路径。
    private fun getSafTreeDisplayPath(treeUri: Uri): String {
        return try {
            val documentId = DocumentsContract.getTreeDocumentId(treeUri)
            val separator = documentId.indexOf(':')
            if (separator > 0) {
                val volume = documentId.substring(0, separator)
                val relativePath = documentId.substring(separator + 1).trim('/')
                if (volume.equals("primary", ignoreCase = true)) {
                    if (relativePath.isBlank()) "/storage/emulated/0"
                    else "/storage/emulated/0/$relativePath"
                } else {
                    if (relativePath.isBlank()) volume
                    else "$volume:/$relativePath"
                }
            } else {
                "系统文件夹（${treeUri.authority ?: "未知位置"}）"
            }
        } catch (_: Exception) {
            "系统文件夹（${treeUri.authority ?: "未知位置"}）"
        }
    }

    private fun preferredOutputExtension(carrier: File?): String {
        if (carrier == null) return ".vst"
        val ext = carrier.extension.lowercase(java.util.Locale.ROOT)
        if (ext in setOf("apk", "xapk", "apks", "aab", "jar", "zip", "ipa")) {
            return ".$ext"
        }
        return when {
            hasZipSignature(carrier) -> ".zip"
            isIsoBmffCarrier(carrier) -> if (ext == "m4v") ".m4v" else if (ext in setOf("mov", "mkv", "webm", "3gp")) ".$ext" else ".mp4"
            hasPdfSignature(carrier) -> ".pdf"
            else -> if (ext.isNotBlank()) ".$ext" else ".vst"
        }
    }

    // ================== 权限与设置 ==================
    internal fun requestNotificationPermission() {
        super.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 99)
    }

    private fun requestPermissions() {
        // Android 13（API 33）及以上先申请通知权限。
        // 注意：TIRAMISU 高于 R，必须先判断，否则通知权限分支永远不会执行。
        if (notificationsEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission()
        }
        // Broad all-files access is never requested during app startup. The SAF
        // document picker is sufficient for hide/extract input files.
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 99) {
            // Notification permission is independent from file access and FGS execution.
            // A denial must not trigger a broad storage permission prompt.
        }
    }


    /**
     * 四档 I/O 缓冲策略。没有人为限速或固定吞吐上限；缓冲越大越有利于连续读写，
     * 但继续扩大到 8/16 MiB 会增加并发任务内存占用和发热风险，因此保留 4 MiB 安全上限。
     * 仅改变普通文件读写缓冲，不改变 SGCM 加密块格式，旧隐藏文件仍可正常提取。
     */
    private fun ioBufferSize(): Int {
        performanceMode = prefs.getInt("performance_mode", com.example.videostego.core.DevicePerformanceProfile.MODE_AUTO_MAX).coerceIn(0, 4)
        return com.example.videostego.core.DevicePerformanceProfile.resolveBufferSize(this, performanceMode)
    }

    internal fun showSettingsDialog() {
        // Home screen and file manager enter the same unified settings hub.
        com.example.videostego.ui.fm.ZArchiverSettingsDialog.showMainCategories(
            activity = this,
            currentDir = Environment.getExternalStorageDirectory(),
            onRecreate = { recreate() },
            onReload = { },
            onOpenArchiveDefaults = { },
            onOpenDiagnostics = { startActivity(Intent(this, DiagnosticsActivity::class.java)) },
            onClearThumbs = { },
            onJumpToFile = { target ->
                runCatching {
                    startActivity(Intent(this, FileManagerActivity::class.java))
                }
            },
            onThemeSelected = { selected ->
                // Keep the exact shared theme ID: remapping to the legacy 0..6 palette
                // used to make the home screen disagree with FileManager for themes 7..12.
                themeId = selected.coerceIn(0, 16)
                applyThemeColors()
            }
        )
    }

    // ================== 业务逻辑与工具 ==================
    private fun applyThemeColors() {
        // Home and file manager now resolve the same palette instead of maintaining two
        // unrelated theme maps. The frosted-glass ID keeps its shared colors; window blur
        // remains provided by the settings/dialog surfaces on supported Android versions.
        val palette = com.example.videostego.ui.fm.ZArchiverTheme.current(this)
        fun hex(color: Int): String = String.format("#%06X", 0xFFFFFF and color)
        colorPrimary = hex(palette.accent)
        colorBg = hex(palette.canvas)
        colorCard = hex(palette.surface)
        colorTextMain = hex(
            com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(palette.ink, palette.surface)
        )
        colorTextSub = hex(
            com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(
                palette.muted, palette.surface, preferMuted = true
            )
        )
        colorInputBg = hex(palette.surfaceRaised)
        colorInputStroke = hex(palette.divider)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "隐写处理进度", NotificationManager.IMPORTANCE_LOW)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private var lastUpdateTime = 0L
    private var statusGeneration = 0
    /** 成功/失败/取消后恢复「等待操作」，避免提示一直留在界面。 */
    private fun scheduleStatusReset(step: String, percent: Int, delayMs: Long = 8000L) {
        val generation = ++statusGeneration
        uiThread {
            progress.visibility = View.GONE
            tvStatus.visibility = View.VISIBLE
            // step 本身可能已含说明，避免重复拼百分比造成难读
            tvStatus.text = step
        }
        android.os.Handler(mainLooper).postDelayed({
            if (!isFinishing && !isDestroyed && !isTaskRunning && generation == statusGeneration) {
                tvStatus.text = ""
                tvStatus.visibility = View.GONE
                progress.visibility = View.GONE
            }
        }, delayMs)
    }

    internal fun updateProgress(step: String, percent: Int, force: Boolean = false) {
        DiagnosticCenter.currentStage = "任务进度：$step（$percent%）"
        val currentTime = System.currentTimeMillis()
        // UI 进度约 500ms 一更；通知再稀一点，减少系统栏刷新抢主线程
        if (!force && currentTime - lastUpdateTime < 500 && percent < 100) return
        lastUpdateTime = currentTime
        val historyId = activeHistoryTaskId
        if (historyId > 0L) taskHistory.updateExternal(historyId, percent.toLong(), 100L, step)
        StegoTaskRuntime.publishProgress(step, percent)

        // 活动任务的 UI 只由 StegoTaskRuntime 监听器刷新，避免 updateProgress
        // 和监听器双写同一个 TextView，造成数字/文字闪烁。非运行时任务保留直接刷新。
        if (!StegoTaskRuntime.isRunning()) {
            uiThread {
                progress.visibility = View.VISIBLE
                tvStatus.visibility = View.VISIBLE
                progress.isIndeterminate = percent <= 0
                if (percent > 0) progress.progress = percent
                val statusText = if (percent <= 0) step else "$step ($percent%)"
                if (tvStatus.text?.toString() != statusText) tvStatus.text = statusText
            }
        }
        if (percent >= 100) {
            // 成功、失败、取消都在数秒后恢复「等待操作」，避免提示一直挂着
            val delay = when {
                step.contains("失败") || step.contains("取消") -> 10000L
                else -> 6000L
            }
            scheduleStatusReset(step, percent, delayMs = delay)
        }
        // Queue advancement is driven by the terminal StegoTaskRuntime snapshot above,
        // never by a 100% progress label which can precede durable output publication.
        if (percent >= 100 && queueAwaitingEmbedFinish &&
            (step.contains("失败") || step.contains("取消"))) {
            queueAwaitingEmbedFinish = false
        }

        // 系统通知只由 FileTaskForegroundService 发布；页面仅更新共享任务快照，
        // 服务订阅该快照后刷新唯一通知，避免两个入口互相覆盖进度。

    }

    internal fun cancelNotification() {
        notificationManager.cancel(NOTIFICATION_ID)
        notificationManager.cancel(LEGACY_NOTIFICATION_ID)
    }

    /**
     * PDF 文件头识别。规范允许文件头前存在少量前导字节，因此在前 1024 字节内查找 %PDF-。
     * 用于选择 PDF 专用附件嵌入与提取路径。
     */
    internal fun hasPdfSignature(file: File): Boolean = CarrierFormatDetector.isPdf(file)

    /** ZIP 载体识别统一按文件头判断，避免改扩展名后被误封装为 VST。 */
    internal fun hasZipSignature(file: File): Boolean = CarrierFormatDetector.isZip(file)


    // Restored carrier/SAF compatibility helpers retained by the original extraction flow.
    internal fun isIsoBmffCarrier(file: File): Boolean = CarrierFormatDetector.isIsoBmff(file)

    /** 把底层异常转成用户能看懂的原因，避免只显示一长串类名。 */
    internal fun uiThread(action: () -> Unit) {
        if (!isFinishing && !isDestroyed) runOnUiThread { if (!isFinishing && !isDestroyed) action() }
    }
    internal fun toast(msg: String) {
        if (!isFinishing && !isDestroyed) runOnUiThread {
            if (!isFinishing && !isDestroyed) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    internal data class FileRowMetadata(
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val modifiedMillis: Long,
        val sortName: String,
        val extension: String,
        val typeLabel: String,
        val detail: String
    )

    internal data class FileRowHolder(
        val icon: TextView,
        val preview: ImageView,
        val title: TextView,
        val detail: TextView,
        val check: TextView
    )

    internal class FilePickerRow(context: Context) : LinearLayout(context), android.widget.Checkable {
        private var checkedState = false
        override fun isChecked(): Boolean = checkedState
        override fun setChecked(checked: Boolean) {
            checkedState = checked
            isActivated = checked
            val palette = com.example.videostego.ui.fm.ZArchiverTheme.current(context)
            setBackgroundColor(if (checked) palette.tabActiveBg else Color.TRANSPARENT)
        }
        override fun toggle() = setChecked(!checkedState)
    }

    // 类型名称表只创建一次；扫描数千个文件时不再为每个文件重复分配 Map。
    private val knownFileTypeLabels = mapOf(
        "7z" to "7-Zip 压缩包", "zip" to "ZIP 压缩包", "rar" to "RAR 压缩包",
        "tar" to "TAR 压缩包", "gz" to "GZIP 压缩包", "mp4" to "MP4 视频",
        "mkv" to "MKV 视频", "avi" to "AVI 视频", "mov" to "MOV 视频",
        "mp3" to "MP3 音频", "wav" to "WAV 音频", "flac" to "FLAC 音频",
        "jpg" to "JPEG 图片", "jpeg" to "JPEG 图片", "png" to "PNG 图片",
        "gif" to "GIF 图片", "webp" to "WebP 图片", "pdf" to "PDF 文档",
        "txt" to "文本文件", "doc" to "Word 文档", "docx" to "Word 文档",
        "xls" to "Excel 表格", "xlsx" to "Excel 表格", "ppt" to "PowerPoint 演示文稿",
        "pptx" to "PowerPoint 演示文稿", "apk" to "Android 安装包", "kt" to "Kotlin 源码",
        "java" to "Java 源码", "json" to "JSON 数据文件", "xml" to "XML 文件"
    )

    internal fun getFileTypeLabel(file: File): String {
        val ext = file.extension.lowercase(java.util.Locale.ROOT)
        if (ext.isBlank()) return "未知类型（无扩展名）"
        return knownFileTypeLabels[ext] ?: "${ext.uppercase(java.util.Locale.ROOT)} 文件"
    }

    private val fileTimeFormatter = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue(): java.text.SimpleDateFormat =
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
    }

    internal fun formatFileTime(millis: Long): String {
        if (millis <= 0L) return "未知时间"
        return try {
            fileTimeFormatter.get().format(java.util.Date(millis))
        } catch (_: Exception) {
            "未知时间"
        }
    }

    internal fun buildFileRowDetail(isDir: Boolean, typeLabel: String, sizeBytes: Long, timeMillis: Long): String {
        val time = formatFileTime(timeMillis)
        return if (isDir) {
            "文件夹  ·  $time  ·  点击进入"
        } else {
            "$typeLabel  ·  ${formatSize(sizeBytes)}  ·  $time"
        }
    }

    internal fun formatSize(size: Long): String {
        if (size < 0) return "未知大小"
        if (size < 1024) return "$size B"
        if (size < 1024 * 1024) return String.format("%.2f KB", size / 1024.0)
        if (size < 1024 * 1024 * 1024) return String.format("%.2f MB", size / (1024.0 * 1024.0))
        return String.format("%.2f GB", size / (1024.0 * 1024.0 * 1024.0))
    }


}