package com.example.videostego

import android.app.AlertDialog
import android.content.ClipData

/** SHA-256 selection workflow UI; streaming/hash implementation lives in FileManagerFileMetrics. */
internal fun FileManagerActivity.calculateSelectedSha256() {
    val files = selected.filter { it.isFile && it.canRead() }.toList()
    if (files.isEmpty()) return toast("请先选择可读取的文件")
    runForegroundJob("正在计算 SHA-256", "${files.size} 个文件") { cancelled, progress ->
        val lines = ArrayList<String>()
        files.forEachIndexed { index, file ->
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
            progress(((index * 100) / files.size).coerceIn(1, 99), file.name)
            val hash = FileManagerFileMetrics.calculateSha256(file, cancelled = { cancelled.get() }) { total, expected ->
                if (expected > 0L) {
                    val pctFile = ((total.coerceAtMost(expected).toDouble() / expected.toDouble()) * 100.0).toInt()
                    val overall = ((index * 100) + pctFile) / files.size
                    progress(overall.coerceIn(1, 99), "${file.name} · $pctFile%")
                }
            }
            lines.add("${file.name}\n$hash")
        }
        progress(100, "完成")
        val message = lines.joinToString("\n\n")
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("SHA-256（${files.size}）")
                .setMessage(message)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制") { _, _ ->
                    (getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("sha256", message))
                    toast("已复制")
                }
                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@calculateSelectedSha256) }
        }
        "SHA-256 计算完成：${files.size} 个文件"
    }
    }

