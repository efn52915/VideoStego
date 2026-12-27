package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.videostego.PersistentFileTaskWorker
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Unified, theme-aware foreground-style progress dialog for durable WorkManager tasks
 * (delete / copy / move / batch rename / SAF import & export).
 *
 * Matches the compression dialog experience (keep-screen-on toggle, percentage,
 * elapsed timer, cancel action) while automatically continuing in the background
 * when the user leaves the app.
 */
internal object FmTaskProgressDialog {

    fun show(
        activity: Activity,
        lifecycleOwner: LifecycleOwner,
        ids: List<UUID>,
        operationLabel: String,
        sources: List<File>,
        confirmAbort: Boolean,
        uniqueQueueName: String? = null,
        onDialogChanged: (AlertDialog?) -> Unit = {}
    ): AlertDialog? {
        if (ids.isEmpty() || activity.isFinishing || activity.isDestroyed) return null

        val p = FmDialogFactory.palette(activity)
        val dp = { v: Int -> FmDialogFactory.dp(activity, v) }
        val titleFg = FmDialogFactory.titleColor(p)
        val bodyFg = FmDialogFactory.bodyColor(p)
        val hintFg = ZArchiverTheme.ensureReadableOn(p.muted, p.surface, preferMuted = true)

        val manager = WorkManager.getInstance(activity.applicationContext)
        val expectedIds = ids.toSet()
        val idToName = LinkedHashMap<String, String>()
        ids.forEachIndexed { index, id ->
            val source = sources.getOrNull(index)
            val rawName = source?.path?.takeIf { it.isNotBlank() }?.let { source.absolutePath }
            idToName[id.toString()] = FmDialogFactory.sanitizeDisplayName(rawName, "${operationLabel}任务")
        }

        var taskStartedAtWallClockMs = System.currentTimeMillis()
        fun formatElapsed(): String {
            val totalSec = ((System.currentTimeMillis() - taskStartedAtWallClockMs) / 1000L).coerceAtLeast(0L)
            return String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L)
        }

        val summaryView = TextView(activity).apply {
            textSize = 13.5f
            setTextColor(titleFg)
            text = "正在启动${operationLabel}（共 ${ids.size} 项）…"
        }
        val detailView = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(bodyFg)
            setPadding(0, dp(6), 0, dp(10))
            text = idToName.values.firstOrNull().orEmpty()
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val percentView = TextView(activity).apply {
            textSize = 12f
            setTextColor(titleFg)
            text = "准备中…"
        }
        val elapsedView = TextView(activity).apply {
            textSize = 12f
            setTextColor(hintFg)
            gravity = Gravity.END
            text = "已用 00:00"
        }
        metaRow.addView(percentView, LinearLayout.LayoutParams(0, -2, 1f))
        metaRow.addView(elapsedView, LinearLayout.LayoutParams(-2, -2))

