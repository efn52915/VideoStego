package com.example.videostego.archive

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.tukaani.xz.XZInputStream

class ParallelArchiveCodecStreamsTest {
    @Test
    fun bzip2MemberStreamsDecodeToTheOriginalByteSequence() {
        val source = sampleData()
        val encoded = ByteArrayOutputStream()
        ParallelArchiveCodecStreams.bzip2(encoded) { false }.use { it.write(source) }
        val decoded = BZip2CompressorInputStream(ByteArrayInputStream(encoded.toByteArray()), true).use { it.readBytes() }
        assertArrayEquals(source, decoded)
    }

    @Test
    fun xzMemberStreamsDecodeToTheOriginalByteSequence() {
        val source = sampleData()
        val encoded = ByteArrayOutputStream()
        ParallelArchiveCodecStreams.xz(encoded) { false }.use { it.write(source) }
        val decoded = XZInputStream(ByteArrayInputStream(encoded.toByteArray())).use { it.readBytes() }
        assertArrayEquals(source, decoded)
    }

    private fun sampleData(): ByteArray = ByteArray(3 * 1024 * 1024 + 73) { index ->
        ((index * 73 + (index ushr 8) + index / 31) and 0xff).toByte()
    }
}
