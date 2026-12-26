package com.example.videostego

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveTaskCancellationPolicyTest {
    @Test fun detectsDirectAndWrappedInterruptions() {
        assertTrue(ArchiveTaskCancellationPolicy.isCancellation(InterruptedException("cancel")))
        assertTrue(ArchiveTaskCancellationPolicy.isCancellation(
            IOException("stream closed", CancellationException("worker cancelled"))
        ))
    }

    @Test fun detectsCancellationSuppressedByArchiveCloseFailure() {
        val closeError = IOException("archive contains unclosed entries")
        closeError.addSuppressed(InterruptedException("task cancelled"))
        assertTrue(ArchiveTaskCancellationPolicy.isCancellation(closeError))
    }

    @Test fun interruptedIoIsCancellationButSocketTimeoutIsNot() {
        assertTrue(ArchiveTaskCancellationPolicy.isCancellation(InterruptedIOException("stream interrupted")))
        assertFalse(ArchiveTaskCancellationPolicy.isCancellation(SocketTimeoutException("read timed out")))
    }

    @Test fun ordinaryArchiveFailureRemainsFailure() {
        assertFalse(ArchiveTaskCancellationPolicy.isCancellation(IOException("CRC mismatch")))
    }
}
