package com.example.videostego

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import android.text.TextUtils
import android.util.TypedValue
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import java.util.UUID
import java.util.Locale
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.Deflater
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.example.videostego.archive.CarrierFormatDetector
import com.example.videostego.archive.PdfCarrierEngine


/** Main workspace view construction */
internal fun MainActivity.buildMainUiContent() {
    val activity = this
    scrollView.setBackgroundColor(Color.parseColor(colorBg))
    root.removeAllViews()

    val headerLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val title = TextView(this).apply {
        text = "隐匿文件管家"
        textSize = 26f
        setTextColor(Color.parseColor(colorTextMain))
        setTypeface(null, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val btnSettings = TextView(this).apply {
        text = "⚙ 设置"
        textSize = 16f
        setTextColor(Color.parseColor(colorPrimary))
        setPadding(dp2px(10f), dp2px(10f), dp2px(10f), dp2px(10f))
        setOnClickListener { showSettingsDialog() }
    }
    headerLayout.addView(title)
    headerLayout.addView(btnSettings)
    root.addView(headerLayout)

    val versionName = try {
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        }
    } catch (_: Exception) { "未知" }
    val subTitle = TextView(this).apply {
        text = "视频隐写工作台 · 文件安全与完整性工具 · v$versionName"
        textSize = 13f
        setTextColor(Color.parseColor(colorTextSub))
        setPadding(0, dp2px(4f), 0, dp2px(24f))
    }
    root.addView(subTitle)

    // Pro 2.0：统一检测入口，避免用户只凭扩展名判断载体。
    val proCard = createCard()
    root.addView(proCard)
    proCard.addView(createLabel("✦ 安全隐写引擎"))
    proCard.addView(createTextView("密码加密 · SHA-256 完整性诊断 · 自适应读写 · 多文件隐藏与提取"))
    val btnCarrierCheck = createButton("智能载体检测 / SHA-256 诊断", "#5856D6")
    btnCarrierCheck.setOnClickListener {
        val target = videoFile ?: stegoFile
        if (target == null || !target.isFile) {
            toast("请先选择载体文件或隐写文件")
        } else {
            thread {
                val report = try {
                    com.example.videostego.core.StegoProEngine.diagnose(target)
                } catch (e: Exception) {
                    emptyList()
                }
                val text = if (report.isEmpty()) "诊断失败，请查看崩溃日志" else report.joinToString("\n\n") {
                    "${if (it.passed) "✓" else "⚠"} ${it.name}\n${it.detail}"
                }
                runOnUiThread {
                    AlertDialog.Builder(activity)
                        .setTitle("智能载体诊断")
                        .setMessage(text)
                        .setPositiveButton("确定", null)
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                }
            }
        }
    }
    proCard.addView(btnCarrierCheck)

    // ============ 模块一：隐藏 ============
    val cardEmbed = createCard()
    root.addView(cardEmbed)
    cardEmbed.addView(createLabel("🔒 隐藏文件"))
    
    val btnPickVideo = createButton("1. 选择载体文件（可多选）", colorPrimary)
    btnPickVideo.setOnClickListener { launchManagerPicker(1, allowMultiple = true) }
    cardEmbed.addView(btnPickVideo)

    tvVideo = createTextView(
        if (videoFile != null) "已选: ${videoFile!!.name} (${formatSize(videoFile!!.length())})" else "未选载体文件"
    )
    cardEmbed.addView(tvVideo)
    cardEmbed.addView(TextView(this).apply {
        text = "清空载体选择"
        textSize = 12f
        setTextColor(Color.parseColor(colorTextSub))
        setPadding(dp2px(10f), dp2px(5f), dp2px(10f), dp2px(5f))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            carrierFileList = emptyList()
            videoFile = null
            tvVideo.text = buildCarrierCountSummary(carrierFileList)
            persistWorkspaceSelectionState()
            refreshCapacityAdviceViews()
        }
    })

    val btnPickFiles = createButton("2. 选择要隐藏的文件（可多选）", colorPrimary)
    btnPickFiles.setOnClickListener { launchManagerPicker(2, allowMultiple = true) }
    cardEmbed.addView(btnPickFiles)

    tvFiles = createTextView(buildPayloadCountSummary(fileList)).apply {
        textSize = 14f
        setTextColor(Color.parseColor(colorTextMain))
        setPadding(dp2px(12f), dp2px(10f), dp2px(12f), dp2px(10f))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(colorInputBg))
            setStroke(dp2px(1f), Color.parseColor(colorInputStroke))
            cornerRadius = dp2px(10f).toFloat()
        }
    }
    cardEmbed.addView(tvFiles)
    cardEmbed.addView(TextView(this).apply {
        text = "清空待隐藏文件"
        textSize = 12f
        setTextColor(Color.parseColor(colorTextSub))
        setPadding(dp2px(10f), dp2px(5f), dp2px(10f), dp2px(5f))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            fileList = emptyList()
            tvFiles.text = buildPayloadCountSummary(fileList)
            persistWorkspaceSelectionState()
            refreshCapacityAdviceViews()
        }
    })

    tvCapacityAdvice = createTextView(buildCapacityAdvice(videoFile, fileList)).apply {
        setTextColor(Color.parseColor(colorTextSub))
        textSize = 12f
    }
    cardEmbed.addView(tvCapacityAdvice)

    val btnSafCarrier = createButton("系统文件选择 · 载体 (SAF，可多选)", "#5856D6")
    btnSafCarrier.setOnClickListener {
        startActivityForResult(UnifiedPickerIntents.openDocuments(allowMultiple = true), 4103)
    }
    cardEmbed.addView(btnSafCarrier)

    val btnSafPayload = createButton("系统文件选择 · 待藏文件 (SAF)", "#5856D6")
    btnSafPayload.setOnClickListener {
        startActivityForResult(UnifiedPickerIntents.openDocuments(allowMultiple = true), 4104)
    }
    cardEmbed.addView(btnSafPayload)

    etPwd = createEditText("设置密码(至少3位)")
    addPasswordField(cardEmbed, etPwd)

    val btnEmbed = createButton("开始生成隐写文件", colorPrimary)
    btnEmbed.setOnClickListener {
        if (isTaskRunning || StegoTaskRuntime.isRunning()) return@setOnClickListener toast("任务进行中")
        if (etPwd.text.length < 3) return@setOnClickListener toast("密码至少3位")
        val selectedCarriers = if (carrierFileList.isNotEmpty()) carrierFileList else listOfNotNull(videoFile)
        val selection = try {
            StegoWorkspaceInputValidator.validateEmbed(selectedCarriers, fileList)
        } catch (error: IOException) {
            return@setOnClickListener toast(error.message ?: "隐藏文件选择无效")
        }
        val carriers = selection.carriers
        val payloads = selection.hiddenFiles
        val maxCarrierBytes = carriers.maxOfOrNull { it.length() } ?: 0L
        // Queue jobs execute one at a time. For N:N selection, reserve for the largest
        // paired payload rather than summing every independent job; for one-to-many,
        // the single output really does contain the complete payload set.
        val maxJobPayloadBytes = when {
            carriers.size == payloads.size -> payloads.maxOfOrNull { it.length() } ?: 0L
            carriers.size == 1 -> selection.hiddenBytes
            payloads.size == 1 -> payloads.single().length()
            else -> return@setOnClickListener toast(
                "多载体任务必须按 1:1 对应选择；或只选 1 个载体隐藏全部文件。"
            )
        }
        val requiredBytes = StoragePreflightPolicy.estimateHideRequiredBytes(maxCarrierBytes, maxJobPayloadBytes)
        val availableBytes = StoragePreflightPolicy.availablePrivateStorageBytes(activity)
        if (!StoragePreflightPolicy.hasEnoughSpace(availableBytes, requiredBytes)) {
            return@setOnClickListener toast(
                "可用暂存空间不足：预计需要 ${formatSize(requiredBytes)}，当前可用 ${formatSize(availableBytes)}"
            )
        }
        // 多载体：追加到持久化队列，不清空用户此前已经排入的任务。
        if (carriers.size > 1 || embedQueue.isNotEmpty() || queueRunning) {
            try {
                val added = appendCarrierJobsToEmbedQueue(carriers, payloads)
                videoFile = carriers.firstOrNull()
                toast("已追加 $added 个载体任务；队列共 ${embedQueue.size} 项")
                if (!queueRunning) startEmbedQueueIfPossible()
            } catch (error: IOException) {
                toast(error.message ?: "无法加入隐藏队列")
            }
            return@setOnClickListener
        }
        videoFile = carriers[0]
        queueAwaitingEmbedFinish = false
        val savedTreeUri = lastEmbedTreeUri?.takeIf { candidate ->
            SafTreePermission.hasReadWrite(this, candidate)
        }
        if (savedTreeUri != null && prefs.getBoolean("remember_embed_tree_uri", true)) {
            startSingleEmbedAutomatically(savedTreeUri)
            return@setOnClickListener
        }
        startActivityForResult(UnifiedPickerIntents.openDirectory(), 4101)
    }
    cardEmbed.addView(btnEmbed)

    // ============ 模块二：提取 ============
    val cardExtract = createCard()
    val lpExtract = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    lpExtract.topMargin = dp2px(16f)
    cardExtract.layoutParams = lpExtract
    root.addView(cardExtract)

    cardExtract.addView(createLabel("🔓 提取文件"))

            val btnPickStego = createButton("1. 选择隐写文件（可多选）", "#34C759")
    btnPickStego.setOnClickListener { launchManagerPicker(3, allowMultiple = true) }
    cardExtract.addView(btnPickStego)

    tvStego = createTextView(
        if (stegoFile != null) "已选: ${stegoFile!!.name} (${formatSize(stegoFile!!.length())})" else "未选隐写文件"
    )
    cardExtract.addView(tvStego)

    btnShowExtractQueue = createButton("查看提取队列（${extractFileList.size}）", "#5B8DEF")
    btnShowExtractQueue.setOnClickListener { showExtractQueueDialog() }
    cardExtract.addView(btnShowExtractQueue)

    etPwdExtract = createEditText("输入解密密码")
    addPasswordField(cardExtract, etPwdExtract)

    val btnPickDir = createButton("2. 选择解压文件夹", "#34C759")
    btnPickDir.setOnClickListener {
        startActivityForResult(UnifiedPickerIntents.openDirectory(), 4102)
    }
    cardExtract.addView(btnPickDir)

    tvDir = createTextView(
        if (outDirUri != null) "已选择系统文件夹" else if (outDirFile != null) "已选: ${outDirFile!!.name}" else "未选文件夹"
    )
    cardExtract.addView(tvDir)

    val btnExtract = createButton("提取并解密", "#FF3B30")
    btnExtract.setOnClickListener {
        if (isTaskRunning || StegoTaskRuntime.isRunning()) return@setOnClickListener toast("任务进行中")
        val selectedStegoFiles = if (extractFileList.isNotEmpty()) extractFileList else listOfNotNull(stegoFile)
        val validatedStegoFiles = try {
            StegoWorkspaceInputValidator.validateExtract(selectedStegoFiles)
        } catch (error: IOException) {
            return@setOnClickListener toast(error.message ?: "隐写文件选择无效")
        }
        if (outDirUri == null && outDirFile == null) return@setOnClickListener toast("请选择解压目录")
        if (etPwdExtract.text.isEmpty()) return@setOnClickListener toast("请输入密码")
        // The foreground extraction engine performs the authoritative carrier detection
        // before decryption. Avoid a second header/tail scan here; it only repeated I/O.
        extractFileList = validatedStegoFiles
        stegoFile = validatedStegoFiles.firstOrNull()
        try {
            persistExtractQueue()
        } catch (error: IOException) {
            return@setOnClickListener toast(error.message ?: "无法保存提取队列")
        }
        doExtract()
    }
    cardExtract.addView(btnExtract)

    // 专业工作台双模式切换：隐藏与提取分开展示，避免长页面里两套流程互相干扰。
    // 两个业务卡片仍使用原有控件与处理函数，仅调整显示状态，不改变隐写数据格式。
    val workspaceSwitch = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp2px(5f), dp2px(5f), dp2px(5f), dp2px(5f))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(colorInputBg))
            cornerRadius = dp2px(14f).toFloat()
        }
    }
    val hideTab = TextView(this).apply {
        text = "🔒  隐藏文件"
        gravity = Gravity.CENTER
        textSize = 14f
        setPadding(dp2px(8f), dp2px(13f), dp2px(8f), dp2px(13f))
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val extractTab = TextView(this).apply {
        text = "🔓  提取文件"
        gravity = Gravity.CENTER
        textSize = 14f
        setPadding(dp2px(8f), dp2px(13f), dp2px(8f), dp2px(13f))
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    workspaceSwitch.addView(hideTab)
    workspaceSwitch.addView(extractTab)
    val workspaceHint = TextView(this).apply {
        textSize = 12f
        setTextColor(Color.parseColor(colorTextSub))
        setPadding(dp2px(4f), dp2px(2f), dp2px(4f), dp2px(8f))
    }
    fun applyWorkspaceMode(mode: Int) {
        stegoWorkspaceMode = mode.coerceIn(0, 1)
        cardEmbed.visibility = if (stegoWorkspaceMode == 0) View.VISIBLE else View.GONE
        cardExtract.visibility = if (stegoWorkspaceMode == 1) View.VISIBLE else View.GONE
        val selectedBg = Color.parseColor(colorCard)
        val idleBg = Color.TRANSPARENT
        hideTab.background = GradientDrawable().apply {
            setColor(if (stegoWorkspaceMode == 0) selectedBg else idleBg)
            cornerRadius = dp2px(10f).toFloat()
        }
        extractTab.background = GradientDrawable().apply {
            setColor(if (stegoWorkspaceMode == 1) selectedBg else idleBg)
            cornerRadius = dp2px(10f).toFloat()
        }
        hideTab.setTextColor(Color.parseColor(if (stegoWorkspaceMode == 0) colorPrimary else colorTextSub))
        extractTab.setTextColor(Color.parseColor(if (stegoWorkspaceMode == 1) colorPrimary else colorTextSub))
        hideTab.setTypeface(null, if (stegoWorkspaceMode == 0) Typeface.BOLD else Typeface.NORMAL)
        extractTab.setTypeface(null, if (stegoWorkspaceMode == 1) Typeface.BOLD else Typeface.NORMAL)
        workspaceHint.text = if (stegoWorkspaceMode == 0) {
            "选择视频载体和待隐藏文件，设置密码后生成新的隐写文件。原始文件不会被覆盖。"
        } else {
            "选择已有隐写文件，输入正确密码并指定输出目录，提取后可进行完整性校验。"
        }
        scrollView.post { scrollView.smoothScrollTo(0, 0) }
        prefs.edit().putInt("stego_workspace_mode", stegoWorkspaceMode).apply()
    }
    hideTab.setOnClickListener { applyWorkspaceMode(0) }
    extractTab.setOnClickListener { applyWorkspaceMode(1) }
    val switchParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp2px(4f)
        bottomMargin = dp2px(8f)
    }
    val workspaceIndex = root.indexOfChild(cardEmbed)
    root.addView(workspaceSwitch, workspaceIndex, switchParams)
    root.addView(workspaceHint, workspaceIndex + 1)
    applyWorkspaceMode(stegoWorkspaceMode)

    // ============ 底部 ============
    progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
        progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(colorPrimary))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp2px(8f)).apply { topMargin = dp2px(20f) }
    }
    root.addView(progress)

    val cancelButton = createButton("取消当前任务", "#8E8E93").apply {
        visibility = View.GONE
        setOnClickListener {
            if (!isTaskRunning) return@setOnClickListener
            activeStegoWorkId?.let { workId ->
                StegoVstWorkScheduler.cancel(applicationContext, workId)
                isEnabled = false
                text = "正在取消…"
                tvStatus.text = if (activeTaskIsExtract) "正在请求 WorkManager 取消后台提取任务…" else "正在请求 WorkManager 取消后台隐藏任务…"
                return@setOnClickListener
            }
            val cancelAccepted = StegoTaskRuntime.requestCancel()
            if (cancelAccepted) {
                stegoProgressCancelPending = true
                stegoProgressDialog?.let { dialog ->
                    runCatching {
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                            isEnabled = false
                            text = "正在安全停止…"
                        }
                    }
                }
            }
            if (activeTaskIsExtract) {
                cancelExtractRequested = true
                // Keep the durable pending queue head; cancellation is not successful completion.
                isEnabled = false
                text = "正在安全停止..."
                tvStatus.text = "正在停止提取并保留队列，稍后可重新输入密码重试..."
            } else {
                cancelEmbedRequested = true
                if (queueRunning || embedQueue.isNotEmpty() || queueAwaitingEmbedFinish) {
                    embedQueue.clear()
                    activeQueueItem = null
                    persistEmbedQueue()
                    queueRunning = false
                    queueAwaitingEmbedFinish = false
                    refreshQueueButtonLabels()
                }
                isEnabled = false
                text = "正在安全停止..."
                tvStatus.text = "正在停止任务/队列并清理未完成文件..."
            }
        }
    }
    cancelEmbedButton = cancelButton
    root.addView(cancelButton)

    val statusColor = Color.parseColor(colorPrimary)
    val statusTextColor = com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(Color.WHITE, statusColor)
    tvStatus = TextView(this).apply {
        text = ""
        visibility = View.GONE
        textSize = 16f
        setTextColor(statusTextColor)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp2px(16f), dp2px(14f), dp2px(16f), dp2px(14f))
        background = GradientDrawable().apply { setColor(statusColor); cornerRadius = dp2px(12f).toFloat() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp2px(12f) }
    }
    root.addView(tvStatus)
}
