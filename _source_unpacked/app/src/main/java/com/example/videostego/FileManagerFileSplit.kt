package com.example.videostego

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText

/** Ordinary reversible file split/join actions exposed from the file context menu. */
internal fun FileManagerActivity.showFileSplitDialog(file: java.io.File) {
    if (!file.isFile || !file.canRead()) return toast("只能拆分可读取的普通文件")
    val labels = arrayOf("100 MiB（便于传输）", "500 MiB", "1 GiB", "2 GiB（较大分卷）")
    val sizes = longArrayOf(100L shl 20, 500L shl 20, 1L shl 30, 2L shl 30)
    val dialog = AlertDialog.Builder(this)
        .setTitle("拆分大文件")
        .setMessage("源文件不会被删除或修改。程序会生成 .part 分卷和 SHA-256 清单，合并时自动校验完整性。")
        .setItems(labels) { _, which ->
            val chunkSize = sizes[which]
            runForegroundJob("拆分文件", "准备拆分 ${file.name}") { cancelled, progress ->
                val result = FileChunkOperations.split(file, chunkSize, { cancelled.get() }) { percent, detail ->
                    progress(percent, detail)
                }
                "拆分完成：${result.partCount} 个分卷，${formatSize(result.byteCount)}；清单 ${result.output.name}"
            }
        }
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this) }
    dialog.show()
}

internal fun FileManagerActivity.showFileMergeDialog(manifest: java.io.File) {
    if (!manifest.isFile || !manifest.name.endsWith(".parts.json", true)) return toast("请选择 .parts.json 分卷清单")
    val originalName = FileChunkOperations.originalNameOfManifest(manifest)
        ?: return toast("分卷清单损坏或版本不受支持")
    // Splitting deliberately keeps the source file. Avoid a default merge target that
    // would collide with that preserved original and make the first merge attempt fail.
    var suggestedName = originalName
    var suffix = 0
    while (java.io.File(manifest.parentFile, suggestedName).exists() && suffix < 100_000) {
        suffix++
        suggestedName = if (suffix == 1) "$originalName.restored" else "$originalName.restored_$suffix"
    }
    val nameInput = EditText(this).apply {
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT
        setText(suggestedName)
        setSelection(text.length)
        hint = "合并后的文件名"
    }
    val wrap = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(4))
        addView(nameInput, android.widget.LinearLayout.LayoutParams(-1, -2))
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle("合并文件分卷")
        .setMessage("将按清单顺序合并，并校验总大小与 SHA-256。现有文件不会被覆盖。")
        .setView(wrap)
        .setPositiveButton("开始合并", null)
        .setNegativeButton("取消", null)
        .create()
    dialog.setOnShowListener {
        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val outputName = nameInput.text?.toString().orEmpty().trim()
            if (outputName.isBlank() || outputName.contains('/') || outputName.contains('\\')) {
                nameInput.error = "请输入有效的文件名"
                return@setOnClickListener
            }
            dialog.dismiss()
            runForegroundJob("合并文件分卷", "正在检查 ${manifest.name}") { cancelled, progress ->
                val result = FileChunkOperations.merge(manifest, outputName, { cancelled.get() }) { percent, detail ->
                    progress(percent, detail)
                }
                "合并完成：${result.output.name} · ${formatSize(result.byteCount)} · SHA-256 校验通过"
            }
        }
    }
    dialog.show()
}
