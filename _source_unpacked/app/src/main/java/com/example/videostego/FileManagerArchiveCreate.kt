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



/** ZIP creation UI and foreground execution coordination. */
internal fun FileManagerActivity.createZipContent(forcedFormat: String? = null) {
    // Snapshot only. Canonical-path resolution, readability checks and directory
    // de-duplication are performed by ArchiveTaskExecutor on its worker thread.
    val activity = this
    val palette = com.example.videostego.ui.fm.FmDialogFactory.palette(this)
    val textColor = com.example.videostego.ui.fm.FmDialogFactory.titleColor(palette)
    val hintColor = com.example.videostego.ui.fm.FmDialogFactory.bodyColor(palette)
    fun styleInput(edit: EditText) = com.example.videostego.ui.fm.FmDialogFactory.styleEditText(edit, activity)
    fun styleCheck(check: CheckBox) {
        check.setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(palette))
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            check.buttonTintList = android.content.res.ColorStateList.valueOf(palette.accent)
        }
    }
    val files = selected.toList()
    if (files.isEmpty()) return toast("请先选择文件或文件夹")

    val defaultName = when {
        files.size == 1 -> files.first().nameWithoutExtension.ifBlank { files.first().name }
        else -> files.first().nameWithoutExtension.ifBlank { files.first().name } + "_等${files.size}项"
    }.replace('/', '_').replace('\\', '_').trim().ifBlank { "archive" }

    val nameInput = EditText(this).apply {
        styleInput(this)
        setSingleLine(true)
        hint = "名称"
        setText(defaultName)
        setSelection(text.length)
    }
    val formatLabels = arrayOf("ZIP", "7Z", "TAR", "TAR.GZ", "TAR.BZ2", "TAR.XZ")
    val formatValues = arrayOf("zip", "7z", "tar", "tar.gz", "tar.bz2", "tar.xz")
    // Migrate the former seven-item list (which exposed a STORE-only RAR creator)
    // without accidentally selecting a different format for existing users.
    val savedFormatIndex = if (prefs.getBoolean("archive_default_format_v2", false)) {
        prefs.getInt("archive_default_format", 0)
    } else {
        val old = prefs.getInt("archive_default_format", 0)
        val migrated = when (old) { 0 -> 0; 1 -> 1; 2 -> 0; 3 -> 2; 4 -> 3; 5 -> 4; 6 -> 5; else -> 0 }
        prefs.edit().putBoolean("archive_default_format_v2", true).putInt("archive_default_format", migrated).apply()
        migrated
    }
    val forcedFormatIndex = forcedFormat?.let { requested -> formatValues.indexOf(requested).takeIf { it >= 0 } }
    val initialFormatIndex = forcedFormatIndex
        ?: savedFormatIndex.coerceIn(0, formatLabels.lastIndex)
    val formatSpinner = Spinner(this).apply {
        adapter = com.example.videostego.ui.fm.FmDialogFactory.spinnerAdapter(activity, formatLabels)
        setSelection(initialFormatIndex)
    }
    val methodLabels = arrayOf(
        "快速（仅存储）",
        "标准（预压缩文件智能存储）",
        "最大（全部 DEFLATE）",
        "极速（预压缩文件智能存储）"
    )
    val methodValues = intArrayOf(0, 1, 2, 3)
    val configuredZipMethod = prefs.getString("zip_default_method", "默认 ZIP 压缩方式") ?: "默认 ZIP 压缩方式"
    val configuredZipLevel = when (configuredZipMethod) {
        "存储" -> 0
        "最快" -> 3
        "标准" -> 1
        "最佳" -> 2
        else -> prefs.getInt("archive_zip_level", 1)
    }
    val methodSpinner = Spinner(this).apply {
        adapter = com.example.videostego.ui.fm.FmDialogFactory.spinnerAdapter(activity, methodLabels)
        setSelection(configuredZipLevel.coerceIn(0, methodLabels.lastIndex))
    }
    val encryptionLabels = arrayOf("无加密", "数据 (ZipCrypto)", "数据 (AES-128)", "数据 (AES-256)")
    val savedEncryptionMode = prefs.getInt(
        "archive_zip_encryption_mode",
        if (prefs.getBoolean("archive_zip_encrypt", false)) 3 else 0
    ).coerceIn(0, encryptionLabels.lastIndex)
    val encryptionSpinner = Spinner(this).apply {
        adapter = com.example.videostego.ui.fm.FmDialogFactory.spinnerAdapter(activity, encryptionLabels)
        setSelection(savedEncryptionMode)
    }
    fun passwordField(input: EditText): LinearLayout {
        val eye = ImageButton(this).apply {
            setImageResource(R.drawable.ic_password_visibility)
            imageTintList = android.content.res.ColorStateList.valueOf(textColor)
            contentDescription = "显示密码"
            isClickable = true
            isFocusable = true
            isEnabled = true
            scaleType = android.widget.ImageView.ScaleType.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundResource(android.R.drawable.list_selector_background)
            minimumWidth = dp(56)
            minimumHeight = dp(48)
            setOnClickListener {
                val showing = input.transformationMethod !is android.text.method.PasswordTransformationMethod
                val cursor = input.selectionStart.coerceAtLeast(0)
                input.transformationMethod = if (showing) {
                    android.text.method.PasswordTransformationMethod.getInstance()
                } else {
                    android.text.method.HideReturnsTransformationMethod.getInstance()
                }
                input.setSelection(cursor.coerceAtMost(input.text?.length ?: 0))
                setImageResource(if (showing) R.drawable.ic_password_visibility else R.drawable.ic_password_visibility_off)
                contentDescription = if (showing) "隐藏密码" else "显示密码"
                isSelected = !showing
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(eye, LinearLayout.LayoutParams(dp(56), dp(48)))
        }
    }
    val passwordInput = EditText(this).apply {
        styleInput(this)
        hint = "输入密码"
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    val passwordInputRow = passwordField(passwordInput).apply {
        visibility = if (savedEncryptionMode > 0) View.VISIBLE else View.GONE
    }
    encryptionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            passwordInputRow.visibility = if (position > 0 && formatSpinner.selectedItemPosition == 0) View.VISIBLE else View.GONE
        }
    }
    val sevenZipEncrypt = CheckBox(this).apply {
        styleCheck(this)
        text = "7Z：启用 AES-256 文件名及内容加密"
        isChecked = prefs.getBoolean("archive_7z_encrypt", false)
    }
    val sevenZipPassword = EditText(this).apply {
        styleInput(this)
        hint = "7Z 密码"
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    val sevenZipPasswordRow = passwordField(sevenZipPassword)
    sevenZipPasswordRow.visibility = View.GONE
    sevenZipEncrypt.setOnCheckedChangeListener { _, checked ->
        val visible = checked && formatSpinner.selectedItemPosition == 1
        sevenZipPasswordRow.visibility = if (visible) View.VISIBLE else View.GONE
    }
    val sevenZipSplitLabels = arrayOf("7Z 不分卷", "7Z 100 MiB/卷", "7Z 500 MiB/卷", "7Z 1 GiB/卷", "7Z 2 GiB/卷")
    val sevenZipSplitValues = arrayOf<Long?>(null, 100L * 1024 * 1024, 500L * 1024 * 1024,
        1024L * 1024 * 1024, 2L * 1024 * 1024 * 1024)
    val sevenZipSplitSpinner = Spinner(this).apply {
        adapter = com.example.videostego.ui.fm.FmDialogFactory.spinnerAdapter(activity, sevenZipSplitLabels)
        setSelection(prefs.getInt("archive_7z_split_index", 0).coerceIn(0, sevenZipSplitLabels.lastIndex))
    }
    val splitLabels = arrayOf("不分卷", "100 MB", "500 MB", "1 GB")
    val splitValues = arrayOf<Long?>(null, 100L * 1024 * 1024, 500L * 1024 * 1024, 1024L * 1024 * 1024)
    val splitSpinner = Spinner(this).apply {
        adapter = com.example.videostego.ui.fm.FmDialogFactory.spinnerAdapter(activity, splitLabels)
        setSelection(prefs.getInt("archive_zip_split_index", 0).coerceIn(0, splitLabels.lastIndex))
    }
    val oneArchivePerItem = CheckBox(this).apply {
        styleCheck(this)
        text = "每个选中项目单独创建一个 ZIP（仅 ZIP）"
        isChecked = prefs.getBoolean("archive_one_archive_per_item", false)
    }
    val deleteSourcesAfterSuccess = CheckBox(this).apply {
        styleCheck(this)
        text = "全部压缩并校验成功后删除源文件（谨慎）"
        isChecked = prefs.getBoolean("delete_after_archive", false)
    }
    val useConfiguredOutput = prefs.getBoolean("use_archive_output_folder", false)
    val configuredOutputPath = prefs.getString(
        "archive_output_folder",
        File(Environment.getExternalStorageDirectory(), "archives").absolutePath
    ) ?: File(Environment.getExternalStorageDirectory(), "archives").absolutePath
    val outputDirectory = if (useConfiguredOutput) File(configuredOutputPath) else current
    val sourceSummary = TextView(this).apply {
        text = "已选 ${files.size} 项 · 文件大小将在后台统计\n保存到：${outputDirectory.absolutePath}"
        textSize = 11.5f
        setTextColor(hintColor)
        setPadding(0, 0, 0, dp(8))
    }
    val formatHint = TextView(this).apply {
        textSize = 11f
        setTextColor(hintColor)
        setPadding(0, dp(4), 0, dp(4))
    }
    val methodLabel = TextView(this).apply { text = "压缩方式："; setTextColor(textColor); setPadding(0, dp(8), 0, dp(2)) }
    val encryptionLabel = TextView(this).apply { text = "加密："; setTextColor(textColor); setPadding(0, dp(8), 0, dp(2)) }
    val sevenSplitLabel = TextView(this).apply { text = "7Z 分卷："; setTextColor(textColor); setPadding(0, dp(8), 0, dp(2)) }
    val zipSplitLabel = TextView(this).apply { text = "ZIP 分卷："; setTextColor(textColor); setPadding(0, dp(8), 0, dp(2)) }
    fun updateFormatOptions() {
        val isZip = formatSpinner.selectedItemPosition == 0
        val isSevenZip = formatSpinner.selectedItemPosition == 1
        fun visible(view: View, show: Boolean) { view.visibility = if (show) View.VISIBLE else View.GONE }
        visible(methodLabel, isZip); visible(methodSpinner, isZip)
        visible(encryptionLabel, isZip); visible(encryptionSpinner, isZip)
        visible(zipSplitLabel, isZip); visible(splitSpinner, isZip)
        visible(sevenZipEncrypt, isSevenZip); visible(sevenSplitLabel, isSevenZip)
        visible(sevenZipSplitSpinner, isSevenZip)
        visible(oneArchivePerItem, isZip && files.size > 1)
        methodSpinner.isEnabled = isZip
        encryptionSpinner.isEnabled = isZip
        splitSpinner.isEnabled = isZip
        oneArchivePerItem.isEnabled = isZip && files.size > 1
        deleteSourcesAfterSuccess.isEnabled = true
        passwordInputRow.visibility = if (isZip && encryptionSpinner.selectedItemPosition > 0) View.VISIBLE else View.GONE
        sevenZipEncrypt.isEnabled = isSevenZip
        sevenZipSplitSpinner.isEnabled = isSevenZip
        val showSevenZipPassword = isSevenZip && sevenZipEncrypt.isChecked
        sevenZipPasswordRow.visibility = if (showSevenZipPassword) View.VISIBLE else View.GONE
        formatHint.text = when (formatSpinner.selectedItemPosition) {
            0 -> "ZIP：支持快速/标准/最大压缩、ZipCrypto、AES-128/256、分卷和完整性校验。"
            1 -> "7Z：支持高压缩率、AES-256 文件名/内容加密及分卷。"
            2 -> "TAR：仅打包，不压缩数据。"
            3 -> "TAR.GZ：打包后使用 GZIP 压缩。"
            4 -> "TAR.BZ2：打包后使用 BZIP2 压缩。"
            else -> "TAR.XZ：打包后使用 XZ 压缩。"
        }
    }
    formatSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateFormatOptions()
    }
    updateFormatOptions()

    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(12), dp(20), dp(8))
        setBackgroundColor(palette.surface)
        fun label(text: String) = TextView(activity).apply {
            this.text = text
            textSize = 12f
            setTextColor(textColor)
            setPadding(0, dp(8), 0, dp(2))
        }
        addView(sourceSummary)
        addView(label("归档名称："))
        addView(nameInput, LinearLayout.LayoutParams(-1, dp(48)))
        addView(label("归档格式："))
        addView(formatSpinner)
        addView(formatHint)
        addView(methodLabel)
        addView(methodSpinner)
        addView(encryptionLabel)
        addView(encryptionSpinner)
        addView(passwordInputRow, LinearLayout.LayoutParams(-1, dp(48)))
        addView(sevenZipEncrypt)
        addView(sevenZipPasswordRow, LinearLayout.LayoutParams(-1, dp(48)))
        addView(sevenSplitLabel)
        addView(sevenZipSplitSpinner)
        addView(zipSplitLabel)
        addView(splitSpinner)
        addView(oneArchivePerItem)
        addView(deleteSourcesAfterSuccess)
    }

    AlertDialog.Builder(this)
        .setCustomTitle(com.example.videostego.ui.fm.FmDialogFactory.themedHeader(this, "创建压缩文件"))
        .setView(ScrollView(this).apply {
            setBackgroundColor(palette.surface)
            addView(content)
        })
        .setNegativeButton("取消", null)
        .setPositiveButton("确定", null)
        .create()
        .also { dialog ->
            dialog.setOnShowListener {
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, activity)
                com.example.videostego.ui.fm.FmDialogFactory.styleAllInputsRecursive(
                    dialog.window?.decorView, activity, onLightSurface = false
                )
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val raw = nameInput.text?.toString()?.trim().orEmpty()
                    val name = raw
                        .removeSuffix(".zip")
                        .removeSuffix(".ZIP")
                        .removeSuffix(".7z")
                        .removeSuffix(".7Z")
                        .removeSuffix(".rar")
                        .removeSuffix(".RAR")
                        .removeSuffix(".tar")
                        .removeSuffix(".TAR")
                        .removeSuffix(".tar.gz")
                        .removeSuffix(".tar.bz2")
                        .removeSuffix(".tar.xz")
                        .removeSuffix(".gz")
                        .trim()
                    if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                        nameInput.error = "名称无效"
                        return@setOnClickListener
                    }
                    val formatIndex = formatSpinner.selectedItemPosition.coerceIn(formatLabels.indices)
                    val format = formatValues[formatIndex]
                    val levelIndex = methodSpinner.selectedItemPosition.coerceIn(methodValues.indices)
                    val level = methodValues[levelIndex]
                    val splitIndex = splitSpinner.selectedItemPosition.coerceIn(splitValues.indices)
                    val split = splitValues[splitIndex]
                    prefs.edit()
                        .putBoolean("archive_default_format_v2", true)
                        .putInt("archive_default_format", formatIndex)
                        .putInt("archive_zip_level", levelIndex)
                        .putBoolean("archive_zip_encrypt", encryptionSpinner.selectedItemPosition > 0)
                        .putInt("archive_zip_encryption_mode", encryptionSpinner.selectedItemPosition)
                        .putInt("archive_zip_split_index", splitIndex)
                        .putBoolean("delete_after_archive", deleteSourcesAfterSuccess.isChecked)
                        .putBoolean("archive_one_archive_per_item", oneArchivePerItem.isChecked)
                        .apply()
                    val encryptionMode = encryptionSpinner.selectedItemPosition.coerceIn(0, encryptionLabels.lastIndex)
                    val password = if (encryptionMode > 0 && format == "zip") {
                        val pwd = passwordInput.text?.toString().orEmpty()
                        if (pwd.isEmpty()) {
                            passwordInput.error = "请输入密码"
                            return@setOnClickListener
                        }
                        pwd.toCharArray()
                    } else null

                    val extension = when (format) {
                        "zip" -> ".zip"
                        "7z" -> ".7z"
                        "tar" -> ".tar"
                        "tar.gz" -> ".tar.gz"
                        "rar" -> ".rar"
                        "tar.bz2" -> ".tar.bz2"
                        "tar.xz" -> ".tar.xz"
                        else -> ".zip"
                    }
                    // Resolve name collisions on the worker thread; do not probe storage from the UI thread.
                    val output = File(outputDirectory, name + extension)
                    val sevenZipSecret = if (format == "7z" && sevenZipEncrypt.isChecked) {
                        val first = sevenZipPassword.text?.toString().orEmpty()
                        if (first.isEmpty()) {
                            password?.fill('\u0000')
                            sevenZipPassword.error = "请输入 7Z 密码"
                            return@setOnClickListener
                        }
                        first.toCharArray()
                    } else null
                    val sevenZipSplit = sevenZipSplitValues[sevenZipSplitSpinner.selectedItemPosition.coerceIn(sevenZipSplitValues.indices)]
                    prefs.edit()
                        .putBoolean("archive_7z_encrypt", sevenZipEncrypt.isChecked)
                        .putInt("archive_7z_split_index", sevenZipSplitSpinner.selectedItemPosition)
                        .apply()
                    passwordInput.text?.clear()
                    sevenZipPassword.text?.clear()
                    dialog.dismiss()
                    when (format) {
                        "zip" -> startForegroundZip(
                            files, output, level, password, split,
                            oneArchivePerItem.isChecked, deleteSourcesAfterSuccess.isChecked, encryptionMode
                        )
                        "7z" -> {
                            password?.fill('\u0000')
                            startArchiveCreateDialog("正在创建 7Z", PersistentFileTaskSpec(
                                operation = PersistentFileTaskWorker.OP_ARCHIVE_CREATE_7Z,
                                source = files.first(), target = output, sources = files,
                                secret = sevenZipSecret, splitSizeBytes = sevenZipSplit
                            ), deleteSourcesAfterSuccess = deleteSourcesAfterSuccess.isChecked)
                        }
                        "tar", "tar.gz", "tar.bz2", "tar.xz" -> {
                            password?.fill('\u0000')
                            val tarFormat = when (format) {
                                "tar" -> PersistentFileTaskWorker.FORMAT_TAR
                                "tar.gz" -> PersistentFileTaskWorker.FORMAT_TAR_GZIP
                                "tar.bz2" -> PersistentFileTaskWorker.FORMAT_TAR_BZIP2
                                else -> PersistentFileTaskWorker.FORMAT_TAR_XZ
                            }
                            startArchiveCreateDialog("正在创建 ${format.uppercase(Locale.ROOT)}", PersistentFileTaskSpec(
                                operation = PersistentFileTaskWorker.OP_ARCHIVE_CREATE_TAR,
                                source = files.first(), target = output, format = tarFormat, sources = files
                            ), deleteSourcesAfterSuccess = deleteSourcesAfterSuccess.isChecked)
                        }
                        else -> {
                            password?.fill('\u0000')
                            sevenZipSecret?.fill('\u0000')
                            toast("暂不支持的格式")
                        }
                    }
                }
            }
            dialog.show()
        }
}

