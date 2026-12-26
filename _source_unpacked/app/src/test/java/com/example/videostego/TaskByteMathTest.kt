package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskByteMathTest {
    @Test fun saturatesByteTotalsInsteadOfWrappingNegative() {
        assertEquals(Long.MAX_VALUE, TaskByteMath.add(Long.MAX_VALUE - 3L, 9L))
        assertEquals(Long.MIN_VALUE, TaskByteMath.add(Long.MIN_VALUE + 3L, -9L))
        assertEquals(Long.MAX_VALUE, TaskByteMath.total(listOf(Long.MAX_VALUE - 8L, 32L)))
    }

    @Test fun progressScalingHandlesLongMaxAndClampsInputs() {
        assertEquals(74L, TaskByteMath.scaled(Long.MAX_VALUE, Long.MAX_VALUE, 74))
        assertTrue(TaskByteMath.scaled(Long.MAX_VALUE / 2L, Long.MAX_VALUE, 100) in 49L..50L)
        assertEquals(0L, TaskByteMath.scaled(-1L, Long.MAX_VALUE, 100))
        assertEquals(100L, TaskByteMath.scaled(Long.MAX_VALUE, 1L, 100))
    }

    @Test fun roundedMebibyteCountDoesNotOverflowAtLongMax() {
        assertEquals(1L, TaskByteMath.mebibytesCeil(1L))
        assertEquals(1L, TaskByteMath.mebibytesCeil(1024L * 1024L))
        assertEquals(Long.MAX_VALUE / 1048576L + 1L, TaskByteMath.mebibytesCeil(Long.MAX_VALUE))
    }
}
