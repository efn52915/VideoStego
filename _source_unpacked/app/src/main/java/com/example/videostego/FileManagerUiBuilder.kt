package com.example.videostego

import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import android.app.Activity.RESULT_CANCELED
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.Context
import android.content.Context.INPUT_METHOD_SERVICE
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.WindowCompat
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import com.example.videostego.archive.ZipSelectionPolicy
import com.example.videostego.archive.ZipArchiveEditor
import com.example.videostego.archive.Zip4jArchiveEditor
import com.example.videostego.archive.SevenZipArchiveEditor
import com.example.videostego.security.AppLockManager
import com.example.videostego.security.AppSecurityExtras
import com.example.videostego.security.PrivacyVaultHelper
import com.example.videostego.ui.fm.ArchiveBrowseSession
import com.example.videostego.ui.fm.ArchiveVirtualBrowserDialog
import com.example.videostego.ui.fm.VirtualArchiveEntry
import com.example.videostego.tools.StorageAnalyzerTools
import com.example.videostego.ui.fm.ArchiveProDialog
import com.example.videostego.ui.fm.BreadcrumbBarController
import com.example.videostego.ui.fm.FileTabsController
import com.example.videostego.ui.fm.ZArchiverPalette
import com.example.videostego.ui.fm.ZArchiverSettingsDialog
import com.example.videostego.ui.fm.ZArchiverTheme
import com.example.videostego.ui.fm.FileManagerCacheHub
import com.example.videostego.ui.fm.FileManagerStableSort
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread


