package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticFaultAnalyzerTest {
    @Test
    fun classifiesStorageFailuresAndProducesStableSignature() {
        val first = DiagnosticFaultAnalyzer.analyze(IllegalStateException("No space left on device"))
        val second = DiagnosticFaultAnalyzer.analyze(IllegalStateException("No space left on device"))
        assertEquals("存储空间不足", first.faultClass)
        assertEquals(first.signature, second.signature)
        assertTrue(first.recommendation.contains("可用空间"))
        assertTrue(second.repeatedCount >= 2)
    }

    @Test
    fun classifiesPermissionFailuresIncludingErrnoForms() {
        val result = DiagnosticFaultAnalyzer.analyze(java.io.IOException("open failed: EACCES (Permission denied)"))
        assertEquals("访问权限或 URI 授权失效", result.faultClass)
        assertTrue(result.recommendation.contains("SAF"))
    }

    @Test
    fun classifiesArchiveIntegrityFailuresAndMissingSources() {
        val archive = DiagnosticFaultAnalyzer.analyze(java.util.zip.ZipException("central directory CRC mismatch"))
        val missing = DiagnosticFaultAnalyzer.analyze(java.nio.file.NoSuchFileException("source.bin"))
        assertEquals("归档结构或完整性异常", archive.faultClass)
        assertEquals("源路径或目标路径失效", missing.faultClass)
    }

    @Test
    fun classifiesPasswordNetworkProviderAndUnsupportedFormatFailures() {
        val password = DiagnosticFaultAnalyzer.analyze(java.util.zip.ZipException("invalid password"))
        val timeout = DiagnosticFaultAnalyzer.analyze(java.net.SocketTimeoutException("read timed out"))
        val provider = DiagnosticFaultAnalyzer.analyze(IllegalStateException("DeadObjectException: provider died"))
        val unsupported = DiagnosticFaultAnalyzer.analyze(IllegalArgumentException("unsupported codec"))

        assertEquals("密码或加密校验失败", password.faultClass)
        assertEquals("网络或提供方响应超时", timeout.faultClass)
        assertEquals("文件提供方或存储连接中断", provider.faultClass)
        assertEquals("格式或编解码器不受支持", unsupported.faultClass)
    }

    @Test
    fun rootCauseCandidateIsSanitizedBeforeReturningAnalysis() {
        val result = DiagnosticFaultAnalyzer.analyze(
            java.io.IOException("failed for /storage/emulated/0/Download/private-report.zip")
        )
        assertFalse(result.rootCause.contains("/storage/emulated/0"))
        assertFalse(result.rootCause.contains("private-report"))
        assertTrue(result.rootCause.contains("[redacted-path].zip"))
    }

    @Test
    fun signatureIgnoresVolatileNumericValues() {
        val first = DiagnosticFaultAnalyzer.analyze(IllegalStateException("chunk 123 failed at offset 4096"))
        val second = DiagnosticFaultAnalyzer.analyze(IllegalStateException("chunk 987 failed at offset 8192"))
        assertEquals(first.signature, second.signature)
    }

    @Test
    fun signatureOccurrenceCacheRemainsBounded() {
        val firstMessage = "unique-diagnostic-signature-anchor"
        DiagnosticFaultAnalyzer.analyze(IllegalStateException(firstMessage))
        repeat(1100) { index ->
            var value = index
            val token = buildString {
                do {
                    append(('a'.code + value % 26).toChar())
                    value /= 26
                } while (value > 0)
            }
            DiagnosticFaultAnalyzer.analyze(IllegalStateException("unique-signature-$token-payload"))
        }
        val afterEviction = DiagnosticFaultAnalyzer.analyze(IllegalStateException(firstMessage))
        assertEquals(1, afterEviction.repeatedCount)
    }
}
