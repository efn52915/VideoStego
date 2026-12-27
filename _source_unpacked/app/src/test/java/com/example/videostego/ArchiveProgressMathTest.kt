package com.example.videostego

import com.example.videostego.archive.ArchiveProgressMath
import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveProgressMathTest {
    @Test fun handlesNormalAndBoundaryValues() {
        assertEquals(0, ArchiveProgressMath.percent(0, 100))
        assertEquals(1, ArchiveProgressMath.percent(1, 100))
        assertEquals(50, ArchiveProgressMath.percent(50, 100))
        assertEquals(99, ArchiveProgressMath.percent(100, 100))
        assertEquals(100, ArchiveProgressMath.percent(100, 100, 100))
        assertEquals(0, ArchiveProgressMath.percent(10, 0))
        assertEquals(0, ArchiveProgressMath.percent(-1, 100))
    }

    @Test fun avoidsLongMultiplicationOverflow() {
        val total = Long.MAX_VALUE
        assertEquals(50, ArchiveProgressMath.percent(total / 2, total, 100))
        assertEquals(99, ArchiveProgressMath.percent(total - 1, total))
        assertEquals(100, ArchiveProgressMath.percent(total, total, 100))
    }
}
