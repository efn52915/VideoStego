package com.example.videostego


/** Rolling-window byte throughput tracker; timestamps are monotonic milliseconds. */
internal class RollingByteRateTracker(
    private val windowMillis: Long = 5_000L,
    private val maxSamples: Int = 128
) {
    private val samples = java.util.ArrayDeque<Pair<Long, Long>>()

    @Synchronized
    fun add(nowMillis: Long, completedBytes: Long): Long {
        val now = nowMillis.coerceAtLeast(0L)
        val completed = completedBytes.coerceAtLeast(0L)
        val previous = samples.peekLast()
        if (previous != null && (now < previous.first || completed < previous.second)) samples.clear()
        // Several engine callbacks can land in the same millisecond. Keep only the
        // newest counter for that tick rather than retaining redundant samples.
        if (samples.peekLast()?.first == now) samples.removeLast()
        while (samples.isNotEmpty() && now - samples.peekFirst().first > windowMillis.coerceAtLeast(1L)) {
            samples.removeFirst()
        }
        samples.addLast(now to completed)
        // Bound memory even when a very fast producer emits thousands of updates
        // inside the rolling window. The oldest point is discarded first.
        val capacity = maxSamples.coerceAtLeast(2)
        while (samples.size > capacity) samples.removeFirst()
        val first = samples.peekFirst() ?: return 0L
        val last = samples.peekLast() ?: return 0L
        if (last.first <= first.first || last.second < first.second) return 0L
        return (((last.second - first.second).toDouble() * 1000.0) /
            (last.first - first.first).toDouble()).coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
    }

    @Synchronized
    fun reset() = samples.clear()
}

/** Stable classification shared by hide, extract and ordinary file operations in Task Center. */
enum class TaskCenterKind {
    HIDE, EXTRACT, ARCHIVE, FILE, OTHER;

    companion object {
        fun from(title: String, threadName: String): TaskCenterKind {
            val value = (title + " " + threadName).lowercase(java.util.Locale.ROOT)
            return when {
                "提取" in value || "extract" in value || "unzip" in value -> EXTRACT
                "隐藏" in value || "隐写" in value || "hide" in value || "embed" in value -> HIDE
                listOf("zip", "7z", "rar", "tar", "gzip", "xz", "bzip", "archive", "压缩").any { it in value } -> ARCHIVE
                listOf("copy", "move", "delete", "rename", "复制", "移动", "删除", "重命名").any { it in value } -> FILE
                else -> OTHER
            }
        }
    }
}


/** Snapshot counters for the task-history overview and filter chips. */
internal data class TaskCenterSummary(
    val total: Int,
    val queued: Int,
    val running: Int,
    val paused: Int,
    val finished: Int,
    val failed: Int,
    val cancelled: Int,
    val interrupted: Int
) {
    val active: Int get() = queued + running + paused
    val terminal: Int get() = finished + failed + cancelled + interrupted

    companion object {
        fun from(records: List<FileTaskHistory.Record>): TaskCenterSummary {
            var queued = 0
            var running = 0
            var paused = 0
            var finished = 0
            var failed = 0
            var cancelled = 0
            var interrupted = 0
            // One pass keeps task-center refresh cost linear with a small constant,
            // instead of scanning the same history once for every state.
            records.forEach { record ->
                when (record.state) {
                    FileTaskHistory.State.QUEUED -> queued++
                    FileTaskHistory.State.RUNNING -> running++
                    FileTaskHistory.State.PAUSED -> paused++
                    FileTaskHistory.State.FINISHED -> finished++
                    FileTaskHistory.State.FAILED -> failed++
                    FileTaskHistory.State.CANCELLED -> cancelled++
                    FileTaskHistory.State.INTERRUPTED -> interrupted++
                }
            }
            return TaskCenterSummary(
                total = records.size,
                queued = queued,
                running = running,
                paused = paused,
                finished = finished,
                failed = failed,
                cancelled = cancelled,
                interrupted = interrupted
            )
        }
    }
}

