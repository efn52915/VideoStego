package com.example.videostego

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Dedicated full-screen diagnostics workspace; no nested settings dialog. */
class DiagnosticsActivity : Activity() {
    private lateinit var eventList: LinearLayout
    private lateinit var summary: TextView
    private var visibleEntries: List<DiagnosticEventRecord> = emptyList()
    private var indexedEntries: List<DiagnosticEventRecord> = emptyList()
    private var indexedSummary = DiagnosticEventSummary(0, 0, 0, 0, 0, 0)
    private var activeErrorCount = 0
    private var rotatedErrorCount = 0
    private val eventCards = ArrayList<TextView>()
    private var emptyStateCard: TextView? = null
    private var eventFooterCard: TextView? = null
    private lateinit var search: EditText
    private var severity = "全部"
    private var category = "全部"
    private var taskStatus = "全部"
    private lateinit var taskIdFilter: EditText
    private lateinit var operationFilter: EditText
    private var refreshGeneration = 0
    private var cachedStorageBytes = 0L
    private var cachedRetentionMb = 2
    private var snapshotComplete = true
    // Refresh is a latest-state operation: while one snapshot is being read, keep at most
    // one pending refresh and replace that pending request when the user refreshes again.
    // Exports and clear operations stay on their own FIFO executor so they are never dropped.
    private val diagnosticsRefreshReader = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1),
        { runnable -> Thread(runnable, "Diagnostics-Refresh").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val diagnosticsReader = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Diagnostics-Reader").apply { isDaemon = true }
    }
    private lateinit var autoCaptureButton: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private lateinit var palette: com.example.videostego.ui.fm.ZArchiverPalette
    private val bg: Int get() = palette.canvas
    private val card: Int get() = palette.surface
    private val ink: Int get() = palette.ink
    private val muted: Int get() = palette.muted
    private val accent: Int get() = palette.accent

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = com.example.videostego.ui.fm.ZArchiverTheme.current(this)
        buildScreen()
        refresh()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(14)); setBackgroundColor(card)
        }
        header.addView(TextView(this).apply { text = "运行诊断工作台"; textSize = 23f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        header.addView(TextView(this).apply { text = "故障记录 · 性能追踪 · 任务事件 · 脱敏导出"; textSize = 12f; setTextColor(muted); setPadding(0, dp(5), 0, 0) })
        root.addView(header)

        val stats = TextView(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextColor(com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(ink, palette.surfaceRaised))
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1.0f)
            setBackgroundColor(palette.surfaceRaised)
        }
        summary = stats
        root.addView(stats)
        root.addView(action("故障分析与任务时间线") { showOverview() }, LinearLayout.LayoutParams(-1, dp(44)))

        search = EditText(this).apply { hint = "搜索任务编号、错误、异常类型、阶段或关键词"; textSize = 14f; setSingleLine(true); setPadding(dp(14), 0, dp(14), 0); setTextColor(ink); setHintTextColor(muted); backgroundTintList = android.content.res.ColorStateList.valueOf(palette.divider) }
        root.addView(search, LinearLayout.LayoutParams(-1, dp(48)).apply { setMargins(dp(12), dp(10), dp(12), dp(6)) })
        val filters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(10), 0, dp(10), dp(6)) }
        val severityLabels = listOf("全部", "错误", "警告", "信息")
        val severityValues = listOf("全部", "ERROR", "WARN", "INFO")
        filters.addView(makeSpinner(severityLabels) { severity = severityValues[severityLabels.indexOf(it).coerceAtLeast(0)]; render() }, LinearLayout.LayoutParams(0, dp(44), 1f))
        filters.addView(makeSpinner(listOf("全部", "导航", "崩溃", "性能", "界面", "隐藏", "提取", "压缩", "解压", "文件管理", "缩略图与图标", "图标", "文件操作", "缓存", "任务", "任务恢复", "归档恢复", "运行", "存储", "权限", "诊断", "其他")) { category = it; render() }, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(filters)
        val taskFilters = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), dp(6)) }
        val taskTextFilters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        taskIdFilter = EditText(this).apply { hint = "任务编号（UUID）"; textSize = 12f; setSingleLine(true); setPadding(dp(8), 0, dp(8), 0); setTextColor(ink); setHintTextColor(muted); backgroundTintList = android.content.res.ColorStateList.valueOf(palette.divider) }
        operationFilter = EditText(this).apply { hint = "任务类型 / 操作"; textSize = 12f; setSingleLine(true); setPadding(dp(8), 0, dp(8), 0); setTextColor(ink); setHintTextColor(muted); backgroundTintList = android.content.res.ColorStateList.valueOf(palette.divider) }
        taskTextFilters.addView(taskIdFilter, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(5) })
        taskTextFilters.addView(operationFilter, LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(5) })
        taskFilters.addView(taskTextFilters, LinearLayout.LayoutParams(-1, -2))
        val taskStatusLabels = listOf("全部状态", "排队中", "已启动", "运行中", "已完成", "失败", "已取消", "已暂停", "重试中")
        val taskStatusValues = listOf("全部", "QUEUED", "STARTED", "RUNNING", "COMPLETED", "FAILED", "CANCELLED", "PAUSED", "RETRYING")
        taskFilters.addView(makeSpinner(taskStatusLabels) {
            taskStatus = taskStatusValues[taskStatusLabels.indexOf(it).coerceAtLeast(0)]
            render()
        }, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(taskFilters)
        val retentionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), dp(6)) }
        retentionRow.addView(TextView(this).apply {
            text = "主日志保留上限"; textSize = 12f; setTextColor(muted)
        }, LinearLayout.LayoutParams(0, dp(40), 1f))
        val retentionOptions = listOf("1 MB", "2 MB", "4 MB", "8 MB")
        cachedRetentionMb = DiagnosticCenter.retentionLimitMb(this)
        var skipInitialRetentionSelection = true
        val retentionSpinner = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(this@DiagnosticsActivity, android.R.layout.simple_spinner_dropdown_item, retentionOptions) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply { setTextColor(ink); textSize = 13f }
                override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    (super.getDropDownView(position, convertView, parent) as TextView).apply { setTextColor(ink); setBackgroundColor(card); textSize = 13f; setPadding(dp(12), dp(10), dp(12), dp(10)) }
            }
            setBackgroundColor(card)
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (skipInitialRetentionSelection) {
                        skipInitialRetentionSelection = false
                        return
                    }
                    val mb = retentionOptions[position].substringBefore(' ').toIntOrNull() ?: 2
                    if (mb != cachedRetentionMb) {
                        DiagnosticCenter.setRetentionLimitMb(applicationContext, mb)
                        cachedRetentionMb = mb
                        Toast.makeText(this@DiagnosticsActivity, "主日志上限已设为 ${mb} MB；后续写入时按新上限滚动", Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                }
            }
        }
        retentionRow.addView(retentionSpinner, LinearLayout.LayoutParams(0, dp(40), 1f))
        root.addView(retentionRow)
        retentionSpinner.setSelection(retentionOptions.indexOf("${cachedRetentionMb} MB").coerceAtLeast(0))

        // Keep the event timeline visible on small screens; filters are opt-in.
        val filterPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterViews = listOf(search, filters, taskFilters, retentionRow)
        filterViews.forEach { root.removeView(it); filterPanel.addView(it) }
        val filterToggle = action("搜索与筛选  ▾") {}
        filterPanel.visibility = View.GONE
        filterToggle.setOnClickListener {
            val show = filterPanel.visibility != View.VISIBLE
            filterPanel.visibility = if (show) View.VISIBLE else View.GONE
            filterToggle.text = if (show) "收起搜索与筛选  ▴" else "搜索与筛选  ▾"
        }
        root.addView(filterToggle, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(filterPanel, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply { setFillViewport(true); setPadding(dp(10), dp(4), dp(10), dp(8)) }
        eventList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(eventList)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(10)); setBackgroundColor(card) }
        autoCaptureButton = action("全局自动采集") { toggleAutoCapture() }
        actions.addView(autoCaptureButton, LinearLayout.LayoutParams(dp(112), dp(46)).apply { setMargins(dp(2), 0, dp(2), 0) })
        actions.addView(action("刷新") { refresh() }, LinearLayout.LayoutParams(dp(70), dp(46)))
        actions.addView(action("复制") { copyVisible() }, LinearLayout.LayoutParams(dp(70), dp(46)))
        actions.addView(action("导出分享") { export() }, LinearLayout.LayoutParams(dp(88), dp(46)))
        actions.addView(action("导出任务链") { exportTaskChain() }, LinearLayout.LayoutParams(dp(104), dp(46)))
        actions.addView(action("清空") { confirmClear() }, LinearLayout.LayoutParams(dp(70), dp(46)))
        val actionScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(actions) }
        root.addView(actionScroll, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: Editable?) {}
        })
        val taskFilterWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: Editable?) {}
        }
        taskIdFilter.addTextChangedListener(taskFilterWatcher)
        operationFilter.addTextChangedListener(taskFilterWatcher)
    }

    private fun makeSpinner(items: List<String>, changed: (String) -> Unit): Spinner = Spinner(this).apply {
        setBackgroundColor(card)
        adapter = object : ArrayAdapter<String>(this@DiagnosticsActivity, android.R.layout.simple_spinner_dropdown_item, items) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { setTextColor(ink); textSize = 13f }
            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply { setTextColor(ink); setBackgroundColor(card); textSize = 13f; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        }
        onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { changed(items[position]) }
        }
    }

    private fun action(label: String, click: () -> Unit) = Button(this).apply {
        text = label; textSize = 12f; isAllCaps = false
        setTextColor(com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(accent, card))
        backgroundTintList = android.content.res.ColorStateList.valueOf(card)
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
    }

    private fun refresh() {
        val generation = ++refreshGeneration
        updateAutoCaptureButton()
        // Drain and read off the UI thread so a busy diagnostic queue never freezes the
        // diagnostics screen. The snapshot includes the rotated log as well as the active one.
        diagnosticsRefreshReader.execute {
            val snapshot = DiagnosticCenter.readSnapshotAfterDrain(applicationContext, 2_500L)
            // The durable per-task journal is a separate bounded source from the main log.
            // Include its ordinary stage events in the diagnostics timeline as well; otherwise
            // successful task progress can be persisted but remain invisible in this screen.
            val taskJournalEvents = DiagnosticTaskTimelineFormatter.toDiagnosticEvents(
                PersistentTaskDiagnosticJournal.snapshotAll(applicationContext)
            )
            val storageBytes = DiagnosticCenter.totalStoredBytes(applicationContext)
            val retentionMb = DiagnosticCenter.retentionLimitMb(applicationContext)
            val completeSnapshot = snapshot != null
            val activeText: String
            val rotatedText: String
            if (snapshot != null) {
                activeText = snapshot.active
                rotatedText = snapshot.rotated
            } else {
                // A timeout is reported by writer health; this fallback is explicitly a live
                // best-effort view, not the complete export snapshot.
                activeText = DiagnosticCenter.read(applicationContext)
                rotatedText = ""
            }
            // Parse each independent source before applying the display budget. Concatenating
            // first and calling takeLast() can cut through an event marker/body and discard a
            // valid record. The parser now keeps whole newest events across all three sources.
            val parsedEvents = DiagnosticEventFields.parseMergedRecentEvents(
                listOf(rotatedText, activeText, taskJournalEvents),
                maxChars = 600_000
            )
            val parsedSummary = DiagnosticEventFields.summarize(parsedEvents)
            val activeErrors = DiagnosticEventFields.countField(activeText, "severity", "ERROR")
            val rotatedErrors = DiagnosticEventFields.countField(rotatedText, "severity", "ERROR")
            runOnUiThread {
                if (generation != refreshGeneration || isFinishing || isDestroyed) return@runOnUiThread
                indexedEntries = parsedEvents
                indexedSummary = parsedSummary
                activeErrorCount = activeErrors
                rotatedErrorCount = rotatedErrors
                cachedStorageBytes = storageBytes
                cachedRetentionMb = retentionMb
                snapshotComplete = completeSnapshot
                updateAutoCaptureButton()
                render()
            }
        }
    }

    override fun onDestroy() {
        refreshGeneration++
        diagnosticsRefreshReader.shutdownNow()
        diagnosticsReader.shutdownNow()
        super.onDestroy()
    }

    private fun updateAutoCaptureButton() {
        if (!::autoCaptureButton.isInitialized) return
        autoCaptureButton.text = if (DiagnosticCenter.isAutoCaptureEnabled(this)) "全局自动采集：已开启（点击关闭）" else "全局自动采集：已关闭（点击开启）"
    }

    private fun toggleAutoCapture() {
        val enabled = !DiagnosticCenter.isAutoCaptureEnabled(this)
        DiagnosticCenter.setAutoCaptureEnabled(this, enabled)
        updateAutoCaptureButton()
        refresh()
        Toast.makeText(this, if (enabled) "已开启全局运行采集" else "已关闭常规采集，崩溃记录仍会保留", Toast.LENGTH_SHORT).show()
    }

    private fun render() {
        // The expensive split/field parse/timestamp sort is performed once per refresh on
        // diagnosticsReader. This method only filters indexed records and updates reusable
        // card views, keeping keyboard filtering responsive on large diagnostic snapshots.
        val entries = indexedEntries
        val stats = indexedSummary
        val totalLogKb = cachedStorageBytes / 1024
        val latestPerformance = entries.lastOrNull { it.event == "运行性能快照" }
        val performanceSummary = latestPerformance?.let {
            val pss = DiagnosticEventFields.value(it.raw, "processPssKb").ifBlank { "—" }
            val heap = DiagnosticEventFields.value(it.raw, "javaHeapUsagePercent").ifBlank { "—" }
            val cpu = DiagnosticEventFields.value(it.raw, "cpuSingleCorePercent").ifBlank { "—" }
            val foreground = when (DiagnosticEventFields.value(it.raw, "appForeground")) {
                "true" -> "前台"
                "false" -> "后台"
                else -> "—"
            }
            val free = DiagnosticEventFields.value(it.raw, "appInternalAvailableBytes").toLongOrNull()
                ?.let { bytes -> String.format(Locale.ROOT, "%.0f", bytes / (1024.0 * 1024.0)) } ?: "—"
            "最近性能采样：${foreground} · PSS ${pss} KB · Java 堆 ${heap}% · CPU ${cpu}% · 内部可用 ${free} MB"
        } ?: "最近性能采样：暂无（应用进程运行期间约每分钟自动采集，后台任务也会记录）"
        val snapshotLabel = if (snapshotComplete) {
            "快照状态：完整（主日志、轮转日志与任务日志）"
        } else {
            "快照状态：临时只读视图（日志写入队列未能及时排空，最新事件可能尚未落盘）"
        }
        summary.text = "共 ${entries.size} 条记录    崩溃 ${stats.crashes}    错误 ${stats.errors}    警告 ${stats.warnings}    重复故障 ${stats.duplicateFaults}\\n当前错误 ${activeErrorCount} / 上轮错误 ${rotatedErrorCount}    任务事件 ${stats.taskEvents} / ${stats.distinctTasks} 个任务\\n诊断总占用 ${totalLogKb} KB / 主日志上限 ${cachedRetentionMb} MB\\n${snapshotLabel}\\n${performanceSummary}\\n${DiagnosticCenter.healthSummary()}"
        val query = search.text?.toString()?.trim().orEmpty()
        val taskIdQuery = taskIdFilter.text?.toString()?.trim().orEmpty()
        val operationQuery = operationFilter.text?.toString()?.trim().orEmpty()
        val filtered = entries.filter { entry ->
            (severity == "全部" || entry.severity == severity) &&
            (category == "全部" || diagnosticCategoryLabel(entry.category) == category || entry.category == category || entry.category == category.lowercase(Locale.ROOT)) &&
            (taskStatus == "全部" || entry.taskStatus == taskStatus) &&
            (taskIdQuery.isEmpty() || entry.taskId.contains(taskIdQuery, ignoreCase = true)) &&
            (operationQuery.isEmpty() || entry.operation.contains(operationQuery, ignoreCase = true)) &&
            (query.isEmpty() || entry.raw.contains(query, ignoreCase = true))
        }
        val newestFirst = filtered.asReversed()
        visibleEntries = newestFirst
        if (newestFirst.isEmpty()) {
            eventFooterCard?.let { eventList.removeView(it) }
            eventCards.forEach { card -> if (card.parent === eventList) eventList.removeView(card) }
            val empty = emptyStateCard ?: TextView(this).apply {
                textSize = 13f
                setTextColor(com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(muted, card, preferMuted = true))
                setPadding(dp(16), dp(20), dp(16), dp(20))
                setBackgroundColor(card)
            }.also { emptyStateCard = it }
            empty.text = "没有匹配的诊断记录。\n\n提示：点击单条事件可查看完整字段、异常链和自动分析建议。"
            if (empty.parent !== eventList) eventList.addView(empty)
            return
        }

        emptyStateCard?.let { eventList.removeView(it) }
        eventFooterCard?.let { eventList.removeView(it) }
        val visibleCount = minOf(300, newestFirst.size)
        while (eventCards.size < visibleCount) eventCards.add(createEventCard())
        for (index in 0 until visibleCount) {
            val cardView = eventCards[index]
            if (cardView.parent !== eventList) {
                eventList.addView(cardView, index, eventCardLayoutParams())
            } else if (eventList.indexOfChild(cardView) != index) {
                eventList.removeView(cardView)
                eventList.addView(cardView, index, eventCardLayoutParams())
            }
            val entry = newestFirst[index]
            cardView.tag = entry
            cardView.text = eventPreview(entry)
        }
        for (index in eventCards.lastIndex downTo visibleCount) {
            val cardView = eventCards[index]
            if (cardView.parent === eventList) eventList.removeView(cardView)
        }
        if (newestFirst.size > 300) {
            val footer = eventFooterCard ?: TextView(this).apply {
                textSize = 11f
                setTextColor(com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(muted, card, preferMuted = true))
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }.also { eventFooterCard = it }
            footer.text = "当前显示最新 300 条；筛选结果共 ${newestFirst.size} 条。复制按钮可复制全部筛选结果。"
            eventList.addView(footer)
        }
    }

    private fun showOverview() {
        val entries = indexedEntries
        val faults = entries.filter { it.severity.equals("ERROR", true) || it.severity.equals("WARN", true) || it.category == "崩溃" }
        val groups = faults.groupBy { it.faultSignature.ifBlank { it.faultClass.ifBlank { "${it.category} / ${it.event}" } } }.entries.sortedByDescending { it.value.size }
        val tasks = entries.filter { it.taskId.isNotBlank() }.groupBy { it.taskId }.entries.sortedByDescending { it.value.maxOfOrNull { e -> e.epochMillis } ?: 0L }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(16), dp(16), dp(16), dp(12)) }
        root.addView(TextView(this).apply { text = "诊断分析 · 当前快照"; textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD) })
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun heading(label: String) {
            body.addView(TextView(this).apply { text = label; textSize = 16f; setTextColor(accent); setPadding(0, dp(14), 0, dp(6)) })
        }
        fun item(label: String, click: (() -> Unit)? = null) {
            body.addView(TextView(this).apply {
                text = label; textSize = 14f; setTextColor(ink); setPadding(dp(12), dp(12), dp(12), dp(12)); setBackgroundColor(card)
                if (click != null) { isFocusable = true; setOnClickListener { click() } }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
        }
        heading("故障聚合 · ${groups.size} 类 / ${faults.size} 条")
        if (groups.isEmpty()) item("当前快照没有错误或警告记录。")
        for ((_, records) in groups.take(50)) {
            val latest = records.maxByOrNull { it.epochMillis } ?: continue
            val cause = DiagnosticEventFields.value(latest.raw, "rootCauseCandidate")
            item("${records.size} 次 · ${latest.faultClass.ifBlank { diagnosticCategoryLabel(latest.category) }}\n${latest.event}\n${cause.ifBlank { "无自动原因记录" }}\n点击查看最近一次") { showEventDetail(latest) }
        }
        if (groups.size > 50) item("仅显示前 50 类；其余可在日志搜索中查看。")
        heading("运行性能监控")
        val latestSample = entries.lastOrNull { it.event == "运行性能快照" }
        if (latestSample == null) {
            item("尚无周期性能样本。应用处于前台运行期间约每分钟自动记录一次；系统内存压力和主线程卡顿会单独记录。")
        } else {
            fun metric(key: String, suffix: String = ""): String {
                val value = DiagnosticEventFields.value(latestSample.raw, key)
                return if (value.isBlank()) "—" else value + suffix
            }
            item(
                "最近采样：${latestSample.time}\\n" +
                    "进程 PSS：${metric("processPssKb", " KB")}\\n" +
                    "Java 堆：${metric("javaHeapUsedBytes", " B")} / ${metric("javaHeapMaxBytes", " B")}（${metric("javaHeapUsagePercent", "%")}）\\n" +
                    "Native 堆：${metric("nativeHeapAllocatedBytes", " B")}\\n" +
                    "系统可用内存：${metric("systemAvailableMemoryBytes", " B")}\\n" +
                    "应用私有空间可用：${metric("appInternalAvailableBytes", " B")}\\n" +
                    "采样时状态：${if (metric("appForeground") == "true") "前台" else "后台"}\\n" +
                    "单核等效 CPU：${metric("cpuSingleCorePercent", "%")} · Java 线程估算：${metric("activeJavaThreadsEstimate")}"
            ) { showEventDetail(latestSample) }
        }
        heading("性能事件与异常")
        val perf = entries.filter { diagnosticCategoryLabel(it.category) == "性能" }.asReversed()
        if (perf.isEmpty()) item("当前快照无性能事件。")
        for (e in perf.take(20)) item("${e.time} · ${e.event}\n点击查看性能详情") { showEventDetail(e) }
        heading("任务时间线 · ${tasks.size} 个任务")
        if (tasks.isEmpty()) item("当前快照无带任务编号的事件。")
        for ((id, records) in tasks.take(50)) {
            val last = records.maxByOrNull { it.epochMillis } ?: continue
            item("${diagnosticOperationLabel(last.operation)} · ${last.taskStatus.ifBlank { "未知" }}\n$id · ${records.size} 条\n点击查看时间线") { showTaskTimeline(id, records) }
        }
        if (tasks.size > 50) item("仅显示最近 50 个任务。")
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar)
        root.addView(action("关闭") { dialog.dismiss() }, LinearLayout.LayoutParams(-1, dp(48)))
        dialog.setContentView(root); dialog.show(); dialog.window?.setLayout(-1, -1)
    }

    private fun showTaskTimeline(id: String, records: List<DiagnosticEventRecord>) {
        val ordered = records.sortedBy { it.epochMillis }
        val labels = ordered.map { "${it.time} · ${it.taskStatus.ifBlank { it.severity }}\n${it.event}" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("任务时间线\n$id")
            .setItems(labels) { _, index -> showEventDetail(ordered[index]) }
            .setNegativeButton("关闭", null)
            .setPositiveButton("复制时间线") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("任务时间线", ordered.joinToString("\n\n") { it.raw }))
                Toast.makeText(this, "已复制时间线", Toast.LENGTH_SHORT).show()
            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
    }

    private fun eventCardLayoutParams() = LinearLayout.LayoutParams(-1, -2).apply {
        setMargins(0, 0, 0, dp(6))
    }

    private fun createEventCard(): TextView = TextView(this).apply {
        textSize = 12f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setLineSpacing(dp(2).toFloat(), 1f)
        setTextColor(ink)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(card); cornerRadius = dp(14).toFloat(); setStroke(dp(1), palette.divider)
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { view ->
            val entry = view.tag as? DiagnosticEventRecord ?: return@setOnClickListener
                showEventDetail(entry)
        }
    }

    /** Full-screen, selectable event inspector. Copy only the selected record or its stack. */
    private fun showEventDetail(entry: DiagnosticEventRecord) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        val heading = TextView(this).apply {
            text = "事件详情 · " + diagnosticCategoryLabel(entry.category)
            textSize = 22f; setTextColor(ink); setTypeface(null, Typeface.BOLD)
        }
        root.addView(heading)
        val meta = TextView(this).apply {
            text = listOf(entry.time, entry.severity, entry.event, entry.taskId)
                .filter { it.isNotBlank() }.joinToString("  ·  ")
            textSize = 13f; setTextColor(muted); setPadding(0, dp(8), 0, dp(12))
            setTextIsSelectable(true)
        }
        root.addView(meta)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun section(title: String, value: String) {
            if (value.isBlank()) return
            body.addView(TextView(this).apply {
                text = title; textSize = 14f; setTextColor(accent)
                setTypeface(null, Typeface.BOLD); setPadding(dp(12), dp(12), dp(12), dp(4))
            })
            body.addView(TextView(this).apply {
                text = value; textSize = 13f; setTextColor(ink); typeface = Typeface.MONOSPACE
                setTextIsSelectable(true); setPadding(dp(12), dp(4), dp(12), dp(12))
                setBackgroundColor(card)
            })
        }
        fun field(name: String) = DiagnosticEventFields.value(entry.raw, name)
        section("故障分类", entry.faultClass)
        section("可能原因（自动推断）", field("rootCauseCandidate"))
        section("处理建议", field("repairSuggestion"))
        section("性能与任务", listOf("taskId", "operation", "taskPhase", "taskStatus")
            .mapNotNull { key -> field(key).takeIf { it.isNotBlank() }?.let { "$key=$it" } }
            .joinToString("\n"))
        section("性能指标", listOf(
            "elapsedMs", "bytes", "entries", "averageBytesPerSecond", "appForeground",
            "processPssKb", "javaHeapUsedBytes", "javaHeapMaxBytes", "javaHeapUsagePercent",
            "nativeHeapAllocatedBytes", "systemAvailableMemoryBytes", "systemMemoryThresholdBytes",
            "appInternalAvailableBytes", "appInternalTotalBytes", "processCpuTimeMs",
            "cpuSingleCorePercent", "activeJavaThreadsEstimate", "heartbeatDelayMs"
        ).mapNotNull { key ->
            field(key).takeIf { it.isNotBlank() }?.let { "$key=$it" }
        }.joinToString("\n"))
        section("完整原始记录（已脱敏）", entry.raw.trim())
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun copy(label: String, value: String) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
        actions.addView(action("复制记录") { copy("诊断记录", entry.raw.trim()) }, LinearLayout.LayoutParams(0, dp(48), 1f))
        val stack = entry.raw.substringAfter("stackTrace=\n", "")
        if (stack.isNotBlank()) actions.addView(action("复制堆栈") { copy("异常堆栈", stack.trim()) }, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(action("关闭") { dialog.dismiss() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(actions)
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setLayout(-1, -1)
    }

    private fun diagnosticCategoryLabel(raw: String): String {
        val value = raw.trim()
        val key = value.lowercase(Locale.ROOT)
        return when (key) {
            "navigation" -> "导航"; "crash" -> "崩溃"; "performance" -> "性能"; "ui", "interface" -> "界面"
            "hide", "hidden" -> "隐藏"; "extract" -> "提取"; "archive_create", "compress" -> "压缩"
            "archive_extract", "decompress" -> "解压"; "file_manager", "file management" -> "文件管理"
            "thumbnail", "thumbnails" -> "缩略图与图标"; "file_operation" -> "文件操作"; "cache" -> "缓存"
            "task" -> "任务"; "runtime" -> "运行"; "storage" -> "存储"; "permission" -> "权限"
            "diagnostics", "diagnostic" -> "诊断"; "other" -> "其他"
            else -> value.takeIf { it.any { ch -> ch.code in 0x4e00..0x9fff } } ?: "其他"
        }
    }

    private fun diagnosticEventLabel(raw: String): String {
        val value = raw.trim()
        val key = value.lowercase(Locale.ROOT)
        return when {
            key.contains("onpause") -> "页面进入后台"
            key.contains("onresume") -> "页面恢复前台"
            key.contains("oncreate") -> "页面创建"
            key.contains("onstop") -> "页面停止"
            key.contains("onstart") -> "页面启动"
            key.contains("permission") -> "权限状态变化"
            key.contains("timeout") -> "操作超时"
            key.contains("failed") || key.contains("failure") -> "操作失败"
            key.contains("cancel") -> "操作取消"
            key.contains("completed") || key.contains("success") -> "操作完成"
            value.any { it.code in 0x4e00..0x9fff } -> value
            else -> "运行事件"
        }
    }

    private fun diagnosticOperationLabel(raw: String): String {
        val value = raw.trim()
        val key = value.uppercase(Locale.ROOT)
        return when {
            key.contains("ARCHIVE_CREATE") || key.contains("COMPRESS") -> "创建压缩包"
            key.contains("ARCHIVE_EXTRACT") || key.contains("DECOMPRESS") -> "解压压缩包"
            key.contains("COPY") -> "复制文件"
            key.contains("MOVE") -> "移动文件"
            key.contains("DELETE") -> "删除文件"
            key.contains("RENAME") -> "重命名"
            key.contains("THUMB") -> "缩略图处理"
            key.contains("NAVIGATION") -> "目录导航"
            value.any { it.code in 0x4e00..0x9fff } -> value
            else -> "文件任务"
        }
    }


    private fun diagnosticFaultLabel(raw: String): String {
        val key = raw.trim().substringAfterLast('.').lowercase(Locale.ROOT)
        return when {
            key.contains("outofmemory") -> "内存不足"
            key.contains("security") || key.contains("permission") -> "权限或安全限制"
            key.contains("filenotfound") || key.contains("nosuchfile") -> "文件不存在"
            key.contains("ioexception") || key.contains("eofexception") -> "文件读写异常"
            key.contains("password") || key.contains("decrypt") -> "密码或解密失败"
            key.contains("timeout") -> "操作超时"
            key.contains("cancel") || key.contains("interrupt") -> "任务取消或中断"
            key.contains("illegalargument") -> "参数错误"
            key.contains("illegalstate") -> "状态异常"
            key.contains("classcastexception") -> "数据类型不匹配"
            key.contains("indexoutofbounds") -> "索引越界"
            key.contains("nullpointer") -> "空对象访问"
            raw.any { it.code in 0x4e00..0x9fff } -> raw
            else -> "其他异常"
        }
    }

    private fun eventPreview(entry: DiagnosticEventRecord): String {
        val level = when (entry.severity.uppercase(Locale.ROOT)) { "ERROR" -> "错误"; "WARN", "WARNING" -> "警告"; else -> "信息" }
        val categoryValue = diagnosticCategoryLabel(entry.category.ifBlank { "其他" })
        val eventValue = diagnosticEventLabel(entry.event.ifBlank { "诊断事件" })
        return buildString {
            append("[").append(level).append("] ").append(categoryValue).append(" · ").append(eventValue)
            if (entry.time.isNotBlank()) append("\n").append(entry.time)
            if (entry.taskId.isNotBlank()) append("\n任务：").append(diagnosticOperationLabel(entry.operation.ifBlank { "文件操作" }))
                .append(" / ").append(when (entry.taskStatus.uppercase(Locale.ROOT)) {
                    "QUEUED" -> "排队中"; "STARTED" -> "已启动"; "RUNNING" -> "运行中"; "COMPLETED" -> "已完成"
                    "FAILED" -> "失败"; "CANCELLED" -> "已取消"; "PAUSED" -> "已暂停"; "RETRYING" -> "重试中"
                    else -> "进行中"
                }).append("\nID：").append(entry.taskId)
            if (entry.faultClass.isNotBlank()) append("\n故障归类：").append(diagnosticFaultLabel(entry.faultClass))
            append("\n点击查看完整详情")
        }
    }

    private fun copyVisible() {
        val entries = visibleEntries
        if (entries.isEmpty()) return
        // Build the potentially large clipboard payload only after the user requests Copy.
        val text = entries.joinToString("\n\n────────────────────────────────\n\n") { it.raw }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("诊断日志", text))
        Toast.makeText(this, "当前筛选日志已复制", Toast.LENGTH_SHORT).show()
    }

    private fun export() {
        Toast.makeText(this, "正在后台整理脱敏诊断包…", Toast.LENGTH_SHORT).show()
        diagnosticsReader.execute {
            val result = runCatching { DiagnosticBundleExporter.exportSanitizedZip(applicationContext) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val zip = result.getOrNull()
                when {
                    result.isFailure -> Toast.makeText(this, "导出失败：${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    zip == null -> Toast.makeText(this, "暂无可导出的诊断记录", Toast.LENGTH_SHORT).show()
                    else -> runCatching {
                        startActivity(Intent.createChooser(DiagnosticBundleExporter.buildShareIntent(this, zip), "分享脱敏诊断日志"))
                    }.onFailure { Toast.makeText(this, "分享失败：${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun exportTaskChain() {
        val taskId = taskIdFilter.text?.toString()?.trim().orEmpty().ifBlank { search.text?.toString()?.trim().orEmpty() }
        if (taskId.isBlank()) {
            Toast.makeText(this, "请先输入任务 ID（UUID）或任务中心编号（historyId）", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在后台整理任务事件链…", Toast.LENGTH_SHORT).show()
        diagnosticsReader.execute {
            val result = runCatching { DiagnosticBundleExporter.exportTaskZip(applicationContext, taskId) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val zip = result.getOrNull()
                when {
                    result.isFailure -> Toast.makeText(this, "任务报告导出失败：${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    zip == null -> {
                        val historyId = taskId.toLongOrNull()?.takeIf { it > 0L }
                        val conflict = historyId?.let { DiagnosticTaskCorrelationStore.lookupTaskId(applicationContext, it).conflict } == true
                        Toast.makeText(
                            this,
                            if (conflict) "该任务编号存在多个诊断 UUID 映射，已停止自动匹配；请使用明确的任务 UUID 导出。"
                            else "没有找到该任务编号对应的诊断事件链；请确认编号完整且任务已产生诊断记录",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    else -> runCatching {
                        startActivity(Intent.createChooser(DiagnosticBundleExporter.buildShareIntent(this, zip), "分享任务诊断事件链"))
                    }.onFailure { Toast.makeText(this, "分享失败：${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun confirmClear() {
        android.app.AlertDialog.Builder(this).setTitle("清空诊断日志？")
            .setMessage("清空后将无法再从本机查看此前的故障记录。建议先导出备份。")
            .setNegativeButton("取消", null).setPositiveButton("清空") { _, _ ->
                Toast.makeText(this, "正在清理诊断记录…", Toast.LENGTH_SHORT).show()
                diagnosticsReader.execute {
                    val cleared = DiagnosticCenter.clear(applicationContext)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (cleared) {
                            refresh()
                            Toast.makeText(this, "诊断日志已清空", Toast.LENGTH_SHORT).show()
                        } else Toast.makeText(this, "清空失败或写入队列超时", Toast.LENGTH_SHORT).show()
                    }
                }
            }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this@DiagnosticsActivity) }
    }
}
