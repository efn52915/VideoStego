package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class StegoProgressFormatterTest {
    @Test
    fun formatRateFormatsUnitsCleanly() {
        assertEquals("计算中…", StegoProgressFormatter.formatRate(0L))
        assertEquals("512 B/秒", StegoProgressFormatter.formatRate(512L))
        assertEquals("2.0 KB/秒", StegoProgressFormatter.formatRate(2048L))
        assertEquals("45.08 MB/秒", StegoProgressFormatter.formatRate(47_269_806L))
        assertEquals("1.50 GB/秒", StegoProgressFormatter.formatRate(1_610_612_736L))
    }

    @Test
    fun formatEtaFormatsMinutesAndHours() {
        assertEquals("即将完成", StegoProgressFormatter.formatEta(0L, 1000L))
        assertEquals("--:--", StegoProgressFormatter.formatEta(1000L, 0L))
        assertEquals("01:05", StegoProgressFormatter.formatEta(6500L, 100L))
        assertEquals("1:01:01", StegoProgressFormatter.formatEta(3661L, 1L))
    }
}
