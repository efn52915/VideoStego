package com.example.videostego

import android.app.AlertDialog
import android.app.ProgressDialog
import java.io.File
import kotlin.concurrent.thread

/** Selected-items size summary UI; recursive traversal is isolated in FileManagerFileMetrics. */
internal fun FileManagerActivity.showSelectedSizeSummary() {
    val selectedSnapshot = selected.toList()
    if (selectedSnapshot.isEmpty()) return toast("请先选择文件或文件夹")
    val dialog = ProgressDialog(this).apply {
        setTitle("统计大小")
        setMessage("正在准备统计…")
        setProgressStyle(ProgressDialog.STYLE_SPINNER)
        setCancelable(true)
        show()
    }
    val workerRef = java.util.concurrent.atomic.AtomicReference<Thread?>()
    val cancelledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    dialog.setOnCancelListener {
        cancelledFlag.set(true)
        workerRef.get()?.interrupt()
    }
    val worker = thread(name = "fm-selected-size") {
        workerRef.set(Thread.currentThread())
        var total = 0L
        var files = 0
        var folders = 0
        var timedOut = false
        var incompleteReason: String? = null
        var targets = emptyList<File>()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6)
        try {
            // Canonical-path and parent checks in the selection planner may touch slow
            // removable storage; keep them off the UI thread with the recursive walk.
            targets = FileManagerSelectionOperations.topLevelSelectedFiles(selectedSnapshot)
            for (item in targets) {
                if (cancelledFlag.get() || Thread.currentThread().isInterrupted) break
                if (System.nanoTime() >= deadline) { timedOut = true; break }
                if (item.isDirectory) {
                    folders++
                    total = FileManagerFileMetrics.measureSizeSaturated(total, FileManagerFileMetrics.measureDirectoryBytes(item, deadline, onYield = this::yieldFolderSizeToThumbnails))
                } else if (item.isFile) {
                    files++
                    total = FileManagerFileMetrics.measureSizeSaturated(total, item.length().coerceAtLeast(0L))
                }
            }
        } catch (_: InterruptedException) {
            cancelledFlag.set(true)
        } catch (error: Exception) {
            incompleteReason = error.message?.takeIf { it.isNotBlank() } ?: "目录读取不完整"
            timedOut = error.message?.contains("超时") == true
            DiagnosticLog.w("FileManagerSize", "selected size scan incomplete", error)
        }
        val cancelled = cancelledFlag.get() || Thread.currentThread().isInterrupted
        runOnUiThread {
            if (dialog.isShowing) dialog.dismiss()
            if (cancelled || isFinishing || isDestroyed) return@runOnUiThread
            if (targets.isEmpty()) {
                toast("所选项目已不可用")
                return@runOnUiThread
            }
            val note = when {
                timedOut -> "\n（统计达到时间上限，结果不完整）"
                incompleteReason != null -> "\n（统计未完成：$incompleteReason；以上为已读取部分）"
                else -> ""
            }
            AlertDialog.Builder(this)
                .setTitle("选中项大小")
                .setMessage("项目：${targets.size}\n文件：$files\n文件夹：$folders\n合计：${formatSize(total)}$note")
                .setPositiveButton("知道了", null)
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
        }
    }
    workerRef.set(worker)
    }

