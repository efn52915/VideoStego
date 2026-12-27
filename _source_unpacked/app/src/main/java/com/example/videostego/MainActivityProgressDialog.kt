package com.example.videostego

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

internal fun MainActivity.updateStegoProgressDialog(state: StegoTaskRuntime.Snapshot) {
    val activity = this
        if (state.running && suppressStegoProgressDialog) return
        if (state.terminal) {
            suppressStegoProgressDialog = false
            stegoProgressCancelPending = false
        }
        var dialog = stegoProgressDialog
        val initialTitle = if (state.isExtract) "正在提取文件" else "正在隐藏文件"
        if (dialog == null && state.running) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp2px(22f), dp2px(8f), dp2px(22f), dp2px(8f))
            }
            val detail = TextView(this).apply {
                textSize = 14f
                val palette = com.example.videostego.ui.fm.ZArchiverTheme.current(activity)
                setTextColor(palette.ink)
                gravity = Gravity.TOP or Gravity.START
                setLineSpacing(dp2px(2f).toFloat(), 1f)
            }
            val detailScroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
                setPadding(0, 0, 0, dp2px(6f))
                addView(
                    detail,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            val stats = TextView(this).apply {
                textSize = 13.5f
                val palette = com.example.videostego.ui.fm.ZArchiverTheme.current(activity)
                setTextColor(palette.muted)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                minLines = 3
                maxLines = 3
                gravity = Gravity.TOP or Gravity.START
                setLineSpacing(dp2px(2f).toFloat(), 1f)
                setPadding(0, 0, 0, dp2px(10f))
            }
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                isIndeterminate = true
            }
            content.addView(
                detailScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp2px(84f))
            )
            content.addView(
                stats,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            content.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp2px(8f)))
            val created = AlertDialog.Builder(this)
                .setTitle(initialTitle)
                .setView(content)
                .setNegativeButton("取消任务", null)
                .setPositiveButton("后台运行", null)
                .create()
            created.setCancelable(false)
            created.setOnDismissListener {
                if (stegoProgressDialog === created) {
                    stegoProgressDialog = null
                    stegoProgressDialogText = null
                    stegoProgressDialogStats = null
                    stegoProgressDialogBar = null
                    stegoProgressDialogTitle = null
                    stegoProgressDialogDetail = null
                    stegoProgressDialogStatsText = null
                }
            }
            stegoProgressDialog = created
            stegoProgressDialogText = detail
            stegoProgressDialogStats = stats
            stegoProgressDialogBar = bar
            stegoProgressDialogTitle = initialTitle
            stegoProgressDialogDetail = null
            stegoProgressDialogStatsText = null
            created.setOnShowListener {
                created.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                    if (StegoTaskRuntime.requestCancel()) {
                        stegoProgressCancelPending = true
                        cancelEmbedButton?.apply { isEnabled = false; text = "正在安全停止…" }
                        created.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                            isEnabled = false
                            text = "正在安全停止…"
                        }
                    }
                }
                created.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    suppressStegoProgressDialog = StegoTaskRuntime.isRunning()
                    created.dismiss()
                }
            }
            created.show()
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(created, this)
            dialog = created
        }
        if (dialog == null) return

        val nextTitle = when {
            state.running && state.isExtract -> "正在提取文件"
            state.running -> "正在隐藏文件"
            state.success && state.isExtract -> "提取完成"
            state.success -> "隐藏完成"
            state.cancelled -> "任务已取消"
            state.terminal && state.isExtract -> "提取失败"
            state.terminal -> "隐藏失败"
            else -> "文件操作"
        }
        if (stegoProgressDialogTitle != nextTitle) {
            stegoProgressDialogTitle = nextTitle
            dialog.setTitle(nextTitle)
        }
        val detailText = state.detail
            .replace(Regex("""[（(]\s*\d+\s*/\s*\d+\s*MB\s*[）)]"""), "")
            .trim()
        if (stegoProgressDialogDetail != detailText) {
            stegoProgressDialogDetail = detailText
            stegoProgressDialogText?.text = detailText
        }
        val statsText = buildString {
            append(if (state.percent > 0) "进度：${state.percent}%" else "进度：准备中…")
            if (state.byteTotal > 0L) {
                append("\n已处理：${formatSize(state.byteProgress)} / ${formatSize(state.byteTotal)}")
                append("\n速度：${StegoProgressFormatter.formatRate(state.bytesPerSecond)}")
                val remaining = (state.byteTotal - state.byteProgress).coerceAtLeast(0L)
                if (state.bytesPerSecond > 0L && remaining > 0L) {
                    append("  ·  预计剩余：${StegoProgressFormatter.formatEta(remaining, state.bytesPerSecond)}")
                }
            }
        }
        stegoProgressDialogStats?.fontFeatureSettings = "tnum"
        if (stegoProgressDialogStatsText != statsText) {
            stegoProgressDialogStatsText = statsText
            stegoProgressDialogStats?.text = statsText
        }
        stegoProgressDialogBar?.apply {
            val targetIndeterminate = state.running && state.percent <= 0
            if (isIndeterminate != targetIndeterminate) isIndeterminate = targetIndeterminate
            val targetProgress = state.percent.coerceIn(0, 100)
            if (progress != targetProgress) progress = targetProgress
        }
        if (dialog.isShowing) {
            val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            val backgroundButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            if (state.terminal) {
                if (cancelButton.visibility != View.GONE) cancelButton.visibility = View.GONE
                if (backgroundButton.text?.toString() != "关闭") {
                    backgroundButton.text = "关闭"
                    backgroundButton.setOnClickListener { dialog.dismiss() }
                }
            } else {
                if (cancelButton.visibility != View.VISIBLE) cancelButton.visibility = View.VISIBLE
                val runtimeReady = StegoTaskRuntime.isRunning()
                val targetEnabled = runtimeReady && !stegoProgressCancelPending
                if (cancelButton.isEnabled != targetEnabled) cancelButton.isEnabled = targetEnabled
                val targetCancelText = if (stegoProgressCancelPending) {
                    "正在安全停止…"
                } else if (runtimeReady) {
                    "取消任务"
                } else {
                    "正在启动…"
                }
                if (cancelButton.text?.toString() != targetCancelText) cancelButton.text = targetCancelText
                if (backgroundButton.text?.toString() != "后台运行") {
                    backgroundButton.text = "后台运行"
                    backgroundButton.setOnClickListener {
                        suppressStegoProgressDialog = StegoTaskRuntime.isRunning()
                        dialog.dismiss()
                    }
                }
            }
        }
    }

