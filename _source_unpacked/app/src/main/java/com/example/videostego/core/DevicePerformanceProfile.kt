package com.example.videostego.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.util.Locale

/** Device-aware I/O and crypto scheduling policy shared by foreground and WorkManager tasks. */
internal object DevicePerformanceProfile {
    const val MODE_ECO = 0
    const val MODE_BALANCED = 1
    const val MODE_HIGH = 2
    const val MODE_EXTREME = 3
    const val MODE_AUTO_MAX = 4

    const val BUFFER_1M = 1 * 1024 * 1024
    const val BUFFER_4M = 4 * 1024 * 1024
    const val BUFFER_8M = 8 * 1024 * 1024
    const val BUFFER_16M = 16 * 1024 * 1024

    @Volatile private var appContext: Context? = null
    @Volatile private var selectedMode: Int = MODE_AUTO_MAX
    @Volatile private var previousCpuTotal: Long = -1L
    @Volatile private var previousCpuIdle: Long = -1L

    /** Returns a rolling system CPU busy percentage from /proc/stat, or null when unavailable. */
    @Synchronized fun cpuUsagePercent(): Int? = runCatching {
        val fields = java.io.File("/proc/stat").useLines { lines ->
            lines.firstOrNull()?.trim()?.split(Regex("\\s+"))
        } ?: return null
        if (fields.firstOrNull() != "cpu" || fields.size < 5) return null
        val values = fields.drop(1).map { it.toLongOrNull() ?: 0L }
        val total = values.sum()
        val idle = values.getOrElse(3) { 0L } + values.getOrElse(4) { 0L }
        val oldTotal = previousCpuTotal
        val oldIdle = previousCpuIdle
        previousCpuTotal = total
        previousCpuIdle = idle
        if (oldTotal < 0L || total <= oldTotal) null
        else (((total - oldTotal - (idle - oldIdle)).coerceAtLeast(0L) * 100L) /
            (total - oldTotal).coerceAtLeast(1L)).toInt().coerceIn(0, 100)
    }.getOrNull()

    data class DeviceInfo(
        val totalRamBytes: Long,
        val availableRamBytes: Long,
        val maxHeapBytes: Long,
        val cpuCores: Int,
        val recommendedMode: Int,
        val recommendedBufferBytes: Int,
        val recommendedCryptoThreads: Int,
        val thermalStatus: Int
    ) {
        fun summaryText(): String {
            val totalGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
            val availGb = availableRamBytes / (1024.0 * 1024.0 * 1024.0)
            val bufMb = recommendedBufferBytes / (1024 * 1024)
            return String.format(Locale.US,
                "设备识别：%.1f GB RAM（可用 %.1f GB）· %d 核 · 建议缓冲 %d MB · 加密线程 %d",
                totalGb, availGb, cpuCores, bufMb, recommendedCryptoThreads)
        }
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        selectedMode = context.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
            .getInt("performance_mode", MODE_AUTO_MAX).coerceIn(MODE_ECO, MODE_AUTO_MAX)
    }

    fun setMode(context: Context, mode: Int) {
        val safe = mode.coerceIn(MODE_ECO, MODE_AUTO_MAX)
        context.applicationContext.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
            .edit().putInt("performance_mode", safe).apply()
        selectedMode = safe
        appContext = context.applicationContext
    }

    fun selectedMode(): Int = selectedMode

    fun inspect(context: Context): DeviceInfo {
        val memory = ActivityManager.MemoryInfo()
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching { manager?.getMemoryInfo(memory) }
        val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val total = memory.totalMem.coerceAtLeast(0L)
        val available = memory.availMem.coerceAtLeast(0L)
        val auto = when {
            total >= 7L * 1024 * 1024 * 1024 && maxHeap >= 512L * 1024 * 1024 && cores >= 8 -> MODE_EXTREME
            total >= 5L * 1024 * 1024 * 1024 && maxHeap >= 256L * 1024 * 1024 && cores >= 6 -> MODE_HIGH
            total >= 3L * 1024 * 1024 * 1024 && maxHeap >= 128L * 1024 * 1024 -> MODE_BALANCED
            else -> MODE_ECO
        }
        val thermal = thermalStatus(context)
        val requestedMode = if (selectedMode == MODE_AUTO_MAX) auto else selectedMode
        val prefs = context.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
        val pressure = prefs.getBoolean("performance_memory_adaptive", true) &&
            (memory.lowMemory || (available > 0 && available < 512L * 1024 * 1024))
        val thermalAdaptive = prefs.getBoolean("performance_thermal_adaptive", true)
        val effectiveThermal = if (thermalAdaptive) thermal else 0
        val safeMode = when {
            pressure || effectiveThermal >= thermalSevere() -> MODE_ECO
            effectiveThermal >= thermalModerate() -> minOf(requestedMode, MODE_BALANCED)
            else -> requestedMode
        }
        val heapSafe = clampToSafeHeap(modeToBufferBytes(safeMode), maxHeap)
        val threads = when (safeMode) {
            MODE_ECO -> 1
            MODE_BALANCED -> if (cores >= 4 && maxHeap >= 256L * 1024 * 1024) 2 else 1
            MODE_HIGH -> minOf(3, cores).coerceAtLeast(1)
            else -> minOf(4, cores).coerceAtLeast(1)
        }.let { if (pressure || effectiveThermal >= thermalModerate()) 1 else it }
        return DeviceInfo(total, available, maxHeap, cores, auto, heapSafe, threads, thermal)
    }

