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
import java.util.Locale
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


    internal fun FileManagerActivity.showTaskHistoryDialog() {
        val activity = this
        val historyPalette = com.example.videostego.ui.fm.FmDialogFactory.palette(activity)
        val historyInk = com.example.videostego.ui.fm.FmDialogFactory.titleColor(historyPalette)
        val historyMuted = com.example.videostego.ui.fm.FmDialogFactory.bodyColor(historyPalette)
        var records = taskHistory.records()
        var pendingTerminalReceipts: Map<Long, PersistentTaskTerminalReceiptStore.Receipt> = emptyMap()
        var pendingTerminalReceiptConflicts: Set<Long> = emptySet()
        var receiptSnapshotLoaded = false
        val runningRecords = records.filter { it.state == FileTaskHistory.State.RUNNING }
        val runningStegoTask = StegoTaskRuntime.isRunning() || runningRecords.any { it.threadName == "main_activity" }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        val intro = TextView(this).apply {
            text = "任务统计加载中…"
            textSize = 12f
            setTextColor(historyMuted)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setLineSpacing(dp(4).toFloat(), 1.04f)
            background = panel(historyPalette.surfaceRaised, 10)
        }
        fun refreshTaskOverview() {
            val summary = TaskCenterSummary.from(records)
            val activeTitles = records.filter { it.state == FileTaskHistory.State.RUNNING }
                .take(3).joinToString("、") { it.title }
            val activeLine = when {
                runningStegoTask -> "视频隐写任务正在运行；离开页面后仍会继续执行。"
                summary.running > 0 -> "正在运行：${activeTitles.ifBlank { "后台任务" }}"
                summary.queued > 0 -> "任务正在排队，等待执行资源。"
                else -> "当前没有运行中的任务。"
            }
            val cleanupPending = pendingTerminalReceipts.size + pendingTerminalReceiptConflicts.size
            val cleanupExhausted = pendingTerminalReceipts.values.count {
                PersistentRecoveryRetryStateStore.isExhausted(activity, it.taskId)
            }
            intro.text = "$activeLine\n总任务 ${summary.total} 项 · 活跃 ${summary.active}（运行 ${summary.running} / 排队 ${summary.queued} / 暂停 ${summary.paused}）\n已完成 ${summary.finished} · 失败 ${summary.failed} · 中断 ${summary.interrupted} · 取消 ${summary.cancelled}\n终态清理待办 $cleanupPending 项 · 自动重试耗尽 $cleanupExhausted 项 · 历史冲突 ${pendingTerminalReceiptConflicts.size} 项"
        }
        refreshTaskOverview()
        content.addView(intro)

        // Show WorkManager archive/file and stego workers in the same task-center
        // surface as FileTaskHistory. The detailed management panel remains available
        // for per-request cancellation and retry, but users no longer need to open it
        // just to discover whether a persistent worker is running.
        val workManager = androidx.work.WorkManager.getInstance(applicationContext)
        val persistentWorkLiveData = workManager.getWorkInfosForUniqueWorkLiveData("persistent-file-task-serial-queue")
        val persistentStegoLiveData = workManager.getWorkInfosByTagLiveData("stego_work")
        val persistentPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = panel(historyPalette.surface, 12)
        }
        persistentPanel.addView(TextView(this).apply {
            text = "后台执行任务 · 实时状态"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
        })
        val persistentSummary = TextView(this).apply {
            text = "正在同步后台任务…"
            textSize = 11f
            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
            setPadding(0, dp(3), 0, dp(4))
        }
        persistentPanel.addView(persistentSummary)
        val persistentRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        persistentPanel.addView(persistentRows)
        content.addView(persistentPanel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        var latestPersistentInfos: List<androidx.work.WorkInfo> = emptyList()
        var latestPersistentStegoInfos: List<androidx.work.WorkInfo> = emptyList()
        var lastPersistentSignature = ""
        fun renderPersistentWorkRows() {
            val allCombined = latestPersistentInfos.map { it to false } + latestPersistentStegoInfos.map { it to true }
            val directRecords = taskHistory.records().filter {
                it.threadName in setOf("archive_direct_service", "main_activity") &&
                    (it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.QUEUED)
            }.take(8)
            val activeCount = allCombined.count { !it.first.state.isFinished } + directRecords.count { it.state == FileTaskHistory.State.RUNNING }
            val queuedCount = allCombined.count { it.first.state == androidx.work.WorkInfo.State.ENQUEUED || it.first.state == androidx.work.WorkInfo.State.BLOCKED } + directRecords.count { it.state == FileTaskHistory.State.QUEUED }
            val failedCount = allCombined.count { it.first.state == androidx.work.WorkInfo.State.FAILED || (!it.second && isPersistentTaskFailure(it.first)) }
            // Active/queued work is always shown before terminal history in this compact panel.
            val combined = allCombined.sortedWith(
                compareBy<Pair<androidx.work.WorkInfo, Boolean>> { it.first.state.isFinished }
                    .thenByDescending { it.first.runAttemptCount }
            ).take(8)
            persistentSummary.text = "后台任务 ${allCombined.size + directRecords.size} 项 · 活跃 $activeCount · 等待 $queuedCount · 失败 $failedCount"
            persistentRows.removeAllViews()
            if (combined.isEmpty() && directRecords.isEmpty()) {
                persistentRows.addView(TextView(this).apply {
                    text = "暂无后台执行任务"
                    textSize = 11f
                    setTextColor(historyMuted)
                })
                return
            }
            combined.forEach { (info, isStego) ->
                // WorkManager progress is separate from immutable task input metadata.
                // Always read live percent/detail/phase from WorkInfo.progress.
                val data = info.progress
                val operation = if (isStego) {
                    if (info.tags.contains("stego_extract")) "提取" else "隐藏"
                } else when (persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_OPERATION)) {
                    PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> "创建 ZIP"
                    PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> "创建 7Z"
                    PersistentFileTaskWorker.OP_ARCHIVE_CREATE_RAR5 -> "已停用的 RAR 创建任务"
                    PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> "创建 TAR 系列"
                    PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP -> "解压 ZIP"
                    PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z -> "解压 7Z"
                    PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR -> "解压 RAR"
                    PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR -> "解压 TAR"
                    PersistentFileTaskWorker.OP_ARCHIVE_TEST -> "归档测试"
                    PersistentFileTaskWorker.OP_ARCHIVE_EDIT_ZIP -> "编辑 ZIP"
                    PersistentFileTaskWorker.OP_ARCHIVE_EDIT_7Z -> "编辑 7Z"
                    PersistentFileTaskWorker.OP_COPY -> "复制文件"
                    PersistentFileTaskWorker.OP_MOVE -> "移动文件"
                    PersistentFileTaskWorker.OP_DELETE -> "删除文件"
                    PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR -> "清理空文件夹"
                    else -> "文件操作"
                }
                val state = when (info.state) {
                    androidx.work.WorkInfo.State.ENQUEUED -> "排队中"
                    androidx.work.WorkInfo.State.BLOCKED -> "等待前序任务"
                    androidx.work.WorkInfo.State.RUNNING -> "运行中"
                    androidx.work.WorkInfo.State.SUCCEEDED -> if (!isStego && isPersistentTaskFailure(info)) "失败" else "已完成"
                    androidx.work.WorkInfo.State.FAILED -> "失败"
                    androidx.work.WorkInfo.State.CANCELLED -> "已取消"
                }
                val percent = if (isStego) data.getInt(StegoVstEmbedWorker.KEY_PROGRESS, 0) else
                    data.getInt(PersistentFileTaskWorker.KEY_PERCENT, 0)
                val indeterminate = !isStego && data.getBoolean(PersistentFileTaskWorker.KEY_INDETERMINATE, false)
                val detail = if (isStego) data.getString(StegoVstEmbedWorker.KEY_DETAIL).orEmpty() else
                    info.progress.getString(PersistentFileTaskWorker.KEY_DETAIL).orEmpty()
                val name = if (isStego) operation else com.example.videostego.ui.fm.FmDialogFactory.sanitizeDisplayName(persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_SOURCE), operation)
                val row = TextView(this).apply {
                    text = "$name · $operation · $state" +
                        (if (info.state == androidx.work.WorkInfo.State.RUNNING) if (indeterminate) " · 执行中" else " · ${percent.coerceIn(0, 100)}%" else "") +
                        (if (detail.isNotBlank() && info.state == androidx.work.WorkInfo.State.RUNNING) "\n$detail" else "")
                    textSize = 11f
                    setTextColor(historyMuted)
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    background = panel(historyPalette.surfaceRaised, 7)
                }
                persistentRows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                if (info.state == androidx.work.WorkInfo.State.RUNNING) {
                    persistentRows.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = percent.coerceIn(0, 100)
                        isIndeterminate = indeterminate
                    }, LinearLayout.LayoutParams(-1, dp(4)).apply { leftMargin = dp(7); rightMargin = dp(7); bottomMargin = dp(4) })
                }
            }
            directRecords.forEach { record ->
                val state = if (record.state == FileTaskHistory.State.RUNNING) "运行中" else "排队中"
                val sourceLabel = if (record.threadName == "main_activity") "隐写前台服务" else "直接归档服务"
                val row = TextView(this).apply {
                    text = "${record.title} · $sourceLabel · $state" +
                        (if (record.total == 100L) " · ${record.percent}%" else if (record.total > 0L) " · ${record.percent}%（${formatSize(record.progress)}/${formatSize(record.total)}）" else " · 执行中") +
                        (if (record.detail.isNotBlank()) "\n${record.detail}" else "")
                    textSize = 11f
                    setTextColor(historyMuted)
                    setPadding(dp(7), dp(5), dp(7), dp(5))
                    background = panel(historyPalette.surfaceRaised, 7)
                }
                persistentRows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                if (record.state == FileTaskHistory.State.RUNNING) {
                    persistentRows.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = record.percent.coerceIn(0, 100)
                        isIndeterminate = record.total <= 0L
                    }, LinearLayout.LayoutParams(-1, dp(4)).apply { leftMargin = dp(7); rightMargin = dp(7); bottomMargin = dp(4) })
                }
            }
        }
        fun refreshPersistentWorkPanel() {
            val signature = (latestPersistentInfos.map { "${it.id}:${it.state}:${it.progress}" } +
                latestPersistentStegoInfos.map { "${it.id}:${it.state}:${it.progress}" } +
                taskHistory.records().filter { it.threadName in setOf("archive_direct_service", "main_activity") && (it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.QUEUED) }.map { "${it.id}:${it.state}:${it.progress}:${it.total}:${it.detail}" }).joinToString("|")
            if (signature != lastPersistentSignature) {
                lastPersistentSignature = signature
                renderPersistentWorkRows()
            }
        }
        val persistentWorkObserver = androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> { infos ->
            latestPersistentInfos = infos
            refreshPersistentWorkPanel()
        }
        val persistentStegoObserver = androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> { infos ->
            latestPersistentStegoInfos = infos
            refreshPersistentWorkPanel()
        }
        if (runningStegoTask && StegoTaskRuntime.currentSnapshot().pauseSupported) {
            content.addView(action("安全暂停当前任务", 12) {
                sendBroadcast(Intent(AppTaskControl.ACTION_PAUSE_STEGO_TASK).setPackage(packageName))
                toast("已请求安全暂停，等待当前检查点提交")
            }, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })
        }
        if (runningStegoTask) {
            content.addView(action("取消当前隐写 / 提取任务", 12) {
                sendBroadcast(Intent(AppTaskControl.ACTION_CANCEL_STEGO_TASK).setPackage(packageName))
                toast("已向隐写工作台发送安全取消请求")
            }, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })
        }
        content.addView(action("查看持久化后台队列", 12) { showPersistentQueueDialog() },
            LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })

        val filterScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filterScroll.addView(filterRow)
        content.addView(filterScroll, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        val searchInput = EditText(this).apply {
            hint = "搜索任务名称、说明或编号"
            textSize = 13f
            setSingleLine(true)
            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
            setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = panel(historyPalette.surfaceRaised, 8)
        }
        content.addView(searchInput, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        val selectedTaskIds = linkedSetOf<Long>()
        lateinit var renderEntries: () -> Unit
        lateinit var renderFilters: () -> Unit
        val batchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val selectTerminalButton = action("选择全部已结束", 11) {
            records.filter { it.state.isTerminal() }.forEach { selectedTaskIds.add(it.id) }
            renderEntries()
        }
        val clearSelectionButton = action("清除选择", 11) {
            selectedTaskIds.clear()
            renderEntries()
        }
        val deleteSelectionButton = action("删除选中（0）", 11) {
            val protectedTaskIds = TaskHistoryProtection.protectedIds(applicationContext, includeTerminalReceipts = false) + pendingTerminalReceipts.keys + pendingTerminalReceiptConflicts
            val removable = records.filter {
                it.id in selectedTaskIds && it.state.isTerminal() && it.id !in protectedTaskIds
            }.map { it.id }.toSet()
            if (removable.isEmpty()) {
                toast("请先选择已结束的任务记录")
            } else {
                val confirmDialog = AlertDialog.Builder(activity)
                    .setTitle("删除选中的历史记录？")
                    .setMessage("仅删除已完成、失败、中断或取消的历史记录，不会影响正在运行或排队的任务。")
                    .setNegativeButton("返回", null)
                    .setPositiveButton("删除") { _, _ ->
                        val removed = taskHistory.removeTerminal(
                            removable,
                            TaskHistoryProtection.protectedIds(applicationContext, includeTerminalReceipts = false) + pendingTerminalReceipts.keys + pendingTerminalReceiptConflicts
                        )
                        selectedTaskIds.clear()
                        records = taskHistory.records()
                        selectedTaskIds.retainAll(records.map { it.id }.toSet())
                        renderFilters()
                        renderEntries()
                        toast("已删除 $removed 条历史记录")
                    }.create()
                confirmDialog.setOnShowListener {
                    com.example.videostego.ui.fm.FmDialogFactory.applyTheme(confirmDialog, activity, accentNegativeAsDanger = true)
                }
                confirmDialog.show()
            }
        }
        batchRow.addView(selectTerminalButton, LinearLayout.LayoutParams(0, dp(36), 1f))
        batchRow.addView(clearSelectionButton, LinearLayout.LayoutParams(0, dp(36), 1f))
        batchRow.addView(deleteSelectionButton, LinearLayout.LayoutParams(0, dp(36), 1f))
        content.addView(batchRow, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(4) })
        val entriesScroll = ScrollView(this)
        val entries = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        entriesScroll.addView(entries)
        // Let the history list consume the remaining viewport instead of a fixed 270dp.
        // This keeps the task center usable on short phones and avoids wasting space on tall screens.
        entriesScroll.minimumHeight = dp(150)
        content.addView(entriesScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        var selectedState: FileTaskHistory.State? = null
        var selectedKind: TaskCenterKind? = null
        val kindFilters = listOf(
            "全部类别" to null,
            "隐藏" to TaskCenterKind.HIDE,
            "提取" to TaskCenterKind.EXTRACT,
            "压缩 / 解压" to TaskCenterKind.ARCHIVE,
            "文件操作" to TaskCenterKind.FILE,
            "其他" to TaskCenterKind.OTHER
        )
        val filters = listOf(
            "全部" to null,
            "排队" to FileTaskHistory.State.QUEUED,
            "运行" to FileTaskHistory.State.RUNNING,
            "暂停" to FileTaskHistory.State.PAUSED,
            "失败" to FileTaskHistory.State.FAILED,
            "已完成" to FileTaskHistory.State.FINISHED,
            "已取消" to FileTaskHistory.State.CANCELLED,
            "中断" to FileTaskHistory.State.INTERRUPTED
        )
        fun stateLabel(state: FileTaskHistory.State): String = when (state) {
            FileTaskHistory.State.QUEUED -> "排队中"
            FileTaskHistory.State.RUNNING -> "运行中"
            FileTaskHistory.State.CANCELLED -> "已取消"
            FileTaskHistory.State.PAUSED -> "已暂停"
            FileTaskHistory.State.INTERRUPTED -> "未正常结束"
            FileTaskHistory.State.FAILED -> "失败"
            FileTaskHistory.State.FINISHED -> "已结束"
        }
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, Locale.getDefault())
        fun showRecordDetail(record: FileTaskHistory.Record) {
            val directArchiveItem = ArchiveDirectQueueStore.findByHistoryId(activity, record.id)
            val progress = if (record.total > 0L) "${record.percent}%（${formatSize(record.progress)}/${formatSize(record.total)}）" else "暂无可用进度"
            val end = if (record.finishedAt > 0L) dateFormat.format(Date(record.finishedAt)) else "尚未结束"
            val durationEnd = if (record.finishedAt > 0L) record.finishedAt else System.currentTimeMillis()
            val durationMs = (durationEnd - record.startedAt).coerceAtLeast(0L)
            val durationText = when {
                durationMs < 60_000L -> "${durationMs / 1000L} 秒"
                durationMs < 3_600_000L -> "${durationMs / 60_000L} 分 ${durationMs % 60_000L / 1000L} 秒"
                else -> "${durationMs / 3_600_000L} 小时 ${durationMs % 3_600_000L / 60_000L} 分"
            }
            val detail = buildString {
                append("任务：").append(record.title).append('\n')
                append("类别：").append(taskKindLabel(record.kind)).append('\n')
                append("状态：").append(stateLabel(record.state)).append('\n')
                append("任务编号：").append(record.id).append('\n')
                val diagnosticCorrelation = DiagnosticTaskCorrelationStore.lookupTaskId(activity, record.id)
                when {
                    diagnosticCorrelation.conflict -> append("诊断关联：任务编号映射冲突，已禁止按编号自动定位\n")
                    diagnosticCorrelation.value != null -> append("诊断关联 UUID：").append(diagnosticCorrelation.value).append('\n')
                    else -> append("诊断关联：暂无稳定 UUID 映射（可能为旧任务或非持久任务）\n")
                }
                append("执行线程：").append(record.threadName.ifBlank { "未知" }).append('\n')
                append("开始时间：").append(dateFormat.format(Date(record.startedAt))).append('\n')
                append("结束时间：").append(end).append('\n')
                append("耗时：").append(durationText).append('\n')
                append("进度：").append(progress).append('\n')
                if (record.ratePerSecond > 0L) {
                    append("平均速度：").append(taskRateLabel(record)).append("\n")
                }
                append("业务任务可重跑：").append(if (record.retryable) "是（需确认任务输入与权限）" else "否").append('\n')
                append("进程会话：").append(record.sessionId.ifBlank { "旧记录 / 未记录" }).append('\n')
                append("任务说明 / 错误：\n").append(record.detail.ifBlank { "无附加说明" })
                val terminalReceipt = pendingTerminalReceipts[record.id]
                if (terminalReceipt != null) {
                    val exhausted = PersistentRecoveryRetryStateStore.isExhausted(activity, terminalReceipt.taskId)
                    append("\n\n终态资源清理：").append(if (exhausted) "自动重试已耗尽，等待手动处理" else "待后台清理 / 自动重试")
                    append("\n业务结果仍为：").append(stateLabel(terminalReceipt.state))
                    append("\n清理任务编号：").append(terminalReceipt.taskId)
                    append("\n说明：不会重新执行隐藏/提取核心，也不会重复发布结果文件。")
                } else if (record.id in pendingTerminalReceiptConflicts) {
                    append("\n\n终态资源清理：历史编号冲突，已暂停自动清理")
                    append("\n保护策略：保留所有回执与任务资源，不覆盖历史记录；需要诊断后人工处理。")
                }
                if (directArchiveItem != null) {
                    val diagnostic = PersistentTaskDiagnosticJournal.read(
                        activity, java.util.UUID.fromString(directArchiveItem.id)
                    ).takeLast(2800)
                    if (diagnostic.isNotBlank()) append("\n\n归档执行诊断：\n").append(diagnostic)
                }
                if (record.resultUris.isNotEmpty()) {
                    append("\n结果文件：").append(record.resultUris.size).append(" 项")
                    record.resultUris.take(5).forEachIndexed { index, rawUri ->
                        val lastPart = runCatching { Uri.parse(rawUri).lastPathSegment?.let { segment -> Uri.decode(segment) } }.getOrNull()
                        append("\n  ").append(index + 1).append(". ").append(lastPart?.takeIf { it.isNotBlank() } ?: "结果文件")
                    }
                    if (record.resultUris.size > 5) append("\n  ……另有 ").append(record.resultUris.size - 5).append(" 项")
                    append("\n可通过下方按钮打开结果")
                }
            }
            val registeredTask = ForegroundTaskRegistry.active(activity)
                ?.takeIf { it.historyId == record.id }
            val actions = taskCenterAvailableActions(
                state = record.state,
                isRegisteredForegroundTask = registeredTask != null,
                runtimeRunning = StegoTaskRuntime.isRunning(),
                pauseSupported = StegoTaskRuntime.currentSnapshot().pauseSupported
            )
            val detailDialog = AlertDialog.Builder(activity)
                .setTitle("任务详情")
                .setMessage(detail)
                .setPositiveButton("关闭", null)
            if (actions.canPause && registeredTask != null) {
                detailDialog.setNeutralButton("安全暂停") { _, _ ->
                    val stillActive = ForegroundTaskRegistry.active(activity)
                        ?.takeIf { it.taskId == registeredTask.taskId && it.historyId == record.id }
                    if (stillActive == null || !StegoTaskRuntime.isRunning()) {
                        toast("任务状态已变化，请刷新任务中心")
                    } else {
                        sendBroadcast(Intent(AppTaskControl.ACTION_PAUSE_STEGO_TASK).setPackage(packageName))
                        toast("已请求安全暂停，等待当前检查点提交")
                    }
                }
            }
            if (directArchiveItem != null && (record.state == FileTaskHistory.State.QUEUED || record.state == FileTaskHistory.State.RUNNING)) {
                detailDialog.setNegativeButton("取消此任务") { _, _ ->
                    ArchiveTaskForegroundService.cancel(activity, record.id)
                    toast("已向归档任务发送取消请求")
                }
            }
            if (actions.canCancel && registeredTask != null) {
                detailDialog.setNegativeButton("取消此任务") { _, _ ->
                    val stillActive = ForegroundTaskRegistry.active(activity)
                        ?.takeIf { it.taskId == registeredTask.taskId && it.historyId == record.id }
                    if (stillActive == null || !StegoTaskRuntime.isRunning()) {
                        toast("任务状态已变化，请刷新任务中心")
                    } else {
                        sendBroadcast(Intent(AppTaskControl.ACTION_CANCEL_STEGO_TASK).setPackage(packageName))
                        toast("已向所选任务发送安全取消请求")
                    }
                }
            }
            if (actions.canRetry && registeredTask != null) {
                detailDialog.setNeutralButton(if (record.state == FileTaskHistory.State.PAUSED) "继续任务" else "继续重试") { _, _ ->
                    val stillActive = ForegroundTaskRegistry.active(activity)
                        ?.takeIf { it.taskId == registeredTask.taskId && it.historyId == record.id }
                    if (stillActive == null) {
                        toast("任务恢复信息已变化，无法重试")
                    } else {
                        val newHistoryId = taskHistory.beginExternal(record.title)
                        val retry = stillActive.copy(historyId = newHistoryId)
                        if (!ForegroundTaskRegistry.save(activity, retry)) {
                            taskHistory.finishExternal(
                                newHistoryId,
                                FileTaskHistory.State.FAILED,
                                "无法保存任务恢复记录，未启动重试"
                            )
                            toast("无法保存任务恢复记录，请检查设备存储空间后重试")
                        } else {
                            runCatching { FileTaskForegroundService.start(activity, retry) }
                                .onFailure {
                                    taskHistory.finishExternal(newHistoryId, FileTaskHistory.State.FAILED,
                                        "重试启动失败：${it.message ?: "未知错误"}")
                                    toast("重试启动失败：${it.message ?: "未知错误"}")
                                }
                                .onSuccess { toast("已重新提交任务，将检查并恢复已完成的核心处理结果") }
                        }
                    }
                }
            } else if (directArchiveItem != null && record.retryable &&
                (directArchiveItem.status == "failed" || directArchiveItem.status == "interrupted")) {
                detailDialog.setNeutralButton("重新执行归档任务") { _, _ ->
                    runCatching {
                        ArchiveTaskForegroundService.retry(activity, record.id)
                    }.onSuccess {
                        toast("已重新加入直接归档队列")
                    }.onFailure {
                        toast("重新提交失败：${it.message ?: "未知错误"}")
                    }
                }
            } else if (record.resultUris.isNotEmpty()) {
                detailDialog.setNeutralButton("打开结果（${record.resultUris.size}）") { _, _ ->
                    openTaskResults(record)
                }
            }
            val cleanupReceipt = pendingTerminalReceipts[record.id]
            if (cleanupReceipt != null && PersistentRecoveryRetryStateStore.isExhausted(
                    activity, cleanupReceipt.taskId
                )) {
                detailDialog.setNeutralButton("重试终态清理") { _, _ ->
                    val latestReceipt = PersistentTaskTerminalReceiptStore.load(activity, cleanupReceipt.taskId)
                    val latestHistory = taskHistory.records().firstOrNull { it.id == record.id }
                    if (latestReceipt == null || latestReceipt.historyId != record.id || latestHistory?.state != latestReceipt.state) {
                        toast("任务回执或历史状态已变化，未执行清理")
                    } else if (PersistentStegoTaskRecoveryWorker.retryTerminalCleanup(
                            activity, cleanupReceipt.taskId, record.id
                        )) {
                        toast("已重新提交该任务的终态清理，不会重跑原任务")
                        refreshTaskOverview()
                        renderEntries()
                    } else {
                        toast("清理任务提交失败，请稍后刷新重试")
                    }
                }
            }
            val themedDetailDialog = detailDialog.create()
            themedDetailDialog.setOnShowListener {
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(themedDetailDialog, activity, accentNegativeAsDanger = true)
            }
            themedDetailDialog.show()
        }
        renderEntries = render@{
            entries.removeAllViews()
            refreshTaskOverview()
            val query = searchInput.text?.toString().orEmpty()
            val visible = records.filter { (selectedState == null || it.state == selectedState) &&
                (selectedKind == null || it.kind == selectedKind) && taskCenterMatchesQuery(it, query) }
            deleteSelectionButton.text = "删除选中（${selectedTaskIds.size}）"
            deleteSelectionButton.isEnabled = receiptSnapshotLoaded && selectedTaskIds.any { id -> records.any { it.id == id && it.state.isTerminal() } }
            if (visible.isEmpty()) {
                entries.addView(TextView(this).apply {
                    text = if (records.isEmpty()) "暂无任务记录" else "此状态下没有任务记录"
                    textSize = 13f
                    setTextColor(historyMuted)
                    setPadding(dp(8), dp(14), dp(8), dp(14))
                })
                return@render
            }
            visible.forEach { record ->
                val endText = if (record.finishedAt > 0L) "\n结束：${dateFormat.format(Date(record.finishedAt))}" else ""
                val progressText = if (record.total > 0L) "\n进度：${record.percent}%（${formatSize(record.progress)}/${formatSize(record.total)}）" else ""
                val speedText = if (record.ratePerSecond > 0L) "\n平均速度：${taskRateLabel(record)}" else ""
                val etaText = ""
                val detailText = record.detail.takeIf { it.isNotBlank() }?.let { "\n说明：$it" }.orEmpty()
                val cleanupReceipt = pendingTerminalReceipts[record.id]
                val receiptConflict = record.id in pendingTerminalReceiptConflicts
                val recoveryStatus = taskCenterRecoveryStatus(
                    hasValidTerminalReceipt = cleanupReceipt != null,
                    automaticRetryExhausted = cleanupReceipt?.let {
                        PersistentRecoveryRetryStateStore.isExhausted(activity, it.taskId)
                    } == true
                )
                val cleanupText = when {
                    receiptConflict -> "\n后台状态：终态回执与历史编号冲突 · 自动清理已隔离"
                    recoveryStatus == TaskCenterRecoveryStatus.NONE -> ""
                    recoveryStatus == TaskCenterRecoveryStatus.CLEANUP_PENDING -> "\n后台状态：终态资源清理待完成"
                    else -> "\n后台状态：自动恢复重试已耗尽 · 可手动重试清理"
                }
                val line = TextView(this).apply {
                    text = "${record.title}  ·  ${taskKindLabel(record.kind)} · ${stateLabel(record.state)}$cleanupText\n开始：${dateFormat.format(Date(record.startedAt))}$endText$progressText$speedText$etaText$detailText\n点击查看完整详情"
                    textSize = 12.5f
                    setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = panel(historyPalette.surfaceRaised, 8)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { showRecordDetail(record) }
                }
                if (record.state.isTerminal()) {
                    val itemRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = panel(historyPalette.surfaceRaised, 8)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                    }
                    val check = CheckBox(this).apply {
                        isChecked = record.id in selectedTaskIds
                        contentDescription = "选择历史任务 ${record.id}"
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) selectedTaskIds.add(record.id) else selectedTaskIds.remove(record.id)
                            deleteSelectionButton.text = "删除选中（${selectedTaskIds.size}）"
                            deleteSelectionButton.isEnabled = receiptSnapshotLoaded && selectedTaskIds.isNotEmpty()
                        }
                    }
                    itemRow.addView(check, LinearLayout.LayoutParams(dp(42), -2))
                    itemRow.addView(line, LinearLayout.LayoutParams(0, -2, 1f))
                    entries.addView(itemRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
                } else {
                    entries.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
                }
                if (record.total > 0L && record.state == FileTaskHistory.State.RUNNING) {
                    val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = record.percent.coerceIn(0, 100)
                        isIndeterminate = false
                    }
                    entries.addView(bar, LinearLayout.LayoutParams(-1, dp(5)).apply {
                        leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(8)
                    })
                }
            }
        }
        renderFilters = {
            filterRow.removeAllViews()
            kindFilters.forEach { (label, kind) ->
                val count = records.count { (selectedState == null || it.state == selectedState) &&
                    (kind == null || it.kind == kind) }
                val chip = TextView(this).apply {
                    text = "$label $count"
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), 0, dp(12), 0)
                    setTextColor(if (kind == selectedKind) historyPalette.onAccent else historyInk)
                    background = panel(if (kind == selectedKind) historyPalette.accent else historyPalette.surfaceRaised, 18)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        selectedKind = kind
                        renderFilters()
                        renderEntries()
                    }
                }
                filterRow.addView(chip, LinearLayout.LayoutParams(-2, dp(34)).apply { rightMargin = dp(6) })
            }
            filters.forEach { (label, state) ->
                val count = records.count { (selectedKind == null || it.kind == selectedKind) &&
                    (state == null || it.state == state) }
                val chip = TextView(this).apply {
                    text = "$label $count"
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), 0, dp(12), 0)
                    setTextColor(if (state == selectedState) historyPalette.onAccent else historyInk)
                    background = panel(if (state == selectedState) historyPalette.accent else historyPalette.surfaceRaised, 18)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        selectedState = state
                        renderFilters()
                        renderEntries()
                    }
                }
                filterRow.addView(chip, LinearLayout.LayoutParams(-2, dp(34)).apply { rightMargin = dp(6) })
            }
        }
        renderFilters()
        renderEntries()
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { renderEntries() }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        val builder = AlertDialog.Builder(this)
            .setTitle("统一任务中心 · 历史记录")
            .setView(content)
            .setPositiveButton("关闭", null)
            .setNeutralButton("清理已结束记录") { _, _ ->
                taskHistory.clearFinished(
                    TaskHistoryProtection.protectedIds(applicationContext, includeTerminalReceipts = false) + pendingTerminalReceipts.keys + pendingTerminalReceiptConflicts
                )
                toast("已清理已结束记录；仍有终态清理待办的任务已保留")
                showTaskHistory()
            }
        if (StegoTaskRuntime.isRunning()) {
            builder.setNegativeButton("取消当前隐写任务") { _, _ ->
                sendBroadcast(Intent(AppTaskControl.ACTION_CANCEL_STEGO_TASK).setPackage(packageName))
                toast("已发送安全取消请求")
            }
        }
        val taskDialog = builder.create()
        val taskCenterHandler = android.os.Handler(mainLooper)
        var receiptRefreshInFlight = false
        var lastReceiptRefreshAt = 0L
        fun refreshPendingReceiptsAsync() {
            val now = System.currentTimeMillis()
            if (receiptRefreshInFlight || now - lastReceiptRefreshAt < 5_000L) return
            receiptRefreshInFlight = true
            lastReceiptRefreshAt = now
            Thread({
                val freshResult = runCatching {
                    val grouped = PersistentTaskTerminalReceiptStore.pendingReceipts(applicationContext)
                        .groupBy { it.historyId }
                    val historyCounts = FileTaskHistory(applicationContext).records()
                        .groupingBy { it.id }.eachCount()
                    val conflictIds = grouped.filterValues { it.size > 1 }.keys +
                        grouped.keys.filter { (historyCounts[it] ?: 0) > 1 }
                    val unique = grouped.filter { (historyId, receipts) ->
                        receipts.size == 1 && historyId !in conflictIds
                    }.mapValues { (_, receipts) -> receipts.single() }
                    unique to conflictIds
                }
                runOnUiThread {
                    receiptRefreshInFlight = false
                    if (freshResult.isSuccess && !isFinishing && !isDestroyed && taskDialog.isShowing) {
                        val (fresh, conflicts) = freshResult.getOrNull() ?: (emptyMap<Long, PersistentTaskTerminalReceiptStore.Receipt>() to emptySet())
                        val changed = fresh != pendingTerminalReceipts || conflicts != pendingTerminalReceiptConflicts
                        pendingTerminalReceipts = fresh
                        pendingTerminalReceiptConflicts = conflicts
                        receiptSnapshotLoaded = true
                        taskDialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
                        if (changed) {
                            refreshTaskOverview()
                            renderEntries()
                        } else {
                            deleteSelectionButton.isEnabled = selectedTaskIds.any { id ->
                                records.any { it.id == id && it.state.isTerminal() }
                            }
                        }
                    }
                }
            }, "task-center-receipt-refresh").start()
        }
        val liveRefresh = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || !taskDialog.isShowing) return
                val latest = taskHistory.records()
                // Refresh business history cheaply on the UI thread; receipt files are
                // scanned on a throttled background thread to avoid directory I/O jank.
                if (latest != records) {
                    records = latest
                    selectedTaskIds.retainAll(latest.filter { it.state.isTerminal() }.map { it.id }.toSet())
                    refreshTaskOverview()
                    renderEntries()
                }
                refreshPendingReceiptsAsync()
                refreshPersistentWorkPanel()
                val active = latest.filter { it.state == FileTaskHistory.State.RUNNING }
                val waiting = latest.count { it.state == FileTaskHistory.State.QUEUED }
                val done = latest.count { it.state == FileTaskHistory.State.FINISHED }
                val failed = latest.count { it.state == FileTaskHistory.State.FAILED || it.state == FileTaskHistory.State.INTERRUPTED }
                val cancelled = latest.count { it.state == FileTaskHistory.State.CANCELLED }
                val paused = latest.count { it.state == FileTaskHistory.State.PAUSED }
                val runtime = StegoTaskRuntime.currentSnapshot()
                val liveBytes = if (runtime.running && runtime.byteTotal > 0L) {
                    "\n当前阶段字节进度：${formatSize(runtime.byteProgress)} / ${formatSize(runtime.byteTotal)}" +
                        (if (runtime.bytesPerSecond > 0L) " · 瞬时速度：${formatLiveByteRate(runtime.bytesPerSecond)}" else " · 正在采样速度")
                } else ""
                intro.text = when {
                    StegoTaskRuntime.isRunning() -> "视频隐写任务正在运行，任务中心持续同步实时状态。\n排队等待：${waiting} 项。"
                    active.isNotEmpty() -> "正在运行：${active.joinToString("、") { it.title }}\n排队等待：${waiting} 项。"
                    waiting > 0 -> "当前没有运行中的操作，排队等待：${waiting} 项。"
                    else -> "当前没有运行中的任务。"
                } + liveBytes + "\n历史统计：已完成 $done · 暂停 $paused · 失败/中断 $failed · 已取消 $cancelled"
                taskCenterHandler.postDelayed(this, if (active.isNotEmpty() || waiting > 0) 1_500L else 5_000L)
            }
        }
        taskDialog.setOnShowListener {
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(taskDialog, activity)
            taskDialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = receiptSnapshotLoaded
            persistentWorkLiveData.observe(this, persistentWorkObserver)
            persistentStegoLiveData.observe(this, persistentStegoObserver)
            taskCenterHandler.post(liveRefresh)
        }
        taskDialog.setOnDismissListener {
            taskCenterHandler.removeCallbacks(liveRefresh)
            persistentWorkLiveData.removeObserver(persistentWorkObserver)
            persistentStegoLiveData.removeObserver(persistentStegoObserver)
        }
        taskDialog.show()
        taskDialog.window?.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT)
    }

