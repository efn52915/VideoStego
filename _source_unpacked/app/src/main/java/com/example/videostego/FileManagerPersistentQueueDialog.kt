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



/** Persistent queue UI separated from the main file-manager Activity. */
internal fun FileManagerActivity.showPersistentQueueDialogContent() {
    val activity = this
    val manager = androidx.work.WorkManager.getInstance(applicationContext)
    val liveData = manager.getWorkInfosForUniqueWorkLiveData("persistent-file-task-serial-queue")
    val stegoLiveData = manager.getWorkInfosByTagLiveData("stego_work")
    val message = TextView(this).apply {
        textSize = 12.5f
        setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@showPersistentQueueDialogContent)))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        text = "正在读取后台队列…"
    }
    val scroll = ScrollView(this).apply { addView(message) }
    val cancelActionPanel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), dp(4), dp(8), dp(4))
    }
    var latestInfos: List<androidx.work.WorkInfo> = emptyList()
    var latestStegoInfos: List<androidx.work.WorkInfo> = emptyList()
    var fileTaskText = "正在读取普通文件任务…"
    var stegoTaskText = "正在读取隐藏/提取任务…"
    fun renderCombinedTaskText() {
        message.text = listOf(fileTaskText, stegoTaskText).filter { it.isNotBlank() }.joinToString("\n\n")
    }
    fun renderIndividualCancelActions() {
        cancelActionPanel.removeAllViews()
        val activeFileTasks = latestInfos.filter { !it.state.isFinished }.takeLast(20).asReversed()
        val activeStegoTasks = latestStegoInfos.filter { !it.state.isFinished }.takeLast(20).asReversed()
        if (activeFileTasks.isEmpty() && activeStegoTasks.isEmpty()) {
            cancelActionPanel.addView(TextView(this).apply {
                text = "当前没有可单独取消的后台任务"
                textSize = 12f
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@showPersistentQueueDialogContent)))
                setPadding(dp(8), dp(8), dp(8), dp(8))
            })
            return
        }
        if (activeFileTasks.isNotEmpty()) {
            cancelActionPanel.addView(TextView(this).apply {
                text = "普通文件任务（取消某项可能同时取消依赖它的后续排队项）"
                textSize = 11.5f
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@showPersistentQueueDialogContent)))
                setPadding(dp(4), dp(8), dp(4), dp(3))
            })
            activeFileTasks.forEach { info ->
                val name = com.example.videostego.ui.fm.FmDialogFactory.sanitizeDisplayName(
                    persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_SOURCE), "文件任务"
                )
                val button = Button(this).apply {
                    text = "取消：$name"
                    isAllCaps = false
                    setOnClickListener {
                        AlertDialog.Builder(activity)
                            .setTitle("取消普通文件任务？")
                            .setMessage("WorkManager 的串行任务可能存在依赖关系。取消此项时，依赖它的后续排队任务也可能被取消。是否继续？")
                            .setNegativeButton("返回", null)
                            .setPositiveButton("确认取消") { _, _ ->
                                manager.cancelWorkById(info.id)
                                toast("已发送单项取消请求")
                            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                    }
                }
                cancelActionPanel.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
            }
        }
        if (activeStegoTasks.isNotEmpty()) {
            cancelActionPanel.addView(TextView(this).apply {
                text = "隐藏 / 提取任务（仅取消选中的任务）"
                textSize = 11.5f
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(this@showPersistentQueueDialogContent)))
                setPadding(dp(4), dp(8), dp(4), dp(3))
            })
            activeStegoTasks.forEach { info ->
                val kind = if (info.tags.contains("stego_extract")) "提取" else "隐藏"
                val suffix = info.tags.firstOrNull { it.startsWith("stego_task_") }
                    ?.removePrefix("stego_task_")?.take(8).orEmpty()
                val button = Button(this).apply {
                    text = "取消${kind}任务${if (suffix.isNotBlank()) " · $suffix" else ""}"
                    isAllCaps = false
                    setOnClickListener {
                        AlertDialog.Builder(activity)
                            .setTitle("取消此${kind}任务？")
                            .setMessage("只向所选任务发送取消请求，其他隐藏/提取任务会继续运行。")
                            .setNegativeButton("返回", null)
                            .setPositiveButton("确认取消") { _, _ ->
                                manager.cancelWorkById(info.id)
                                toast("已发送${kind}任务取消请求")
                            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                    }
                }
                cancelActionPanel.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
            }
        }
    }
    // Per-WorkRequest samples are kept only while this dialog is open. They are
    // deliberately not persisted: a process restart must not report a bogus speed.
    val progressSamples = HashMap<java.util.UUID, Pair<Long, Long>>()
    val retryButton = Button(this).apply {
        text = "重试可安全恢复的失败任务"
        setOnClickListener {
            val failedItems = latestInfos.filter { isPersistentTaskFailure(it) }
            var safRetryCount = 0
            var safRetryBlocked = 0
            failedItems.filter { persistentTaskData(it).getString(PersistentFileTaskWorker.KEY_OPERATION) == SafTransferWorker.OPERATION }
                .forEach { info ->
                    // Legacy results have no ownership receipt. Unknown rollback state
                    // must not be retried automatically over a possible partial output.
                    if (!info.outputData.getBoolean(SafTransferWorker.KEY_RETRY_SAFE, false)) {
                        safRetryBlocked++
                        return@forEach
                    }
                    val data = persistentTaskData(info)
                    runCatching {
                        val request = androidx.work.OneTimeWorkRequestBuilder<SafTransferWorker>().setInputData(data).build()
                        PersistentTaskMetadataStore.put(applicationContext, request.id, data)
                        try {
                            androidx.work.WorkManager.getInstance(applicationContext)
                                .beginUniqueWork(SafTransferWorker.QUEUE, androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, request).enqueue()
                            safRetryCount++
                        } catch (enqueueError: Throwable) {
                            runCatching { PersistentTaskMetadataStore.remove(applicationContext, request.id) }
                            throw enqueueError
                        }
                    }
                }
            val retryReadErrors = ArrayList<String>()
            val retrySpecs = failedItems
                .filter { persistentTaskData(it).getString(PersistentFileTaskWorker.KEY_OPERATION) != SafTransferWorker.OPERATION }
                .mapNotNull { info ->
                    val operation = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_OPERATION) ?: return@mapNotNull null
                    val source = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_SOURCE) ?: return@mapNotNull null
                    val target = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_TARGET)
                    runCatching {
                        val sourceFiles = persistentTaskData(info).getStringArray(PersistentFileTaskWorker.KEY_SOURCES)
                            ?.map { File(it) } ?: listOf(File(source))
                        PersistentFileTaskSpec(
                            operation = operation,
                            source = File(source),
                            target = target?.let { File(it) },
                            overwriteTarget = persistentTaskData(info).getBoolean(PersistentFileTaskWorker.KEY_OVERWRITE, false),
                            format = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_FORMAT),
                            sources = sourceFiles,
                            compressionLevel = persistentTaskData(info).getInt(PersistentFileTaskWorker.KEY_COMPRESSION_LEVEL, 1),
                            splitSizeBytes = persistentTaskData(info).getLong(PersistentFileTaskWorker.KEY_SPLIT_SIZE, -1L).takeIf { it > 0L },
                            selectedNames = persistentTaskData(info).getStringArray(PersistentFileTaskWorker.KEY_SELECTED_NAMES)?.toList(),
                            removeNames = persistentTaskData(info).getStringArray(PersistentFileTaskWorker.KEY_REMOVE_NAMES)?.toList().orEmpty(),
                            renameOldName = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_RENAME_OLD),
                            renameNewName = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_RENAME_NEW),
                            renameDirectory = persistentTaskData(info).getBoolean(PersistentFileTaskWorker.KEY_RENAME_DIRECTORY, false),
                            addFiles = persistentTaskData(info).getStringArray(PersistentFileTaskWorker.KEY_ADD_FILES)?.map { File(it) }.orEmpty(),
                            // Read the secret only after all other potentially-throwing getters.
                            // The resulting buffer is then owned by the spec and wiped by enqueueBatch.
                            encryptedSecret = PersistentTaskSecret.readEncrypted(persistentTaskData(info))
                        )
                    }.onFailure { error ->
                        retryReadErrors += "${File(source).name}: ${error.message ?: error.javaClass.simpleName}"
                        DiagnosticCenter.record(
                            applicationContext, "归档任务重试", "无法读取失败任务的持久化参数",
                            "workId=${info.id}; source=$source; error=${error.javaClass.simpleName}: ${error.message}",
                            error, "ERROR"
                        )
                    }.getOrNull()
                }
            var pathRetryCount = 0
            if (retrySpecs.isNotEmpty()) {
                runCatching { PersistentFileTaskWorker.enqueueBatch(applicationContext, retrySpecs) }
                    .onSuccess { pathRetryCount = it.size }
                    .onFailure { toast("普通文件任务重试加入失败：${it.message}") }
            }
            val totalRetry = safRetryCount + pathRetryCount
            val retrySummary = when {
                totalRetry > 0 -> "已重新加入 $totalRetry 项任务"
                retryReadErrors.isEmpty() -> "当前没有可重试的失败任务"
                else -> "有 ${retryReadErrors.size} 项失败任务的参数无法读取"
            }
            val retryDetail = buildString {
                retryReadErrors.firstOrNull()?.let { append("；首项原因：${it.take(120)}") }
                if (safRetryBlocked > 0) append("；$safRetryBlocked 个 SAF 任务因残留输出未确认而禁止自动重试")
            }
            toast(retrySummary + retryDetail)
        }
    }
    val cancelScroll = ScrollView(this).apply { addView(cancelActionPanel) }
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(scroll, LinearLayout.LayoutParams(-1, dp(250)))
        addView(cancelScroll, LinearLayout.LayoutParams(-1, dp(170)))
        addView(retryButton, LinearLayout.LayoutParams(-1, -2))
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle("持久化后台任务")
        .setView(content)
        .setPositiveButton("关闭", null)
        .setNeutralButton("取消全部后台任务", null)
        .create()
    lateinit var observer: androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>
    observer = androidx.lifecycle.Observer { infos ->
        latestInfos = infos
        val failedCount = infos.count { info ->
            isPersistentTaskFailure(info) && (
                persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_OPERATION) != SafTransferWorker.OPERATION ||
                    info.outputData.getBoolean(SafTransferWorker.KEY_RETRY_SAFE, false)
                )
        }
        val blockedSafCount = infos.count { info ->
            isPersistentTaskFailure(info) &&
                persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_OPERATION) == SafTransferWorker.OPERATION &&
                !info.outputData.getBoolean(SafTransferWorker.KEY_RETRY_SAFE, false)
        }
        retryButton.isEnabled = failedCount > 0
        retryButton.text = when {
            failedCount > 0 -> "重试可安全恢复的失败任务（$failedCount）"
            blockedSafCount > 0 -> "有 $blockedSafCount 项 SAF 残留未确认，禁止重试"
            else -> "暂无可重试的失败任务"
        }
        val relevant = infos.takeLast(40)
        fileTaskText = if (relevant.isEmpty()) "普通文件任务：暂无记录" else "【普通文件任务】\n" + relevant.asReversed().joinToString("\n\n") { info ->
            val taskOperation = persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_OPERATION)
            val name = if (taskOperation == PersistentFileTaskWorker.OP_RENAME_BATCH) "批量重命名项目" else
                persistentTaskData(info).getString(PersistentFileTaskWorker.KEY_SOURCE)?.let { File(it).name } ?: "文件任务"
            val operation = when (taskOperation) {
                PersistentFileTaskWorker.OP_COPY -> "复制"
                PersistentFileTaskWorker.OP_MOVE -> "移动"
                PersistentFileTaskWorker.OP_DELETE -> "删除"
                PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR -> "清理空文件夹"
                PersistentFileTaskWorker.OP_SHA256 -> "SHA-256"
                PersistentFileTaskWorker.OP_RENAME, PersistentFileTaskWorker.OP_RENAME_BATCH -> "重命名"
                PersistentFileTaskWorker.OP_SIZE -> "统计大小"
                PersistentFileTaskWorker.OP_ARCHIVE_TEST -> "归档完整性测试"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP -> "创建 ZIP"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_ZIP -> "解压 ZIP"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_TAR -> "解压 TAR"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_RAR5 -> "已停用的 RAR 创建任务"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR -> "创建 TAR 系列"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_7Z -> "解压 7Z"
                PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z -> "创建 7Z"
                PersistentFileTaskWorker.OP_ARCHIVE_EDIT_ZIP -> "编辑 ZIP"
                PersistentFileTaskWorker.OP_ARCHIVE_EDIT_7Z -> "编辑 7Z"
                PersistentFileTaskWorker.OP_ARCHIVE_EXTRACT_RAR -> "解压 RAR"
                SafTransferWorker.OPERATION -> "SAF 文件传输"
                else -> "文件操作"
            }
            val state = when (info.state) {
                androidx.work.WorkInfo.State.ENQUEUED -> "排队中"
                androidx.work.WorkInfo.State.BLOCKED -> "等待前序任务"
                androidx.work.WorkInfo.State.RUNNING -> "运行中"
                androidx.work.WorkInfo.State.SUCCEEDED -> if (isPersistentTaskFailure(info)) "失败" else "已完成"
                androidx.work.WorkInfo.State.FAILED -> "失败"
                androidx.work.WorkInfo.State.CANCELLED -> "已取消"
            }
            val percent = info.progress.getInt(PersistentFileTaskWorker.KEY_PERCENT, 0)
            val doneBytes = info.progress.getLong(PersistentFileTaskWorker.KEY_PROGRESS, 0L).coerceAtLeast(0L)
            val totalBytes = info.progress.getLong(PersistentFileTaskWorker.KEY_TOTAL, 0L).coerceAtLeast(0L)
            val detail = info.progress.getString(PersistentFileTaskWorker.KEY_DETAIL).orEmpty()
            val error = info.outputData.getString(PersistentFileTaskWorker.KEY_ERROR).orEmpty()
            val failurePhase = info.outputData.getString(PersistentFileTaskWorker.KEY_FAILURE_PHASE).orEmpty()
            val failureClass = info.outputData.getString(PersistentFileTaskWorker.KEY_FAILURE_CLASS).orEmpty()
            val liveMetrics = if (info.state == androidx.work.WorkInfo.State.RUNNING && totalBytes > 0L &&
                info.progress.getBoolean(PersistentFileTaskWorker.KEY_PROGRESS_IS_BYTES, false)) {
                val now = android.os.SystemClock.elapsedRealtime()
                val previous = progressSamples.put(info.id, doneBytes to now)
                val speed = if (previous != null && now > previous.second && doneBytes >= previous.first) {
                    ((doneBytes - previous.first) * 1000L / (now - previous.second)).coerceAtLeast(0L)
                } else 0L
                "\n进度：$percent%（${formatSize(doneBytes)} / ${formatSize(totalBytes)}）" +
                    if (speed > 0L) "\n速度：${formatSize(speed)}/秒" else "\n速度：采样中"
            } else if (info.state == androidx.work.WorkInfo.State.RUNNING) {
                "\n进度：${if (percent > 0) "$percent%" else "执行中"}"
            } else ""
            "$name · $operation · $state" + liveMetrics +
                (if (detail.isNotBlank() && info.state == androidx.work.WorkInfo.State.RUNNING) "\n$detail" else "") +
                (if (error.isNotBlank()) "\n$error" else if (isPersistentTaskFailure(info)) "\n${workInfoFailureDiagnostic(info)}" else "") +
                (if (failurePhase.isNotBlank() && error.isBlank()) "\n失败阶段：$failurePhase" else "") +
                (if (failureClass.isNotBlank() && error.isNotBlank()) "\n异常类型：$failureClass" else "")
        }
        renderCombinedTaskText()
        renderIndividualCancelActions()
    }
    lateinit var stegoObserver: androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>
    stegoObserver = androidx.lifecycle.Observer { infos ->
        latestStegoInfos = infos
        val relevantStego = infos.takeLast(40)
        stegoTaskText = if (relevantStego.isEmpty()) "隐藏/提取任务：暂无记录" else "【隐藏 / 提取任务】\n" + relevantStego.asReversed().joinToString("\n\n") { info ->
            val operation = when {
                info.tags.contains("stego_embed") -> "隐藏"
                info.tags.contains("stego_extract") -> "提取"
                else -> "隐写处理"
            }
            val state = when (info.state) {
                androidx.work.WorkInfo.State.ENQUEUED -> "排队中"
                androidx.work.WorkInfo.State.BLOCKED -> "等待执行条件"
                androidx.work.WorkInfo.State.RUNNING -> "运行中"
                androidx.work.WorkInfo.State.SUCCEEDED -> "已完成"
                androidx.work.WorkInfo.State.FAILED -> "失败"
                androidx.work.WorkInfo.State.CANCELLED -> "已取消"
            }
            val percent = info.progress.getInt(StegoVstEmbedWorker.KEY_PROGRESS, 0).coerceIn(0, 100)
            val detail = info.progress.getString(StegoVstEmbedWorker.KEY_DETAIL).orEmpty()
            val format = info.outputData.getString(StegoVstEmbedWorker.KEY_FORMAT)
                ?: if (detail.contains("PDF")) "PDF" else if (detail.contains("MP4")) "MP4" else if (detail.contains("ZIP")) "ZIP" else "载体"
            val error = info.outputData.getString(StegoVstEmbedWorker.KEY_ERROR)
                ?: info.outputData.getString(ZipCarrierExtractWorker.KEY_ERROR).orEmpty()
            val taskSuffix = info.tags.firstOrNull { it.startsWith("stego_task_") }?.removePrefix("stego_task_")?.take(8).orEmpty()
            val progressText = if (info.state == androidx.work.WorkInfo.State.RUNNING || info.state == androidx.work.WorkInfo.State.ENQUEUED || info.state == androidx.work.WorkInfo.State.BLOCKED) {
                "\n进度：${if (percent > 0) "$percent%" else "执行中"}" + if (detail.isNotBlank()) "\n$detail" else ""
            } else ""
            "$format $operation · $state" + progressText +
                (if (error.isNotBlank()) "\n$error" else "") +
                (if (taskSuffix.isNotBlank()) "\n任务：$taskSuffix" else "")
        }
        renderCombinedTaskText()
        renderIndividualCancelActions()
    }
    dialog.setOnDismissListener {
        liveData.removeObserver(observer)
        stegoLiveData.removeObserver(stegoObserver)
    }
    dialog.setOnShowListener {
        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, activity)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            manager.cancelUniqueWork("persistent-file-task-serial-queue")
            manager.cancelAllWorkByTag("stego_work")
            ArchiveTaskForegroundService.cancelAll(activity)
            toast("已向普通文件、压缩解压、隐藏和提取任务发送取消请求")
        }
        liveData.observe(this, observer)
        stegoLiveData.observe(this, stegoObserver)
    }
    dialog.show()
    dialog.window?.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT, android.view.WindowManager.LayoutParams.MATCH_PARENT)
}
