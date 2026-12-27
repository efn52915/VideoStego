package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class ArchiveTurboPolicyTest {
    @Test fun zipUsesStoreForPrecompressedFilesExceptExplicitMaximumCompression() {
        val dir = createTestTempDir("turbo-policy-")
        try {
            val video = File(dir, "movie.mp4")
            RandomAccessFile(video, "rw").use { it.setLength(300L * 1024L * 1024L) }
            val image = File(dir, "cover.jpg").apply { writeText("jpeg") }
            val archive = File(dir, "nested.7z").apply { writeText("7z") }
            val text = File(dir, "notes.txt").apply { writeText("hello") }
            assertTrue(ArchiveTurboPolicy.isVideo(video))
            assertTrue(ArchiveTurboPolicy.isAlreadyCompressed(video))
            assertTrue(ArchiveTurboPolicy.shouldStoreZipEntry(video, 1))
            assertTrue(ArchiveTurboPolicy.shouldStoreZipEntry(image, 1))
            assertTrue(ArchiveTurboPolicy.shouldStoreZipEntry(archive, 3))
            assertFalse("explicit maximum compression remains DEFLATE", ArchiveTurboPolicy.shouldStoreZipEntry(video, 2))
            assertFalse("ordinary documents continue to use DEFLATE", ArchiveTurboPolicy.shouldStoreZipEntry(text, 1))
            assertTrue("explicit STORE applies to every file", ArchiveTurboPolicy.shouldStoreZipEntry(text, 0))
            val pcm = File(dir, "voice.wav").apply { writeText("RIFF") }
            assertFalse("ordinary WAV/PCM is not assumed to be pre-compressed", ArchiveTurboPolicy.isAlreadyCompressed(pcm))
        } finally { dir.deleteRecursively() }
    }

    @Test fun bufferSelectionScalesWithMediaAndHonorsHeapLimit() {
        val dir = createTestTempDir("turbo-buffer-")
        try {
            val video = File(dir, "movie.mkv")
            RandomAccessFile(video, "rw").use { it.setLength(300L * 1024L * 1024L) }
            val text = File(dir, "notes.txt").apply { writeText("hello") }
            assertEquals(8 * 1024 * 1024, ArchiveTurboPolicy.recommendedBufferBytes(listOf(video), 256 * 1024, 8 * 1024 * 1024))
            assertEquals(4 * 1024 * 1024, ArchiveTurboPolicy.recommendedBufferBytes(listOf(text), 256 * 1024, 8 * 1024 * 1024))
            assertEquals(1024 * 1024, ArchiveTurboPolicy.recommendedBufferBytes(listOf(video), 256 * 1024, 1024 * 1024))
        } finally { dir.deleteRecursively() }
    }
    @Test fun smallArchiveTransferDoesNotReserveLargeProfileBuffers() {
        val dir = createTestTempDir("turbo-small-")
        try {
            val archive = File(dir, "small.zip").apply { writeBytes(ByteArray(100)) }
            assertEquals(1024 * 1024, ArchiveTurboPolicy.recommendedTransferBufferBytes(archive, 8 * 1024 * 1024, 8 * 1024 * 1024))
            assertEquals(256 * 1024, ArchiveTurboPolicy.recommendedTransferBufferBytes(archive, 8 * 1024 * 1024, 256 * 1024))
            RandomAccessFile(archive, "rw").use { it.setLength(300L * 1024 * 1024) }
            assertEquals(8 * 1024 * 1024, ArchiveTurboPolicy.recommendedTransferBufferBytes(archive, 8 * 1024 * 1024, 8 * 1024 * 1024))
        } finally { dir.deleteRecursively() }
    }

    @Test fun readAheadAndPerEntryOutputBuffersStayWithinMemoryBudgets() {
        assertEquals(4 * 1024 * 1024, ArchiveTurboPolicy.recommendedReadAheadBufferBytes(8 * 1024 * 1024, 8 * 1024 * 1024))
        assertEquals(1024 * 1024, ArchiveTurboPolicy.recommendedReadAheadBufferBytes(8 * 1024 * 1024, 1024 * 1024))
        assertEquals(8 * 1024, ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(8 * 1024 * 1024, 32 * 1024))
        assertEquals(64 * 1024, ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(8 * 1024 * 1024, 512 * 1024))
        assertEquals(256 * 1024, ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(8 * 1024 * 1024, 64L * 1024L * 1024L))
        assertTrue(ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(256 * 1024, Long.MAX_VALUE) <= 64 * 1024)
    }

}
