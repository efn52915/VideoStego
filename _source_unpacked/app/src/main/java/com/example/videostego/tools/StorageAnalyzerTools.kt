package com.example.videostego.tools

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import com.example.videostego.PersistentFileTaskSpec
import com.example.videostego.PersistentFileTaskWorker
import java.security.MessageDigest
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * ZArchiver Pro 级存储分析与维护工具箱：
 * - 大文件排行
 * - 重复文件扫描（按大小 -> 首尾指纹 -> SHA-256 三级极速过滤）
 * - 空文件夹扫描与一键清理
 * - APK 包信息快速预览（无新增依赖）
 */
internal object StorageAnalyzerTools {
    private const val MAX_TREE_SCAN_ENTRIES = 300_000

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    fun showAnalyzerMenu(
        activity: Activity,
        currentDir: File,
        onJumpToFile: (File) -> Unit,
        onRefresh: () -> Unit
    ) {
        val options = arrayOf(
            "大文件排行（当前目录及子目录 Top 30）",
            "重复文件扫描（三级极速 SHA-256 比对）",
            "空文件夹扫描与一键清理"
        )
        AlertDialog.Builder(activity)
            .setTitle("存储分析与清理 · ${currentDir.name.ifBlank { "存储" }}")
            .setItems(options) { _, i ->
                when (i) {
                    0 -> scanLargeFiles(activity, currentDir, onJumpToFile)
                    1 -> scanDuplicateFiles(activity, currentDir, onJumpToFile, onRefresh)
                    2 -> scanEmptyFolders(activity, currentDir, onRefresh)
                }
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
    }

    private data class TreeScanResult(
        val files: List<File>,
        val emptyDirectories: List<File>,
        val inaccessiblePaths: List<String>,
        val inaccessibleCount: Int,
        val visitedEntries: Int,
        val totalFiles: Long,
        val truncated: Boolean,
        val cancelled: Boolean
    ) {
        // Count is authoritative: the sample list is deliberately capped at 100 paths.
        val complete: Boolean get() = inaccessibleCount == 0 && !truncated && !cancelled
        fun statusText(): String = when {
            cancelled -> "扫描已取消；以下结果仅包含取消前已检查的内容。"
            truncated -> "扫描达到安全上限（300,000 项）；以下结果仅供参考，请缩小目录范围后重试。"
            inaccessibleCount > 0 -> "部分扫描：${inaccessibleCount} 个目录/路径无法读取，结果不代表完整范围。"
            else -> "扫描完成：已检查 $visitedEntries 个项目。"
        }
    }

    /**
     * A single conservative walker shared by all storage-analysis scans.
     * It does not follow symbolic links, reports unreadable directories instead of
     * silently treating them as empty, and checks cancellation between entries.
     */
    private fun scanTree(root: File, cancelled: AtomicBoolean, maxFiles: Int? = null): TreeScanResult {
        // Large-file ranking keeps only a bounded min-heap; duplicate scanning still
        // requests the complete file list because every candidate must be compared.
        val files = ArrayList<File>()
        val largestFiles = if (maxFiles != null && maxFiles > 0)
            java.util.PriorityQueue<File>(maxFiles, compareBy<File> { it.length() }) else null
        var totalFiles = 0L
        fun collectFile(file: File) {
            totalFiles++
            val heap = largestFiles
            if (heap == null) {
                files.add(file)
            } else if (heap.size < maxFiles!!) {
                heap.add(file)
            } else if (file.length() > (heap.peek()?.length() ?: Long.MIN_VALUE)) {
                heap.poll()
                heap.add(file)
            }
        }
        val emptyDirs = ArrayList<File>()
        val inaccessible = ArrayList<String>()
        var inaccessibleCount = 0
        fun recordInaccessible(file: File) {
            inaccessibleCount++
            if (inaccessible.size < 100) inaccessible.add(file.absolutePath)
        }
        if (runCatching { Files.isSymbolicLink(root.toPath()) }.getOrDefault(false)) {
            return TreeScanResult(emptyList(), emptyList(), listOf(root.absolutePath), 1, 0, 0L, false, false)
        }
        val pending = ArrayDeque<File>()
        val visitedCanonical = HashSet<String>()
        var visited = 0
        var truncated = false
        val rootCanonical = runCatching { root.canonicalFile }.getOrElse {
            return TreeScanResult(emptyList(), emptyList(), listOf(root.absolutePath), 1, 0, 0L, false, false)
        }
        if (!rootCanonical.exists() || !rootCanonical.isDirectory || !rootCanonical.canRead()) {
            return TreeScanResult(emptyList(), emptyList(), listOf(root.absolutePath), 1, 0, 0L, false, false)
        }
        pending.add(rootCanonical)
        while (pending.isNotEmpty()) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) break
            val dir = pending.removeLast()
            val canonical = try {
                dir.canonicalPath
            } catch (_: Exception) {
                recordInaccessible(dir)
                continue
            }
            if (!visitedCanonical.add(canonical)) continue
            if (runCatching { Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false)) continue
            if (!dir.canRead()) {
                recordInaccessible(dir)
                continue
            }
            var childCount = 0
            try {
                Files.newDirectoryStream(dir.toPath()).use { children ->
                    for (entry in children) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) break
                        if (visited >= MAX_TREE_SCAN_ENTRIES) {
                            truncated = true
                            break
                        }
                        childCount++
                        visited++
                        val child = entry.toFile()
                        if (runCatching { Files.isSymbolicLink(entry) }.getOrDefault(false)) continue
                        when {
                            child.isDirectory -> pending.add(child)
                            child.isFile -> collectFile(child)
                            !child.exists() -> recordInaccessible(child)
                        }
                    }
                }
            } catch (_: Exception) {
                recordInaccessible(dir)
                continue
            }
            if (truncated) {
                recordInaccessible(dir)
                break
            }
            visited++
            if (childCount == 0 && dir != rootCanonical) emptyDirs.add(dir)
        }
        if (largestFiles != null) files.addAll(largestFiles)
        return TreeScanResult(files, emptyDirs, inaccessible.distinct(), inaccessibleCount, visited, totalFiles,
            truncated, cancelled.get() || Thread.currentThread().isInterrupted)
    }

    fun scanLargeFiles(activity: Activity, rootDir: File, onJumpToFile: (File) -> Unit) {
        val cancelled = AtomicBoolean(false)
        val status = AlertDialog.Builder(activity)
            .setTitle("扫描大文件中...")
            .setMessage("正在遍历 ${rootDir.absolutePath}")
            .setCancelable(false)
            .setNegativeButton("取消扫描") { _, _ -> cancelled.set(true) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        thread(name = "fm-large-files") {
            val result = scanTree(rootDir, cancelled, maxFiles = 30)
            val top = result.files.sortedByDescending { it.length() }
            activity.runOnUiThread {
                if (status.isShowing) status.dismiss()
                if (top.isEmpty()) {
                    Toast.makeText(activity, if (result.complete) "未找到文件" else result.statusText(), Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val labels = top.map {
                    "${it.name}\n${Formatter.formatFileSize(activity, it.length())} · ${it.parentFile?.name.orEmpty()}"
                }.toTypedArray()
                AlertDialog.Builder(activity)
                    .setTitle("大文件排行（${if (result.complete) "共" else "已检查"} ${result.totalFiles} 个文件，展示 Top ${top.size}）")
                    .setItems(labels) { _, idx -> onJumpToFile(top[idx]) }
                    .setMessage(result.statusText() + if (result.inaccessibleCount > 0) "\n示例：\n${result.inaccessiblePaths.take(5).joinToString("\n")}" else "")
                    .setNegativeButton("关闭", null)
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
            }
        }
    }

    fun scanDuplicateFiles(
        activity: Activity,
        rootDir: File,
        onJumpToFile: (File) -> Unit,
        onRefresh: () -> Unit
    ) {
        val cancelled = AtomicBoolean(false)
        val status = AlertDialog.Builder(activity)
            .setTitle("扫描重复文件中...")
            .setMessage("正在按文件大小与 SHA-256 指纹分析...")
            .setCancelable(false)
            .setNegativeButton("取消扫描") { _, _ -> cancelled.set(true) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        thread(name = "fm-dup-files") {
            try {
                val result = scanTree(rootDir, cancelled)
                val bySize = result.files.asSequence().filter { it.length() > 0L }
                    .groupBy { it.length() }
                val groups = mutableListOf<List<File>>()
                for (candidates in bySize.values) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted) break
                    if (candidates.size < 2) continue
                    val byQuick = candidates.groupBy { quickEdgeFingerprint(it) }
                    for (qList in byQuick.values) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) break
                        if (qList.size < 2) continue
                        val byFull = qList.groupBy { fullSha256(it, cancelled) }
                        for ((hash, dupList) in byFull) {
                            if (hash.isNotEmpty() && dupList.size >= 2) groups.add(dupList)
                        }
                    }
                }
                val finalResult = result.copy(cancelled = result.cancelled || cancelled.get() || Thread.currentThread().isInterrupted)
                val reclaimable = groups.sumOf { g -> (g.size - 1) * g.first().length() }
                activity.runOnUiThread {
                    if (status.isShowing) status.dismiss()
                    if (groups.isEmpty()) {
                        Toast.makeText(activity, if (finalResult.complete) "未发现重复文件" else finalResult.statusText(), Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val labels = groups.take(50).mapIndexed { i, g ->
                        "组 ${i + 1}：${g.first().name} ×${g.size}（可省 ${Formatter.formatFileSize(activity, (g.size - 1) * g.first().length())}）"
                    }.toTypedArray()
                    AlertDialog.Builder(activity)
                        .setTitle("${if (finalResult.complete) "发现" else "已发现"} ${groups.size} 组重复（可释放 ${Formatter.formatFileSize(activity, reclaimable)}）")
                        .setMessage(finalResult.statusText() + if (finalResult.inaccessibleCount > 0) "\n示例：\n${finalResult.inaccessiblePaths.take(5).joinToString("\n")}" else "")
                        .setItems(labels) { _, idx ->
                            val g = groups[idx]
                            AlertDialog.Builder(activity)
                                .setTitle("定位重复文件")
                                .setItems(g.map { it.absolutePath }.toTypedArray()) { _, j -> onJumpToFile(g[j]) }
                                .setPositiveButton("保留首项并加入删除队列") { _, _ ->
                                    val victims = g.drop(1).filter { it.exists() }
                                    if (victims.isEmpty()) {
                                        Toast.makeText(activity, "重复副本已不存在", Toast.LENGTH_SHORT).show()
                                        onRefresh()
                                    } else {
                                        runCatching {
                                            PersistentFileTaskWorker.enqueueBatch(activity.applicationContext,
                                                victims.map { PersistentFileTaskSpec(PersistentFileTaskWorker.OP_DELETE, it) })
                                        }.onSuccess {
                                            Toast.makeText(activity, "已将 ${victims.size} 个副本加入安全删除队列；完成状态请在任务中心查看", Toast.LENGTH_LONG).show()
                                            onRefresh()
                                        }.onFailure { error ->
                                            Toast.makeText(activity, "加入删除队列失败：${error.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                                .setNegativeButton("取消", null)
                                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                        }
                        .setNegativeButton("关闭", null)
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (status.isShowing) status.dismiss()
                    Toast.makeText(activity, "扫描失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun scanEmptyFolders(activity: Activity, rootDir: File, onRefresh: () -> Unit) {
        val cancelled = AtomicBoolean(false)
        val status = AlertDialog.Builder(activity)
            .setTitle("扫描空文件夹中...")
            .setMessage("正在检查目录内容...")
            .setCancelable(false)
            .setNegativeButton("取消扫描") { _, _ -> cancelled.set(true) }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        thread(name = "fm-empty-dirs") {
            val result = scanTree(rootDir, cancelled)
            val emptyDirs = result.emptyDirectories
            activity.runOnUiThread {
                if (status.isShowing) status.dismiss()
                if (emptyDirs.isEmpty()) {
                    Toast.makeText(activity, if (result.complete) "当前目录没有空文件夹" else result.statusText(), Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(activity)
                    .setTitle("${if (result.complete) "发现" else "已发现"} ${emptyDirs.size} 个空文件夹")
                    .setMessage(
                        emptyDirs.take(15).joinToString("\n") { it.absolutePath } +
                            (if (emptyDirs.size > 15) "\n..." else "") +
                            "\n\n" + result.statusText() +
                            (if (result.inaccessibleCount > 0) "\n示例：\n${result.inaccessiblePaths.take(5).joinToString("\n")}" else "")
                    )
                    .setPositiveButton("加入安全清理队列") { _, _ ->
                        val candidates = emptyDirs.filter { it.exists() && it.isDirectory }
                        if (candidates.isEmpty()) {
                            Toast.makeText(activity, "空文件夹已不存在", Toast.LENGTH_SHORT).show()
                            onRefresh()
                        } else {
                            runCatching {
                                PersistentFileTaskWorker.enqueueBatch(activity.applicationContext,
                                    candidates.map { PersistentFileTaskSpec(PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR, it) })
                            }.onSuccess {
                                Toast.makeText(activity, "已将 ${candidates.size} 个空文件夹加入安全清理队列；请在任务中心查看结果", Toast.LENGTH_LONG).show()
                                onRefresh()
                            }.onFailure { error ->
                                Toast.makeText(activity, "加入清理队列失败：${error.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun showApkInfoDialog(activity: Activity, apkFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        val cancelled = AtomicBoolean(false)
        val progress = ProgressDialog(activity).apply {
            setMessage("正在后台解析 APK 信息…")
            setCancelable(true)
            setOnCancelListener { cancelled.set(true) }
            show()
        }
        thread(name = "apk-info-reader") {
            val result = runCatching {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    throw java.util.concurrent.CancellationException("APK 信息读取已取消")
                }
                if (!apkFile.isFile || !apkFile.canRead()) throw java.io.IOException("APK 文件不可读或已不存在")
                val pm = activity.packageManager
                val info = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0))
                } else {
                    pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
                } ?: throw IllegalArgumentException("无法解析 APK 信息（文件可能已损坏或非标准 APK）")
                val appInfo = info.applicationInfo
                appInfo?.sourceDir = apkFile.absolutePath
                appInfo?.publicSourceDir = apkFile.absolutePath
                val appName = appInfo?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() }
                    ?: apkFile.nameWithoutExtension
                val verCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                val minSdk = if (Build.VERSION.SDK_INT >= 24) appInfo?.minSdkVersion?.toString() ?: "-" else "-"
                val targetSdk = appInfo?.targetSdkVersion?.toString() ?: "-"
                """
                    应用名称：$appName
                    包名：${info.packageName}
                    版本：${info.versionName ?: "-"} ($verCode)
                    SDK：min $minSdk / target $targetSdk
                    大小：${Formatter.formatFileSize(activity.applicationContext, apkFile.length())}
                    路径：${apkFile.absolutePath}
                """.trimIndent()
            }
            activity.runOnUiThread {
                runCatching { if (progress.isShowing) progress.dismiss() }
                if (cancelled.get() || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess { body ->
                    val tv = TextView(activity).apply {
                        text = body
                        textSize = 13.5f
                        setTextIsSelectable(true)
                        setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 12))
                    }
                    AlertDialog.Builder(activity)
                        .setTitle("APK 安装包信息")
                        .setView(ScrollView(activity).apply { addView(tv) })
                        .setPositiveButton("关闭", null)
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                }.onFailure { error ->
                    if (error !is java.util.concurrent.CancellationException) {
                        Toast.makeText(activity, "解析 APK 失败：${error.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun quickEdgeFingerprint(file: File): String = runCatching {
        val len = file.length()
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(64 * 1024)
        RandomAccessFile(file, "r").use { raf ->
            val n1 = raf.read(chunk)
            if (n1 > 0) digest.update(chunk, 0, n1)
            if (len > chunk.size) {
                raf.seek((len - chunk.size).coerceAtLeast(0L))
                val n2 = raf.read(chunk)
                if (n2 > 0) digest.update(chunk, 0, n2)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private fun fullSha256(file: File, cancelled: AtomicBoolean): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(512 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) return ""
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
