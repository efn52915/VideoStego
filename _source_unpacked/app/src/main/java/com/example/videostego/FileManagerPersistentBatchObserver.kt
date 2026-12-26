package com.example.videostego

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

internal fun FileManagerActivity.observePersistentFileBatchContent(
        title: String,
        ids: List<java.util.UUID>,
        sources: List<File>,
        showProgressDialog: Boolean = false,
        onComplete: (Int, List<File>, List<androidx.work.WorkInfo>) -> Unit
    ) {
        val activity = this
        if (ids.isEmpty() || ids.size != sources.size || ids.distinct().size != ids.size) {
            toast("后台任务参数不完整或任务编号重复")
            return
        }
        val workManager = androidx.work.WorkManager.getInstance(applicationContext)
        val liveData = workManager.getWorkInfosForUniqueWorkLiveData("persistent-file-task-serial-queue")
        val directItems = ids.map { ArchiveDirectQueueStore.findByTaskId(applicationContext, it.toString()) }
        val directHistoryIds = if (directItems.all { it != null }) directItems.map { it!!.historyId } else null
        var completed = false
        var progressDialog: AlertDialog? = null
        var progressMessage: TextView? = null
        var progressBar: android.widget.ProgressBar? = null
        var progressPercent: TextView? = null

        if (showProgressDialog && !isFinishing && !isDestroyed) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(8), dp(22), dp(4))
            }
            progressMessage = TextView(this).apply {
                text = sources.firstOrNull()?.name ?: title
                textSize = 15f
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            progressPercent = TextView(this).apply {
                text = "0%"
                textSize = 18f
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            }
            val progressHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(progressMessage, LinearLayout.LayoutParams(0, -2, 1f))
                addView(progressPercent, LinearLayout.LayoutParams(dp(58), -2))
            }
            progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                isIndeterminate = false
            }
            val keepAwakeCheck = CheckBox(this).apply {
                text = "保持屏幕常亮"
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                textSize = 15f
                setPadding(0, dp(12), 0, dp(4))
                setOnCheckedChangeListener { _, checked ->
                    if (checked) progressDialog?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else progressDialog?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            content.addView(progressHeader)
            content.addView(progressBar, LinearLayout.LayoutParams(-1, dp(8)).apply {
                topMargin = dp(18)
                bottomMargin = dp(8)
            })
            content.addView(keepAwakeCheck)
            val dialog = AlertDialog.Builder(this)
                .setTitle(title)
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("后台运行", null)
                .create()
            progressDialog = dialog
            dialog.setCancelable(false)
            dialog.setOnShowListener {
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this@observePersistentFileBatchContent, accentNegativeAsDanger = true)
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                    if (directHistoryIds != null) {
                        ArchiveTaskForegroundService.cancelBatch(activity, directHistoryIds)
                    } else {
                        ids.forEach { workManager.cancelWorkById(it) }
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                    progressMessage?.text = "正在取消任务…"
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    // Keep the live progress window visible. The archive continues in
                    // ArchiveTaskForegroundService; this action must not dismiss the UI.
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                        text = "窗口保持中"
                        isEnabled = false
                    }
                    progressMessage?.text = progressMessage?.text?.toString()
                        ?.takeIf { it.isNotBlank() } ?: "任务正在后台服务中执行…"
                }
            }
            dialog.show()
        }

        if (directHistoryIds != null) {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            val poll = object : Runnable {
                override fun run() {
                    if (completed) return
                    if (isFinishing || isDestroyed) {
                        completed = true
                        handler.removeCallbacks(this)
                        runCatching { progressDialog?.dismiss() }
                        progressDialog = null
                        return
                    }
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                        handler.postDelayed(this, 1_000L)
                        return
                    }
                    val records = taskHistory.records().associateBy { it.id }
                    val orderedRecords = directHistoryIds.map { records[it] }
                    val taskRecords = orderedRecords.filterNotNull()
                    if (taskRecords.isNotEmpty() && progressDialog?.isShowing == true) {
                        val activeIndex = orderedRecords.indexOfFirst {
                            it?.state == FileTaskHistory.State.RUNNING || it?.state == FileTaskHistory.State.QUEUED
                        }.takeIf { it >= 0 } ?: orderedRecords.indexOfLast { it != null }.coerceAtLeast(0)
                        val active = orderedRecords.getOrNull(activeIndex)
                        val aggregate = if (taskRecords.isEmpty()) 0 else taskRecords.sumOf { it.percent } / taskRecords.size
                        val waiting = active?.state == FileTaskHistory.State.QUEUED
                        val activeIndeterminate = active?.let { it.state == FileTaskHistory.State.RUNNING && it.total <= 0L } == true
                        progressBar?.isIndeterminate = waiting || activeIndeterminate
                        if (progressBar?.isIndeterminate == false) progressBar?.progress = aggregate
                        progressPercent?.text = when {
                            waiting -> "排队中"
                            activeIndeterminate -> "执行中"
                            else -> "$aggregate%"
                        }
                        progressMessage?.text = active?.detail?.takeIf { it.isNotBlank() }
                            ?: sources.getOrNull(activeIndex)?.name ?: title
                    }
                    if (orderedRecords.all { record -> record != null && (
                            record.state == FileTaskHistory.State.FINISHED || record.state == FileTaskHistory.State.FAILED ||
                                record.state == FileTaskHistory.State.CANCELLED || record.state == FileTaskHistory.State.INTERRUPTED
                            ) }) {
                        completed = true
                        handler.removeCallbacks(this)
                        progressDialog?.dismiss()
                        progressDialog = null
                        val succeeded = orderedRecords.count { it?.state == FileTaskHistory.State.FINISHED }
                        val failed = directHistoryIds.mapIndexedNotNull { index, historyId ->
                            val record = records[historyId]
                            if (record?.state == FileTaskHistory.State.FINISHED) null else sources.getOrNull(index)
                        }
                        onComplete(succeeded, failed, emptyList())
                        return
                    }
                    handler.postDelayed(this, 300L)
                }
            }
            handler.post(poll)
            return
        }

        lateinit var observer: androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>
        observer = androidx.lifecycle.Observer { allInfos ->
            if (completed) return@Observer
            val orderedInfos = PersistentBatchOrderPolicy.ordered(ids, allInfos) { it.id }
            val infos = orderedInfos.filterNotNull()
            if (infos.isNotEmpty() && progressDialog?.isShowing == true) {
                val percentValues = infos.map { info ->
                    if (info.state == androidx.work.WorkInfo.State.SUCCEEDED) 100
                    else info.progress.getInt(PersistentFileTaskWorker.KEY_PERCENT, 0).coerceIn(0, 100)
                }
                val aggregate = if (percentValues.isEmpty()) 0 else percentValues.sum() / percentValues.size
                val activeIndex = orderedInfos.indexOfFirst { it != null && !it.state.isFinished }.takeIf { it >= 0 }
                    ?: orderedInfos.indexOfLast { it != null }.coerceAtLeast(0)
                val activeInfo = orderedInfos.getOrNull(activeIndex)
                val detail = activeInfo?.progress
                    ?.getString(PersistentFileTaskWorker.KEY_DETAIL)
                    ?.takeIf { it.isNotBlank() }
                    ?: sources.getOrNull(activeIndex)?.name
                    ?: title
                val waiting = activeInfo?.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    activeInfo?.state == androidx.work.WorkInfo.State.BLOCKED
                val indeterminate = activeInfo?.state == androidx.work.WorkInfo.State.RUNNING &&
                    activeInfo.progress.getBoolean(PersistentFileTaskWorker.KEY_INDETERMINATE, false)
                progressBar?.isIndeterminate = waiting || indeterminate
                if (!waiting && !indeterminate) progressBar?.progress = aggregate
                progressPercent?.text = when {
                    waiting -> "排队中"
                    indeterminate -> "执行中"
                    else -> "$aggregate%"
                }
                progressMessage?.text = detail
            }
            if (orderedInfos.size != ids.size || orderedInfos.any { it == null || !it.state.isFinished }) return@Observer
            completed = true
            liveData.removeObserver(observer)
            progressDialog?.dismiss()
            progressDialog = null
            val succeeded = infos.count {
                it.state == androidx.work.WorkInfo.State.SUCCEEDED && !isPersistentTaskFailure(it)
            }
            val failed = orderedInfos.mapIndexedNotNull { index, info ->
                if (info == null || info.state != androidx.work.WorkInfo.State.SUCCEEDED || isPersistentTaskFailure(info)) {
                    sources.getOrNull(index)
                } else null
            }
            onComplete(succeeded, failed, infos)
            if (failed.isNotEmpty() && !isFinishing && !isDestroyed) {
                val failedInfo = infos.firstOrNull { info ->
                    info.state != androidx.work.WorkInfo.State.SUCCEEDED || isPersistentTaskFailure(info)
                }
                val diagnostic = failedInfo?.let { workInfoFailureDiagnostic(it) }
                    ?: "未找到失败任务的 WorkInfo 记录。请检查任务是否被系统清理。"
                AlertDialog.Builder(this)
                    .setTitle("文件任务失败")
                    .setMessage(diagnostic)
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("复制错误") { _, _ ->
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("任务失败诊断", diagnostic))
                        toast("错误详情已复制")
                    }
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@observePersistentFileBatchContent) }
            }
            if (succeeded == ids.size && failed.isEmpty()) {
                selected.clear()
                loadDirectory()
            }
        }
        liveData.observe(this, observer)
    }

