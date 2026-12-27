package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DirectoryScrollStateCodecTest {
    @Test
    fun roundTripsUnicodeAnchorAndNegativeOffset() {
        val path = "/storage/emulated/0/下载/影片 片段.mp4"
        val encoded = DirectoryScrollStateCodec.encode(path, 42, -27)
        val decoded = DirectoryScrollStateCodec.decode(encoded)
        assertEquals(DirectoryScrollStateCodec.State(path, 42, -27), decoded)
    }

    @Test
    fun readsLegacyPositionAndOffsetRecords() {
        assertEquals(DirectoryScrollStateCodec.State(null, 17, -8), DirectoryScrollStateCodec.decode("17,-8"))
        assertEquals(DirectoryScrollStateCodec.State(null, 0, 0), DirectoryScrollStateCodec.decode("0"))
    }

    @Test
    fun rejectsMalformedAndOutOfRangePositions() {
        assertNull(DirectoryScrollStateCodec.decode(null))
        assertNull(DirectoryScrollStateCodec.decode("2:bad"))
        assertNull(DirectoryScrollStateCodec.decode("-1,0"))
        assertNull(DirectoryScrollStateCodec.decode("1000001,0"))
        assertNull(DirectoryScrollStateCodec.encode("/x", -1, 0))
    }

    @Test
    fun clampsPersistedOffsetsAndHandlesInvalidAnchorWithoutLosingPosition() {
        val encoded = DirectoryScrollStateCodec.encode("/path", 3, 99_999)!!
        assertEquals(DirectoryScrollStateCodec.State("/path", 3, 10_000), DirectoryScrollStateCodec.decode(encoded))
        val malformedAnchor = "2:%%%:9:12"
        assertEquals(DirectoryScrollStateCodec.State(null, 9, 12), DirectoryScrollStateCodec.decode(malformedAnchor))
    }
}