    fun resolveBufferSize(context: Context, mode: Int): Int {
        if (mode != selectedMode) selectedMode = mode.coerceIn(MODE_ECO, MODE_AUTO_MAX)
        val info = inspect(context)
        val active = if (selectedMode == MODE_AUTO_MAX) info.recommendedMode else selectedMode
        val thermalAdaptive = context.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE).getBoolean("performance_thermal_adaptive", true)
        val thermalCap = if (thermalAdaptive && info.thermalStatus >= thermalModerate()) BUFFER_4M else modeToBufferBytes(active)
        return clampToSafeHeap(minOf(thermalCap, info.recommendedBufferBytes.coerceAtLeast(BUFFER_1M)), info.maxHeapBytes)
    }

    fun resolveRuntimeBufferSize(preferredBytes: Int = BUFFER_16M): Int {
        val context = appContext
        if (context != null) {
            val info = inspect(context)
            val requested = if (selectedMode == MODE_AUTO_MAX) info.recommendedBufferBytes else modeToBufferBytes(selectedMode)
            val thermalAdaptive = context.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE).getBoolean("performance_thermal_adaptive", true)
            val thermalSafe = if (thermalAdaptive && info.thermalStatus >= thermalModerate()) minOf(requested, BUFFER_4M) else requested
            return clampToSafeHeap(minOf(preferredBytes, thermalSafe), info.maxHeapBytes)
        }
        return clampToSafeHeap(minOf(preferredBytes, BUFFER_8M), Runtime.getRuntime().maxMemory())
    }

    fun cryptoChunkBytes(): Int {
        val context = appContext
        val info = context?.let(::inspect)
        val mode = selectedMode
        val requested = when (if (mode == MODE_AUTO_MAX) info?.recommendedMode ?: MODE_BALANCED else mode) {
            MODE_ECO -> BUFFER_4M
            MODE_BALANCED -> BUFFER_8M
            MODE_HIGH -> 12 * 1024 * 1024
            else -> BUFFER_16M
        }
        val heap = Runtime.getRuntime().maxMemory()
        val thermal = info?.thermalStatus ?: 0
        val thermalAdaptive = context?.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)?.getBoolean("performance_thermal_adaptive", true) ?: true
        val thermalSafe = if (thermalAdaptive && thermal >= thermalModerate()) minOf(requested, BUFFER_4M) else requested
        val memorySafe = minOf(thermalSafe, info?.recommendedBufferBytes ?: thermalSafe)
        return maxOf(BUFFER_4M, clampToSafeHeap(memorySafe, heap))
    }

    fun cryptoThreads(): Int {
        val context = appContext ?: return 1
        val prefs = context.getSharedPreferences("stego_prefs", Context.MODE_PRIVATE)
        val requested = prefs.getInt("performance_crypto_threads", 0).coerceIn(0, 4)
        return if (requested == 0) inspect(context).recommendedCryptoThreads.coerceIn(1, 4)
        else minOf(requested, inspect(context).recommendedCryptoThreads.coerceAtLeast(1)).coerceIn(1, 4)
    }

    fun modeToBufferBytes(mode: Int): Int = when (mode) {
        MODE_ECO -> BUFFER_1M
        MODE_BALANCED -> BUFFER_4M
        MODE_HIGH -> BUFFER_8M
        else -> BUFFER_16M
    }

    fun clampToSafeHeap(requestedBytes: Int, maxHeapBytes: Long): Int {
        val heapLimit = (maxHeapBytes / 20L).coerceIn(BUFFER_1M.toLong(), BUFFER_16M.toLong()).toInt()
        return requestedBytes.coerceIn(BUFFER_1M, heapLimit)
    }

    private fun thermalStatus(context: Context): Int = if (Build.VERSION.SDK_INT >= 29) runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: 0
    }.getOrDefault(0) else 0

    private fun thermalModerate() = if (Build.VERSION.SDK_INT >= 29) PowerManager.THERMAL_STATUS_MODERATE else Int.MAX_VALUE
    private fun thermalSevere() = if (Build.VERSION.SDK_INT >= 29) PowerManager.THERMAL_STATUS_SEVERE else Int.MAX_VALUE
}
