package com.example.videostego

import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Date

/** Properties workflow UI kept separate from the main file-manager Activity. */
internal fun FileManagerActivity.showProperties() {
    val selectionSnapshot = (if (selected.isEmpty()) listOf(current) else selected.toList())
    if (selectionSnapshot.isEmpty()) return toast("没有可统计的项目")
    runForegroundJob("正在统计属性", "正在整理 ${selectionSnapshot.size} 项…", clearSelectionOnFinish = false) { cancelled, progress ->
        val files = FileManagerSelectionOperations.topLevelSelectedFiles(
            selectionSnapshot,
            cancelled = { cancelled.get() },
            onProgress = { processed, total -> progress(0, "正在整理所选项目：$processed/$total") }
        )
        if (files.isEmpty()) throw java.io.IOException("没有可统计的有效项目")
        val lines = ArrayList<String>(files.size)
        files.forEachIndexed { index, file ->
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException("已取消")
            progress(((index * 100) / files.size).coerceIn(1, 99), "统计 ${file.name}")
            val restricted = com.example.videostego.storage.PrivilegedStorageBridge.isRestrictedAndroidPath(file.absolutePath)
            // This workflow runs in the background. A missing list-cache entry must
            // not turn a real file into an unknown/non-regular file in Properties.
            val cached = metadataForBinding(file)
            val meta = if (!restricted) {
                FileRowMetadata(file.isDirectory, file.isFile, file.length(), file.lastModified())
            } else cached
            val isDir = if (restricted) meta.isDirectory else file.isDirectory
            val isRegFile = if (restricted) meta.isRegularFile else file.isFile
            var incompleteNote = ""
            val size = if (restricted) {
                if (isDir) {
                    val measured = com.example.videostego.storage.PrivilegedStorageBridge.computeDirectorySize(file.absolutePath)
                    if (measured == null) incompleteNote = "\n统计状态：受限路径未能完整读取，当前大小仅供参考"
                    measured ?: 0L
                } else meta.length
            } else if (isDir) {
                val measured = FileManagerFileMetrics.measureDirectoryBytesPartial(file) { visited, bytes ->
                    progress(1, "统计 ${file.name}：已检查 $visited 项，${formatSize(bytes)}")
                }
                if (!measured.complete) {
                    incompleteNote = "\n统计状态：不完整（${measured.reason ?: "扫描未完成"}），已检查 ${measured.visitedEntries} 项"
                }
                measured.bytes
            } else meta.length
            val modifiedMs = if (restricted && meta.modified > 0L) meta.modified else file.lastModified()
            val fsType = runCatching { java.nio.file.Files.getFileStore(file.toPath()).type() }.getOrDefault("未知")
            val permission = if (restricted) "Shizuku 受限路径" else "${if (file.canRead()) "r" else "-"}${if (file.canWrite()) "w" else "-"}${if (file.canExecute()) "x" else "-"}"
            val hashState = if (isRegFile && !restricted) "未计算（可按需计算校验值）" else if (restricted) "受限路径跳过实时哈希" else "目录不计算"
            val baseDetails = "${file.name}\n\n一般信息\n类型：${fileKind(file, isDir)}\n大小：${formatSize(size)}\n精确大小：$size B\n最后修改：${Date(modifiedMs)}\n权限：$permission\n文件系统路径：${file.absolutePath}\n文件系统类型：$fsType\nMD5：$hashState$incompleteNote"
            val videoCandidate = isVideo(file) || file.extension.equals("mp4", true) ||
                android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(java.util.Locale.ROOT))?.startsWith("video/") == true
            val mediaDetails = if (isRegFile && !restricted && videoCandidate) {
                FileManagerVideoMetadataReader.read(file, this::formatSize)
            } else null
            lines.add(if (mediaDetails.isNullOrBlank()) { if (isRegFile && videoCandidate) "$baseDetails\n\n视频信息\n无法读取媒体元数据" else baseDetails } else "$baseDetails\n\n视频信息\n$mediaDetails")
        }
        progress(100, "完成")
        val message = lines.joinToString("\n\n")
        runOnUiThread {
            val dialogPalette = com.example.videostego.ui.fm.FmDialogFactory.palette(this)
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(14))
            }
            lines.forEachIndexed { index, detail ->
                val sections = detail.split("\n\n")
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = com.example.videostego.ui.fm.ZArchiverTheme.panel(
                        dialogPalette.surfaceRaised, 12f, dialogPalette.divider, dp(1)
                    )
                }
                card.addView(TextView(this).apply {
                    text = sections.firstOrNull()?.lineSequence()?.firstOrNull().orEmpty()
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(dialogPalette))
                    setPadding(0, 0, 0, dp(8))
                })
                sections.drop(1).forEach { section ->
                    val heading = section.substringBefore('\n')
                    val body = section.substringAfter('\n', "")
                    if (heading.isNotBlank()) {
                        card.addView(TextView(this).apply {
                            text = heading
                            textSize = 12f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(dialogPalette))
                            setPadding(0, dp(5), 0, dp(3))
                        })
                    }
                    if (body.isNotBlank()) {
                        card.addView(TextView(this).apply {
                            text = body
                            textSize = 13f
                            setTextColor(com.example.videostego.ui.fm.FmDialogFactory.bodyColor(dialogPalette))
                            setTextIsSelectable(true)
                            setLineSpacing(dp(2).toFloat(), 1.02f)
                        })
                    }
                }
                content.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = dp(10)
                })
            }
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                addView(content, ViewGroup.LayoutParams(-1, -2))
            }
            val builder = AlertDialog.Builder(this)
                .setCustomTitle(com.example.videostego.ui.fm.FmDialogFactory.themedHeader(this, "文件信息"))
                .setView(scroll)
                .setNegativeButton("复制") { _, _ ->
                    val clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboardManager.setPrimaryClip(ClipData.newPlainText("文件属性", message))
                    toast("属性信息已复制")
                }
            if (files.size == 1 && files.single().isFile) {
                builder.setPositiveButton("校验值") { _, _ ->
                    com.example.videostego.ui.fm.ArchiveProDialog.showMultiHashDialog(this, files.single())
                }
                if (files.single().extension.equals("apk", true)) {
                    builder.setNeutralButton("APK 信息") { _, _ ->
                        com.example.videostego.tools.StorageAnalyzerTools.showApkInfoDialog(this, files.single())
                    }
                }
            } else builder.setPositiveButton("确定", null)
            val infoDialog = builder.create()
            infoDialog.setOnShowListener {
                com.example.videostego.ui.fm.FmDialogFactory.applyTheme(infoDialog, this)
            }
            infoDialog.show()
        }
        "属性统计完成：${files.size} 项"
    }
    }


