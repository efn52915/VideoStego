package com.example.videostego

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentLinkedDeque

/** Central, bounded, privacy-sanitized diagnostic journal shared by UI, workers and crash handler. */
internal object DiagnosticCenter {
    private const val DEFAULT_MAX_BYTES = 2L * 1024L * 1024L
    private const val DEFAULT_RETENTION_MB = (DEFAULT_MAX_BYTES / (1024L * 1024L)).toInt()
    private const val KEY_RETENTION_MB = "diagnostic_retention_limit_mb"
    private val lock = Any()
    // Changes on every process start, allowing durable events to be grouped across restarts.
    private val processSessionId = UUID.randomUUID().toString()
    private val droppedEvents = AtomicLong(0L)
    private val totalDroppedEvents = AtomicLong(0L)
    private val writeFailures = AtomicLong(0L)
    private val criticalOverflow = ConcurrentLinkedDeque<PendingCritical>()
    private val criticalOverflowDropped = AtomicLong(0L)
    @Volatile private var lastWriteFailure: String = ""
    @Volatile private var cachedAppVersion: String = "unknown"
    @Volatile private var cachedAppVersionLoaded = false
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { runnable -> Thread(runnable, "Diagnostic-Writer").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    @Volatile var currentStage: String = "应用运行"
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT) }
    private data class PendingCritical(
        val context: Context, val category: String, val event: String,
        val detail: String, val error: Throwable?, val severity: String
    )

    private const val PREFS = "diagnostic_center_settings"
    private const val KEY_NAV_TRACE = "navigation_trace_enabled"
    private const val KEY_APK_ICON_TRACE = "apk_icon_trace_enabled"
    private const val KEY_AUTO_CAPTURE = "auto_capture_enabled"

    fun isAutoCaptureEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CAPTURE, true)

    fun setAutoCaptureEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        // Persist the transition while the previous state still permits its event to be queued.
        val wasEnabled = isAutoCaptureEnabled(app)
        if (wasEnabled && !enabled) record(app, "诊断", "关闭全局自动采集", "autoCaptureEnabled=false", severity = "INFO")
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CAPTURE, enabled).apply()
        if (!wasEnabled && enabled) record(app, "诊断", "开启全局自动采集", "autoCaptureEnabled=true", severity = "INFO")
    }

    /** One stable task id is shared by all stages of a single user-visible operation. */
    fun taskStart(context: Context, taskId: String, operation: String, detail: String = "") {
        taskEvent(context, taskId, operation, "开始", detail, "INFO")
    }

    fun taskStage(context: Context, taskId: String, operation: String, stage: String, detail: String = "") {
        taskEvent(context, taskId, operation, stage, detail, "INFO")
    }

    fun taskFinish(context: Context, taskId: String, operation: String, result: String, startedAtElapsed: Long, error: Throwable? = null) {
        val elapsed = (android.os.SystemClock.elapsedRealtime() - startedAtElapsed).coerceAtLeast(0L)
        val severity = DiagnosticTaskEventPolicy.terminalSeverity(result, error != null)
        taskEvent(context, taskId, operation, result, "elapsedMs=$elapsed", severity, error)
    }


    /** Store aggregate throughput for completed ordinary archive tasks without file paths. */
    fun taskPerformance(context: Context, taskId: String, operation: String, elapsedMs: Long, bytes: Long, entryCount: Int) {
        val safeElapsed = elapsedMs.coerceAtLeast(1L)
        val safeBytes = bytes.coerceAtLeast(0L)
        val bytesPerSecond = (safeBytes.toDouble() * 1000.0 / safeElapsed.toDouble()).toLong()
        taskEvent(
            context, taskId, operation, "性能摘要",
            "elapsedMs=$elapsedMs; bytes=$safeBytes; entries=${entryCount.coerceAtLeast(0)}; averageBytesPerSecond=$bytesPerSecond",
            "INFO"
        )
    }

    private fun taskEvent(context: Context, taskId: String, operation: String, stage: String, detail: String, severity: String, error: Throwable? = null) {
        record(context, "任务", "任务事件", "taskId=$taskId\noperation=$operation\nstage=$stage\n$detail", error, severity)
    }

    private fun appVersion(context: Context): String {
        if (!cachedAppVersionLoaded) synchronized(lock) {
            if (!cachedAppVersionLoaded) {
                cachedAppVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "unknown"
                cachedAppVersionLoaded = true
            }
        }
        return cachedAppVersion
    }

    fun recordLog(context: Context, category: String, level: String, tag: String, message: String, error: Throwable? = null) {
        if (!isAutoCaptureEnabled(context)) return
        val severity = when (level.uppercase(Locale.ROOT)) {
            "E", "ERROR", "ASSERT" -> "ERROR"
            "W", "WARN" -> "WARN"
            else -> "INFO"
        }
        record(context, category, "[$tag] $message", error = error, severity = severity)
    }

    fun isApkIconTraceEnabled(context: Context): Boolean = isAutoCaptureEnabled(context) ||
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_APK_ICON_TRACE, false)

    fun setApkIconTraceEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_APK_ICON_TRACE, enabled).apply()
        record(context, "图标", if (enabled) "开启 APK 图标诊断" else "关闭 APK 图标诊断", "apkIconTraceEnabled=$enabled")
    }

    fun isNavigationTraceEnabled(context: Context): Boolean = isAutoCaptureEnabled(context) ||
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NAV_TRACE, false)

    fun setNavigationTraceEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NAV_TRACE, enabled).apply()
        record(context, "导航", if (enabled) "开始导航追踪" else "停止导航追踪", "navigationTraceEnabled=$enabled")
    }

    fun recordNavigation(
        context: Context, event: String, detail: String = "",
        severity: String = "INFO", error: Throwable? = null
    ) {
        if (!isNavigationTraceEnabled(context)) return
        record(context, "导航", event, detail, error, severity)
    }

    fun processSessionId(): String = processSessionId

    fun file(context: Context): File = File(context.applicationContext.filesDir, "stego_crash.log")

    fun retentionLimitMb(context: Context): Int = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getInt(KEY_RETENTION_MB, DEFAULT_RETENTION_MB).let { if (it in listOf(1, 2, 4, 8)) it else DEFAULT_RETENTION_MB }

    fun setRetentionLimitMb(context: Context, value: Int) {
        val normalized = value.coerceIn(1, 8).let { if (it in listOf(1, 2, 4, 8)) it else DEFAULT_RETENTION_MB }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_RETENTION_MB, normalized).apply()
        record(context, "诊断", "调整主日志保留上限", "limitMb=$normalized")
    }

    private fun retentionLimitBytes(context: Context): Long =
        retentionLimitMb(context).toLong() * 1024L * 1024L

    fun totalStoredBytes(context: Context): Long {
        val active = file(context)
        val rotated = File(active.parentFile, active.name + ".1")
        val logBytes = active.length() + rotated.length()
        val taskBytes = PersistentTaskDiagnosticJournal.snapshotAll(context).toByteArray(Charsets.UTF_8).size.toLong()
        return logBytes + taskBytes
    }

    fun migrateLegacy(context: Context) {
        synchronized(lock) {
            runCatching {
                val target = file(context)
                val legacy = File(context.getExternalFilesDir(null) ?: context.filesDir, "stego_crash.log")
                val sameFile = runCatching { target.canonicalFile == legacy.canonicalFile }.getOrDefault(false)
                if (!sameFile && legacy.isFile && legacy.length() > 0L) {
                    target.parentFile?.mkdirs()
                    // Append even if a new-process event has already created the target;
                    // startup/lifecycle logging can race this background migration.
                    DiagnosticLogSanitizer.appendSanitizedFromFile(target, legacy, retentionLimitBytes(context))
                    legacy.renameTo(File(legacy.parentFile, "stego_crash.log.migrated"))
                }
            }
        }
    }

    private fun isCategoryCaptureEnabled(context: Context, category: String): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return when (category) {
            "导航" -> prefs.getBoolean(KEY_NAV_TRACE, false)
            "图标" -> prefs.getBoolean(KEY_APK_ICON_TRACE, false)
            else -> false
        }
    }

    fun record(context: Context, category: String, event: String, detail: String = "", error: Throwable? = null, severity: String = "INFO") {
        // Global capture is the default gate, but explicit per-category switches must remain
        // effective when global capture is off. Keep crash and diagnostic-setting events too.
        if (!isAutoCaptureEnabled(context) && category != "崩溃" && category != "诊断" &&
            !isCategoryCaptureEnabled(context, category)) return

        currentStage = "$category：$event"
        val appContext = context.applicationContext
        if (category == "崩溃") {
            // Uncaught exceptions may be followed immediately by process termination, so this
            // path deliberately bypasses the asynchronous writer.
            appendRaw(appContext, buildReport(appContext, category, event, detail, error, severity))
            return
        }

        // Build the report on the single writer thread. In particular, avoid PackageManager
        // lookups and stack-trace formatting on the UI thread for high-volume diagnostic calls.
        // The dropped-event counter is consumed only after this event has been accepted by the
        // executor; if the queue rejects it, the counter remains available for the next event.
        try {
            writer.execute {
                drainCriticalOverflow()
                val dropped = droppedEvents.getAndSet(0L)
                val report = buildReport(appContext, category, event, detail, error, severity, dropped)
                if (!appendRaw(appContext, report) && dropped > 0L) {
                    // Preserve the pending loss count if the event carrying it cannot be written.
                    droppedEvents.addAndGet(dropped)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Keep ERROR events in a small in-memory reserve; never write synchronously on
            // the caller thread (which may be the UI). Lower-severity events are counted.
            if (severity.equals("ERROR", true) || severity.equals("FATAL", true)) {
                synchronized(criticalOverflow) {
                    if (criticalOverflow.size < 32) {
                        criticalOverflow.addLast(PendingCritical(appContext, category, event, detail, error, severity))
                    } else {
                        criticalOverflowDropped.incrementAndGet()
                        totalDroppedEvents.incrementAndGet()
                    }
                }
            } else {
                droppedEvents.incrementAndGet()
                totalDroppedEvents.incrementAndGet()
            }
        }
    }

    private fun drainCriticalOverflow(): Boolean {
        while (true) {
            val pending = criticalOverflow.pollFirst() ?: return true
            val report = buildReport(
                pending.context, pending.category, pending.event, pending.detail,
                pending.error, pending.severity
            )
            if (!appendRaw(pending.context, report)) {
                criticalOverflow.addFirst(pending)
                return false
            }
        }
    }

    private fun buildReport(
        context: Context,
        category: String,
        event: String,
        detail: String,
        error: Throwable?,
        severity: String,
        previousDroppedEvents: Long = 0L
    ): String = buildString {
        append("\n========== DIAGNOSTIC EVENT ==========\n")
        append("time=").append(timeFormat.get().format(Date())).append('\n')
        append("epochMillis=").append(System.currentTimeMillis()).append('\n')
        append("eventId=").append(UUID.randomUUID()).append('\n')
        append("severity=").append(severity).append('\n')
        append("category=").append(category).append('\n')
        append("event=").append(event).append('\n')
        if (previousDroppedEvents > 0L) append("previousDroppedEvents=").append(previousDroppedEvents).append('\n')
        append("appVersion=").append(appVersion(context)).append('\n')
        append("device=").append(Build.MANUFACTURER).append('/').append(Build.MODEL).append('\n')
        append("android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("pid=").append(Process.myPid()).append("; processSessionId=").append(processSessionId)
            .append("; thread=").append(Thread.currentThread().name).append('\n')
        if (detail.isNotBlank()) append("detail=\n").append(detail).append('\n')
        val taskId = Regex("(?:^|\\n)taskId=([^\\r\\n]+)").find(detail)?.groupValues?.get(1)
        val operation = Regex("(?:^|\\n)operation=([^\\r\\n]+)").find(detail)?.groupValues?.get(1)
        val phase = Regex("(?:^|\\n)stage=([^\\r\\n]+)").find(detail)?.groupValues?.get(1)
        if (!taskId.isNullOrBlank()) {
            append("taskId=").append(taskId).append('\n')
            append("operation=").append(operation.orEmpty()).append('\n')
            append("taskPhase=").append(phase.orEmpty()).append('\n')
            val taskStatus = DiagnosticTaskEventPolicy.statusForStage(phase.orEmpty(), severity)
            append("taskStatus=").append(taskStatus).append('\n')
        }
        if (error != null) {
            val analysis = DiagnosticFaultAnalyzer.analyze(error, detail)
            append("faultClass=").append(analysis.faultClass).append('\n')
            append("rootCauseCandidate=").append(DiagnosticLogSanitizer.sanitize(analysis.rootCause)).append('\n')
            append("faultSignature=").append(analysis.signature).append('\n')
            append("sameSignatureOccurrences=").append(analysis.repeatedCount).append('\n')
            append("repairSuggestion=").append(analysis.recommendation).append('\n')
            append("exceptionClass=").append(error.javaClass.name).append('\n')
            append("exceptionMessage=").append(DiagnosticLogSanitizer.sanitize(error.message ?: "(no message)")).append('\n')
            var cause = error.cause
            var depth = 0
            while (cause != null && depth++ < 12) {
                append("causedBy[").append(depth).append("]=").append(cause.javaClass.name).append(": ")
                    .append(DiagnosticLogSanitizer.sanitize(cause.message ?: "")).append('\n')
                cause = cause.cause
            }
            append("stackTrace=\n").append(DiagnosticLogSanitizer.sanitize(error.stackTraceToString())).append('\n')
        }
    }

    fun appendRaw(context: Context, raw: String): Boolean {
        return try {
            synchronized(lock) {
                DiagnosticLogSanitizer.appendSanitized(file(context), raw, retentionLimitBytes(context))
            }
            true
        } catch (error: Throwable) {
            writeFailures.incrementAndGet()
            lastWriteFailure = DiagnosticLogSanitizer.sanitize(
                "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            ).take(240)
            false
        }
    }

    /** Runtime health counters are shown separately; they must not depend on another log write. */
    fun healthSummary(): String = buildString {
        append("队列待写 ").append(writer.queue.size)
        append(" · 关键错误缓冲 ").append(criticalOverflow.size).append("/32")
        append(" · 关键错误缓冲溢出 ").append(criticalOverflowDropped.get())
        append(" · 累计丢弃 ").append(totalDroppedEvents.get())
        append(" · 写盘失败 ").append(writeFailures.get())
        if (lastWriteFailure.isNotBlank()) append(" · 最近写盘错误：").append(lastWriteFailure)
    }

    /** Read both generations in chronological order; the UI must not hide rotated history. */
    fun read(context: Context, maxChars: Int = 600_000): String = synchronized(lock) {
        runCatching {
            val active = file(context)
            val rotated = File(active.parentFile, active.name + ".1")
            val combined = buildString {
                if (rotated.isFile) append(rotated.readText(Charsets.UTF_8))
                if (active.isFile) append(active.readText(Charsets.UTF_8))
            }
            combined.takeLast(maxChars.coerceAtLeast(0))
        }.getOrDefault("")
    }

    data class LogSnapshot(val active: String, val rotated: String)

    /** Drain the writer and capture active + rotated files under the same file lock. */
    fun readSnapshotAfterDrain(context: Context, timeoutMs: Long = 10_000L): LogSnapshot? {
        // A timeout is not a successful drain. Returning null prevents exporters from
        // silently presenting a partial event chain as a complete report.
        val drained = runCatching {
            writer.submit<Boolean> { drainCriticalOverflow() }.get(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!drained) return null
        return synchronized(lock) {
            runCatching {
                val activeFile = file(context)
                val rotatedFile = File(activeFile.parentFile, activeFile.name + ".1")
                LogSnapshot(
                    active = if (activeFile.isFile) activeFile.readText(Charsets.UTF_8) else "",
                    rotated = if (rotatedFile.isFile) rotatedFile.readText(Charsets.UTF_8) else ""
                )
            }.getOrNull()
        }
    }

    /** Backward-compatible active-log reader. */
    fun readAllAfterDrain(context: Context, timeoutMs: Long = 10_000L): String? =
        readSnapshotAfterDrain(context, timeoutMs)?.active

    fun clear(context: Context): Boolean {
        // A barrier drains all events queued before the clear action. Events created after
        // the barrier are intentionally retained as new diagnostics.
        return runCatching {
            writer.submit {
                check(drainCriticalOverflow()) { "关键错误缓冲尚未成功写入，已取消清空" }
                synchronized(lock) {
                    file(context).writeText("诊断日志已清空：${timeFormat.get().format(Date())}\n", Charsets.UTF_8)
                    File(context.filesDir, "stego_crash.log.1").delete()
                    check(PersistentTaskDiagnosticJournal.clearAll(context)) { "持久任务诊断记录清理失败" }
                    droppedEvents.set(0L)
                    totalDroppedEvents.set(0L)
                    criticalOverflowDropped.set(0L)
                    writeFailures.set(0L)
                    lastWriteFailure = ""
                }
            }.get(5, TimeUnit.SECONDS)
            true
        }.getOrDefault(false)
    }
}
