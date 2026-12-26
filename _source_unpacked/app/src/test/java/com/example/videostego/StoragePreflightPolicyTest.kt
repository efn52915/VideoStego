package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoragePreflightPolicyTest {
    @Test
    fun estimateHideRequiredBytesIncludesSafetyMargin() {
        val carrier = 100L * 1024L * 1024L
        val payload = 50L * 1024L * 1024L
        val required = StoragePreflightPolicy.estimateHideRequiredBytes(carrier, payload)
        assertTrue(required > carrier + payload)
        assertTrue(StoragePreflightPolicy.hasEnoughSpace(required, required))
        assertFalse(StoragePreflightPolicy.hasEnoughSpace(required - 1L, required))
    }
}
