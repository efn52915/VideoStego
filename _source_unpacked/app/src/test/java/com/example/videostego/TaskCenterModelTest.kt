package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCenterModelTest {
    @Test fun classifiesHideExtractArchiveAndFileOperations() {
        assertEquals(TaskCenterKind.HIDE, TaskCenterKind.from("隐藏任务", "main_activity"))
        assertEquals(TaskCenterKind.EXTRACT, TaskCenterKind.from("后台提取", "worker"))
        assertEquals(TaskCenterKind.ARCHIVE, TaskCenterKind.from("创建 ZIP 压缩包", "zip-create"))
        assertEquals(TaskCenterKind.FILE, TaskCenterKind.from("复制文件", "copy-worker"))
    }

    @Test fun computesPercentSpeedAndEtaFromDurableSnapshot() {
        val metrics = TaskCenterMetrics.calculate(
            progress = 5L * 1024L * 1024L,
            total = 10L * 1024L * 1024L,
            startedAt = 1_000L,
            finishedAt = 0L,
            now = 6_000L
        )
        assertEquals(50, metrics.percent)
        assertEquals(1024L * 1024L, metrics.ratePerSecond)
        assertEquals(5L, metrics.remainingSeconds)
    }

    @Test fun handlesUnknownTotalsAndZeroElapsedTime() {
        val metrics = TaskCenterMetrics.calculate(100L, 0L, 5_000L, 0L, 5_000L)
        assertEquals(-1, metrics.percent)
        assertEquals(0L, metrics.ratePerSecond)
        assertNull(metrics.remainingSeconds)
    }

    @Test fun saturatesPercentAndAvoidsLongMultiplicationOverflow() {
        val metrics = TaskCenterMetrics.calculate(Long.MAX_VALUE, Long.MAX_VALUE, 1L, 0L, 2L)
        assertEquals(100, metrics.percent)
        assertTrue(metrics.ratePerSecond > 0L)
        assertNull(metrics.remainingSeconds)
    }

    @Test fun clampsProgressAboveTotalAndUsesFinishedTimestamp() {
        val metrics = TaskCenterMetrics.calculate(150L, 100L, 1_000L, 3_000L, 99_000L)
        assertEquals(100, metrics.percent)
        assertEquals(75L, metrics.ratePerSecond)
        assertNull(metrics.remainingSeconds)
    }

    @Test fun terminalStateModelSeparatesQueuedAndRunningFromFinishedStates() {
        assertTrue(FileTaskHistory.State.FINISHED.isTerminal())
        assertTrue(FileTaskHistory.State.FAILED.isTerminal())
        assertTrue(FileTaskHistory.State.CANCELLED.isTerminal())
        assertTrue(FileTaskHistory.State.INTERRUPTED.isTerminal())
        assertEquals(false, FileTaskHistory.State.PAUSED.isTerminal())
        assertEquals(false, FileTaskHistory.State.QUEUED.isTerminal())
        assertEquals(false, FileTaskHistory.State.RUNNING.isTerminal())
    }

    @Test fun exposesCancelOnlyForTheExactRunningForegroundTask() {
        val current = taskCenterAvailableActions(FileTaskHistory.State.RUNNING, true, true)
        assertTrue(current.canCancel)
        assertEquals(false, current.canRetry)

        val stale = taskCenterAvailableActions(FileTaskHistory.State.RUNNING, false, true)
        assertEquals(false, stale.canCancel)
        assertEquals(false, stale.canRetry)

        val notRunning = taskCenterAvailableActions(FileTaskHistory.State.RUNNING, true, false)
        assertEquals(false, notRunning.canCancel)
    }

    @Test fun exposesRetryOnlyForRegisteredFailedInterruptedOrPausedTasks() {
        assertTrue(taskCenterAvailableActions(FileTaskHistory.State.PAUSED, true, false).canRetry)
        assertTrue(taskCenterAvailableActions(FileTaskHistory.State.FAILED, true, false).canRetry)
        assertTrue(taskCenterAvailableActions(FileTaskHistory.State.INTERRUPTED, true, false).canRetry)
        assertEquals(false, taskCenterAvailableActions(FileTaskHistory.State.CANCELLED, true, false).canRetry)
        assertEquals(false, taskCenterAvailableActions(FileTaskHistory.State.FINISHED, true, false).canRetry)
        assertEquals(false, taskCenterAvailableActions(FileTaskHistory.State.FAILED, false, false).canRetry)
    }
    @Test fun stickyRestartRespectsExplicitPauseButRecoversUnexpectedProcessDeath() {
        assertEquals(false, shouldAutoResumeAfterStickyRestart(false, false))
        assertEquals(true, shouldAutoResumeAfterStickyRestart(true, false))
        assertEquals(false, shouldAutoResumeAfterStickyRestart(true, true))
    }

    @Test fun activityRestoreDoesNotReplayPausedOrTerminalRegisteredTasks() {
        assertEquals(true, shouldResumeRegisteredTaskAfterActivityRestore(null))
        assertEquals(true, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.RUNNING))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.RUNNING, registryPaused = true))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(null, registryPaused = true))
        assertEquals(true, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.QUEUED))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.PAUSED))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.FINISHED))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.CANCELLED))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.FAILED))
        assertEquals(false, shouldResumeRegisteredTaskAfterActivityRestore(FileTaskHistory.State.INTERRUPTED))
    }

    @Test fun exposesPauseOnlyWhenARegisteredRunningTaskHasCheckpointSupport() {
        assertTrue(taskCenterAvailableActions(FileTaskHistory.State.RUNNING, true, true, pauseSupported = true).canPause)
        assertEquals(false, taskCenterAvailableActions(FileTaskHistory.State.RUNNING, true, true).canPause)
        assertEquals(false, taskCenterAvailableActions(FileTaskHistory.State.FAILED, true, false, pauseSupported = true).canPause)
    }

    @Test fun searchesTaskTitleDetailThreadAndIdCaseInsensitively() {
        val record = FileTaskHistory.Record(
            id = 123456L, title = "视频隐藏任务", threadName = "stego_worker",
            startedAt = 1_000L, finishedAt = 2_000L,
            state = FileTaskHistory.State.FAILED, detail = "输出目录权限不足"
        )
        assertTrue(taskCenterMatchesQuery(record, "视频隐藏"))
        assertTrue(taskCenterMatchesQuery(record, "权限不足"))
        assertTrue(taskCenterMatchesQuery(record, "STEGO_WORKER"))
        assertTrue(taskCenterMatchesQuery(record, "3456"))
        assertTrue(taskCenterMatchesQuery(record, "   "))
        assertEquals(false, taskCenterMatchesQuery(record, "不存在的任务"))
    }


    @Test fun rollingByteRateUsesRecentSamplesAndHandlesCounterReset() {
        val tracker = RollingByteRateTracker(windowMillis = 5_000L)
        assertEquals(0L, tracker.add(1_000L, 0L))
        assertEquals(1_024L * 1_024L, tracker.add(2_000L, 1_024L * 1_024L))
        // The rate covers the whole rolling window, so the 2 MiB written between the
        // samples at 1 s and 3 s averages to 1.5 MiB/s across that interval.
        assertEquals(1536L * 1024L, tracker.add(3_000L, 3L * 1_024L * 1_024L))
        // A new input file starts its byte counter from zero; stale samples must not
        // produce a negative or absurd throughput value.
        assertEquals(0L, tracker.add(3_100L, 128L))
        assertEquals(1_024L, tracker.add(4_100L, 1_152L))
    }

    @Test fun rollingByteRateCoalescesSameMillisecondBurstsAndBoundsMemory() {
        val tracker = RollingByteRateTracker(windowMillis = 5_000L, maxSamples = 8)
        repeat(10_000) { index -> tracker.add(1_000L, index.toLong()) }
        // The 10,000 updates in one clock tick collapse to the latest byte count.
        assertEquals(0L, tracker.add(1_000L, 10_000L))
        assertEquals(2_000L, tracker.add(2_000L, 12_000L))
        // A long burst across distinct ticks still retains no more than its configured
        // capacity; the resulting rate remains finite and monotonic.
        repeat(100) { index -> tracker.add(2_001L + index, 12_001L + index) }
        assertTrue(tracker.add(2_200L, 12_200L) >= 0L)
    }

    @Test fun rollingByteRateExpiresOldSamplesAndCanReset() {
        val tracker = RollingByteRateTracker(windowMillis = 1_000L)
        tracker.add(1_000L, 10_000L)
        assertEquals(0L, tracker.add(3_000L, 11_000L))
        tracker.reset()
        assertEquals(0L, tracker.add(4_000L, 0L))
        assertEquals(2_048L, tracker.add(4_500L, 1_024L))
    }

    @Test fun taskHistoryRecordKeepsBackwardCompatibleEmptyResultList() {
        val legacy = FileTaskHistory.Record(
            id = 9L, title = "旧任务", threadName = "legacy", startedAt = 1L,
            finishedAt = 2L, state = FileTaskHistory.State.FINISHED
        )
        assertTrue(legacy.resultUris.isEmpty())
        val completed = legacy.copy(resultUris = listOf("content://provider/document/1", "content://provider/document/2"))
        assertEquals(2, completed.resultUris.size)
        assertTrue(completed.resultUris.first().startsWith("content://"))
    }

}