/** Builds the file-manager view tree; Activity state remains owned by FileManagerActivity. */
    @androidx.media3.common.util.UnstableApi
    internal fun FileManagerActivity.buildFileManagerUi() {
        val activity = this
        val buildStartedAt = android.os.SystemClock.elapsedRealtime()
        // Professional compact file-browser layout: dark navigation header, clear path,
        // restrained quick access, compact storage summary and dense file rows.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        fmPalette = ZArchiverTheme.current(this)
        val navy = fmPalette.toolbar
        val navy2 = fmPalette.toolbarAlt
        val toolbarTint = fmPalette.toolbar
        val toolbarInk = fmPalette.toolbarOnColor
        // Custom light backgrounds are honored only in light themes. Applying them
        // unconditionally used to create bright file lists with dark-mode toolbar/text.
        val canvas = if (fmPalette.isDark) fmPalette.canvas else when (prefs.getString("ui_background", "默认")) {
            "浅灰" -> color(0xFFF2F1F7)
            "纯白" -> Color.WHITE
            else -> fmPalette.canvas
        }
        val surface = fmPalette.surface
        val ink = fmPalette.ink
        val muted = fmPalette.muted
        val blue = fmPalette.accent
        val line = fmPalette.divider
        ZArchiverTheme.applySystemBars(this, fmPalette)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Keep the toolbar full-bleed; apply horizontal safe insets to content rows below.
            setPadding(0, 0, 0, dp(3))
            setBackgroundColor(canvas)
            clipToPadding = false
        }

        fun tool(label: String, size: Int = 13, foreground: Int = ink, background: Int = surface, click: () -> Unit): TextView {
            return action(label, size, click).apply {
                setTextColor(foreground)
                this.background = panel(background, 10)
                minWidth = dp(40)
                minHeight = dp(40)
                setPadding(dp(10), 0, dp(10), 0)
            }
        }
        fun label(value: String, size: Float, foreground: Int, bold: Boolean = false): TextView = TextView(this).apply {
            text = value; textSize = size; setTextColor(foreground)
            if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
        }

        // Reference layout: path title, contextual search close, view and overflow actions.
        searchExpanded = false
        var searchPanelView: View? = null
        var typeFilterPanelView: View? = null
        lateinit var searchButton: TextView
        lateinit var closeSearchButton: TextView
        fun setSearchMode(expanded: Boolean) {
            searchExpanded = expanded
            pathTitleText.text = if (expanded) "搜索" else current.name.ifBlank { "0" }
            pathText.visibility = if (expanded) View.GONE else View.VISIBLE
            searchPanelView?.visibility = if (expanded) View.VISIBLE else View.GONE
            typeFilterPanelView?.visibility = if (expanded) View.VISIBLE else View.GONE
            searchButton.visibility = if (expanded) View.GONE else View.VISIBLE
            closeSearchButton.visibility = if (expanded) View.VISIBLE else View.GONE
            if (expanded) {
                search.requestFocus()
                search.post {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            } else {
                search.setText("")
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(search.windowToken, 0)
            }
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(3), dp(5), dp(3))
            setBackgroundColor(toolbarTint)
        }
        toolbar.addView(tool("‹", 30, toolbarInk, toolbarTint) {
            // The toolbar arrow and Android system Back must share one route. In particular,
            // reaching the storage root must never silently finish this Activity.
            handleFileManagerBack("toolbar")
        }, LinearLayout.LayoutParams(dp(46), dp(50)))

        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), 0, dp(2), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { showBreadcrumbMenu() }
            setOnLongClickListener { copyPath(); true }
        }
        pathTitleText = label(current.name.ifBlank { "0" }, 18f, toolbarInk, true).apply {
            maxLines = 3
            isSingleLine = false
            ellipsize = null
        }
        pathText = label("${current.absolutePath}  ▾", 15f, toolbarInk).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.START
            contentDescription = "当前路径，点击打开路径导航，长按复制路径"
        }
        heading.addView(pathTitleText, LinearLayout.LayoutParams(-1, -2))
        heading.addView(pathText, LinearLayout.LayoutParams(-1, -2))
        toolbar.addView(heading, LinearLayout.LayoutParams(0, -1, 1f))

        searchButton = tool("⌕", 27, toolbarInk, toolbarTint) {
            setSearchMode(true)
        }
        closeSearchButton = tool("×", 25, toolbarInk, toolbarTint) {
            setSearchMode(false)
        }.apply { visibility = View.GONE }
        toolbar.addView(searchButton, LinearLayout.LayoutParams(dp(42), dp(50)))
        toolbar.addView(closeSearchButton, LinearLayout.LayoutParams(dp(42), dp(50)))
        if (!pickerMode && returnSelectionTarget <= 0) {
            multiSelectButton = tool("☑", 22, toolbarInk, toolbarTint) {
                updateMultiSelectMode(!multiSelectMode)
            }.apply {
                contentDescription = "进入多选模式"
                textAlignment = View.TEXT_ALIGNMENT_CENTER
            }
            toolbar.addView(multiSelectButton, LinearLayout.LayoutParams(dp(42), dp(50)))
            selectionQuickButton = tool("▦", 22, toolbarInk, toolbarTint) {
                showSelectionMenu()
            }.apply {
                contentDescription = "多选快捷操作"
                visibility = View.GONE
            }
            toolbar.addView(selectionQuickButton, LinearLayout.LayoutParams(dp(42), dp(50)))
        }
        if (!pickerMode) {
            toolbar.addView(tool("☷", 23, toolbarInk, toolbarTint) {
                showViewMenu()
            }, LinearLayout.LayoutParams(dp(42), dp(50)))
            val moreButton = tool("⋮", 25, toolbarInk, toolbarTint) {
                showMainMenu()
            }
            mainMenuAnchor = moreButton
            toolbar.addView(moreButton, LinearLayout.LayoutParams(dp(42), dp(50)))
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(58)))
        if (!pickerMode) {
            fmTabs = FileTabsController(
                context = this,
                palette = fmPalette,
                initialDir = current,
                maxTabs = 4,
                onSwitchTab = { directory ->
                    if (directory.isDirectory) {
                        current = directory
                        loadDirectory()
                    }
                }
            ).also { tabs -> root.addView(tabs.view, LinearLayout.LayoutParams(-1, dp(40))) }
            fmBreadcrumb = BreadcrumbBarController(
                context = this,
                palette = fmPalette,
                onNavigate = { directory ->
                    if (directory.isDirectory) {
                        current = directory
                        loadDirectory()
                    }
                },
                onLongClickPath = { copyPath() }
            ).also { crumbs ->
                crumbs.update(current)
                root.addView(crumbs.view, LinearLayout.LayoutParams(-1, dp(34)))
            }
        }

        // Search
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(5), dp(10), dp(4)) }
        search = EditText(this).apply {
            hint = "搜索文件和文件夹"; textSize = 13f; setTextColor(ink); setHintTextColor(muted)
            isSingleLine = true; setPadding(dp(13), 0, dp(10), 0)
            background = panel(surface, 11)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setCompoundDrawablesWithIntrinsicBounds(null, null, null, null)
        }
        searchRow.addView(search, LinearLayout.LayoutParams(0, dp(43), 1f).apply { rightMargin = dp(5) })
        searchClearButton = TextView(this).apply {
            text = "×"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(muted)
            background = panel(surface, 10)
            contentDescription = "清除搜索"
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { search.setText(""); search.requestFocus() }
        }
        searchRow.addView(searchClearButton, LinearLayout.LayoutParams(dp(42), dp(43)))
        searchRow.visibility = View.GONE
        searchPanelView = searchRow
        root.addView(searchRow)

        // Video-style quick type filter chip bar directly under search
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chipViews = mutableListOf<Pair<String, TextView>>()
        fun chipColor(category: String): Int = when (category) {
            FileTypeFilter.FOLDERS -> color(0xFFE45C5C)
            "APK" -> color(0xFFE28A2D)
            "压缩文件" -> color(0xFFD49A24)
            "音频" -> color(0xFF9B59B6)
            "文档" -> color(0xFF3478C8)
            "图片" -> color(0xFF2E9B77)
            else -> color(0xFF367CA8)
        }
        fun refreshFilterChips() {
            chipViews.forEach { (cat, tv) ->
                val active = typeFilter == cat
                val tint = chipColor(cat)
                tv.setTextColor(if (active) Color.WHITE else tint)
                tv.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (active) tint else Color.WHITE)
                    setStroke(dp(1), tint)
                }
            }
        }
        FileTypeFilter.categories.forEach { cat ->
            val chip = TextView(this).apply {
                val glyph = when (cat) {
                    FileTypeFilter.FOLDERS -> "📁"
                    "APK" -> "▢"
                    "压缩文件" -> "▣"
                    "音频" -> "♫"
                    "文档" -> "▤"
                    "图片" -> "▧"
                    else -> "▶"
                }
                text = "$glyph  $cat"
                textSize = 11.5f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    typeFilter = if (typeFilter == cat) FileTypeFilter.ALL else cat
                    prefs.edit().putString("type_filter", typeFilter).apply()
                    refreshFilterChips()
                    filter(search.text?.toString().orEmpty())
                }
            }
            chipViews += cat to chip
            filterRow.addView(chip, LinearLayout.LayoutParams(-2, dp(30)).apply { rightMargin = dp(6) })
        }
        refreshFilterChips()
        filterScroll.addView(filterRow)
        filterScroll.visibility = View.GONE
        typeFilterPanelView = filterScroll
        root.addView(filterScroll, LinearLayout.LayoutParams(-1, -2))

        // Pull-down storage/folder overview. It stays collapsed until the user pulls down
        // at the top of the list or taps the handle, preserving first-screen file space.
        val storageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(13), dp(9), dp(13), dp(9))
            background = panel(surface, 12)
            visibility = View.GONE
        }
        storageCardView = storageCard
        val storageHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        storageHead.addView(label("▣  内部存储", 12f, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        val collapseStorage = label("收起  ⌃", 11f, blue, true).apply {
            setPadding(dp(10), dp(5), dp(2), dp(5)); isClickable = true
            setOnClickListener { storagePanelExpanded = false; storageCard.visibility = View.GONE }
        }
        storageHead.addView(collapseStorage)
        storageCard.addView(storageHead)
        storageText = label("可用空间：正在读取…", 11f, ink).apply { setPadding(0, dp(7), 0, dp(5)) }
        storageCard.addView(storageText)
        root.addView(storageCard, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), dp(3), dp(10), dp(5)) })

        // Copy/move destination bar
        clipboardBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(5), dp(7), dp(5)); background = panel(fmPalette.accentSoft, 9)
            visibility = View.GONE
        }
        clipboardInfo = label("", 11f, ink).apply { maxLines = 2 }
        clipboardBar.addView(clipboardInfo, LinearLayout.LayoutParams(0, -2, 1f))
        clipboardBar.addView(tool("粘贴", 12, fmPalette.onAccent, blue) { pasteFiles() }, LinearLayout.LayoutParams(-2, dp(36)))
        clipboardBar.addView(tool("取消", 11, ink, fmPalette.surfaceRaised) { clearClipboard() }, LinearLayout.LayoutParams(-2, dp(36)).apply { leftMargin = dp(5) })
        root.addView(clipboardBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(10), 0, dp(10), dp(7)) })

        // List heading and view controls
        val listHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(13), dp(1), dp(10), dp(5)) }
        val listTitle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sectionText = label("文件与文件夹", 13f, ink, true).apply { setPadding(0, 0, 0, 0) }
        summaryText = label("正在读取目录…", 10f, muted).apply { setPadding(0, dp(2), 0, 0) }
        listTitle.addView(sectionText)
        listTitle.addView(summaryText)
        listHeader.addView(listTitle, LinearLayout.LayoutParams(0, dp(38), 1f))
        listHeader.addView(tool("查看", 11, muted, surface) { showViewMenu() }, LinearLayout.LayoutParams(-2, dp(34)).apply { rightMargin = dp(5) })
        listHeader.addView(tool("排序", 11, muted, surface) { showSortMenu() }, LinearLayout.LayoutParams(-2, dp(34)))
        listHeader.visibility = View.GONE
        root.addView(listHeader, LinearLayout.LayoutParams(-1, 0))

        val listPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val edge = ZArchiverTheme.horizontalEdgePaddingDp(activity)
            setPadding(dp(edge), 0, dp(edge), 0)
            setBackgroundColor(canvas)
            clipToPadding = false
        }
        list = RecyclerView(this).apply {
            clipToPadding = false
            setPadding(0, dp(3), 0, dp(if (!pickerMode && ZArchiverTheme.isFabEnabled(activity)) 88 else 10))
            // Rows now use wrap-content height for long filenames and accessibility font sizes.
            setHasFixedSize(false)
            // File-manager rows are frequently replaced by asynchronous directory snapshots.
            // DefaultItemAnimator fades/moves every row during navigation and makes the list
            // appear to flash; keep navigation and thumbnail updates visually stable.
            itemAnimator = null
            // A dedicated draggable fast-scroller replaces the thin platform scrollbar.
            // Keep the preference key for compatibility with existing settings.
            isVerticalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            overScrollMode = View.OVER_SCROLL_NEVER
            // Keep the last row and its overflow action clear of the panel edge.
            setClipToPadding(true)
            // Reuse rows aggressively for large folders; thumbnail work itself is separately bounded.
            setItemViewCacheSize(8)
            recycledViewPool.setMaxRecycledViews(0, 24)
        }
        adapter = FilesAdapter(); list.adapter = adapter; list.layoutManager = LinearLayoutManager(this)
        val listViewport = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        listViewport.addView(list, FrameLayout.LayoutParams(-1, -1))
        fastScrollOverlay = if (prefs.getBoolean("ui_fast_scroll", true)) {
            FileManagerFastScrollOverlay(
                context = this,
                recyclerView = list,
                itemCount = { adapter.itemCount },
                itemNameAt = { position -> adapter.snapshot().getOrNull(position)?.name.orEmpty() },
                isEnabled = { prefs.getBoolean("ui_fast_scroll", true) },
                dp = { value -> dp(value) },
                sp = { value -> sp(value) },
                accentColor = { if (fmPaletteIsInitialized()) fmPalette.accent else color(0xFF3978C6) },
                surfaceColor = { if (fmPaletteIsInitialized()) fmPalette.surfaceRaised else Color.WHITE },
                dividerColor = { if (fmPaletteIsInitialized()) fmPalette.divider else 0x33000000 },
                inkColor = { if (fmPaletteIsInitialized()) fmPalette.ink else Color.DKGRAY },
                mutedColor = { if (fmPaletteIsInitialized()) fmPalette.muted else Color.GRAY }
            ).also { overlay ->
                listViewport.addView(overlay, FrameLayout.LayoutParams(-1, -1))
            }
        } else null
        val prefetchHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val prefetchRunnable = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            // 搜索模式下避免用当前查询结果去预热，防止无效解码。
            if (!search.text.isNullOrBlank()) return@Runnable
            val manager = list.layoutManager as? LinearLayoutManager ?: return@Runnable
            val first = manager.findFirstVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION) return@Runnable
            prefetchThumbnailsAround(first, list.childCount.coerceAtLeast(1))
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                fastScrollOverlay?.onListScrolled()
                // 阈值对齐显式下拉手势（dp(24)），避免滚动过动就弹存储面板
                if (dy < -dp(24) && !recyclerView.canScrollVertically(-1) && !storagePanelExpanded && !pickerMode) {
                    storagePanelExpanded = true
                    storageCardView?.visibility = View.VISIBLE
                    updateStorageInfo()
                } else if (dy > dp(12) && storagePanelExpanded) {
                    // 向上滚动文件列表即自动收起顶部存储信息面板，无需再点“收起”。
                    storagePanelExpanded = false
                    storageCardView?.visibility = View.GONE
                }
                // Phase 2.2/3.3: 滚动停止 200ms 后，预取可见区两侧缩略图到 L1/L2 缓存。
                // 用滚动事件的 debounce 替代逐事件触发，避免高频滚动时大量无效解码。
                prefetchHandler.removeCallbacks(prefetchRunnable)
                prefetchHandler.postDelayed(prefetchRunnable, ThumbnailPrefetchPolicy.IDLE_DELAY_MS)
            }
        })
        var pullStartY = 0f
        list.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> pullStartY = event.y
                android.view.MotionEvent.ACTION_UP -> {
                    val pulledDown = event.y - pullStartY
                    if (pulledDown > dp(32) && !view.canScrollVertically(-1) && !storagePanelExpanded && !pickerMode) {
                        storagePanelExpanded = true
                        storageCardView?.visibility = View.VISIBLE
                        updateStorageInfo()
                    }
                }
            }
            false
        }
        listPanel.addView(listViewport, LinearLayout.LayoutParams(-1, 0, 1f))
        emptyText = TextView(this).apply {
            text = "此文件夹为空"; textSize = 14f; gravity = Gravity.CENTER
            setTextColor(muted); visibility = View.GONE
        }
        listPanel.addView(emptyText, LinearLayout.LayoutParams(-1, dp(54)))
        root.addView(listPanel, LinearLayout.LayoutParams(-1, 0, 1f))

        // Multi-select action rail
        selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5)); visibility = View.GONE
            background = panel(navy, 12); elevation = dp(5).toFloat()
        }
        val selectionActions = mutableListOf<Pair<String, () -> Unit>>()
        if (returnSelectionTarget > 0) {
            selectionActions.add("确认选择" to { finishSelectionForCaller() })
        }
        // One format-aware compression entry is shared by long-press and multi-select.
        selectionActions.addAll(listOf(
            "压缩…" to { createZip() },
            "解压…" to { extractSelectedArchiveQuick() },
            "复制" to { copySelected(false) },
            "移动" to { copySelected(true) },
            "分享" to { shareSelected() },
            "属性" to { showProperties() },
            "隐藏" to { setSelectedHidden(true) },
            "取消隐藏" to { setSelectedHidden(false) },
            "删除" to { deleteSelected() },
            "全选" to { selectAll() },
            "反选" to { invertSelection() },
            "清空" to { selected.clear(); multiSelectMode = false; notifySelectionRowsChanged(); updateSelectionBar() },
            "更多" to { showSelectionMenu() }
        ))
        // A compact live summary stays at the start of the horizontal action rail.
        selectionSummaryView = TextView(this).apply {
            text = "已选 0 项"
            textSize = 10f
            gravity = Gravity.CENTER
            maxLines = 2
            setTextColor(color(0xFFE6EDF7))
            setPadding(dp(7), 0, dp(7), 0)
            background = panel(navy2, 9)
        }
        selectionBar.addView(selectionSummaryView, LinearLayout.LayoutParams(dp(82), dp(39)).apply {
            rightMargin = dp(4)
        })
        selectionActions.forEachIndexed { index, (caption, click) ->
            val isPrimary = caption == "压缩…"
            val actionView = tool(caption, 11, color(0xFFF0F4FA), if (isPrimary) color(0xFF2867B2) else navy2, click)
            actionView.tag = "selection_action_$caption"
            selectionBar.addView(actionView,
                LinearLayout.LayoutParams(dp(if (isPrimary) 82 else 70), dp(39)).apply {
                    leftMargin = if (index == 0) 0 else dp(4)
                    rightMargin = dp(1)
                })
        }
        val selectionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            clipToPadding = false
            addView(selectionBar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(selectionScroll, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), dp(7), dp(8), dp(4)) })

        // Common destinations are grouped in the top toolbar's More menu. This avoids
        // duplicating navigation controls at both the top and bottom of a single-pane browser.
        if (pickerMode) {
            val pickerFooter = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = panel(surface, 0)
            }
            pickerFooter.addView(tool("取消", 11, ink, fmPalette.surfaceRaised) {
                setResult(RESULT_CANCELED)
                finish()
            }, LinearLayout.LayoutParams(0, dp(42), 0.85f).apply { rightMargin = dp(5) })
            pickerFooter.addView(tool("清空", 11, ink, fmPalette.surfaceRaised) {
                selected.clear()
                notifySelectionRowsChanged()
                updateSelectionBar()
            }, LinearLayout.LayoutParams(0, dp(42), 0.75f).apply { rightMargin = dp(5) })
            val confirmCaption = when (returnSelectionTarget) {
                2 -> "选好并隐藏（0）"
                3 -> "选好并提取（0）"
                else -> "选择已选文件（0）"
            }
            val confirmButton = tool(confirmCaption, 11, fmPalette.onAccent, blue) {
                finishPickerSelection()
            }
            pickerConfirmButton = confirmButton
            confirmButton.isEnabled = false
            pickerFooter.addView(confirmButton, LinearLayout.LayoutParams(0, dp(42), 1.4f))
            root.addView(pickerFooter, LinearLayout.LayoutParams(-1, dp(58)))
            sectionText.text = "选择文件 · 点击文件夹进入，选择文件后确认"
        }

        val rootFrame = FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(-1, -1))
        }
        if (!pickerMode && ZArchiverTheme.isFabEnabled(this)) {
            val fab = TextView(this).apply {
                text = "+"
                textSize = 28f
                gravity = Gravity.CENTER
                setTextColor(fmPalette.onAccent)
                setTypeface(null, android.graphics.Typeface.BOLD)
                background = ZArchiverTheme.circle(fmPalette.accent)
                elevation = dp(8).toFloat()
                alpha = if (ZArchiverTheme.isFabTranslucent(activity)) 0.68f else 1.0f
                contentDescription = "快速创建"
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    ArchiveProDialog.showFabCreateSheet(
                        activity,
                        fmPalette,
                        onNewFolder = { createFolder() },
                        onNewFile = { createTextFile() },
                        onCreateArchive = { showCompressionFormatMenu() },
                        onQuickStegoHide = { navigateToStegoWorkspace() }
                    )
                }
            }
            fabButton = fab
            rootFrame.addView(fab, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(22)
                bottomMargin = dp(28)
            })
        }
        setContentView(rootFrame)
        prefs.getString("ui_background_uri", null)?.let { savedUri ->
            thread(name = "fm-custom-background") {
                val bitmap = runCatching {
                    FileManagerBackgroundDecoder.decode(contentResolver, Uri.parse(savedUri))
                }.getOrNull()
                if (bitmap != null && !bitmap.isRecycled) runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        root.background = android.graphics.drawable.BitmapDrawable(resources, bitmap)
                    } else bitmap.recycle()
                }
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchClearButton?.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                val query = s?.toString().orEmpty()
                // Invalidate an in-flight recursive search immediately, not only when the
                // delayed replacement starts. This prevents stale results flashing in.
                searchGeneration++
                pendingSearchRunnable?.let(searchDebounceHandler::removeCallbacks)
                val task = Runnable {
                    pendingSearchRunnable = null
                    if (!isFinishing && !isDestroyed && search.text?.toString().orEmpty() == query) {
                        filter(query)
                    }
                }
                pendingSearchRunnable = task
                searchDebounceHandler.postDelayed(task, if (recursiveSearch) 350L else 160L)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        uiBuilt = true
        DiagnosticLog.i(
            "FileManagerStartup",
            "UI built in ${android.os.SystemClock.elapsedRealtime() - buildStartedAt}ms mode=${if (pickerMode) "picker" else "browse"}"
        )
    }
