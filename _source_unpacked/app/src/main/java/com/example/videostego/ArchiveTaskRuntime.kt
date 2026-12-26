package com.example.videostego

import java.util.concurrent.CopyOnWriteArrayList

/** In-process progress bus for the foreground archive service and any attached UI. */
internal object ArchiveTaskRuntime {
    data class Snapshot(
        val running: Boolean,
        val title: String,
        val detail: String,
        val percent: Int,
        val byteProgress: Long = 0L,
        val byteTotal: Long = 0L,
        val bytesPerSecond: Long = 0L,
        val indeterminate: Boolean = true,
        val terminal: Boolean = false,
        val success: Boolean = false,
        val cancelled: Boolean = false,
        val historyId: Long = 0L
    )
    fun interface Listener { fun onChanged(snapshot: Snapshot) }

    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile private var snapshot = Snapshot(false, "", "等待归档任务", 0)
    @Volatile private var lastSampleAt = 0L
    @Volatile private var lastSampleBytes = 0L
    @Volatile private var smoothedRate = 0.0

    fun currentSnapshot(): Snapshot = snapshot

    fun addListener(listener: Listener): AutoCloseable {
        listeners.add(listener)
        listener.onChanged(snapshot)
        return AutoCloseable { listeners.remove(listener) }
    }

    @Synchronized fun begin(title: String, detail: String, historyId: Long) {
        lastSampleAt = android.os.SystemClock.elapsedRealtime()
        lastSampleBytes = 0L
        smoothedRate = 0.0
        publish(Snapshot(true, title, detail, 0, historyId = historyId))
    }

    @Synchronized fun update(title: String, detail: String, percent: Int, done: Long, total: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        val safeDone = done.coerceAtLeast(0L)
        val safeTotal = total.coerceAtLeast(0L)
        val elapsed = now - lastSampleAt
        if (elapsed >= 500L || safeDone < lastSampleBytes) {
            if (elapsed > 0L && safeDone >= lastSampleBytes) {
                val instant = (safeDone - lastSampleBytes) * 1000.0 / elapsed
                smoothedRate = if (smoothedRate <= 0.0) instant else smoothedRate * 0.65 + instant * 0.35
            } else if (safeDone < lastSampleBytes) {
                smoothedRate = 0.0
            }
            lastSampleAt = now
            lastSampleBytes = safeDone
        }
        val rate = smoothedRate.toLong().coerceAtLeast(0L)
        publish(Snapshot(
            true, title, detail, percent.coerceIn(0, 100), safeDone, safeTotal, rate,
            safeTotal <= 0L, historyId = snapshot.historyId
        ))
    }

    @Synchronized fun finish(title: String, detail: String, success: Boolean, cancelled: Boolean) {
        val old = snapshot
        publish(old.copy(
            running = false, title = title, detail = detail,
            percent = if (success) 100 else old.percent,
            terminal = true, success = success, cancelled = cancelled,
            indeterminate = false
        ))
    }

    private fun publish(value: Snapshot) {
        snapshot = value
        listeners.forEach { listener -> runCatching { listener.onChanged(value) } }
    }
}
