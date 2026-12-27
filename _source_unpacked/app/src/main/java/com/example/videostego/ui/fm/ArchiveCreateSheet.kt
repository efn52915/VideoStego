package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Unified, theme-aware compression preset sheet modeled after ZArchiver Pro.
 * Remembers the last chosen archive format and routes to the existing validated
 * archive builders in FileManagerActivity.
 */
internal object ArchiveCreateSheet {

    private fun android.view.ViewGroup.childrenCompat(): List<android.view.View> =
        (0 until childCount).map { getChildAt(it) }

    private const val PREF_NAME = "file_manager"
    private const val KEY_LAST_FORMAT = "fm_last_archive_format_idx"

    data class FormatPreset(
        val id: Int,
        val badge: String,
        val title: String,
        val summary: String
    )

    private val presets = listOf(
        FormatPreset(0, "ZIP", "ZIP 归档（推荐）", "快速/标准/最大压缩 · ZipCrypto / AES-256 · 分卷与校验"),
        FormatPreset(1, "7Z", "7Z 高压缩归档", "高压缩率 · AES-256 文件名与内容加密 · 支持分卷"),
        FormatPreset(2, "TAR", "TAR 打包", "仅归档不压缩 · 保留完整目录结构"),
        FormatPreset(3, "GZ", "TAR.GZ 压缩包", "TAR 打包 + GZIP 压缩 · 兼顾速度与体积"),
        FormatPreset(4, "BZ2", "TAR.BZ2 压缩包", "TAR 打包 + BZIP2 压缩 · 适合文本/日志"),
        FormatPreset(5, "XZ", "TAR.XZ 压缩包", "TAR 打包 + XZ 高压缩 · 体积更小但耗时较长")
    )

    fun show(
        activity: Activity,
        selectedCount: Int,
        onSelectPreset: (presetId: Int) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val prefs = activity.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val lastIdx = if (prefs.getBoolean("archive_last_format_v2", false)) {
            prefs.getInt(KEY_LAST_FORMAT, 0).coerceIn(0, presets.lastIndex)
        } else {
            val old = prefs.getInt(KEY_LAST_FORMAT, 0)
            val migrated = when (old) { 0 -> 0; 1 -> 1; 2 -> 0; 3 -> 2; 4 -> 3; 5 -> 4; 6 -> 5; else -> 0 }
            prefs.edit().putBoolean("archive_last_format_v2", true).putInt(KEY_LAST_FORMAT, migrated).apply()
            migrated.coerceIn(0, presets.lastIndex)
        }
        val p = FmDialogFactory.palette(activity)
        val dp = { v: Int -> FmDialogFactory.dp(activity, v) }

        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }

        val filter = EditText(activity).apply {
            hint = "筛选格式（ZIP / 7Z / TAR…）"
            setSingleLine(true)
        }
        val rows = mutableListOf<Pair<FormatPreset, android.view.View>>()
        var quickFilter = "全部"
        fun applyFilters(query: String = filter.text?.toString()?.trim().orEmpty()) {
            rows.forEach { (preset, row) ->
                val textMatch = query.isEmpty() || preset.badge.contains(query, true) ||
                    preset.title.contains(query, true) || preset.summary.contains(query, true)
                val groupMatch = when (quickFilter) {
                    "ZIP" -> preset.id == 0
                    "7Z" -> preset.id == 1
                    "其他" -> preset.id !in 0..1
                    else -> true
                }
                row.visibility = if (textMatch && groupMatch) android.view.View.VISIBLE else android.view.View.GONE
            }
        }
        lateinit var dialog: AlertDialog
        presets.forEach { preset ->
            val isLast = preset.id == lastIdx
            val rowBg = if (isLast) p.accentSoft else p.surfaceRaised
            val titleFg = ZArchiverTheme.ensureReadableOn(p.ink, rowBg, preferMuted = false)
            val subFg = ZArchiverTheme.ensureReadableOn(p.muted, rowBg, preferMuted = true)
            val badgeBg = if (isLast) p.accent else p.badgeArchive
            val badgeFg = ZArchiverTheme.ensureReadableOn(p.onAccent, badgeBg, preferMuted = false)

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = ZArchiverTheme.panel(rowBg, 10f, if (isLast) p.accent else p.divider, dp(1))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    prefs.edit().putBoolean("archive_last_format_v2", true).putInt(KEY_LAST_FORMAT, preset.id).apply()
                    dialog.dismiss()
                    onSelectPreset(preset.id)
                }
            }

            val badge = TextView(activity).apply {
                text = preset.badge
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(badgeFg)
                gravity = android.view.Gravity.CENTER
                background = ZArchiverTheme.panel(badgeBg, 6f)
                setPadding(dp(6), dp(5), dp(6), dp(5))
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                addView(TextView(activity).apply {
                    text = preset.title + if (isLast) " · 上次使用" else ""
                    textSize = 13.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(titleFg)
                })
                addView(TextView(activity).apply {
                    text = preset.summary
                    textSize = 11.5f
                    setTextColor(subFg)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            row.addView(badge, LinearLayout.LayoutParams(dp(48), -2))
            row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
            rows.add(preset to row)
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        filter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilters(s?.toString()?.trim().orEmpty()) }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        val quickFilters = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        listOf("全部", "ZIP", "7Z", "其他").forEach { label ->
            val chip = TextView(activity).apply {
                text = label
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = ZArchiverTheme.panel(if (label == quickFilter) p.accentSoft else p.surfaceRaised, 16f)
                setTextColor(if (label == quickFilter) p.accent else p.ink)
                setOnClickListener {
                    quickFilter = label
                    quickFilters.childrenCompat().forEach { child ->
                        val selected = (child as? TextView)?.text?.toString() == quickFilter
                        child.background = ZArchiverTheme.panel(if (selected) p.accentSoft else p.surfaceRaised, 16f)
                        (child as? TextView)?.setTextColor(if (selected) p.accent else p.ink)
                    }
                    applyFilters()
                }
            }
            quickFilters.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = dp(4)
            })
        }
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(filter, LinearLayout.LayoutParams(-1, -2))
            addView(quickFilters, LinearLayout.LayoutParams(-1, -2))
            addView(ScrollView(activity).apply { addView(list) }, LinearLayout.LayoutParams(-1, -2))
        }
        dialog = AlertDialog.Builder(activity)
            .setCustomTitle(
                FmDialogFactory.themedHeader(
                    activity,
                    "创建压缩归档",
                    "已选择 $selectedCount 项 · 点击格式立即进入参数配置"
                )
            )
            .setView(panel)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener { FmDialogFactory.applyTheme(dialog, activity) }
        dialog.show()
    }
}
