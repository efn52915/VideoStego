package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskCenterSummaryTest {
    private fun record(id: Long, state: FileTaskHistory.State) = FileTaskHistory.Record(
        id = id, title = "任务$id", threadName = "test", startedAt = 1L, finishedAt = 0L, state = state
    )

    @Test fun countsEveryStateAndSeparatesActiveFromTerminal() {
        val summary = TaskCenterSummary.from(listOf(
            record(1, FileTaskHistory.State.QUEUED),
            record(2, FileTaskHistory.State.RUNNING),
            record(3, FileTaskHistory.State.PAUSED),
            record(4, FileTaskHistory.State.FINISHED),
            record(5, FileTaskHistory.State.FAILED),
            record(6, FileTaskHistory.State.CANCELLED),
            record(7, FileTaskHistory.State.INTERRUPTED)
        ))
        assertEquals(7, summary.total)
        assertEquals(3, summary.active)
        assertEquals(4, summary.terminal)
        assertEquals(1, summary.queued)
        assertEquals(1, summary.running)
        assertEquals(1, summary.paused)
        assertEquals(1, summary.finished)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.cancelled)
        assertEquals(1, summary.interrupted)
    }

    @Test fun emptyHistoryHasZeroCounts() {
        val summary = TaskCenterSummary.from(emptyList())
        assertEquals(0, summary.total)
        assertEquals(0, summary.active)
        assertEquals(0, summary.terminal)
    }
}
