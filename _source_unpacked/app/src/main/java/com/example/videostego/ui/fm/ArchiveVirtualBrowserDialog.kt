package com.example.videostego.ui.fm

import java.util.Locale

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * ZArchiver Pro 级统一压缩包虚拟浏览器：
 * - 支持 ZIP / 7z / TAR / GZ / BZ2 / XZ / RAR 统一浏览界面
 * - 包内目录逐级进入、面包屑路径、返回上级
 * - 防抖过滤搜索、排序切换（名称 / 大小 / 类型，正反序）
 * - 多选复选框 + 批处理操作（提取选中 / 管理 / 全部解压 / 全选 / 配置）
 */
internal object ArchiveVirtualBrowserDialog {

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    fun show(
        activity: Activity,
        session: ArchiveBrowseSession,
        onPreviewFile: ((String) -> Unit)? = null,
        onExtractSelected: (List<String>) -> Unit,
        onDeleteSelected: ((List<String>) -> Unit)? = null,
        onAddFiles: (() -> Unit)? = null,
        onManageSelected: ((List<String>) -> Unit)? = null,
        onExtractAll: (() -> Unit)? = null,
        onConfigure: (() -> Unit)? = null,
        onUseAsPayload: ((List<String>) -> Unit)? = null
    ) {
        val palette = ZArchiverTheme.current(activity)
        var currentPath = ""
        var currentQuery = ""
        var sortField = ArchiveSortField.NAME
        var sortAsc = true
        val selectedPaths = LinkedHashSet<String>()
        var displayed = emptyList<VirtualArchiveEntry>()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.canvas)
            setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 6))
        }

        // Header info + controls
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6))
            background = ZArchiverTheme.rounded(palette.toolbar, dp(activity, 8).toFloat())
        }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleView = TextView(activity).apply {
            text = "${session.formatLabel} · ${session.archiveName}"
            textSize = 14f
            maxLines = Int.MAX_VALUE
            isSingleLine = false
            ellipsize = null
            setTypeface(null, Typeface.BOLD)
            setTextColor(ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbar))
        }
        val metaView = TextView(activity).apply {
            text = "${session.totalFiles} 个文件 · ${Formatter.formatFileSize(activity, session.totalBytes)}"
            textSize = 11f
            setTextColor(ZArchiverTheme.ensureReadableOn(palette.muted, palette.toolbar, preferMuted = true))
        }
        titleCol.addView(titleView)
        titleCol.addView(metaView)
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        val sortBtn = TextView(activity).apply {
            text = "排序"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbar))
            background = ZArchiverTheme.rounded(palette.toolbarAlt, dp(activity, 6).toFloat())
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
        }
        header.addView(sortBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // Path & Up row
        val pathRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
            background = ZArchiverTheme.rounded(palette.surface, dp(activity, 8).toFloat())
        }
        val upBtn = TextView(activity).apply {
            text = "↑ 上级"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.accent)
            setPadding(dp(activity, 6), dp(activity, 4), dp(activity, 8), dp(activity, 4))
        }
        val pathLabel = TextView(activity).apply {
            text = "/"
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setTextColor(palette.ink)
        }
        pathRow.addView(upBtn)
        pathRow.addView(pathLabel, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(pathRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 6) })

        // Search input
        val search = EditText(activity).apply {
            hint = "在压缩包内搜索文件名..."
            textSize = 12.5f
            isSingleLine = true
            setTextColor(palette.ink)
            setHintTextColor(palette.muted)
            background = ZArchiverTheme.rounded(palette.surface, dp(activity, 8).toFloat(), palette.divider, dp(activity, 1))
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
        }
        root.addView(search, LinearLayout.LayoutParams(-1, dp(activity, 38)).apply { topMargin = dp(activity, 6) })

        // Entry RecyclerView
        val recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            setBackgroundColor(palette.canvas)
            clipToPadding = false
            setPadding(0, 0, 0, dp(activity, 6))
        }
        // The browser dialog has fixed header/action controls but a flexible entry viewport.
        // A fixed 360dp list clipped the bottom actions on short screens and in landscape.
        root.addView(recycler, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(activity, 6) })

        // Bottom action strip
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), dp(activity, 6), dp(activity, 4), dp(activity, 2))
        }
        fun barBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(fg)
            background = ZArchiverTheme.rounded(bg, dp(activity, 7).toFloat())
            setPadding(dp(activity, 6), dp(activity, 8), dp(activity, 6), dp(activity, 8))
            setOnClickListener { onClick() }
        }

        lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
        val refreshHandler = Handler(Looper.getMainLooper())
        val refreshVersion = java.util.concurrent.atomic.AtomicInteger(0)
        // Keep at most one active and one newest pending listing request. A bounded
        // queue prevents rapid search input from accumulating stale full-archive scans.
        val listingExecutor = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.LinkedBlockingQueue<Runnable>(1),
            { runnable -> Thread(runnable, "archive-browser-list").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
        )
        var dialogDismissed = false
        var listingInProgress = false
        fun refresh() {
            if (dialogDismissed) return
            val version = refreshVersion.incrementAndGet()
            val pathSnapshot = currentPath
            val querySnapshot = currentQuery
            val fieldSnapshot = sortField
            val ascendingSnapshot = sortAsc
            pathLabel.text = if (pathSnapshot.isEmpty()) "根目录 /" else "/$pathSnapshot"
            upBtn.visibility = if (pathSnapshot.isEmpty()) View.INVISIBLE else View.VISIBLE
            listingInProgress = true
            recycler.isEnabled = false
            listingExecutor.execute {
                val result = runCatching {
                    session.listChildren(pathSnapshot, querySnapshot, fieldSnapshot, ascendingSnapshot)
                }
                refreshHandler.post {
                    if (dialogDismissed || activity.isFinishing || version != refreshVersion.get()) return@post
                    result.onSuccess { next ->
                        displayed = next
                    }.onFailure {
                        displayed = emptyList()
                        Toast.makeText(activity, "无法刷新压缩包目录：${it.message}", Toast.LENGTH_SHORT).show()
                    }
                    listingInProgress = false
                    adapter.notifyDataSetChanged()
                    recycler.isEnabled = true
                }
            }
        }

        class VH(val row: LinearLayout, val check: CheckBox, val icon: TextView, val name: TextView, val sub: TextView) :
            RecyclerView.ViewHolder(row)

        adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = displayed.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(activity, 6), dp(activity, 7), dp(activity, 8), dp(activity, 7))
                    layoutParams = RecyclerView.LayoutParams(-1, -2)
                }
                val check = CheckBox(activity)
                val icon = TextView(activity).apply {
                    textSize = 16f
                    gravity = Gravity.CENTER
                }
                val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val name = TextView(activity).apply {
                    textSize = 13f
                    maxLines = Int.MAX_VALUE
                    isSingleLine = false
                    ellipsize = null
                    setTextColor(palette.ink)
                }
                val sub = TextView(activity).apply {
                    textSize = 10.5f
                    setTextColor(palette.muted)
                }
                textCol.addView(name)
                textCol.addView(sub)
                row.addView(check, LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)))
                row.addView(icon, LinearLayout.LayoutParams(dp(activity, 28), dp(activity, 28)))
                row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(activity, 6) })
                return VH(row, check, icon, name, sub)
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val h = holder as VH
                val item = displayed[position]
                val checked = selectedPaths.contains(item.fullPath)
                h.row.setBackgroundColor(if (checked) palette.accentSoft else palette.surface)
                h.check.setOnCheckedChangeListener(null)
                h.check.isChecked = checked
                h.check.isEnabled = !listingInProgress
                h.check.setOnCheckedChangeListener { _, isChecked ->
                    if (listingInProgress) {
                        h.check.isChecked = selectedPaths.contains(item.fullPath)
                        return@setOnCheckedChangeListener
                    }
                    if (isChecked) selectedPaths.add(item.fullPath) else selectedPaths.remove(item.fullPath)
                    h.row.setBackgroundColor(if (isChecked) palette.accentSoft else palette.surface)
                }
                h.icon.text = if (item.isDirectory) "📁" else when (item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                    "jpg", "jpeg", "png", "webp", "gif", "bmp" -> "🖼"
                    "mp4", "mkv", "mov", "avi", "webm" -> "🎬"
                    "mp3", "flac", "wav", "aac", "ogg" -> "🎵"
                    "pdf" -> "📕"
                    "txt", "md", "json", "xml", "kt", "java", "log" -> "📝"
                    else -> "📄"
                }
                h.name.text = if (currentQuery.isNotBlank()) item.fullPath else item.name
                val modified = if (item.lastModified > 0L) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(java.util.Date(item.lastModified)) else "时间未知"
                val type = if (item.isDirectory) "文件夹" else item.name.substringAfterLast('.', "无扩展名").uppercase(Locale.ROOT)
                h.sub.text = if (item.isDirectory) "文件夹 · $modified" else "$type · ${Formatter.formatFileSize(activity, item.size)} · $modified"
                h.row.setOnClickListener {
                    if (listingInProgress) return@setOnClickListener
                    if (item.isDirectory) {
                        currentPath = item.fullPath
                        search.setText("")
                        refresh()
                    } else {
                        val opts = mutableListOf<Pair<String, () -> Unit>>()
                        if (onPreviewFile != null) opts += "预览 / 打开" to { onPreviewFile(item.fullPath) }
                        opts += "提取此文件" to { onExtractSelected(listOf(item.fullPath)) }
                        if (session.canEdit && onDeleteSelected != null) {
                            opts += "从压缩包删除" to { onDeleteSelected(listOf(item.fullPath)) }
                        }
                        AlertDialog.Builder(activity)
                            .setTitle(item.name)
                            .setItems(opts.map { it.first }.toTypedArray()) { _, i -> opts[i].second() }
                            .setNegativeButton("取消", null)
                            .show().also { FmDialogFactory.applyTheme(it, activity) }
                    }
                }
            }
        }
        recycler.adapter = adapter

        upBtn.setOnClickListener {
            if (currentPath.isNotEmpty()) {
                currentPath = session.parentPath(currentPath)
                refresh()
            }
        }

        sortBtn.setOnClickListener {
            val fields = arrayOf("按名称", "按大小", "按扩展名", "切换升序/降序（当前：${if (sortAsc) "升序" else "降序"}）")
            AlertDialog.Builder(activity)
                .setTitle("包内排序")
                .setItems(fields) { _, i ->
                    when (i) {
                        0 -> sortField = ArchiveSortField.NAME
                        1 -> sortField = ArchiveSortField.SIZE
                        2 -> sortField = ArchiveSortField.TYPE
                        3 -> sortAsc = !sortAsc
                    }
                    refresh()
                }.show().also { FmDialogFactory.applyTheme(it, activity) }
        }

        val searchHandler = Handler(Looper.getMainLooper())
        var pendingSearchRefresh: Runnable? = null
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString().orEmpty()
                pendingSearchRefresh?.let(searchHandler::removeCallbacks)
                val refreshRequest = Runnable { refresh() }
                pendingSearchRefresh = refreshRequest
                // A large archive may contain tens of thousands of paths. Coalesce rapid
                // keystrokes so each character does not trigger a full filter + sort pass.
                searchHandler.postDelayed(refreshRequest, 180L)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val dialog = AlertDialog.Builder(activity)
            .setView(root)
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnDismissListener {
            dialogDismissed = true
            refreshVersion.incrementAndGet()
            pendingSearchRefresh?.let(searchHandler::removeCallbacks)
            pendingSearchRefresh = null
            listingExecutor.shutdownNow()
        }

        bar.addView(barBtn("全选", palette.surfaceRaised, palette.ink) {
            if (listingInProgress) return@barBtn
            if (displayed.all { selectedPaths.contains(it.fullPath) }) {
                displayed.forEach { selectedPaths.remove(it.fullPath) }
            } else {
                displayed.forEach { selectedPaths.add(it.fullPath) }
            }
            adapter.notifyDataSetChanged()
        }, LinearLayout.LayoutParams(0, -2, 0.8f).apply { rightMargin = dp(activity, 4) })

        bar.addView(barBtn("选文件", palette.surfaceRaised, palette.ink) {
            if (!listingInProgress) {
                displayed.filter { !it.isDirectory }.forEach { selectedPaths.add(it.fullPath) }
                adapter.notifyDataSetChanged()
            }
        }, LinearLayout.LayoutParams(0, -2, 0.9f).apply { rightMargin = dp(activity, 4) })
        bar.addView(barBtn("提取选中", palette.accent, palette.onAccent) {
            val selected = session.selectedEntryNames(selectedPaths)
            if (selected.isEmpty()) {
                Toast.makeText(activity, "请先勾选要提取的文件或文件夹", Toast.LENGTH_SHORT).show()
            } else {
                dialog.dismiss()
                onExtractSelected(selected)
            }
        }, LinearLayout.LayoutParams(0, -2, 1.25f).apply { rightMargin = dp(activity, 4) })
        if (onUseAsPayload != null) {
            bar.addView(barBtn("作为待藏文件", palette.toolbarAlt, ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbarAlt)) {
                val selected = session.selectedEntryNames(selectedPaths)
                if (selected.isEmpty()) {
                    Toast.makeText(activity, "请先勾选要作为待藏文件的条目", Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    onUseAsPayload(selected)
                }
            }, LinearLayout.LayoutParams(0, -2, 1.15f))
        }

        if (session.canEdit && onDeleteSelected != null) {
            bar.addView(barBtn("删除", palette.danger, ZArchiverTheme.ensureReadableOn(0xFFFFFFFF.toInt(), palette.danger)) {
                val selected = session.selectedEntryNames(selectedPaths)
                if (selected.isEmpty()) {
                    Toast.makeText(activity, "请先勾选要删除的条目", Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    onDeleteSelected(selected)
                }
            }, LinearLayout.LayoutParams(0, -2, 0.8f).apply { rightMargin = dp(activity, 4) })
        }

        if (session.canEdit && onAddFiles != null) {
            bar.addView(barBtn("+ 添加", palette.toolbarAlt, ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbarAlt)) {
                dialog.dismiss()
                onAddFiles()
            }, LinearLayout.LayoutParams(0, -2, 0.85f))
        }

        root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 6) })

        if (onManageSelected != null || onExtractAll != null || onConfigure != null) {
            val extraBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 4), dp(activity, 2), dp(activity, 4), dp(activity, 2))
            }
            if (onManageSelected != null && session.canEdit) {
                extraBar.addView(barBtn("管理所选", palette.surfaceRaised, palette.ink) {
                    val selected = session.selectedEntryNames(selectedPaths)
                    if (selected.isEmpty()) Toast.makeText(activity, "请先选择要管理的条目", Toast.LENGTH_SHORT).show()
                    else { dialog.dismiss(); onManageSelected(selected) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(activity, 4) })
            }
            if (onExtractAll != null) {
                extraBar.addView(barBtn("全部解压", palette.toolbarAlt, ZArchiverTheme.ensureReadableOn(palette.toolbarOnColor, palette.toolbarAlt)) {
                    dialog.dismiss()
                    onExtractAll()
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(activity, 4) })
            }
            if (onConfigure != null) {
                extraBar.addView(barBtn("设置", palette.surfaceRaised, palette.ink) {
                    dialog.dismiss()
                    onConfigure()
                }, LinearLayout.LayoutParams(0, -2, 0.7f))
            }
            root.addView(extraBar, LinearLayout.LayoutParams(-1, -2))
        }
        refresh()
        val metrics = activity.resources.displayMetrics
        val dialogHeight = (metrics.heightPixels * 0.88f).toInt().coerceAtMost(metrics.heightPixels)
            .coerceAtLeast(dp(activity, 280).coerceAtMost(metrics.heightPixels))
        val dialogWidth = (metrics.widthPixels * 0.94f).toInt().coerceAtMost(dp(activity, 560))
        dialog.show()
        dialog.window?.setLayout(dialogWidth, dialogHeight)
        // Give the vertical LinearLayout a bounded viewport so the RecyclerView weight
        // allocates remaining height instead of measuring all archive rows eagerly.
        root.layoutParams = root.layoutParams?.apply { height = dialogHeight }
            ?: ViewGroup.LayoutParams(-1, dialogHeight)
    }
}
