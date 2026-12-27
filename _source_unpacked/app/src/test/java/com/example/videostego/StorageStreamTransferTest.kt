package com.example.videostego

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException

class StorageStreamTransferTest {
    @Test fun copiesLargePayloadWithDigestAndProgress() {
        val source = ByteArray(9 * 1024 * 1024 + 17) { (it * 31).toByte() }
        val output = ByteArrayOutputStream()
        var lastProgress = 0L
        val result = StorageStreamTransfer.copy(ByteArrayInputStream(source), output, source.size.toLong(),
            onProgress = { copied, _ -> lastProgress = copied })
        assertArrayEquals(source, output.toByteArray())
        assertEquals(source.size.toLong(), result.bytesCopied)
        assertEquals(source.size.toLong(), lastProgress)
        assertEquals(32, result.sha256.size)
    }

    @Test fun copyCanSkipDigestWhenCallerVerifiesSeparately() {
        val source = ByteArray(2 * 1024 * 1024 + 19) { (it * 17).toByte() }
        val output = ByteArrayOutputStream()
        val result = StorageStreamTransfer.copy(
            ByteArrayInputStream(source), output, source.size.toLong(), calculateSha256 = false
        )
        assertArrayEquals(source, output.toByteArray())
        assertEquals(source.size.toLong(), result.bytesCopied)
        assertEquals(0, result.sha256.size)
    }

    @Test fun digestMatchesStandardSha256() {
        val source = "round81-storage-boundary".toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream()
        val result = StorageStreamTransfer.copy(ByteArrayInputStream(source), output, source.size.toLong())
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest(source)
        assertArrayEquals(expected, result.sha256)
        assertArrayEquals(source, output.toByteArray())
    }

    @Test fun rejectsTruncatedStream() {
        try {
            StorageStreamTransfer.copy(ByteArrayInputStream(byteArrayOf(1, 2)), ByteArrayOutputStream(), 3L)
            fail("expected length mismatch")
        } catch (expected: java.io.IOException) {
            assertTrue(expected.message!!.contains("长度不一致"))
        }
    }

    @Test fun cancellationStopsBeforeFurtherWrites() {
        val output = ByteArrayOutputStream()
        try {
            StorageStreamTransfer.copy(ByteArrayInputStream(ByteArray(1024 * 1024)), output,
                isCancelled = { true })
            fail("expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(0, output.size())
        }
    }

    @Test fun rejectsUnsafeBufferSizes() {
        try {
            StorageStreamTransfer.copy(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), bufferSize = 1)
            fail("expected invalid buffer")
        } catch (_: IllegalArgumentException) { }
    }
}
