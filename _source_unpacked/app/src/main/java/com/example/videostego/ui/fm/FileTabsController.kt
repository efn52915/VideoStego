package com.example.videostego.ui.fm

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * ZArchiver Pro 级多标签页控制器：
 * 支持 1..4 个目录标签页快速切换，方便跨目录复制 / 剪切 / 隐写选择。
 */
internal class FileTabsController(
    private val context: Context,
    private val palette: ZArchiverPalette,
    private val initialDir: File,
    private val maxTabs: Int = 4,
    private val onSwitchTab: (File) -> Unit
) {
    private val dp = context.resources.displayMetrics.density
    private fun px(v: Int): Int = (v * dp + 0.5f).toInt()

    private val tabs = mutableListOf(initialDir)
    private var activeIndex = 0

    private val tabRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(px(6), px(3), px(6), px(4))
    }

    val view: View = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(palette.toolbar)
        addView(tabRow, LinearLayout.LayoutParams(-2, -2))
    }

    fun updateActiveDirectory(dir: File) {
        if (activeIndex in tabs.indices) {
            tabs[activeIndex] = dir
        }
        render()
    }

    fun addTab(dir: File) {
        if (tabs.size >= maxTabs) return
        tabs.add(dir)
        activeIndex = tabs.lastIndex
        render()
        onSwitchTab(dir)
    }

    fun closeTab(index: Int) {
        if (tabs.size <= 1 || index !in tabs.indices) return
        tabs.removeAt(index)
        activeIndex = activeIndex.coerceAtMost(tabs.lastIndex)
        render()
        onSwitchTab(tabs[activeIndex])
    }

    fun currentTabs(): List<File> = tabs.toList()

    fun render() {
        tabRow.removeAllViews()
        tabs.forEachIndexed { idx, file ->
            val active = idx == activeIndex
            val extRoot = android.os.Environment.getExternalStorageDirectory().absolutePath
            val labelText = when {
                file.absolutePath == extRoot -> "内部存储"
                else -> file.name.ifBlank { "存储" }
            }
            val chip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(5), px(8), px(5))
                background = ZArchiverTheme.rounded(
                    fill = if (active) palette.tabActiveBg else palette.tabInactiveBg,
                    radiusPx = px(8).toFloat(),
                    strokeColor = if (active) palette.accent else 0,
                    strokeWidthPx = if (active) px(1) else 0
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (activeIndex != idx) {
                        activeIndex = idx
                        render()
                        onSwitchTab(tabs[idx])
                    }
                }
            }
            val title = TextView(context).apply {
                text = labelText
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = px(110)
                setTextColor(
                    if (active) ZArchiverTheme.ensureReadableOn(palette.ink, palette.tabActiveBg)
                    else ZArchiverTheme.ensureReadableOn(palette.muted, palette.tabInactiveBg, preferMuted = true)
                )
                if (active) setTypeface(null, Typeface.BOLD)
            }
            chip.addView(title)
            if (tabs.size > 1) {
                val closeBtn = TextView(context).apply {
                    text = " ×"
                    textSize = 12f
                    setTextColor(
                        if (active) ZArchiverTheme.ensureReadableOn(palette.ink, palette.tabActiveBg)
                        else ZArchiverTheme.ensureReadableOn(palette.muted, palette.tabInactiveBg, preferMuted = true)
                    )
                    setPadding(px(4), 0, px(2), 0)
                    setOnClickListener { closeTab(idx) }
                }
                chip.addView(closeBtn)
            }
            tabRow.addView(chip, LinearLayout.LayoutParams(-2, px(30)).apply {
                rightMargin = px(5)
            })
        }
        if (tabs.size < maxTabs) {
            val addBtn = TextView(context).apply {
                text = "+"
                textSize = 15f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setTextColor(palette.accent)
                background = ZArchiverTheme.rounded(
                    fill = palette.tabInactiveBg,
                    radiusPx = px(8).toFloat(),
                    strokeColor = palette.accent,
                    strokeWidthPx = px(1)
                )
                setOnClickListener {
                    val cur = tabs.getOrNull(activeIndex) ?: initialDir
                    addTab(cur)
                }
            }
            tabRow.addView(addBtn, LinearLayout.LayoutParams(px(32), px(30)))
        }
    }
}
