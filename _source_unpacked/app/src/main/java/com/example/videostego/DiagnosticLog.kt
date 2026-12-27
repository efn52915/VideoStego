package com.example.videostego

import android.content.Context

/** Single app-wide Logcat + persistent-diagnostics bridge. */
internal object DiagnosticLog {
    private data class ThrottleWindow(var lastAtMs: Long = 0L, var suppressed: Long = 0L)
    private val throttleLock = Any()
    // Bound this process-lifetime index; dynamic tags/keys must not grow it indefinitely.
    private val throttleWindows = java.util.LinkedHashMap<String, ThrottleWindow>(128, 0.75f, true)
    private const val MAX_THROTTLE_WINDOWS = 512
    @Volatile private var appContext: Context? = null

    // Quick Win (优化方案 Phase 0): 生产环境 Debug 日志 1% 采样。
    // 使用 ThreadLocal Random 避免每次调用创建新实例，也避免多线程竞争。
    private val samplingRandom: ThreadLocal<java.util.Random> = ThreadLocal.withInitial { java.util.Random() }
    private const val PRODUCTION_SAMPLE_RATE = 0.01f

    fun bind(context: Context) { appContext = context.applicationContext }

    private fun category(tag: String): String = when {
        tag.contains("Thumb", true) || tag.contains("Icon", true) || tag.contains("Glide", true) -> "缩略图与图标"
        tag.contains("Navigation", true) -> "导航"
        tag.contains("Task", true) || tag.contains("Archive", true) -> "任务"
        tag.contains("Transfer", true) -> "文件操作"
        tag.contains("Size", true) -> "性能"
        tag.contains("Cache", true) -> "缓存"
        else -> "运行"
    }

    private fun write(level: String, tag: String, message: String, error: Throwable? = null) {
        val context = appContext ?: return
        DiagnosticCenter.recordLog(context, category(tag), level, tag, message, error)
    }

    fun d(tag: String, message: String): Int {
        // Quick Win (优化方案 Phase 0): 生产环境 1% 采样，避免日志 IO 竞争。
        if (isProduction() && samplingRandom.get().nextFloat() >= PRODUCTION_SAMPLE_RATE) {
            return 0
        }
        write("D", tag, message)
        return android.util.Log.d(tag, message)
    }

    /** 判断是否为生产环境（非 DEBUG 模式）。 */
    private fun isProduction(): Boolean = !BuildConfig.DEBUG
    fun i(tag: String, message: String): Int { write("I", tag, message); return android.util.Log.i(tag, message) }
    fun w(tag: String, message: String): Int { write("W", tag, message); return android.util.Log.w(tag, message) }
    fun w(tag: String, message: String, error: Throwable): Int { write("W", tag, message, error); return android.util.Log.w(tag, message, error) }
    /** Rate-limit repetitive diagnostics while retaining a suppressed-event count. */
    private fun logThrottled(level: String, tag: String, key: String, intervalMs: Long, message: String, error: Throwable?): Int {
        val state = synchronized(throttleLock) {
            val windowKey = "$tag|$key"
            throttleWindows[windowKey] ?: ThrottleWindow().also {
                throttleWindows[windowKey] = it
                while (throttleWindows.size > MAX_THROTTLE_WINDOWS) {
                    val oldest = throttleWindows.entries.iterator()
                    if (!oldest.hasNext()) break
                    oldest.next()
                    oldest.remove()
                }
            }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        var shouldWrite = false
        var suppressed = 0L
        synchronized(state) {
            if (state.lastAtMs == 0L || now - state.lastAtMs >= intervalMs.coerceAtLeast(1L)) {
                shouldWrite = true
                suppressed = state.suppressed
                state.suppressed = 0L
                state.lastAtMs = now
            } else {
                state.suppressed++
            }
        }
        if (!shouldWrite) return 0
        val summary = if (suppressed > 0L) "$message; suppressedSincePrevious=$suppressed" else message
        write(level, tag, summary, error)
        return when (level) {
            "D" -> android.util.Log.d(tag, summary)
            "E" -> if (error == null) android.util.Log.e(tag, summary) else android.util.Log.e(tag, summary, error)
            else -> if (error == null) android.util.Log.w(tag, summary) else android.util.Log.w(tag, summary, error)
        }
    }

    fun dThrottled(tag: String, key: String, intervalMs: Long = 30_000L, message: String): Int =
        logThrottled("D", tag, key, intervalMs, message, null)

    fun wThrottled(tag: String, key: String, intervalMs: Long = 60_000L, message: String, error: Throwable? = null): Int =
        logThrottled("W", tag, key, intervalMs, message, error)

    fun eThrottled(tag: String, key: String, intervalMs: Long = 60_000L, message: String, error: Throwable? = null): Int =
        logThrottled("E", tag, key, intervalMs, message, error)
    fun e(tag: String, message: String): Int { write("E", tag, message); return android.util.Log.e(tag, message) }
    fun e(tag: String, message: String, error: Throwable): Int { write("E", tag, message, error); return android.util.Log.e(tag, message, error) }
}
