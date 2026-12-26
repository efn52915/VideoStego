package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import kotlin.concurrent.thread

/**
 * ZArchiver Pro 级常用弹窗工具集：
 * - 压缩包快捷操作菜单（查看 / 解压到当前目录 / 解压到同名文件夹 / 解压到... / 测试 / 隐藏到载体 / 校验）
 * - 多算法哈希校验与粘贴比对（CRC32 / MD5 / SHA-1 / SHA-256）
 * - 悬浮按钮（+）快速新建面板
 * - 主题切换器
 */
internal object ArchiveProDialog {

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density + 0.5f).toInt()

    fun showThemePicker(activity: Activity, onChanged: () -> Unit) {
        val currentId = ZArchiverTheme.currentId(activity)
        // 主题名称由 ZArchiverTheme.THEME_NAMES 统一维护；避免引用不存在的 allThemes。
        val themeIds = ZArchiverTheme.SELECTABLE_THEME_IDS
        val names = Array<CharSequence>(themeIds.size) { index -> ZArchiverTheme.THEME_NAMES[themeIds[index]] }
        val selectedIndex = themeIds.indexOf(currentId).coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle("界面主题（ZArchiver Pro）")
            .setSingleChoiceItems(
                names,
                selectedIndex,
                DialogInterface.OnClickListener { dialog: DialogInterface, which: Int ->
                    if (which in themeIds.indices) {
                        ZArchiverTheme.saveTheme(activity, themeIds[which])
                        dialog.dismiss()
                        onChanged()
                    }
                }
            )
            .setNegativeButton("取消", null)
            .show().also { FmDialogFactory.applyTheme(it, activity) }
    }

    fun showFabCreateSheet(
        activity: Activity,
        palette: ZArchiverPalette,
        onNewFolder: () -> Unit,
        onNewFile: () -> Unit,
        onCreateArchive: () -> Unit,
        onQuickStegoHide: () -> Unit
    ) {
        val items = listOf(
            "新建文件夹" to onNewFolder,
            "新建文本文件" to onNewFile,
            "新建压缩包（ZIP / 7z / TAR 系列）" to onCreateArchive,
            "直接进入隐写工作台" to onQuickStegoHide
        )
        AlertDialog.Builder(activity)
            .setTitle("快速创建")
            .setItems(items.map { it.first }.toTypedArray()) { _, i ->
                items[i].second()
            }
            .setNegativeButton("取消", null)
            .show().also { FmDialogFactory.applyTheme(it, activity) }
    }

    /**
     * 计算并展示 CRC32 / MD5 / SHA-1 / SHA-256，支持粘贴期望哈希实时比对。
     */
    fun showMultiHashDialog(activity: Activity, file: File) {
        if (!file.exists() || !file.isFile) {
            Toast.makeText(activity, "请选择单个有效文件计算校验值", Toast.LENGTH_SHORT).show()
            return
        }
        val palette = ZArchiverTheme.current(activity)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 12), dp(activity, 18), dp(activity, 8))
        }
        val statusText = TextView(activity).apply {
            text = "正在计算 CRC32 / MD5 / SHA-1 / SHA-256..."
            textSize = 13f
            setTextColor(palette.muted)
        }
        val resultView = TextView(activity).apply {
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(activity, 10), 0, dp(activity, 10))
            typeface = Typeface.MONOSPACE
        }
        val compareInput = EditText(activity).apply { setTextColor(FmDialogFactory.titleColor(FmDialogFactory.palette(activity))); setHintTextColor(FmDialogFactory.bodyColor(FmDialogFactory.palette(activity))); 
            hint = "粘贴期望校验值以自动比对（不区分大小写）"
            textSize = 12.5f
            isSingleLine = true
        }
        val compareBadge = TextView(activity).apply {
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(activity, 6), 0, 0)
        }
        container.addView(statusText)
        container.addView(resultView)
        container.addView(compareInput)
        container.addView(compareBadge)

        val scroll = ScrollView(activity).apply { addView(container) }
        val hashes = linkedMapOf<String, String>()
        var cancelled = false

        val dialog = AlertDialog.Builder(activity)
            .setTitle("校验值 · ${file.name}")
            .setView(scroll)
            .setPositiveButton("复制全部") { _, _ ->
                if (hashes.isNotEmpty()) {
                    val clip = hashes.entries.joinToString("\n") { "${it.key}: ${it.value}" }
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("checksums", clip))
                    Toast.makeText(activity, "已复制全部校验值", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("关闭") { _, _ -> cancelled = true }
            .setOnCancelListener { cancelled = true }
            .show().also { FmDialogFactory.applyTheme(it, activity) }

        fun refreshMatch() {
            val expected = compareInput.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (expected.isEmpty() || hashes.isEmpty()) {
                compareBadge.text = ""
                return
            }
            val matched = hashes.entries.firstOrNull { it.value.lowercase(Locale.ROOT) == expected }
            val palette = ZArchiverTheme.current(activity)
            if (matched != null) {
                compareBadge.setTextColor(if (palette.isDark) 0xFF4ADE80.toInt() else 0xFF15803D.toInt())
                compareBadge.text = "✓ 校验一致（匹配 ${matched.key}）"
            } else {
                compareBadge.setTextColor(palette.danger)
                compareBadge.text = "✕ 与 CRC32 / MD5 / SHA-1 / SHA-256 均不一致"
            }
        }
        compareInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refreshMatch() }
            override fun afterTextChanged(s: Editable?) {}
        })

        thread(name = "fm-multihash") {
            try {
                val crc = CRC32()
                val md5 = MessageDigest.getInstance("MD5")
                val sha1 = MessageDigest.getInstance("SHA-1")
                val sha256 = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(1024 * 1024)
                val total = file.length().coerceAtLeast(1L)
                var readTotal = 0L
                var lastUi = 0L
                FileInputStream(file).use { input ->
                    while (!cancelled) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            crc.update(buf, 0, n)
                            md5.update(buf, 0, n)
                            sha1.update(buf, 0, n)
                            sha256.update(buf, 0, n)
                            readTotal += n.toLong()
                            val now = System.currentTimeMillis()
                            if (now - lastUi >= 200L) {
                                lastUi = now
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                activity.runOnUiThread {
                                    if (dialog.isShowing) statusText.text = "正在计算... $pct%"
                                }
                            }
                        }
                    }
                }
                if (cancelled) return@thread
                hashes["CRC32"] = String.format(Locale.ROOT, "%08x", crc.value)
                hashes["MD5"] = md5.digest().joinToString("") { "%02x".format(it) }
                hashes["SHA-1"] = sha1.digest().joinToString("") { "%02x".format(it) }
                hashes["SHA-256"] = sha256.digest().joinToString("") { "%02x".format(it) }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    statusText.text = "计算完成（${file.length()} 字节）"
                    resultView.text = hashes.entries.joinToString("\n\n") { "${it.key}\n${it.value}" }
                    refreshMatch()
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (dialog.isShowing) statusText.text = "计算失败：${e.message ?: "读取异常"}"
                }
            }
        }
    }

    /**
     * 展示 ZArchiver 风格压缩包点击菜单（包含查看、解压到当前目录、解压到同名子目录、选择路径、测试、校验、分享、属性）。
     */
    fun showArchiveActionSheet(
        activity: Activity,
        file: File,
        isTar: Boolean,
        isZip: Boolean,
        onBrowse: () -> Unit,
        onExtractHere: () -> Unit,
        onExtractToFolder: () -> Unit,
        onExtractChoose: () -> Unit,
        onTest: () -> Unit,
        onRecoverZip: (() -> Unit)? = null,
        onHash: () -> Unit,
        onShare: () -> Unit,
        onProperties: () -> Unit
    ) {
        val baseName = file.nameWithoutExtension.ifBlank { "extracted" }
        val labels = mutableListOf(
            "查看（像文件夹一样浏览）",
            "解压到当前目录",
            "解压到 \"$baseName/\"",
            "解压到指定目录...",
            "测试完整性"
        )
        val actions = mutableListOf<() -> Unit>(
            onBrowse,
            onExtractHere,
            onExtractToFolder,
            onExtractChoose,
            onTest
        )
        if (isZip && onRecoverZip != null) {
            labels += "尽力恢复可读取条目"
            actions += onRecoverZip
        }
        labels += "校验值（CRC32 / MD5 / SHA-1 / SHA-256）"
        actions += onHash
        labels += "分享"
        actions += onShare
        labels += "属性"
        actions += onProperties

        AlertDialog.Builder(activity)
            .setTitle(file.name)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("取消", null)
            .show().also { FmDialogFactory.applyTheme(it, activity) }
    }
}
