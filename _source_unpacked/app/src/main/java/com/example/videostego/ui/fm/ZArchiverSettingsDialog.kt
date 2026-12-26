package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Environment
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import com.example.videostego.security.AppLockManager
import com.example.videostego.security.PrivacyVaultHelper
import com.example.videostego.tools.StorageAnalyzerTools
import org.json.JSONObject
import java.io.File

/**
 * Full-screen, page-based settings navigator modelled on the supplied reference recording.
 * A category remains on screen while its choice dialogs are open; cancelling a choice only
 * closes that choice dialog and never dismisses the settings navigator.
 */
internal object ZArchiverSettingsDialog {
    private const val PREF_NAME = "professional_file_manager"

    private val categories = arrayOf("一般设置", "主题", "诊断中心", "用户界面", "文件管理", "压缩设置", "高级设置", "媒体预览", "任务中心", "ROOT", "插件")

    fun showMainCategories(
        activity: Activity,
        currentDir: File,
        onRecreate: () -> Unit,
        onReload: () -> Unit,
        onOpenArchiveDefaults: () -> Unit,
        onOpenDiagnostics: () -> Unit,
        onClearThumbs: () -> Unit,
        onJumpToFile: (File) -> Unit,
        onThemeSelected: ((Int) -> Unit)? = null
    ) {
        val p = prefs(activity)
        val themePrefs = activity.getSharedPreferences("file_manager", Context.MODE_PRIVATE)
        var palette = ZArchiverTheme.current(activity)
        var headerColor = if (palette.isGlass) ZArchiverTheme.glassTint(palette.toolbar) else palette.toolbar
        var canvasColor = if (palette.isGlass) ZArchiverTheme.glassTint(palette.canvas) else palette.canvas
        var inkColor = ZArchiverTheme.ensureReadableOn(palette.ink, palette.canvas)
        var mutedColor = ZArchiverTheme.ensureReadableOn(palette.muted, palette.canvas, preferMuted = true)
        var dividerColor = palette.divider
        var accentColor = palette.accent
        val dialog = Dialog(activity)
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvasColor)
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
            setBackgroundColor(headerColor)
        }
        val back = TextView(activity).apply {
            text = "←"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(inkColor)
            isClickable = true
            isFocusable = true
        }
        val title = TextView(activity).apply {
            textSize = 22f
            setTextColor(inkColor)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        val more = TextView(activity).apply {
            text = "⋮"
            textSize = 27f
            gravity = Gravity.CENTER
            setTextColor(inkColor)
            isClickable = true
            isFocusable = true
        }
        header.addView(back, LinearLayout.LayoutParams(dp(activity, 52), dp(activity, 56)))
        header.addView(title, LinearLayout.LayoutParams(0, dp(activity, 56), 1f))
        header.addView(more, LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 56)))
        page.addView(header)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(canvasColor)
        }
        page.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        var currentCategory: String? = null
        var pendingRecreate = false

        fun refreshActivitySettings() {
            onReload()
        }

        fun showChoice(
            heading: String,
            values: Array<String>,
            selected: Int,
            onChoose: (Int) -> Unit
        ) {
            val safeSelected = selected.coerceIn(0, values.lastIndex)
            val choiceDialog = AlertDialog.Builder(activity)
                .setTitle(heading)
                .setSingleChoiceItems(values, safeSelected) { dialog, which ->
                    if (which in values.indices) {
                        dialog.dismiss()
                        onChoose(which)
                    }
                }
                .setNegativeButton("取消", null)
                .create()
            choiceDialog.show()
            FmDialogFactory.applyTheme(choiceDialog, activity)
            // Android platform single-choice rows may retain the device's light-theme
            // text color even after the dialog surface is recolored. Rebind every row.
            val list = choiceDialog.listView
            val readable = ZArchiverTheme.ensureReadableOn(inkColor, canvasColor)
            for (index in 0 until list.childCount) {
                val row = list.getChildAt(index) as? android.widget.CheckedTextView ?: continue
                row.setTextColor(readable)
                row.setPadding(dp(activity, 22), row.paddingTop, dp(activity, 18), row.paddingBottom)
            }
        }

        fun showColorChoice(heading: String, selected: Int, onChoose: (Int) -> Unit) {
            val choices = ZArchiverTheme.COLOR_OPTIONS
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
            }
            val scroll = ScrollView(activity).apply { addView(box) }
            val picker = AlertDialog.Builder(activity)
                .setTitle(heading)
                .setView(scroll)
                .setNegativeButton("取消", null)
                .create()
            choices.forEachIndexed { index, (label, color) ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(activity, 48)
                    setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        picker.dismiss()
                        onChoose(index)
                    }
                }
                val swatch = View(activity).apply {
                    background = ZArchiverTheme.rounded(color, dp(activity, 6).toFloat())
                }
                row.addView(swatch, LinearLayout.LayoutParams(dp(activity, 30), dp(activity, 30)))
                val text = TextView(activity).apply {
                    this.text = if (index == selected) "$label  ✓" else label
                    textSize = 16f
                    setTextColor(inkColor)
                    if (index == selected) setTypeface(null, Typeface.BOLD)
                    setPadding(dp(activity, 18), 0, 0, 0)
                }
                row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                box.addView(row)
            }
            picker.show()
            FmDialogFactory.applyTheme(picker, activity)
        }

        fun rowDivider(target: LinearLayout) {
            target.addView(View(activity).apply { setBackgroundColor(dividerColor) },
                LinearLayout.LayoutParams(-1, dp(activity, 1)))
        }

        fun addRow(
            target: LinearLayout,
            name: String,
            summary: String = "",
            checked: Boolean? = null,
            onToggle: ((Boolean) -> Unit)? = null,
            onClick: (() -> Unit)? = null
        ): LinearLayout {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 12))
                minimumHeight = dp(activity, if (summary.isBlank()) 58 else 76)
                setBackgroundColor(canvasColor)
            }
            val texts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            texts.addView(TextView(activity).apply {
                text = name
                textSize = 17f
                setTextColor(inkColor)
                setTypeface(null, Typeface.NORMAL)
            })
            if (summary.isNotBlank()) {
                texts.addView(TextView(activity).apply {
                    text = summary
                    textSize = 14.5f
                    setTextColor(mutedColor)
                    setPadding(0, dp(activity, 2), 0, 0)
                })
            }
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            if (checked != null) {
                val switchStates = arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf()
                )
                val switch = SwitchCompat(activity).apply {
                    isChecked = checked
                    showText = false
                    thumbTintList = ColorStateList(
                        switchStates,
                        intArrayOf(accentColor, 0xFFB8BAC4.toInt())
                    )
                    trackTintList = ColorStateList(
                        switchStates,
                        intArrayOf(0xFFB8C1DF.toInt(), 0xFFE0E0E5.toInt())
                    )
                    if (onToggle != null) {
                        setOnCheckedChangeListener { _: CompoundButton, enabled: Boolean -> onToggle(enabled) }
                    }
                }
                row.isClickable = true
                row.isFocusable = true
                row.setOnClickListener { switch.isChecked = !switch.isChecked }
                row.addView(switch, LinearLayout.LayoutParams(-2, -2).apply {
                    leftMargin = dp(activity, 12)
                })
            } else if (onClick != null) {
                row.isClickable = true
                row.isFocusable = true
                row.setOnClickListener { onClick() }
            }
            target.addView(row, LinearLayout.LayoutParams(-1, -2))
            rowDivider(target)
            return row
        }

        fun toggle(
            target: LinearLayout,
            name: String,
            summary: String,
            key: String,
            defaultValue: Boolean,
            afterChange: (() -> Unit)? = null
        ) {
            addRow(target, name, summary, p.getBoolean(key, defaultValue), { value ->
                p.edit().putBoolean(key, value).apply()
                afterChange?.invoke()
            })
        }

        lateinit var render: (String?) -> Unit

        fun optionsRow(
            target: LinearLayout,
            name: String,
            summary: String,
            values: Array<String>,
            selected: Int,
            save: (Int) -> Unit,
            afterSave: (() -> Unit)? = null
        ) {
            addRow(target, name, summary, onClick = {
                showChoice(name, values, selected) { index ->
                    save(index)
                    afterSave?.invoke()
                    render(currentCategory)
                }
            })
        }

        render = fun(category: String?) {
            currentCategory = category
            title.text = category ?: "设置"
            back.text = "←"
            body.removeAllViews()
            val scroll = ScrollView(activity).apply {
                isFillViewport = true
                setBackgroundColor(canvasColor)
            }
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(canvasColor)
            }
            scroll.addView(content)
            body.addView(scroll, LinearLayout.LayoutParams(-1, -1))

            if (category == null) {
                categories.forEach { label ->
                    addRow(content, label, onClick = { render(label) })
                }
                return
            }

            when (category) {
                "主题" -> {
                    val themeIds = ZArchiverTheme.SELECTABLE_THEME_IDS
                    val themeLabels = themeIds.map { ZArchiverTheme.THEME_NAMES[it] }.toTypedArray()
                    val storedTheme = ZArchiverTheme.currentId(activity)
                    val themeIndex = themeIds.indexOf(storedTheme).coerceAtLeast(0)
                    optionsRow(content, "应用主题", themeLabels[themeIndex], themeLabels, themeIndex, {
                        val id = themeIds[it]
                        ZArchiverTheme.saveTheme(activity, id)
                        onThemeSelected?.invoke(id)
                        // Keep this settings/theme page open for repeated changes; recreate
                        // the underlying Activity only after the user eventually closes settings.
                        pendingRecreate = true
                        palette = ZArchiverTheme.current(activity)
                        headerColor = if (palette.isGlass) ZArchiverTheme.glassTint(palette.toolbar) else palette.toolbar
                        canvasColor = if (palette.isGlass) ZArchiverTheme.glassTint(palette.canvas) else palette.canvas
                        inkColor = ZArchiverTheme.ensureReadableOn(palette.ink, palette.canvas)
                        mutedColor = ZArchiverTheme.ensureReadableOn(palette.muted, palette.canvas, preferMuted = true)
                        dividerColor = palette.divider
                        accentColor = palette.accent
                        page.setBackgroundColor(canvasColor)
                        header.setBackgroundColor(headerColor)
                        body.setBackgroundColor(canvasColor)
                        title.setTextColor(inkColor)
                        back.setTextColor(inkColor)
                        more.setTextColor(inkColor)
                        render(currentCategory)
                    })
                }
                "诊断中心" -> {
                    addRow(content, "查看诊断日志", "查看任务记录、错误与性能事件", onClick = onOpenDiagnostics)
                    addRow(content, "导出诊断日志", "生成不含文件内容的脱敏诊断包", onClick = {
                        val app = activity.applicationContext
                        Thread {
                            val result = runCatching { com.example.videostego.DiagnosticBundleExporter.exportSanitizedZip(app) }
                            activity.runOnUiThread {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    val file = result.getOrNull()
                                    if (file != null) {
                                        runCatching {
                                            activity.startActivity(android.content.Intent.createChooser(
                                                com.example.videostego.DiagnosticBundleExporter.buildShareIntent(activity, file),
                                                "分享脱敏诊断日志"
                                            ))
                                        }.onFailure { toast(activity, "无法分享诊断包：${it.message}") }
                                    } else {
                                        toast(activity, result.exceptionOrNull()?.let { "导出失败：${it.message}" } ?: "暂无诊断日志")
                                    }
                                }
                            }
                        }.start()
                    })
                }
                "一般设置" -> {
                    val shield = com.example.videostego.SecurityPrivacyPolicy
                    addRow(content, "隐私防窥", "禁止截屏、录屏及最近任务预览",
                        shield.isScreenShieldEnabled(activity), { enabled ->
                            shield.setScreenShieldEnabled(activity, enabled)
                            shield.applyWindowSecurityFlag(activity, enabled)
                        })
                    addRow(content, "应用信息与权限", "打开系统应用信息、通知与存储权限设置", onClick = {
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${activity.packageName}")
                        )
                        runCatching { activity.startActivity(intent) }
                            .onFailure { toast(activity, "无法打开系统应用信息：${it.message ?: it.javaClass.simpleName}") }
                    })
                    addRow(content, "清理缩略图缓存", "删除可重新生成的缩略图，不触碰任务文件", onClick = {
                        Thread({
                            val result = runCatching {
                                com.example.videostego.TempCacheCleaner.cleanStaleOrphaned(
                                    activity.applicationContext, includeThumbnails = true
                                )
                            }
                            activity.runOnUiThread {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    result.onSuccess { summary ->
                                        toast(activity, "已清理 ${summary.deletedFiles} 个缩略图文件，释放 ${summary.freedBytes} 字节")
                                    }.onFailure { error ->
                                        toast(activity, "清理失败：${error.message ?: error.javaClass.simpleName}")
                                    }
                                }
                            }
                        }, "fm-thumbnail-cleanup").start()
                    })
                    addRow(content, "其他应用操作", "查看内容", onClick = {
                        AlertDialog.Builder(activity).setTitle("其他应用操作")
                            .setMessage("文件仍按系统已安装应用的默认处理方式打开。")
                            .setPositiveButton("确定", null).show().also { FmDialogFactory.applyTheme(it, activity) }
                    })
                    val archiveMenuEnabled = p.getBoolean("archive_action_menu", true)
                    optionsRow(
                        content,
                        "打开压缩文件",
                        if (archiveMenuEnabled) "显示可操作菜单" else "直接打开压缩文件",
                        arrayOf("显示可操作菜单", "直接打开压缩文件"),
                        if (archiveMenuEnabled) 0 else 1,
                        { p.edit().putBoolean("archive_action_menu", it == 0).apply() }
                    )
                    val fileMenuEnabled = p.getBoolean("file_action_menu", true)
                    optionsRow(
                        content,
                        "打开文件操作",
                        if (fileMenuEnabled) "显示可用操作菜单" else "直接打开文件",
                        arrayOf("显示可用操作菜单", "直接打开文件"),
                        if (fileMenuEnabled) 0 else 1,
                        { p.edit().putBoolean("file_action_menu", it == 0).apply() }
                    )
                    toggle(content, "中止操作确认", "中止操作时弹出确认对话框", "confirm_abort", true)
                    toggle(content, "覆盖操作确认", "覆盖文件时弹出确认对话框", "confirm_overwrite", true)
                    toggle(content, "压缩后删除", "压缩成功后删除源文件", "delete_after_archive", false)
                    toggle(content, "互动粘贴", "使用互动粘贴模式", "interactive_paste", true)
                    val outputFolderEnabled = p.getBoolean("use_archive_output_folder", false)
                    toggle(content, "设置保存压缩文件文件夹", "压缩文件将被创建到指定文件夹", "use_archive_output_folder", false) {
                        render(category)
                    }
                    val outputDir = p.getString("archive_output_folder", File(Environment.getExternalStorageDirectory(), "archives").absolutePath)
                        ?: File(Environment.getExternalStorageDirectory(), "archives").absolutePath
                    addRow(content, "压缩文件存储文件夹", outputDir, onClick = {
                        val input = android.widget.EditText(activity).apply {
                            setTextColor(inkColor)
                            setHintTextColor(mutedColor)
                            setSingleLine(true)
                            setText(outputDir)
                            setSelection(text.length)
                        }
                        val outputDialog = AlertDialog.Builder(activity).setTitle("压缩文件存储文件夹")
                            .setView(input).setNegativeButton("取消", null)
                            .setPositiveButton("保存") { _, _ ->
                                val path = input.text?.toString()?.trim().orEmpty()
                                if (path.isBlank()) {
                                    toast(activity, "请输入压缩文件保存目录")
                                    return@setPositiveButton
                                }
                                val requestedDir = File(path)
                                if (!requestedDir.isAbsolute) {
                                    toast(activity, "请填写绝对路径")
                                    return@setPositiveButton
                                }
                                Thread({
                                    val result = runCatching {
                                        if (!requestedDir.exists() && !requestedDir.mkdirs()) {
                                            throw IllegalStateException("无法创建目录")
                                        }
                                        if (!requestedDir.isDirectory || !requestedDir.canWrite()) {
                                            throw IllegalStateException("目录不可写")
                                        }
                                        requestedDir.canonicalPath
                                    }
                                    activity.runOnUiThread {
                                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                        result.onSuccess { canonical ->
                                            p.edit().putString("archive_output_folder", canonical).apply()
                                            toast(activity, "压缩文件保存目录已更新")
                                            render(category)
                                        }.onFailure { error ->
                                            toast(activity, "目录设置失败：${error.message ?: "无法访问"}")
                                        }
                                    }
                                }, "fm-settings-output-dir").start()
                            }.create()
                        outputDialog.show()
                        FmDialogFactory.applyTheme(outputDialog, activity)
                    }).also { row ->
                        row.isEnabled = outputFolderEnabled
                        row.alpha = if (outputFolderEnabled) 1f else 0.45f
                    }

                }
                "用户界面" -> {
                    addRow(content, "双界面", "双文件列表界面", checked = false).also { row ->
                        (row.getChildAt(1) as? SwitchCompat)?.isEnabled = false
                        // 保留原有设置入口；当前版本双窗口浏览尚未接入可用的布局切换逻辑。
                        row.setOnClickListener(null)
                        row.isClickable = false
                        row.isFocusable = false
                    }
                    optionsRow(content, "语言", p.getString("ui_language", "Default") ?: "Default",
                        arrayOf("Default", "简体中文", "English"),
                        arrayOf("Default", "简体中文", "English").indexOf(p.getString("ui_language", "Default")).coerceAtLeast(0),
                        { p.edit().putString("ui_language", arrayOf("Default", "简体中文", "English")[it]).apply() })
                    addRow(content, "工具栏颜色", ZArchiverTheme.COLOR_OPTIONS[ZArchiverTheme.toolbarColorIdx(activity)].first, onClick = {
                        showColorChoice("工具栏颜色", ZArchiverTheme.toolbarColorIdx(activity)) {
                            ZArchiverTheme.saveToolbarColorIdx(activity, it)
                            pendingRecreate = true
                            render(category)
                        }
                    })
                    optionsRow(content, "文件图标", ZArchiverTheme.ICON_STYLES[ZArchiverTheme.iconStyleIdx(activity)],
                        ZArchiverTheme.ICON_STYLES, ZArchiverTheme.iconStyleIdx(activity), {
                            themePrefs.edit().putInt(ZArchiverTheme.KEY_ICON_STYLE, it).apply(); pendingRecreate = true
                        })
                    addRow(content, "文件夹颜色", ZArchiverTheme.COLOR_OPTIONS[ZArchiverTheme.folderColorIdx(activity)].first, onClick = {
                        showColorChoice("文件夹颜色", ZArchiverTheme.folderColorIdx(activity)) {
                            ZArchiverTheme.saveFolderColorIdx(activity, it)
                            pendingRecreate = true
                            render(category)
                        }
                    })
                    optionsRow(
                        content,
                        "侧边安全边距",
                        ZArchiverTheme.EDGE_PADDING_NAMES[ZArchiverTheme.edgePaddingMode(activity)],
                        ZArchiverTheme.EDGE_PADDING_NAMES,
                        ZArchiverTheme.edgePaddingMode(activity),
                        {
                            ZArchiverTheme.saveEdgePaddingMode(activity, it)
                            pendingRecreate = true
                        }
                    )
                    toggle(content, "进入目录即时缓存", "再次进入已访问目录先显示缓存列表，后台刷新", "dir_list_cache_enabled", true)
                    toggle(content, "列表动画", "列表增删动画（大目录建议关闭）", "ui_animations", true)
                    addRow(content, "悬浮操作按钮", "显示悬浮操作按钮",
                        themePrefs.getBoolean(ZArchiverTheme.KEY_FAB_ENABLED, true), { enabled ->
                            themePrefs.edit().putBoolean(ZArchiverTheme.KEY_FAB_ENABLED, enabled).apply()
                            pendingRecreate = true
                        })
                    addRow(content, "半透明 FAB", "半透明悬浮操作按钮",
                        themePrefs.getBoolean(ZArchiverTheme.KEY_FAB_TRANSLUCENT, false), { enabled ->
                            themePrefs.edit().putBoolean(ZArchiverTheme.KEY_FAB_TRANSLUCENT, enabled).apply()
                            pendingRecreate = true
                        })
                    optionsRow(content, "列表项目大小", "设置列表项目大小", arrayOf("小", "标准", "大"),
                        p.getInt("ui_list_item_size", 1).coerceIn(0, 2), { p.edit().putInt("ui_list_item_size", it).apply(); pendingRecreate = true })
                    optionsRow(content, "字体大小", "设置列表项目字体大小", arrayOf("小", "标准", "大"),
                        p.getInt("ui_font_size", 1).coerceIn(0, 2), { p.edit().putInt("ui_font_size", it).apply(); pendingRecreate = true })
                    toggle(content, "收藏夹面板", "在横屏模式显示收藏夹面板", "ui_favorites_panel", true) { pendingRecreate = true }
                    optionsRow(content, "背景", p.getString("ui_background", "默认") ?: "默认",
                        arrayOf("默认", "浅灰", "纯白"),
                        arrayOf("默认", "浅灰", "纯白").indexOf(p.getString("ui_background", "默认")).coerceAtLeast(0),
                        { p.edit().putString("ui_background", arrayOf("默认", "浅灰", "纯白")[it]).apply(); pendingRecreate = true })
                    addRow(content, "自定义背景", "选择自定义背景图片", onClick = {
                        val intent = com.example.videostego.UnifiedPickerIntents.openDocuments(
                            allowMultiple = false, mimeType = "image/*"
                        )
                        runCatching { activity.startActivityForResult(intent, 73108) }
                            .onFailure { toast(activity, "无法打开图片选择器：${it.message}") }
                    })
                    toggle(content, "动画效果", "使用动画过渡效果", "ui_animations", true) { pendingRecreate = true }
                    toggle(content, "快速滚动", "使用拇指快速滚动", "ui_fast_scroll", true) { pendingRecreate = true }
                }
                "文件管理" -> {
                    val sortNames = arrayOf("名称", "日期", "大小", "类型")
                    optionsRow(content, "文件排序", sortNames[p.getInt("sort_mode", 0).coerceIn(0, 3)],
                        sortNames, p.getInt("sort_mode", 0).coerceIn(0, 3), {
                            p.edit().putInt("sort_mode", it).apply(); refreshActivitySettings()
                        }, ::refreshActivitySettings)
                    toggle(content, "排序", "按降序排序", "descending", false, ::refreshActivitySettings)
                    toggle(content, "显示 \"..\"", "点击 \"..\" 返回上一级文件夹", "fm_show_parent_entry", true, ::refreshActivitySettings)
                    toggle(content, "显示隐藏文件", "显示以 \".\" 开头文件和文件夹", "show_hidden", false, ::refreshActivitySettings)
                    toggle(content, "显示文件扩展名", "在名称后显示文件扩展名", "extensions", true, ::refreshActivitySettings)
                    toggle(content, "递归搜索子目录", "搜索当前目录及其子目录", "recursive_search", false, ::refreshActivitySettings)
                    toggle(content, "记住上次文件夹位置", "下次打开文件管理器时恢复上次目录", "remember_last_directory", true)
                    toggle(content, "删除前二次确认", "删除文件或文件夹前显示确认对话框", "confirm_delete", true)
                    val modes = arrayOf("详细", "紧凑", "网格")
                    val mode = when {
                        p.getBoolean("grid", false) -> 2
                        p.getBoolean("compact_view", false) -> 1
                        else -> 0
                    }
                    optionsRow(content, "列表模式", modes[mode], modes, mode, {
                        p.edit().putBoolean("grid", it == 2).putBoolean("compact_view", it == 1).apply()
                        refreshActivitySettings()
                    }, ::refreshActivitySettings)
                    toggle(content, "显示大小", "显示文件大小", "show_size", true, ::refreshActivitySettings)
                    toggle(content, "显示日期", "显示文件最后修改日期", "show_date", true, ::refreshActivitySettings)
                    toggle(content, "显示时间", "显示文档最后修改时间", "show_time", true, ::refreshActivitySettings)
                    toggle(content, "缩略图", "显示缩略图", "thumbnails", true, ::refreshActivitySettings)
                    toggle(content, "PDF 缩略图", "显示 PDF 文档缩略图（某些设备可能出错）", "pdf_thumbnails", true, ::refreshActivitySettings)
                    toggle(content, "视频缩略图", "显示视频缩略图", "video_thumbnails", true, ::refreshActivitySettings)
                    toggle(content, "专辑封面", "显示音乐文件专辑封面", "audio_album_art", true, ::refreshActivitySettings)
                    toggle(content, "APK 图标", "显示 APK 应用图标", "apk_icons", true, ::refreshActivitySettings)
                    toggle(content, "压缩文件缩略图", "在压缩文件内显示图片文件缩略图", "archive_thumbnails", true, ::refreshActivitySettings)
                    toggle(content, "方形缩略图", "使用方形缩略图", "square_thumbnails", false, ::refreshActivitySettings)

                }
                "压缩设置" -> {
                    toggle(content, "压缩文档内直接打开文件", "打开时不提取小文件", "open_in_archive_direct", true)
                    optionsRow(content, "7z 压缩方式", p.getString("sevenz_default_method", "默认 7z 压缩方式") ?: "默认 7z 压缩方式",
                        arrayOf("默认 7z 压缩方式", "LZMA", "LZMA2", "仅存储"),
                        arrayOf("默认 7z 压缩方式", "LZMA", "LZMA2", "仅存储").indexOf(p.getString("sevenz_default_method", "默认 7z 压缩方式")).coerceAtLeast(0),
                        { p.edit().putString("sevenz_default_method", arrayOf("默认 7z 压缩方式", "LZMA", "LZMA2", "仅存储")[it]).apply() })
                    optionsRow(content, "ZIP 压缩方式", p.getString("zip_default_method", "默认 ZIP 压缩方式") ?: "默认 ZIP 压缩方式",
                        arrayOf("默认 ZIP 压缩方式", "存储", "最快", "标准", "最佳"),
                        arrayOf("默认 ZIP 压缩方式", "存储", "最快", "标准", "最佳").indexOf(p.getString("zip_default_method", "默认 ZIP 压缩方式")).coerceAtLeast(0),
                        { p.edit().putString("zip_default_method", arrayOf("默认 ZIP 压缩方式", "存储", "最快", "标准", "最佳")[it]).apply() })
                    val charsets = arrayOf("AUTO", "UTF-8", "GBK", "GB18030", "Big5", "Shift_JIS", "CP437")
                    val cs = p.getString("zip_filename_charset", "AUTO") ?: "AUTO"
                    optionsRow(content, "默认字符编码", "自动识别中文及其他 ZIP 文件名编码；也可手动指定：$cs", charsets,
                        charsets.indexOf(cs).coerceAtLeast(0), { p.edit().putString("zip_filename_charset", charsets[it]).apply() })
                    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                    val coreValues = (1..cores).map { "$it" }.toTypedArray()
                    val currentCores = p.getInt("cpu_cores", cores).coerceIn(1, cores)
                    optionsRow(content, "CPU", "指定你设备 CPU 核心数：$currentCores / $cores", coreValues,
                        currentCores - 1, { p.edit().putInt("cpu_cores", it + 1).apply() })
                    toggle(content, "强制允许所有压缩方式", "警告！启用此选项可能会影响稳定性", "force_all_archive_methods", false)
                    optionsRow(content, "7z 压缩文件压缩方法", p.getString("sevenz_method", "LZMA/LZMA2") ?: "LZMA/LZMA2",
                        arrayOf("LZMA/LZMA2", "LZMA", "LZMA2", "BZip2"),
                        arrayOf("LZMA/LZMA2", "LZMA", "LZMA2", "BZip2").indexOf(p.getString("sevenz_method", "LZMA/LZMA2")).coerceAtLeast(0),
                        { p.edit().putString("sevenz_method", arrayOf("LZMA/LZMA2", "LZMA", "LZMA2", "BZip2")[it]).apply() })
                    toggle(content, "7z 压缩文件固体模式", "使用固体模式创建 7z 压缩文件", "sevenz_solid", false)
                    val levels = arrayOf("仅存储 STORE", "标准（视频/图片/归档自动存储）", "最大压缩 DEFLATE", "极速（视频/图片/归档自动存储）")
                    val level = p.getInt("compression_level", 1).coerceIn(0, levels.lastIndex)
                    optionsRow(content, "ZIP 压缩等级", levels[level], levels, level,
                        { p.edit().putInt("compression_level", it).apply() })
                    val buffers = arrayOf("512 KB · 省内存", "1 MB · 均衡", "2 MB · 推荐", "8 MB · 大文件高速（按堆内存自动限幅）")
                    val bufferIndex = p.getInt("archive_buffer", 2).coerceIn(0, 3)
                    optionsRow(content, "归档读写缓冲", buffers[bufferIndex], buffers, bufferIndex,
                        { p.edit().putInt("archive_buffer", it).apply() })
                    val zaReference = p.getFloat("za_reference_speed_mbps", 0f)
                    addRow(content, "ZArchiver 对照速度", if (zaReference > 0f) "同设备参考速度：${String.format(java.util.Locale.ROOT, "%.1f MB/s", zaReference)}（仅作同条件比较）" else "尚未设置参考速度；可在 ZArchiver 用同一文件实测后填写", onClick = {
                        val input = android.widget.EditText(activity).apply {
                            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                            setTextColor(inkColor); setHintTextColor(mutedColor); hint = "MB/s，例如 85.0"
                            if (zaReference > 0f) setText(String.format(java.util.Locale.ROOT, "%.1f", zaReference))
                        }
                        AlertDialog.Builder(activity).setTitle("ZArchiver 实测速度（MB/s）")
                            .setMessage("请使用同一设备、同一文件、相同压缩格式和加密条件测试。留空或输入 0 可清除参考值。")
                            .setView(input).setNegativeButton("取消", null)
                            .setPositiveButton("保存") { _, _ ->
                                val value = input.text?.toString()?.trim()?.toFloatOrNull() ?: 0f
                                if (value < 0f || value > 100000f) toast(activity, "请输入有效的 MB/s 数值")
                                else { p.edit().putFloat("za_reference_speed_mbps", value).apply(); render(currentCategory) }
                            }.show().also { FmDialogFactory.applyTheme(it, activity) }
                    })
                    toggle(content, "pipe 综合操作", "解压/压缩 tar.gz（.tgz）压缩文件", "pipe_stream_ops", true)
                }
                "高级设置" -> {
                    val performancePrefs = activity.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
                    val profile = com.example.videostego.core.DevicePerformanceProfile.inspect(activity)
                    val modes = arrayOf("省内存", "均衡", "高速", "极限", "智能识别设备（推荐）")
                    val mode = performancePrefs.getInt("performance_mode", com.example.videostego.core.DevicePerformanceProfile.MODE_AUTO_MAX).coerceIn(0, 4)
                    optionsRow(content, "性能档位", modes[mode], modes, mode, { selected ->
                        com.example.videostego.core.DevicePerformanceProfile.setMode(activity, selected)
                        (activity as? com.example.videostego.MainActivity)?.performanceMode = selected
                    })
                    addRow(content, "设备智能识别", profile.summaryText() + if (mode == 4) "；当前按设备能力自动调节" else "；当前使用手动档位")
                    addRow(content, "温度自适应降载", "设备温度升高时自动降低并行线程与 I/O 缓冲，温度恢复后自动恢复",
                        performancePrefs.getBoolean("performance_thermal_adaptive", true), { enabled ->
                            performancePrefs.edit().putBoolean("performance_thermal_adaptive", enabled).apply()
                        })
                    addRow(content, "低内存保护", "可用内存不足时自动降至安全档，降低大文件任务 OOM 风险",
                        performancePrefs.getBoolean("performance_memory_adaptive", true), { enabled ->
                            performancePrefs.edit().putBoolean("performance_memory_adaptive", enabled).apply()
                        })
                    val threadOptions = arrayOf("自动识别", "1 线程", "2 线程", "3 线程", "4 线程")
                    val threadValue = performancePrefs.getInt("performance_crypto_threads", 0).coerceIn(0, 4)
                    optionsRow(content, "加密并行线程", threadOptions[threadValue], threadOptions, threadValue, {
                        performancePrefs.edit().putInt("performance_crypto_threads", it).apply()
                    })
                    addRow(content, "性能策略说明", "档位只调整 I/O 缓冲和 SGCM0004 加解密并行度，不改变隐藏文件格式、密钥派生参数或认证规则。智能模式会综合 RAM、应用堆上限、CPU 核心数、可用内存和系统温控状态决策。")
                    val scheduler = com.example.videostego.core.StegoComputeScheduler.snapshot()
                    addRow(content, "全局任务调度", "当前加密/解密计算块 ${scheduler.activeOrQueuedChunks}/${scheduler.globalLimit}；累计完成 ${scheduler.completedChunks} 块。多个任务共享计算线程池，避免同时运行时争抢 CPU 和内存。")
                    addRow(content, "实时性能监控", "打开实时面板：系统内存、应用堆、温控等级、建议缓冲、加密线程和全局任务负载", onClick = {
                        val monitor = android.widget.TextView(activity).apply {
                            setTextColor(inkColor)
                            textSize = 14f
                            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
                            typeface = android.graphics.Typeface.MONOSPACE
                        }
                        val handler = android.os.Handler(android.os.Looper.getMainLooper())
                        var dialog: AlertDialog? = null
                        val refresh = object : Runnable {
                            override fun run() {
                                val activeDialog = dialog ?: return
                                if (!activeDialog.isShowing) return
                                val current = com.example.videostego.core.DevicePerformanceProfile.inspect(activity)
                                val load = com.example.videostego.core.StegoComputeScheduler.snapshot()
                                val totalMb = current.totalRamBytes / (1024 * 1024)
                                val availableMb = current.availableRamBytes / (1024 * 1024)
                                val heapMb = current.maxHeapBytes / (1024 * 1024)
                                val thermal = when {
                                    android.os.Build.VERSION.SDK_INT < 29 -> "系统未提供温控等级"
                                    current.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> "严重"
                                    current.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE -> "中等"
                                    current.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_LIGHT -> "轻微"
                                    else -> "正常"
                                }
                                val modeName = arrayOf("省内存", "均衡", "高速", "极限", "智能识别").getOrElse(mode) { "智能识别" }
                                val bufferMb = current.recommendedBufferBytes / (1024 * 1024)
                                val cpuLoad = com.example.videostego.core.DevicePerformanceProfile.cpuUsagePercent()?.let { "$it%" } ?: "采样中"
                                monitor.text = "性能档位：$modeName\n" +
                                    "系统内存：${totalMb} MB\n可用内存：${availableMb} MB\n" +
                                    "应用最大堆：${heapMb} MB\nCPU 核心：${current.cpuCores}\n系统 CPU：$cpuLoad\n" +
                                    "系统温控：$thermal\n建议 I/O 缓冲：${bufferMb} MB\n" +
                                    "建议加密线程：${current.recommendedCryptoThreads}\n" +
                                    "计算任务：${load.activeOrQueuedChunks}/${load.globalLimit}\n" +
                                    "累计完成计算块：${load.completedChunks}\n\n" +
                                    "面板每 2 秒刷新。温控与低内存保护由任务执行时的性能策略自动应用。"
                                handler.postDelayed(this, 2000L)
                            }
                        }
                        dialog = AlertDialog.Builder(activity).setTitle("实时性能监控")
                            .setView(monitor).setPositiveButton("关闭", null).create()
                        dialog?.setOnDismissListener { handler.removeCallbacks(refresh) }
                        dialog?.show()
                        dialog?.let { FmDialogFactory.applyTheme(it, activity) }
                        refresh.run()
                    })
                }
                "媒体预览" -> {
                    toggle(content, "启用内部预览", "图片、视频、PDF 和文本优先使用应用内查看器", "internal_media_preview", true)
                    val imageLimits = arrayOf("8 MP · 更省内存", "18 MP · 均衡", "24 MP · 更清晰")
                    val imageLimit = p.getInt("media_image_max_mp", 18)
                    val imageIndex = when (imageLimit) { 8 -> 0; 24 -> 2; else -> 1 }
                    optionsRow(content, "图片解码上限", imageLimits[imageIndex], imageLimits, imageIndex,
                        { p.edit().putInt("media_image_max_mp", arrayOf(8, 18, 24)[it]).apply() })
                    val pdfLimits = arrayOf("前 4 页", "前 8 页", "前 16 页")
                    val pdfLimit = p.getInt("media_pdf_max_pages", 8)
                    val pdfIndex = when (pdfLimit) { 4 -> 0; 16 -> 2; else -> 1 }
                    optionsRow(content, "PDF 预览页数", pdfLimits[pdfIndex], pdfLimits, pdfIndex,
                        { p.edit().putInt("media_pdf_max_pages", arrayOf(4, 8, 16)[it]).apply() })
                    addRow(content, "格式支持说明", "图片与视频受设备解码能力限制；未知格式可交给系统应用打开。")
                }
                "任务中心" -> {
                    addRow(content, "查看运行中任务", "查看队列、进度和取消状态", onClick = {
                        val manager = activity as? com.example.videostego.FileManagerActivity
                        if (manager != null) manager.showPersistentQueueDialog()
                        else activity.startActivity(android.content.Intent(activity, com.example.videostego.FileManagerActivity::class.java)
                            .putExtra("open_task_center", true))
                    })
                    addRow(content, "任务历史记录", "查看已完成、失败和已取消的归档任务", onClick = {
                        val manager = activity as? com.example.videostego.FileManagerActivity
                        if (manager != null) manager.showTaskHistory()
                        else activity.startActivity(android.content.Intent(activity, com.example.videostego.FileManagerActivity::class.java)
                            .putExtra("open_task_center", true))
                    })
                    addRow(content, "后台归档说明", "压缩和解压任务提交后由前台服务持续执行；收起窗口不会停止任务。")
                }
                "ROOT" -> {
                    val rootMode = p.getString("root_permission_type", "Shizuku") ?: "Shizuku"
                    addRow(content, "Root 权限类型", "Shizuku / SUI", onClick = {
                        showChoice("Root 权限类型", arrayOf("Shizuku", "SUI"),
                            if (rootMode.equals("SUI", true)) 1 else 0) { which ->
                            p.edit().putString("root_permission_type", if (which == 1) "SUI" else "Shizuku").apply()
                            render(category)
                        }
                    })
                    toggle(content, "用于 Android/data/obb", "与 SAF 访问相比，操作更快", "root_android_data_enabled", false)
                    toggle(content, "文件操作", "支持以 Root 身份进行文件操作", "root_file_operations", true)
                    toggle(content, "修复 SELinux 上下文", "复制到 /data、/system 或 /sys 后恢复默认 SELinux 上下文", "root_restore_selinux", true)
                    addRow(content, "检测本机权限环境", "查看 Shizuku / Root / 所有文件访问状态", onClick = {
                        com.example.videostego.storage.PrivilegedStorageBridge.showStatusDialog(activity)
                    })
                }
                "插件" -> {
                    addRow(content, "搜索插件", onClick = {
                        AlertDialog.Builder(activity).setTitle("搜索插件")
                            .setMessage("当前版本没有配置外部插件仓库。")
                            .setPositiveButton("知道了", null).show().also { FmDialogFactory.applyTheme(it, activity) }
                    })
                }
            }
        }

        back.setOnClickListener {
            if (currentCategory != null) render(null) else dialog.dismiss()
        }
        more.setOnClickListener { anchor ->
            PopupMenu(activity, anchor).apply {
                menu.add("备份")
                menu.add("恢复")
                setOnMenuItemClickListener { item ->
                    when (item.title.toString()) {
                        "备份" -> backupSettings(activity)
                        "恢复" -> restoreSettings(activity) { pendingRecreate = true; render(currentCategory) }
                    }
                    true
                }
            }.show()
        }

        dialog.setContentView(page)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            if (pendingRecreate && !activity.isFinishing && !activity.isDestroyed) onRecreate()
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (currentCategory != null) render(null) else dialog.dismiss()
                true
            } else false
        }
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(canvasColor))
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = headerColor
            window.navigationBarColor = canvasColor
            var bars = 0
            if (ZArchiverTheme.isLightColor(palette.toolbar)) bars = bars or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26 && ZArchiverTheme.isLightColor(palette.canvas)) {
                bars = bars or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            window.decorView.systemUiVisibility = bars
            if (Build.VERSION.SDK_INT >= 31 && palette.isGlass) {
                window.setBackgroundBlurRadius(dp(activity, 26))
                window.setDimAmount(0.34f)
            }
        }
        render(null)
        dialog.show()
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun backupSettings(activity: Activity) {
        // Preferences are snapshotted quickly; JSON serialization and file writes stay off main.
        val regularSnapshot = prefs(activity).all.toMap()
        val themeSnapshot = activity.getSharedPreferences("file_manager", Context.MODE_PRIVATE).all.toMap()
        Thread({
            val result = runCatching {
                val json = JSONObject()
                val namespaces = listOf(
                    "professional_file_manager" to regularSnapshot,
                    "file_manager" to themeSnapshot
                )
                for ((namespace, values) in namespaces) {
                    for ((key, value) in values) {
                        if (value is Boolean || value is Int || value is Long || value is String || value is Float) {
                            json.put(if (namespace == "file_manager") "__theme__$key" else key, value)
                        }
                    }
                }
                val dir = File(activity.filesDir, "settings_backup").apply {
                    if (!exists() && !mkdirs()) throw IllegalStateException("无法创建备份目录")
                }
                val out = File(dir, "fm_settings_backup.json")
                out.writeText(json.toString(2), Charsets.UTF_8)
                json.length()
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess { count -> toast(activity, "设置已备份（${count} 项）") }
                    .onFailure { error -> toast(activity, "备份失败：${error.message ?: "未知错误"}") }
            }
        }, "fm-settings-backup").start()
    }

    private fun restoreSettings(activity: Activity, onRestored: () -> Unit) {
        Thread({
            val result = runCatching {
                val file = File(activity.filesDir, "settings_backup/fm_settings_backup.json")
                if (!file.isFile) throw IllegalStateException("未找到已保存的设置备份")
                val json = JSONObject(file.readText(Charsets.UTF_8))
                val values = ArrayList<Pair<String, Any>>(json.length())
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    when (val value = json.get(key)) {
                        is Boolean -> values.add(key to value)
                        is Int -> values.add(key to value)
                        is Long -> values.add(key to value)
                        is String -> values.add(key to value)
                        is Double -> values.add(key to value)
                    }
                }
                values
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess { values ->
                    val regularEditor = prefs(activity).edit()
                    val themeEditor = activity.getSharedPreferences("file_manager", Context.MODE_PRIVATE).edit()
                    values.forEach { (storedKey, value) ->
                        val isThemeKey = storedKey.startsWith("__theme__")
                        val key = if (isThemeKey) storedKey.removePrefix("__theme__") else storedKey
                        val editor = if (isThemeKey) themeEditor else regularEditor
                        when (value) {
                            is Boolean -> editor.putBoolean(key, value)
                            is Int -> editor.putInt(key, value)
                            is Long -> editor.putLong(key, value)
                            is String -> editor.putString(key, value)
                            is Double -> editor.putFloat(key, value.toFloat())
                        }
                    }
                    regularEditor.apply()
                    themeEditor.apply()
                    toast(activity, "设置已恢复")
                    onRestored()
                }.onFailure { error ->
                    val message = error.message ?: "未知错误"
                    toast(activity, if (message.contains("未找到")) message else "恢复失败：$message")
                }
            }
        }, "fm-settings-restore").start()
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
