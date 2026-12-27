package com.example.videostego

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Process counters sampled over one archive task's lifetime. */
internal data class ArchiveRuntimeSnapshot(
    val elapsedRealtimeMs: Long,
    val processCpuTimeMs: Long,
    val pssKb: Long?,
    val heapUsedBytes: Long,
    val threadCount: Int?,
    val ioReadBytes: Long?,
    val ioWriteBytes: Long?
)

/** Metrics are process-window deltas, not exclusive per-task attribution when jobs overlap. */
internal data class ArchiveRuntimeSummary(
    val wallTimeMs: Long,
    val processCpuTimeMs: Long,
    val averageCpuCores: Double,
    val deviceCpuPercent: Double,
    val peakPssKb: Long?,
    val peakHeapUsedBytes: Long,
    val peakThreadCount: Int?,
    val readBytes: Long?,
    val writeBytes: Long?
) {
    fun toDiagnosticText(): String {
        fun value(number: Any?): String = number?.toString() ?: "unavailable"
        return String.format(
            Locale.US,
            "scope=process_window_shared; wallMs=%d; processCpuMs=%d; avgCpuCores=%.3f; deviceCpuPercent=%.1f; peakPssKb=%s; peakHeapUsedBytes=%d; peakThreads=%s; procReadBytes=%s; procWriteBytes=%s",
            wallTimeMs, processCpuTimeMs, averageCpuCores, deviceCpuPercent,
            value(peakPssKb), peakHeapUsedBytes, value(peakThreadCount),
            value(readBytes), value(writeBytes)
        )
    }
}

/** Pure arithmetic kept separate so boundary and missing-counter behavior is unit-testable. */
internal object ArchiveRuntimeMetricsMath {
    fun summarize(
        start: ArchiveRuntimeSnapshot,
        end: ArchiveRuntimeSnapshot,
        peak: ArchiveRuntimeSnapshot,
        cpuCores: Int
    ): ArchiveRuntimeSummary {
        val wall = (end.elapsedRealtimeMs - start.elapsedRealtimeMs).coerceAtLeast(1L)
        val cpu = (end.processCpuTimeMs - start.processCpuTimeMs).coerceAtLeast(0L)
        val averageCores = cpu.toDouble() / wall.toDouble()
        return ArchiveRuntimeSummary(
            wallTimeMs = wall,
            processCpuTimeMs = cpu,
            averageCpuCores = averageCores,
            deviceCpuPercent = (averageCores * 100.0 / cpuCores.coerceAtLeast(1)).coerceIn(0.0, 100.0),
            peakPssKb = peak.pssKb,
            peakHeapUsedBytes = peak.heapUsedBytes.coerceAtLeast(0L),
            peakThreadCount = peak.threadCount,
            readBytes = counterDelta(start.ioReadBytes, end.ioReadBytes),
            writeBytes = counterDelta(start.ioWriteBytes, end.ioWriteBytes)
        )
    }

    private fun counterDelta(start: Long?, end: Long?): Long? =
        if (start == null || end == null) null else (end - start).coerceAtLeast(0L)
}

/**
 * Low-overhead sampler for archive task diagnostics. The process-wide counters are explicitly
 * labelled as shared windows so concurrent WorkManager/foreground tasks are not misrepresented
 * as exclusive per-task CPU or disk attribution.
 */
internal class ArchiveTaskRuntimeMetrics private constructor(
    private val start: ArchiveRuntimeSnapshot,
    private val sampleIntervalMs: Long
) {
    private val running = AtomicBoolean(true)
    private val peak = AtomicReference(start)
    private val sampler = Thread({
        while (running.get()) {
            try {
                Thread.sleep(sampleIntervalMs)
            } catch (_: InterruptedException) {
                break
            }
            if (running.get()) updatePeak(snapshot())
        }
    }, "archive-runtime-metrics").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    @Volatile private var result: ArchiveRuntimeSummary? = null

    @Synchronized
    fun finish(): ArchiveRuntimeSummary {
        result?.let { return it }
        running.set(false)
        sampler.interrupt()
        var interrupted = Thread.interrupted()
        try {
            while (sampler.isAlive) {
                try {
                    sampler.join(250L)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        val end = snapshot()
        updatePeak(end)
        val summary = ArchiveRuntimeMetricsMath.summarize(
            start, end, peak.get(), Runtime.getRuntime().availableProcessors()
        )
        result = summary
        return summary
    }

    private fun updatePeak(candidate: ArchiveRuntimeSnapshot) {
        while (true) {
            val previous = peak.get()
            val merged = ArchiveRuntimeSnapshot(
                elapsedRealtimeMs = candidate.elapsedRealtimeMs,
                processCpuTimeMs = candidate.processCpuTimeMs,
                pssKb = maxOfNullable(previous.pssKb, candidate.pssKb),
                heapUsedBytes = maxOf(previous.heapUsedBytes, candidate.heapUsedBytes),
                threadCount = maxOfNullable(previous.threadCount, candidate.threadCount),
                ioReadBytes = candidate.ioReadBytes,
                ioWriteBytes = candidate.ioWriteBytes
            )
            if (peak.compareAndSet(previous, merged)) return
        }
    }

    companion object {
        private const val DEFAULT_SAMPLE_INTERVAL_MS = 750L

        fun start(sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS): ArchiveTaskRuntimeMetrics =
            ArchiveTaskRuntimeMetrics(snapshot(), sampleIntervalMs.coerceAtLeast(100L))

        private fun snapshot(): ArchiveRuntimeSnapshot {
            val runtime = Runtime.getRuntime()
            val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            val io = readProcIo()
            return ArchiveRuntimeSnapshot(
                elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                processCpuTimeMs = Process.getElapsedCpuTime().coerceAtLeast(0L),
                pssKb = runCatching { Debug.getPss().toLong().coerceAtLeast(0L) }.getOrNull(),
                heapUsedBytes = heapUsed,
                threadCount = readThreadCount(),
                ioReadBytes = io?.first,
                ioWriteBytes = io?.second
            )
        }

        private fun readProcIo(): Pair<Long, Long>? = runCatching {
            var read: Long? = null
            var written: Long? = null
            File("/proc/self/io").forEachLine { line ->
                when {
                    line.startsWith("read_bytes:") -> read = line.substringAfter(':').trim().toLongOrNull()
                    line.startsWith("write_bytes:") -> written = line.substringAfter(':').trim().toLongOrNull()
                }
            }
            val r = read ?: return@runCatching null
            val w = written ?: return@runCatching null
            r to w
        }.getOrNull()

        private fun readThreadCount(): Int? = runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("Threads:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull()
            }
        }.getOrNull()

        private fun maxOfNullable(first: Long?, second: Long?): Long? = when {
            first == null -> second
            second == null -> first
            else -> maxOf(first, second)
        }

        private fun maxOfNullable(first: Int?, second: Int?): Int? = when {
            first == null -> second
            second == null -> first
            else -> maxOf(first, second)
        }
    }
}
