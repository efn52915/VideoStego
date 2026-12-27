package com.example.videostego.archive

import java.io.File
import java.io.FileOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TarArchiveExtractorTest {
    @Test
    fun extractsTarIntoPrivateDestination() {
        val root = createTestTempDir("tar-extract-test-")
        try {
            val archive = File(root, "sample.tar")
            val content = "tar worker extraction".toByteArray()
            TarArchiveOutputStream(FileOutputStream(archive)).use { output ->
                val entry = TarArchiveEntry("folder/message.txt").apply { size = content.size.toLong() }
                output.putArchiveEntry(entry)
                output.write(content)
                output.closeArchiveEntry()
                output.finish()
            }
            val destination = File(root, "unpacked")
            val result = TarArchiveExtractor.extract(archive, destination)
            assertEquals(1, result.entryCount)
            assertEquals(content.size.toLong(), result.bytesWritten)
            assertEquals("tar worker extraction", File(destination, "folder/message.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun selectiveExtractionProgressCountsSkippedEntriesConsumedBeforeSelection() {
        val root = createTestTempDir("tar-selected-progress-")
        try {
            val archive = File(root, "selection.tar")
            val skippedBytes = ByteArray(5 * 1024 * 1024) { ((it * 23 + 11) and 0xff).toByte() }
            val selectedBytes = "keep this entry".toByteArray()
            TarArchiveOutputStream(FileOutputStream(archive)).use { output ->
                val skipped = TarArchiveEntry("a-skip.bin").apply { size = skippedBytes.size.toLong() }
                output.putArchiveEntry(skipped)
                output.write(skippedBytes)
                output.closeArchiveEntry()
                val selected = TarArchiveEntry("b-keep.txt").apply { size = selectedBytes.size.toLong() }
                output.putArchiveEntry(selected)
                output.write(selectedBytes)
                output.closeArchiveEntry()
                output.finish()
            }

            val reports = mutableListOf<Long>()
            val destination = File(root, "selected-output")
            val result = TarArchiveExtractor.extract(
                archive, destination, setOf("b-keep.txt"),
                onProgress = { _, processedBytes, _ -> reports += processedBytes }
            )

            assertEquals(selectedBytes.size.toLong(), result.bytesWritten)
            assertEquals("keep this entry", File(destination, "b-keep.txt").readText())
            assertTrue("the skipped entry must still contribute to sequential stream progress", reports.isNotEmpty())
            assertTrue("processed bytes must include the skipped entry", (reports.maxOrNull() ?: 0L) >= skippedBytes.size.toLong() + selectedBytes.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsTarPathTraversalWithoutWritingOutsideDestination() {
        val root = createTestTempDir("tar-traversal-test-")
        try {
            val archive = File(root, "unsafe.tar")
            val content = "must not escape".toByteArray()
            TarArchiveOutputStream(FileOutputStream(archive)).use { output ->
                val entry = TarArchiveEntry("../escaped.txt").apply { size = content.size.toLong() }
                output.putArchiveEntry(entry)
                output.write(content)
                output.closeArchiveEntry()
                output.finish()
            }
            val destination = File(root, "unpacked")
            val failure = runCatching { TarArchiveExtractor.extract(archive, destination) }.exceptionOrNull()
            assertTrue(failure is SecurityException || failure is java.io.IOException)
            assertTrue(!File(root, "escaped.txt").exists())
            assertTrue(!destination.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationCallbackStopsTarExtractionBeforePublishingOutput() {
        val root = createTestTempDir("tar-cancel-test-")
        try {
            val archive = File(root, "cancel.tar")
            val content = ByteArray(1024) { 7 }
            TarArchiveOutputStream(FileOutputStream(archive)).use { output ->
                val entry = TarArchiveEntry("payload.bin").apply { size = content.size.toLong() }
                output.putArchiveEntry(entry)
                output.write(content)
                output.closeArchiveEntry()
                output.finish()
            }
            val destination = File(root, "cancelled-output")
            val failure = runCatching {
                TarArchiveExtractor.extract(archive, destination, isCancelled = { true })
            }.exceptionOrNull()
            assertTrue(failure is InterruptedException)
            assertTrue("cancelled extraction must not publish a destination", !destination.exists())
        } finally {
            root.deleteRecursively()
        }
    }

}