/** Overflow-safe metrics derived from durable task snapshots. */
data class TaskCenterMetrics(
    val percent: Int,
    val ratePerSecond: Long,
    val remainingSeconds: Long?
) {
    companion object {
        fun calculate(
            progress: Long,
            total: Long,
            startedAt: Long,
            finishedAt: Long,
            now: Long = System.currentTimeMillis()
        ): TaskCenterMetrics {
            val safeProgress = progress.coerceAtLeast(0L)
            val safeTotal = total.coerceAtLeast(0L)
            val percent = if (safeTotal <= 0L) -1 else
                ((safeProgress.coerceAtMost(safeTotal).toDouble() / safeTotal.toDouble()) * 100.0)
                    .toInt().coerceIn(0, 100)
            val end = if (finishedAt > 0L) finishedAt else now
            val elapsed = (end - startedAt).coerceAtLeast(0L)
            val speed = if (safeProgress == 0L || elapsed == 0L) 0L else {
                (safeProgress.toDouble() * 1000.0 / elapsed.toDouble())
                    .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
            }
            val remaining = if (safeTotal > safeProgress && speed > 0L) {
                ((safeTotal - safeProgress).toDouble() / speed.toDouble())
                    .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
            } else null
            return TaskCenterMetrics(percent, speed, remaining)
        }
    }
}

internal fun FileTaskHistory.State.isTerminal(): Boolean = when (this) {
    FileTaskHistory.State.FINISHED,
    FileTaskHistory.State.FAILED,
    FileTaskHistory.State.CANCELLED,
    FileTaskHistory.State.INTERRUPTED -> true
    FileTaskHistory.State.QUEUED,
    FileTaskHistory.State.RUNNING,
    FileTaskHistory.State.PAUSED -> false
}

/** Sticky-service recovery must respect an explicit user pause across process death. */
internal fun shouldAutoResumeAfterStickyRestart(hasRegisteredTask: Boolean, explicitlyPaused: Boolean): Boolean =
    hasRegisteredTask && !explicitlyPaused

/**
 * Activity recreation must not turn a durable terminal/paused history record into
 * a fresh ACTION_START. A missing history record remains recoverable from its manifest.
 */
internal fun shouldResumeRegisteredTaskAfterActivityRestore(
    state: FileTaskHistory.State?,
    registryPaused: Boolean = false
): Boolean {
    if (registryPaused) return false
    return when (state) {
    FileTaskHistory.State.PAUSED,
    FileTaskHistory.State.FINISHED,
    FileTaskHistory.State.FAILED,
    FileTaskHistory.State.CANCELLED,
    FileTaskHistory.State.INTERRUPTED -> false
    FileTaskHistory.State.QUEUED,
    FileTaskHistory.State.RUNNING,
    null -> true
    }
}

/** Separates a committed business outcome from its still-pending terminal resource cleanup. */
enum class TaskCenterRecoveryStatus {
    NONE,
    CLEANUP_PENDING,
    AUTOMATIC_RETRY_EXHAUSTED
}

internal fun taskCenterRecoveryStatus(
    hasValidTerminalReceipt: Boolean,
    automaticRetryExhausted: Boolean
): TaskCenterRecoveryStatus = when {
    !hasValidTerminalReceipt -> TaskCenterRecoveryStatus.NONE
    automaticRetryExhausted -> TaskCenterRecoveryStatus.AUTOMATIC_RETRY_EXHAUSTED
    else -> TaskCenterRecoveryStatus.CLEANUP_PENDING
}

/** Actions are offered only when the task center can address the exact durable task. */
data class TaskCenterAvailableActions(
    val canCancel: Boolean,
    val canRetry: Boolean,
    val canPause: Boolean = false
)

internal fun taskCenterAvailableActions(
    state: FileTaskHistory.State,
    isRegisteredForegroundTask: Boolean,
    runtimeRunning: Boolean,
    pauseSupported: Boolean = false
): TaskCenterAvailableActions {
    val currentTask = isRegisteredForegroundTask
    return TaskCenterAvailableActions(
        canCancel = currentTask && runtimeRunning && state == FileTaskHistory.State.RUNNING,
        canRetry = currentTask && (state == FileTaskHistory.State.PAUSED || state == FileTaskHistory.State.FAILED || state == FileTaskHistory.State.INTERRUPTED),
        canPause = currentTask && runtimeRunning && state == FileTaskHistory.State.RUNNING && pauseSupported
    )
}


/** Search is deliberately limited to durable, user-visible task metadata. */
internal fun taskCenterMatchesQuery(record: FileTaskHistory.Record, query: String): Boolean {
    val normalized = query.trim().lowercase(java.util.Locale.ROOT)
    if (normalized.isEmpty()) return true
    return record.title.lowercase(java.util.Locale.ROOT).contains(normalized) ||
        record.detail.lowercase(java.util.Locale.ROOT).contains(normalized) ||
        record.id.toString().contains(normalized) ||
        record.threadName.lowercase(java.util.Locale.ROOT).contains(normalized)
}