        val transferView = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(hintFg)
            setPadding(0, dp(6), 0, 0)
            text = "文件任务会在后台继续执行。"
        }
        val hintView = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(hintFg)
            setPadding(0, dp(4), 0, 0)
            text = "离开应用后自动转入后台运行，通知栏可随时查看进度或取消。"
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
            addView(summaryView, LinearLayout.LayoutParams(-1, -2))
            addView(detailView, LinearLayout.LayoutParams(-1, -2))
            addView(progressBar, LinearLayout.LayoutParams(-1, -2))
            addView(metaRow, LinearLayout.LayoutParams(-1, -2))
            addView(transferView, LinearLayout.LayoutParams(-1, -2))
            addView(hintView, LinearLayout.LayoutParams(-1, -2))
        }

        var cancelRequested = false
        var keepAwake = false
        var latestInfos: List<WorkInfo> = emptyList()
        var sampledTaskId: UUID? = null
        var sampledBytes = -1L
        var sampledAtMs = 0L
        var smoothedBytesPerSecond = 0.0
        fun formatBytes(value: Long): String {
            if (value < 1024L) return "$value B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var amount = value.toDouble()
            var unit = -1
            while (amount >= 1024.0 && unit < units.lastIndex) {
                amount /= 1024.0
                unit++
            }
            return String.format(Locale.ROOT, "%.1f %s", amount, units[unit])
        }
        val liveData = if (uniqueQueueName != null) {
            manager.getWorkInfosForUniqueWorkLiveData(uniqueQueueName)
        } else {
            PersistentFileTaskWorker.observe(activity.applicationContext)
        }
        val timerHandler = Handler(Looper.getMainLooper())

        val dialog = AlertDialog.Builder(activity)
            .setCustomTitle(FmDialogFactory.themedHeader(activity, "正在${operationLabel}"))
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("收起窗口", null)
            .setNeutralButton("保持亮屏", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setCanceledOnTouchOutside(false)

        val elapsedTicker = object : Runnable {
            override fun run() {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return
                elapsedView.text = "已用 ${formatElapsed()}"
                timerHandler.postDelayed(this, 1000L)
            }
        }

        val observer = object : Observer<List<WorkInfo>> {
            override fun onChanged(infos: List<WorkInfo>) {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return
                val matching = infos.filter { it.id in expectedIds }
                if (matching.isEmpty()) return
                latestInfos = matching

                val finished = matching.count { it.state.isFinished }
                val running = matching.firstOrNull { it.state == WorkInfo.State.RUNNING }
                val queued = matching.count {
                    it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
                }
                val total = ids.size

                if (finished >= total && matching.size >= total) {
                    dialog.dismiss()
                    return
                }

                val cancelBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                if (cancelRequested) {
                    summaryView.text = "正在取消${operationLabel}…（已结束 $finished / $total）"
                    progressBar.isIndeterminate = true
                    percentView.text = "取消中…"
                    cancelBtn?.isEnabled = false
                    cancelBtn?.text = "正在取消…"
                } else {
                    val activeText = if (running != null) "执行中" else if (queued > 0) "排队中" else "处理中"
                    summaryView.text = "${operationLabel}${activeText}：已完成 $finished / $total 项" +
                        if (queued > 0) "（等待 $queued）" else ""
                }

                if (running != null) {
                    val pData = running.progress
                    val persistedStart = pData.getLong(PersistentFileTaskWorker.KEY_STARTED_AT, 0L)
                    if (persistedStart > 0L) {
                        taskStartedAtWallClockMs = persistedStart
                        elapsedView.text = "已用 ${formatElapsed()}"
                    }
                    val percent = pData.getInt(PersistentFileTaskWorker.KEY_PERCENT, -1)
                    val indeterminate = pData.getBoolean(PersistentFileTaskWorker.KEY_INDETERMINATE, percent !in 0..100)
                    val itemName = idToName[running.id.toString()].orEmpty()
                    val detailText = pData.getString(PersistentFileTaskWorker.KEY_DETAIL)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { android.net.Uri.decode(it) }.getOrDefault(it) }
                    detailView.text = when {
                        !detailText.isNullOrBlank() && itemName.isNotBlank() -> "$itemName · $detailText"
                        !detailText.isNullOrBlank() -> detailText
                        else -> itemName
                    }
                    if (!cancelRequested) {
                        if (!indeterminate && percent in 0..100) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            percentView.text = "${percent}%"
                        } else {
                            progressBar.isIndeterminate = true
                            percentView.text = "处理中…"
                        }
                    }
                    val hasByteProgress = pData.getBoolean(PersistentFileTaskWorker.KEY_PROGRESS_IS_BYTES, false)
                    val completedBytes = pData.getLong(PersistentFileTaskWorker.KEY_PROGRESS, -1L)
                    val totalBytes = pData.getLong(PersistentFileTaskWorker.KEY_TOTAL, -1L)
                    if (hasByteProgress && completedBytes >= 0L && totalBytes > 0L) {
                        val now = SystemClock.elapsedRealtime()
                        if (sampledTaskId == running.id && sampledBytes >= 0L && completedBytes >= sampledBytes && sampledAtMs > 0L) {
                            val elapsedMs = now - sampledAtMs
                            val delta = completedBytes - sampledBytes
                            if (elapsedMs >= 250L && delta > 0L) {
                                val instantRate = delta * 1000.0 / elapsedMs.toDouble()
                                smoothedBytesPerSecond = if (smoothedBytesPerSecond <= 0.0) instantRate
                                    else smoothedBytesPerSecond * 0.72 + instantRate * 0.28
                            }
                        } else {
                            smoothedBytesPerSecond = 0.0
                        }
                        sampledTaskId = running.id
                        sampledBytes = completedBytes
                        sampledAtMs = now
                        val rateText = if (smoothedBytesPerSecond > 0.0) {
                            " · ${formatBytes(smoothedBytesPerSecond.toLong())}/s"
                        } else " · 正在计算速度"
                        transferView.text = "${formatBytes(completedBytes)} / ${formatBytes(totalBytes)}$rateText"
                    } else {
                        sampledTaskId = running.id
                        sampledBytes = -1L
                        sampledAtMs = 0L
                        smoothedBytesPerSecond = 0.0
                        transferView.text = "当前步骤未提供可计算的字节进度。"
                    }
                } else {
                    sampledTaskId = null
                    sampledBytes = -1L
                    sampledAtMs = 0L
                    smoothedBytesPerSecond = 0.0
                    transferView.text = "等待任务执行后显示实时速度。"
                    val nextQueued = matching.firstOrNull { !it.state.isFinished }
                    detailView.text = nextQueued?.let { idToName[it.id.toString()].orEmpty() }.orEmpty()
                    if (!cancelRequested) {
                        progressBar.isIndeterminate = true
                        percentView.text = "等待执行…"
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            timerHandler.removeCallbacks(elapsedTicker)
            runCatching { liveData.removeObserver(observer) }
            onDialogChanged(null)
        }

        onDialogChanged(dialog)
        dialog.show()
        FmDialogFactory.applyTheme(dialog, activity, accentNegativeAsDanger = true)
        timerHandler.postDelayed(elapsedTicker, 1000L)

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { button ->
            keepAwake = !keepAwake
            if (keepAwake) {
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            (button as? Button)?.text = if (keepAwake) "取消亮屏" else "保持亮屏"
        }

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { button ->
            if (cancelRequested) return@setOnClickListener
            val requestCancel = {
                if (!cancelRequested) {
                    val pendingIds = if (latestInfos.isNotEmpty()) {
                        latestInfos.filter { !it.state.isFinished }.map { it.id }
                    } else {
                        ids
                    }
                    if (pendingIds.isEmpty()) {
                        Toast.makeText(activity, "${operationLabel}已完成，无法取消", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        cancelRequested = true
                        button.isEnabled = false
                        (button as? Button)?.text = "正在取消…"
                        summaryView.text = "正在取消${operationLabel}…"
                        percentView.text = "取消中…"
                        progressBar.isIndeterminate = true
                        pendingIds.forEach { taskId ->
                            PersistentFileTaskWorker.requestFastCancel(taskId)
                            runCatching { manager.cancelWorkById(taskId) }
                        }
                        Toast.makeText(activity, "已发送${operationLabel}取消请求", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            val skipConfirm = operationLabel == "删除"
            if (!skipConfirm && confirmAbort) {
                FmDialogFactory.showConfirm(
                    activity = activity,
                    title = "确认中止操作",
                    message = "当前${operationLabel}任务尚未完成，确定要中止吗？",
                    positiveLabel = "确认中止",
                    negativeLabel = "继续操作",
                    danger = true,
                    onConfirm = requestCancel
                )
            } else {
                requestCancel()
            }
        }

        liveData.observe(lifecycleOwner, observer)
        return dialog
    }
}
