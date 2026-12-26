package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticTaskEventPolicyTest {
    @Test
    fun interruptionWithExceptionSuffixIsCancellationNotFailure() {
        val result = DiagnosticTaskEventPolicy.classify("Worker 捕获中断异常")
        assertEquals("WARN", result.severity)
        assertEquals("CANCELLED", result.status)
        assertTrue(result.shouldMirrorToCentralLog)
    }

    @Test
    fun explicitFailureRemainsError() {
        val result = DiagnosticTaskEventPolicy.classify("Worker 执行异常")
        assertEquals("ERROR", result.severity)
        assertEquals("FAILED", result.status)
        assertTrue(result.shouldMirrorToCentralLog)
    }

    @Test
    fun terminalInterruptionWithThrowableIsWarnAndCancelled() {
        assertEquals("WARN", DiagnosticTaskEventPolicy.terminalSeverity("任务中断", hasError = true))
        assertEquals("CANCELLED", DiagnosticTaskEventPolicy.statusForStage("任务中断", "WARN"))
    }

    @Test
    fun terminalFailureWithThrowableRemainsError() {
        assertEquals("ERROR", DiagnosticTaskEventPolicy.terminalSeverity("任务执行失败", hasError = true))
        assertEquals("FAILED", DiagnosticTaskEventPolicy.statusForStage("写入失败", "ERROR"))
    }

    @Test
    fun ordinaryProgressIsNotDuplicatedIntoCentralLog() {
        val result = DiagnosticTaskEventPolicy.classify("ZIP：读取源文件并写入压缩包")
        assertEquals("INFO", result.severity)
        assertEquals("RUNNING", result.status)
        assertFalse(result.shouldMirrorToCentralLog)
    }

    @Test
    fun recoveryExceptionThatRequestsRetryIsNotTerminalFailure() {
        val result = DiagnosticTaskEventPolicy.classify("隐写恢复 Worker 执行异常并请求重试")
        assertEquals("WARN", result.severity)
        assertEquals("RETRYING", result.status)
        assertTrue(result.shouldMirrorToCentralLog)
    }

    @Test
    fun failedServiceHandoffThatFallsBackToWorkerIsRetrying() {
        val result = DiagnosticTaskEventPolicy.classify("隐写恢复服务接管失败")
        assertEquals("WARN", result.severity)
        assertEquals("RETRYING", result.status)
        assertTrue(result.shouldMirrorToCentralLog)
    }

    @Test
    fun retryStageIsNotOverriddenByAnErrorSeverity() {
        assertEquals("RETRYING", DiagnosticTaskEventPolicy.statusForStage("恢复 Worker 执行异常并请求重试", "ERROR"))
    }

    @Test
    fun recoveryMilestonesAreMirroredWithoutBeingMarkedAsFailures() {
        val result = DiagnosticTaskEventPolicy.classify("任务恢复成功")
        assertEquals("INFO", result.severity)
        assertEquals("COMPLETED", result.status)
        assertTrue(result.shouldMirrorToCentralLog)
    }
}