internal fun FileManagerActivity.startArchiveCreateDialogContent(
    title: String,
    spec: PersistentFileTaskSpec,
    deleteSourcesAfterSuccess: Boolean = false,
    encryptionMode: Int = 4
) {
    val activity = this
    val output = spec.target ?: run {
        spec.secret?.fill('\u0000')
        return toast("压缩包输出路径无效")
    }
    val persistentDeleteSources = spec.sources.takeIf { deleteSourcesAfterSuccess && it.isNotEmpty() }
    val afterSuccess: (() -> String?)? = if (deleteSourcesAfterSuccess && persistentDeleteSources == null) {
        {
            val deleted = deleteSourceEntriesAndSync(spec.sources)
            "${title}完成：${output.name}（已删除源文件 $deleted/${spec.sources.size} 项）"
        }
    } else null
    runArchivePreflightAsync(spec.sources, output, createMissingParent = true) { preflight ->
        if (preflight != null) {
            spec.secret?.fill('\u0000')
            AlertDialog.Builder(this).setTitle("压缩前检查未通过").setMessage(preflight)
                .setPositiveButton("知道了", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        } else {
            runForegroundArchiveSpec(
                title, spec, "${title}完成：${output.name}", afterSuccess,
                deleteBatchSources = persistentDeleteSources
            )
        }
    }
}

internal fun FileManagerActivity.startForegroundZipContent(
    files: List<File>,
    output: File,
    level: Int = 0,
    password: CharArray? = null,
    splitSizeBytes: Long? = null,
    oneArchivePerItem: Boolean = false,
    deleteSourcesAfterSuccess: Boolean = false,
    encryptionMode: Int = 4
) {
    val activity = this
    if (files.isEmpty()) {
        password?.fill('\u0000')
        return toast("没有选择待压缩的文件")
    }
    val sourceSnapshot = files.toList()

    // 轻量 preflight：输出目录可用，失败立即返回，不启动任何任务。
    val preflightOutputDir = try {
        output.absoluteFile.parentFile ?: throw IOException("压缩文件输出目录无效")
    } catch (error: Throwable) {
        password?.fill('\u0000')
        throw error
    }
    try {
        if (!preflightOutputDir.exists() && !preflightOutputDir.mkdirs()) {
            throw IOException("无法创建压缩文件输出目录：${preflightOutputDir.absolutePath}")
        }
        if (!preflightOutputDir.isDirectory || !preflightOutputDir.canWrite()) {
            throw IOException("压缩文件输出目录不可写：${preflightOutputDir.absolutePath}")
        }
    } catch (error: Throwable) {
        password?.fill('\u0000')
        throw error
    }

    /** 为常规 ZIP 输出文件分配唯一名称（archive_1.zip / archive_2.zip …），避免覆盖已有文件。 */
    fun FileManagerActivity.uniqueZipOutput(candidate: File): File {
        if (!candidate.exists()) return candidate
        val parent = candidate.absoluteFile.parentFile ?: return candidate
        val prefix = candidate.nameWithoutExtension.ifBlank { candidate.name }
        val extension = candidate.name.substring(prefix.length)
        var index = 1
        while (index <= 100_000) {
            val next = File(parent, "${prefix}_$index$extension")
            if (!next.exists()) return next
            index++
        }
        throw IOException("无法为输出文件分配唯一名称：${candidate.name}")
    }

    // 单项独立 ZIP 批量任务进入持久化前台队列；文件和目录源项目均由批次快照校验后统一清理。
    if (oneArchivePerItem) {
        try {
            thread(name = "zip-per-item-submit") {
            // Append incrementally: List.map() would hide already-created password copies
            // if a later item failed before the resulting list was assigned.
            val batchSpecs = ArrayList<PersistentFileTaskSpec>()
            try {
                val normalized = FileManagerSelectionOperations.topLevelSelectedFiles(sourceSnapshot)
                if (normalized.isEmpty()) throw IOException("没有可压缩的有效项目")
                val reservedNames = HashSet<String>()
                fun zipOutputSetExists(candidate: File): Boolean {
                    if (candidate.exists()) return true
                    val parent = candidate.absoluteFile.parentFile ?: return false
                    val prefix = candidate.nameWithoutExtension
                    val volumePattern = Regex("^${Regex.escape(prefix)}\\.z[0-9]{2,}$", RegexOption.IGNORE_CASE)
                    return runCatching {
                        java.nio.file.Files.newDirectoryStream(parent.toPath()).use { entries ->
                            val iterator = entries.iterator()
                            var found = false
                            while (!found && iterator.hasNext()) found = volumePattern.matches(iterator.next().fileName.toString())
                            found
                        }
                    }.getOrDefault(false)
                }
                normalized.forEach { source ->
                    val base = source.nameWithoutExtension.ifBlank { source.name }
                        .replace('/', '_').replace('\\', '_').trim().ifBlank { "archive" }
                    var index = 0
                    var target: File
                    do {
                        val suffix = if (index == 0) "" else "_$index"
                        target = File(preflightOutputDir, "$base$suffix.zip")
                        index++
                        if (index > 100_000) throw IOException("无法为 ${source.name} 分配 ZIP 输出名称")
                    } while (zipOutputSetExists(target) || !reservedNames.add(target.name.lowercase(Locale.ROOT)))
                    batchSpecs += PersistentFileTaskSpec(
                        operation = PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP,
                        source = source,
                        target = target,
                        format = "zip",
                        sources = listOf(source),
                        compressionLevel = level.coerceIn(0, 3),
                        secret = password?.copyOf(),
                        splitSizeBytes = splitSizeBytes,
                        bestEffortRecovery = true,
                        zipCharsetName = "UTF-8",
                        zipEncryptionMode = encryptionMode.coerceIn(1, 4)
                    )
                }
                val ids = PersistentFileTaskWorker.enqueueBatch(
                    applicationContext,
                    batchSpecs,
                    deleteSourceBatchSources = if (deleteSourcesAfterSuccess) normalized else null
                )
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) toast("已加入后台 ZIP 队列：${ids.size} 个独立任务，可在任务中心取消或重试")
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this).setTitle("批量 ZIP 提交失败")
                            .setMessage(error.message ?: error.javaClass.simpleName)
                            .setPositiveButton("知道了", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                    }
                }
            } finally {
                batchSpecs.forEach { it.secret?.fill('\u0000') }
                password?.fill('\u0000')
            }
            }
        } catch (error: Throwable) {
            password?.fill('\u0000')
            throw error
        }
        return
    }

    // 常规 ZIP（包括分卷）统一走持久化前台任务服务；切到后台不会依赖 Activity 存活。
    if (!oneArchivePerItem) {
        val finalOutput = try {
            uniqueZipOutput(output)
        } catch (error: Throwable) {
            password?.fill('\u0000')
            throw error
        }
        val spec = PersistentFileTaskSpec(
            operation = PersistentFileTaskWorker.OP_ARCHIVE_CREATE_ZIP,
            source = sourceSnapshot.first(),
            target = finalOutput,
            format = "zip",
            sources = sourceSnapshot,
            compressionLevel = level.coerceIn(0, 3),
            secret = password,
            splitSizeBytes = splitSizeBytes,
            bestEffortRecovery = true,
            zipCharsetName = "UTF-8",
            zipEncryptionMode = encryptionMode.coerceIn(1, 4)
        )
        runForegroundArchiveSpec(
            "正在压缩", spec, "ZIP 创建完成",
            deleteBatchSources = if (deleteSourcesAfterSuccess) sourceSnapshot else null
        )
        return
    }

}
