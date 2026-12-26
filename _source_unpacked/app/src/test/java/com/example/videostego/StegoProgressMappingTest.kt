package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class StegoProgressMappingTest {
    @Test fun carrierWriterUsesItsOwnProgressDomainAfterPackaging() {
        assertEquals(82, StegoProgressMapping.carrierWrite(0))
        assertEquals(88, StegoProgressMapping.carrierWrite(50))
        assertEquals(94, StegoProgressMapping.carrierWrite(100))
        assertEquals(82, StegoProgressMapping.carrierWrite(-10))
        assertEquals(94, StegoProgressMapping.carrierWrite(110))
    }

    @Test fun processingProgressIsBoundedAndMonotonicByInputPercent() {
        assertEquals(1, StegoProgressMapping.processing(0))
        assertEquals(47, StegoProgressMapping.processing(50))
        assertEquals(94, StegoProgressMapping.processing(100))
    }
}
