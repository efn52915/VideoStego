package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SevenZipEditSpacePlannerTest {
    @Test fun reservesStageAndRebuiltArchivePlusFixedHeadroom() {
        val payload = 100L * 1024L * 1024L
        assertEquals(payload * 2L + 64L * 1024L * 1024L, SevenZipEditSpacePlanner.requiredBytes(payload))
    }

    @Test fun rejectsInsufficientSpaceBeforeStaging() {
        val required = SevenZipEditSpacePlanner.requiredBytes(10L * 1024L * 1024L)
        try {
            SevenZipEditSpacePlanner.ensureAvailable(required, required - 1L)
            throw AssertionError("Expected insufficient-space rejection")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("磁盘空间不足"))
        }
    }

    @Test fun rejectsOverflowingSpaceEstimate() {
        try {
            SevenZipEditSpacePlanner.requiredBytes(Long.MAX_VALUE)
            throw AssertionError("Expected overflow rejection")
        } catch (_: IOException) { }
    }
}
