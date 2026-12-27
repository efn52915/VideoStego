package com.example.videostego

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.work.Configuration
import com.example.videostego.archive.ArchiveEditRecovery
import java.io.File
import java.util.concurrent.Executors

/** Initializes crash recovery before archive editing can be started. */
class VideoStegoApplication : Application(), Configuration.Provider {
    private val startedActivityCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val appIsForeground = java.util.concurrent.atomic.AtomicBoolean(false)

    // Quick Win (优化方案 Phase 0): WorkManager 线程池隔离。
    // 默认 Executor 使用 2×CPU 核数的线程池，CPU 密集型隐写/压缩任务会挤占 IO 任务。
    // 固定 4 线程的 IO 池确保文件复制/SAF 传输等 IO 任务始终有可用线程。
    private val workManagerExecutor = Executors.newFixedThreadPool(4)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setExecutor(workManagerExecutor)
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()
    override fun onCreate() {
        super.onCreate()
        // The isolated native 7-Zip process must not initialize WorkManager, diagnostics,
        // crash recovery, or application-wide observers a second time.
        if (android.os.Build.VERSION.SDK_INT >= 28 && Application.getProcessName().endsWith(":sevenzip")) return
        com.example.videostego.core.DevicePerformanceProfile.initialize(this)
        DiagnosticLog.bind(this)
        // Reconcile task metadata and UUID-owned transaction artifacts periodically.
        // WorkManager state queries and filesystem cleanup run in background workers;
        // startup and UI threads never wait for them.
        runCatching { PersistentTaskMetadataReconcileWorker.schedule(this) }
        installGlobalCrashLogger()
        // Legacy migration can read and rotate log files; serialize it before the startup
        // event, but keep the operation off the application main thread.
        Thread({
            DiagnosticCenter.migrateLegacy(this)
            DiagnosticCenter.record(this, "运行", "应用进程启动", runtimeSnapshot())
            runCatching { PersistentStegoTaskRecoveryWorker.schedulePendingReceipts(this) }
                .onFailure { DiagnosticCenter.record(this, "任务恢复", "孤立终态回执重新调度失败", it.message.orEmpty(), it, "WARN") }
            runCatching { PersistentArchiveTaskRecoveryWorker.schedule(this) }
                .onFailure { DiagnosticCenter.record(this, "归档恢复", "归档队列恢复 Worker 调度失败", it.message.orEmpty(), it, "WARN") }
        }, "diagnostic-startup-migration").apply { isDaemon = true; start() }
        DiagnosticPerformanceMonitor.start(this)
        registerDiagnosticLifecycle()
        startMainThreadStallMonitor()
        val recoveryDirectory = File(filesDir, "archive-edit-recovery")
        ArchiveEditRecovery.initialize(recoveryDirectory) { report ->
            if (report.recovered > 0 || report.cleaned > 0 || report.conflicts.isNotEmpty()) {
                val summary = buildString {
                    if (report.recovered > 0) append("已恢复 ${report.recovered} 个归档编辑事务。")
                    if (report.cleaned > 0) append("已清理 ${report.cleaned} 个已完成事务。")
                    if (report.conflicts.isNotEmpty()) append("有 ${report.conflicts.size} 个归档恢复冲突，原备份和记录已保留。")
                }
                runCatching {
                    File(recoveryDirectory, "last-recovery-report.txt").writeText(
                        buildString {
                            appendLine(summary)
                            report.conflicts.forEach { appendLine(it) }
                        }
                    )
                }
                if (report.recovered > 0 || report.conflicts.isNotEmpty()) {
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }


    private fun runtimeSnapshot(): String = runCatching {
        val memory = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(memory)
        val storage = android.os.StatFs(filesDir.absolutePath)
        val totalBytes = storage.totalBytes
        val availableBytes = storage.availableBytes
        buildString {
            append("启动时间=").append(System.currentTimeMillis()).append(';')
            append(" lowMemory=").append(memory.lowMemory).append(';')
            append(" availMemBytes=").append(memory.availMem).append(';')
            append(" thresholdBytes=").append(memory.threshold).append(';')
            append(" appStorageTotalBytes=").append(totalBytes).append(';')
            append(" appStorageAvailableBytes=").append(availableBytes).append(';')
            append(" memoryPressure=").append(memory.lowMemory || memory.availMem <= memory.threshold)
        }
    }.getOrElse { "启动时间=${System.currentTimeMillis()}; runtimeSnapshotError=${it.javaClass.simpleName}" }

    private fun registerDiagnosticLifecycle() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                DiagnosticCenter.record(this@VideoStegoApplication, "界面", "页面创建", "activity=${activity.javaClass.simpleName}")
            }
            override fun onActivityResumed(activity: Activity) {
                DiagnosticCenter.record(this@VideoStegoApplication, "界面", "页面进入前台", "activity=${activity.javaClass.simpleName}")
            }
            override fun onActivityPaused(activity: Activity) {
                DiagnosticCenter.record(this@VideoStegoApplication, "界面", "页面进入后台", "activity=${activity.javaClass.simpleName}")
            }
            override fun onActivityStarted(activity: Activity) {
                if (startedActivityCount.incrementAndGet() == 1 && appIsForeground.compareAndSet(false, true)) {
                    DiagnosticPerformanceMonitor.setForeground(true)
                    DiagnosticCenter.record(this@VideoStegoApplication, "运行", "应用进入前台", "foreground=true")
                }
            }
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivityCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                if (remaining == 0 && appIsForeground.compareAndSet(true, false)) {
                    DiagnosticPerformanceMonitor.setForeground(false)
                    DiagnosticCenter.record(this@VideoStegoApplication, "运行", "应用进入后台", "foreground=false")
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                DiagnosticCenter.record(this@VideoStegoApplication, "界面", "页面销毁", "activity=${activity.javaClass.simpleName}")
            }
        })
    }

    /** Detects main-thread stalls without polling or doing work on the UI thread. */
    private fun startMainThreadStallMonitor() {
        val main = Handler(Looper.getMainLooper())
        val heartbeat = java.util.concurrent.atomic.AtomicLong(SystemClock.uptimeMillis())
        val pulse = object : Runnable {
            override fun run() {
                heartbeat.set(SystemClock.uptimeMillis())
                main.postDelayed(this, 500L)
            }
        }
        main.post(pulse)
        Thread({
            var lastReportedAt = 0L
            while (!Thread.currentThread().isInterrupted) {
                try { Thread.sleep(1500L) } catch (_: InterruptedException) { return@Thread }
                if (!DiagnosticCenter.isAutoCaptureEnabled(this)) continue
                val now = SystemClock.uptimeMillis()
                val lag = now - heartbeat.get()
                if (lag >= 5000L && now - lastReportedAt >= 10000L) {
                    lastReportedAt = now
                    val mainThread = Looper.getMainLooper().thread
                    val stack = runCatching { mainThread.stackTrace.joinToString("\n") { "    at $it" } }.getOrDefault("主线程堆栈不可用")
                    DiagnosticCenter.record(this, "性能", "检测到主线程疑似卡顿",
                        "heartbeatDelayMs=$lag; thresholdMs=5000; mainThreadState=${mainThread.state}\nmainThreadStack=\n$stack",
                        severity = "ERROR")
                }
            }
        }, "Diagnostic-Stall-Watchdog").apply { isDaemon = true; start() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val severity = when (level) {
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "ERROR"
            android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "WARN"
            else -> "INFO"
        }
        DiagnosticCenter.record(this, "性能", "系统内存压力通知",
            "trimMemoryLevel=$level; severity=$severity", severity = severity)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        val runtime = Runtime.getRuntime()
        val approximateFreeHeap = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        DiagnosticCenter.record(this, "性能", "系统报告低内存",
            "lowMemory=true; approximateFreeHeapBytes=$approximateFreeHeap", severity = "ERROR")
    }

    private fun installGlobalCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                DiagnosticCenter.record(
                    this, "崩溃", "未捕获异常导致应用崩溃",
                    "stage=${DiagnosticCenter.currentStage}; thread=${thread.name}; process=${android.os.Process.myPid()}",
                    throwable, "ERROR"
                )
            }
            if (previous != null) previous.uncaughtException(thread, throwable)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
