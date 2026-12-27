package com.example.videostego

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-overhead process monitor. Samples only while at least one Activity is started,
 * and persists aggregate resource figures rather than file names or user content.
 */
internal object DiagnosticPerformanceMonitor {
    private val started = AtomicBoolean(false)
    private val foreground = AtomicBoolean(false)
    private val lastSampleAt = AtomicLong(0L)
    private val lastCpuTime = AtomicLong(-1L)
    private val lastCpuWallTime = AtomicLong(-1L)
    @Volatile private var appContext: Context? = null

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "Diagnostic-Performance").apply { isDaemon = true }
    }

    fun start(context: Context) {
        appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        executor.scheduleWithFixedDelay(
            { capture("periodic") },
            10L,
            DiagnosticPerformancePolicy.SAMPLE_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    fun setForeground(isForeground: Boolean) {
        val changed = foreground.getAndSet(isForeground) != isForeground
        if (changed && isForeground) executor.execute { capture("foreground") }
    }

    private fun capture(trigger: String) {
        val context = appContext ?: return
        // Background archive/copy workers may still be active after every Activity stops.
        // Keep low-frequency sampling enabled while the process is alive; avoid waking the
        // device every few seconds just to poll a foreground-only condition.
        if (!DiagnosticCenter.isAutoCaptureEnabled(context)) return

        val now = SystemClock.elapsedRealtime()
        val previousSample = lastSampleAt.get()
        if (!DiagnosticPerformancePolicy.shouldCapture(now, previousSample)) return
        lastSampleAt.set(now)

        try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val systemMemory = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(systemMemory)

            @Suppress("DEPRECATION")
            val processMemory = activityManager.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()
            val runtime = Runtime.getRuntime()
            val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            val heapMax = runtime.maxMemory().coerceAtLeast(0L)
            val nativeHeap = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0L)
            val storage = StatFs(context.filesDir.absolutePath)
            val availableStorage = storage.availableBytes.coerceAtLeast(0L)
            val totalStorage = storage.totalBytes.coerceAtLeast(0L)

            val cpuNow = Process.getElapsedCpuTime().coerceAtLeast(0L)
            val previousCpu = lastCpuTime.getAndSet(cpuNow)
            val previousWall = lastCpuWallTime.getAndSet(now)
            val cpuPercent = if (previousCpu >= 0L && previousWall >= 0L) {
                DiagnosticPerformancePolicy.cpuSingleCorePercent(cpuNow - previousCpu, now - previousWall)
            } else 0

            val severity = DiagnosticPerformancePolicy.severity(systemMemory.lowMemory, availableStorage)
            val detail = buildString {
                append("trigger=").append(trigger).append('\n')
                append("appForeground=").append(foreground.get()).append('\n')
                append("sampleIntervalMs=").append(if (previousSample > 0L) now - previousSample else 0L).append('\n')
                append("processPssKb=").append(processMemory?.totalPss ?: -1).append('\n')
                append("javaHeapUsedBytes=").append(heapUsed).append('\n')
                append("javaHeapMaxBytes=").append(heapMax).append('\n')
                append("javaHeapUsagePercent=").append(DiagnosticPerformancePolicy.heapUsagePercent(heapUsed, heapMax)).append('\n')
                append("nativeHeapAllocatedBytes=").append(nativeHeap).append('\n')
                append("systemAvailableMemoryBytes=").append(systemMemory.availMem).append('\n')
                append("systemMemoryThresholdBytes=").append(systemMemory.threshold).append('\n')
                append("systemLowMemory=").append(systemMemory.lowMemory).append('\n')
                append("appInternalAvailableBytes=").append(availableStorage).append('\n')
                append("appInternalTotalBytes=").append(totalStorage).append('\n')
                append("processCpuTimeMs=").append(cpuNow).append('\n')
                append("cpuSingleCorePercent=").append(cpuPercent).append('\n')
                append("activeJavaThreadsEstimate=").append(Thread.activeCount())
            }
            DiagnosticCenter.record(context, "性能", "运行性能快照", detail, severity = severity)
        } catch (failure: Throwable) {
            DiagnosticCenter.record(
                context, "性能", "运行性能快照采集失败",
                "trigger=$trigger; exceptionClass=${failure.javaClass.name}",
                failure, "WARN"
            )
        }
    }
}
