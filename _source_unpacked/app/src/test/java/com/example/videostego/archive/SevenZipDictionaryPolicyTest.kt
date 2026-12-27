package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SevenZipDictionaryPolicyTest {
    private val mib = 1024 * 1024L
    @Test fun boundsDictionaryByInputAndBudget() {
        val small = NativeSevenZipRunner.dictionaryBytes(100, 4, 64 * mib)
        val large = NativeSevenZipRunner.dictionaryBytes(1024 * mib, 1, 1024 * mib)
        val constrained = NativeSevenZipRunner.dictionaryBytes(1024 * mib, 4, 64 * mib)
        assertEquals(256 * 1024, small)
        assertEquals(16 * mib, large.toLong())
        assertTrue(constrained < large)
        assertTrue(constrained >= 4096)
    }
}
