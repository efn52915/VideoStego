package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSevenZipRunnerTest {
    @Test
    fun nativeThreadLimitHonorsDeviceProfileAndProcessorCount() {
        assertEquals("-mmt=1", NativeSevenZipRunner.nativeThreadArgument(4, 1))
        assertEquals("-mmt=4", NativeSevenZipRunner.nativeThreadArgument(8, 8))
        assertEquals(1, NativeSevenZipRunner.effectiveThreadCount(4, 1))
        assertEquals(1, NativeSevenZipRunner.effectiveThreadCount(1, 8))
        assertEquals(2, NativeSevenZipRunner.effectiveThreadCount(2, 8))
        assertEquals(4, NativeSevenZipRunner.effectiveThreadCount(8, 8))
        assertEquals(3, NativeSevenZipRunner.effectiveThreadCount(8, 3))
        assertEquals(1, NativeSevenZipRunner.effectiveThreadCount(0, 0))
    }
}
