package com.example.videostego

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

@androidx.media3.common.util.UnstableApi
internal fun FileManagerActivity.showHomeContentContent(
        shortcuts: List<Triple<String, String, File>>,
        favorites: List<File>,
        recent: List<File>
    ) {
        val activity = this
        val palette = com.example.videostego.ui.fm.FmDialogFactory.palette(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(16))
            background = panel(palette.surface, 18)
        }
        content.addView(TextView(this).apply {
            text = "文件空间"; textSize = 19f; setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(palette)); setPadding(0, 0, 0, dp(3))
        })
        content.addView(TextView(this).apply {
            text = "快速进入常用目录，或继续最近处理的文件"; textSize = 11.5f
            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(palette)); setPadding(0, 0, 0, dp(12))
        })
        fun section(title: String) {
            content.addView(TextView(this).apply {
                text = title; textSize = 12f; setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(palette)); setPadding(dp(1), dp(9), 0, dp(7))
            })
        }
        lateinit var homeDialog: AlertDialog
        fun tile(glyph: String, title: String, subtitle: String, click: () -> Unit): View {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(7), dp(8), dp(7)); background = panel(palette.surfaceRaised, 11)
                isClickable = true; isFocusable = true
                addView(TextView(activity).apply {
                    text = glyph; textSize = 20f; gravity = Gravity.CENTER
                    setTextColor(palette.accent); background = panel(palette.accentSoft, 9)
                }, LinearLayout.LayoutParams(dp(38), dp(38)))
                val labels = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(9), 0, 0, 0)
                    addView(TextView(activity).apply {
                        text = title; textSize = 12.5f; setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(palette)); maxLines = 1
                    })
                    addView(TextView(activity).apply {
                        text = subtitle; textSize = 9.5f; setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(palette)); maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    })
                }
                addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(activity).apply {
                    text = "›"; textSize = 20f; setTextColor(palette.muted)
                })
                setOnClickListener { homeDialog.dismiss(); click() }
            }
        }
        section("常用目录")
        shortcuts.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { (glyph, label, folder) ->
                row.addView(tile(glyph, label, folder.absolutePath) {
                    recordNavigationTrace("快捷目录点击", "shortcut=$label; folder=${navigationDiagnosticLabel(folder)}; from=${navigationDiagnosticLabel(current)}")
                    if (navigationEngine.jumpTo(folder)) { search.setText(""); loadDirectory() }
                    else toast("目标目录不在内部共享存储范围内")
                }, LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    leftMargin = dp(2); rightMargin = dp(4); bottomMargin = dp(5)
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, dp(58), 1f))
            content.addView(row)
        }
        if (favorites.isNotEmpty()) {
            section("收藏夹 · ${favorites.size}")
            favorites.take(5).forEach { folder ->
                content.addView(tile("☆", folder.name.ifBlank { "内部存储" }, folder.absolutePath) {
                    recordNavigationTrace("收藏目录点击", "folder=${navigationDiagnosticLabel(folder)}; from=${navigationDiagnosticLabel(current)}")
                    if (navigationEngine.jumpTo(folder)) { search.setText(""); loadDirectory() }
                    else toast("目标目录不在内部共享存储范围内")
                }, LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(5) })
            }
            if (favorites.size > 5) content.addView(action("查看全部收藏夹", 12) { homeDialog.dismiss(); showFavorites() })
        }
        if (recent.isNotEmpty()) {
            section("最近访问")
            recent.take(4).forEach { file ->
                content.addView(tile("◷", file.name, file.parent.orEmpty()) {
                    recordNavigationTrace("最近目录点击", "item=${navigationDiagnosticLabel(file)}; directory=${file.isDirectory}; from=${navigationDiagnosticLabel(current)}")
                    if (file.isDirectory) {
                        if (navigationEngine.jumpTo(file)) { search.setText(""); loadDirectory() }
                        else toast("目标目录不在内部共享存储范围内")
                    }
                    else openFile(file)
                }, LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(5) })
            }
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(content) }
        homeDialog = AlertDialog.Builder(this).setView(scroll).setNegativeButton("关闭", null).create()
        homeDialog.setOnShowListener {
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(homeDialog, this)
            homeDialog.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                setLayout((resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(280)),
                    (resources.displayMetrics.heightPixels * 0.78f).toInt())
                setGravity(Gravity.BOTTOM)
            }
        }
        homeDialog.show()
        homeDialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout((resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(280)),
                (resources.displayMetrics.heightPixels * 0.78f).toInt())
            setGravity(Gravity.BOTTOM)
        }
    }
