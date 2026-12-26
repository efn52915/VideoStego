package com.example.videostego

import android.app.AlertDialog
import android.widget.EditText
import java.io.File

internal fun FileManagerActivity.startArchiveIntegrityTask(file: File, format: String, password: CharArray? = null) {
        val title = when (format) {
            PersistentFileTaskWorker.FORMAT_ZIP -> "ZIP 完整性测试"
            PersistentFileTaskWorker.FORMAT_RAR -> "RAR 完整性测试"
            PersistentFileTaskWorker.FORMAT_7Z -> "7Z 完整性测试"
            else -> "TAR 完整性测试"
        }
        runForegroundJob(title, file.name) { cancelled, progress ->
            try {
                progress(1, "开始测试：${file.name}")
                val message = when (format) {
                    PersistentFileTaskWorker.FORMAT_ZIP -> {
                        val r = com.example.videostego.archive.Zip4jArchiveReader.test(file, password) { checked, total, bytes, name ->
                            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                            val pct = if (total > 0) ((checked * 100) / total).coerceIn(1, 99) else 1
                            progress(pct, "$name · ${formatSize(bytes)}")
                        }
                        "条目：${r.entryCount}\n读取：${formatSize(r.bytesRead)}"
                    }
                    PersistentFileTaskWorker.FORMAT_RAR -> {
                        val r = com.example.videostego.archive.RarIntegrityTester.test(file, password ?: CharArray(0)) { checked, total, bytes, name ->
                            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                            val pct = if (total > 0) ((checked * 100) / total).coerceIn(1, 99) else 1
                            progress(pct, "$name · ${formatSize(bytes)}")
                        }
                        "条目：${r.entryCount}\n读取：${formatSize(r.bytesRead)}"
                    }
                    PersistentFileTaskWorker.FORMAT_7Z -> {
                        val r = com.example.videostego.archive.SevenZipIntegrityTester.test(file, password ?: CharArray(0)) { checked, total, bytes, name ->
                            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                            val pct = if (total > 0) ((checked * 100) / total).coerceIn(1, 99) else 1
                            progress(pct, "$name · ${formatSize(bytes)}")
                        }
                        "条目：${r.entryCount}\n读取：${formatSize(r.bytesRead)}"
                    }
                    else -> {
                        val r = com.example.videostego.archive.TarIntegrityTester.test(file, onProgress = { count, bytes, name ->
                            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
                            progress(0, "$name · ${formatSize(bytes)}")
                        })
                        "条目：${r.entryCount}\n读取：${formatSize(r.bytesRead)}"
                    }
                }
                progress(100, "测试通过")
                runOnUiThread {
                    AlertDialog.Builder(this).setTitle("${title}通过")
                        .setMessage(message)
                        .setPositiveButton("确定", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@startArchiveIntegrityTask) }
                }
                "${title}通过"
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    /** Reads every ZIP entry through Zip4j so AES and standard split archives are validated too. */
internal fun FileManagerActivity.testZipIntegrity(file: File) {
        withZipPassword(file) { password -> testZipIntegrityWithPassword(file, password) }
    }

internal fun FileManagerActivity.testZipIntegrityWithPassword(file: File, password: CharArray?) {
        startArchiveIntegrityTask(file, PersistentFileTaskWorker.FORMAT_ZIP, password)
    }

internal fun FileManagerActivity.promptRarPasswordAndTest(file: File) {
    val activity = this
        val input = EditText(this).apply { setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity))); setHintTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity))); 
            hint = "无密码请留空"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle("RAR 完整性测试")
            .setMessage("将完整读取所有条目并验证解压数据；加密压缩包请输入密码。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始测试") { _, _ -> testRarIntegrity(file, input.text.toString()) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
    }

internal fun FileManagerActivity.testRarIntegrity(file: File, password: String) {
        startArchiveIntegrityTask(file, PersistentFileTaskWorker.FORMAT_RAR, password.toCharArray())
    }

internal fun FileManagerActivity.testTarIntegrity(file: File) {
        startArchiveIntegrityTask(file, PersistentFileTaskWorker.FORMAT_TAR)
    }

internal fun FileManagerActivity.testSevenZipIntegrity(file: File, password: String) {
        startArchiveIntegrityTask(file, PersistentFileTaskWorker.FORMAT_7Z, password.toCharArray())
    }

