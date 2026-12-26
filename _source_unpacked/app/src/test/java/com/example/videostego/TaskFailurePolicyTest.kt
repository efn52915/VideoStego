package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TaskFailurePolicyTest {
    @Test fun transientIoCanRetry() {
        assertTrue(TaskFailurePolicy.isRetryable(IOException("temporary provider I/O")))
    }

    @Test fun outputCleanupUncertaintyIsPreservedButNotAutoRetried() {
        assertFalse(TaskFailurePolicy.isRetryable(TaskOutputCleanupException("cleanup could not be confirmed")))
    }

    @Test fun authenticationAndCancellationAreNotRetryable() {
        assertFalse(TaskFailurePolicy.isRetryable(IOException("认证失败")))
        assertFalse(TaskFailurePolicy.isRetryable(java.util.concurrent.CancellationException("cancelled")))
    }
}
