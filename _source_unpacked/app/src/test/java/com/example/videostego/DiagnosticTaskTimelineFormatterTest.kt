package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticTaskTimelineFormatterTest {
    private val taskId = "550e8400-e29b-41d4-a716-446655440000"

    @Test fun convertsDurableStageIntoSearchableDiagnosticEvent() {
        val source = """========== TASK JOURNAL ==========
taskId=$taskId
eventId=event-1 | timeEpochMillis=1760000000000 | processSessionId=session-1 | severity=INFO | status=RUNNING | operation=ZIP | phase=写入 | event=正在写入文件 | detail=bytes=1024"""
        val result = DiagnosticTaskTimelineFormatter.toDiagnosticEvents(source)
        assertTrue(result.contains("category=任务"))
        assertTrue(result.contains("taskId=$taskId"))
        assertTrue(result.contains("operation=ZIP"))
        assertTrue(result.contains("taskPhase=写入"))
        assertTrue(result.contains("taskStatus=RUNNING"))
        assertTrue(result.contains("event=正在写入文件"))
        assertTrue(result.contains("bytes=1024"))
    }

    @Test fun preservesDelimitersInsideDetail() {
        val source = """========== TASK JOURNAL ==========
taskId=$taskId
eventId=event-2 | timeEpochMillis=1760000000000 | processSessionId=session-1 | severity=WARN | status=RETRYING | operation=COPY | phase=重试 | event=准备重试 | detail=reason=a | provider=b"""
        val result = DiagnosticTaskTimelineFormatter.toDiagnosticEvents(source)
        assertTrue(result.contains("reason=a | provider=b"))
    }

    @Test fun ignoresMalformedAndUnscopedLines() {
        val source = """eventId=orphan | timeEpochMillis=1
taskId=$taskId
eventId=broken | not-a-time | processSessionId=x"""
        assertFalse(DiagnosticTaskTimelineFormatter.toDiagnosticEvents(source).contains("DIAGNOSTIC EVENT"))
    }
}
