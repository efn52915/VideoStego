package com.example.videostego.ui.fm

import android.content.Context
import android.graphics.Typeface
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * 可横向滚动、逐级点击跳转的面包屑路径栏。
 */
internal class BreadcrumbBarController(
    private val context: Context,
    private val palette: ZArchiverPalette,
    private val onNavigate: (File) -> Unit,
    private val onLongClickPath: () -> Unit
) {
    private val dp = context.resources.displayMetrics.density
    private fun px(v: Int): Int = (v * dp + 0.5f).toInt()

    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(px(2), 0, px(6), 0)
    }

    val view: HorizontalScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        addView(row, LinearLayout.LayoutParams(-2, -1))
    }

    fun update(dir: File) {
        row.removeAllViews()
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        val abs = dir.absolutePath
        val segments = mutableListOf<Pair<String, File>>()
        if (abs.startsWith(extRoot)) {
            segments += "内部存储" to File(extRoot)
            val rest = abs.removePrefix(extRoot).trim('/')
            if (rest.isNotEmpty()) {
                var acc = File(extRoot)
                for (part in rest.split('/')) {
                    if (part.isBlank()) continue
                    acc = File(acc, part)
                    segments += part to acc
                }
            }
        } else {
            val rootFile = File("/")
            segments += "/" to rootFile
            var acc = rootFile
            for (part in abs.trim('/').split('/')) {
                if (part.isBlank()) continue
                acc = File(acc, part)
                segments += part to acc
            }
        }

        segments.forEachIndexed { idx, (label, target) ->
            val isLast = idx == segments.lastIndex
            if (idx > 0) {
                row.addView(TextView(context).apply {
                    text = "›"
                    textSize = 14f
                    setTextColor(palette.muted)
                    setPadding(px(3), 0, px(3), 0)
                })
            }
            val pill = TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(if (isLast) palette.accent else palette.ink)
                if (isLast) setTypeface(null, Typeface.BOLD)
                setPadding(px(6), px(4), px(6), px(4))
                background = if (isLast) {
                    ZArchiverTheme.rounded(palette.accentSoft, px(6).toFloat())
                } else null
                isClickable = true
                isFocusable = true
                setOnClickListener { onNavigate(target) }
                setOnLongClickListener { onLongClickPath(); true }
            }
            row.addView(pill, LinearLayout.LayoutParams(-2, -2))
        }
        view.post { view.fullScroll(View.FOCUS_RIGHT) }
    }
}
