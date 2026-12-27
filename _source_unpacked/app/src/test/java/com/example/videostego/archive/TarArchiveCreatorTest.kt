package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TarArchiveCreatorTest {
    @Test
    fun createsReadableTarFamilyArchivesWithNestedAndEmptyDirectories() {
        val root = createTestTempDir("tar-creator-test-")
        try {
            val folder = File(root, "folder").apply { mkdir() }
            File(folder, "empty").mkdir()
            File(folder, "hello.txt").writeText("hello tar archive")
            val second = File(root, "second.bin").apply { writeBytes(ByteArray(8192) { (it % 251).toByte() }) }
            val sources = listOf(folder, second)
            val formats = listOf(
                "tar" to "archive.tar",
                "tar.gz" to "archive.tar.gz",
                "tar.bz2" to "archive.tar.bz2",
                "tar.xz" to "archive.tar.xz"
            )
            formats.forEach { (format, name) ->
                val output = File(root, name)
                val created = TarArchiveCreator.create(sources, output, format)
                assertTrue(output.isFile && output.length() > 0L)
                assertEquals(4, created.entryCount)
                assertEquals(17L + 8192L, created.totalBytes)
                val checked = TarIntegrityTester.test(output)
                assertEquals(created.entryCount, checked.entryCount)
                assertEquals(created.totalBytes, checked.bytesRead)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun largeTarEntryUsesReadAheadAndRoundTripsExactly() {
        val root = createTestTempDir("tar-read-ahead-")
        try {
            val source = File(root, "large-video.mp4")
            val expected = ByteArray(33 * 1024 * 1024 + 23) { ((it * 17 + it / 131) and 0xff).toByte() }
            source.writeBytes(expected)
            val archive = File(root, "large.tar")
            TarArchiveCreator.create(listOf(source), archive, "tar")
            val destination = File(root, "opened")
            TarArchiveExtractor.extract(archive, destination)
            assertTrue(expected.contentEquals(File(destination, source.name).readBytes()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun largeEntriesRoundTripAcrossTarCompressionCodecsWithReadAhead() {
        val root = createTestTempDir("tar-family-large-read-ahead-")
        try {
            val source = File(root, "large-payload.bin")
            val expected = ByteArray(16 * 1024 * 1024 + 29) { index ->
                ((index * 29 + index / 97 + (index ushr 5)) and 0xff).toByte()
            }
            source.writeBytes(expected)
            val formats = listOf(
                "tar" to "large.tar",
                "tar.gz" to "large.tar.gz",
                "tar.bz2" to "large.tar.bz2",
                "tar.xz" to "large.tar.xz"
            )
            formats.forEachIndexed { index, (format, name) ->
                val archive = File(root, name)
                val created = TarArchiveCreator.create(listOf(source), archive, format)
                assertEquals(expected.size.toLong(), created.totalBytes)
                val destination = File(root, "opened-$index")
                val extracted = TarArchiveExtractor.extract(archive, destination)
                assertEquals(expected.size.toLong(), extracted.bytesWritten)
                assertTrue("$format must preserve the full payload", expected.contentEquals(
                    File(destination, source.name).readBytes()
                ))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun integrityTesterAcceptsTemporaryNamesWhenFormatIsExplicit() {
        val root = createTestTempDir("tar-temp-integrity-")
        try {
            val source = File(root, "payload.txt").apply { writeText("temporary archive verification") }
            val temporary = File(root, ".archive.tar.gz.task.partial")
            val created = TarArchiveCreator.create(listOf(source), temporary, "tar.gz")
            val verified = TarIntegrityTester.test(temporary, format = "tar.gz")
            assertEquals(created.entryCount, verified.entryCount)
            assertEquals(created.totalBytes, verified.bytesRead)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gzipUsesFastestDeflateLevelAndKeepsUsefulCompressionRatio() {
        val root = createTestTempDir("tar-gzip-fast-level-")
        try {
            val source = File(root, "repetitive.bin").apply { writeBytes(ByteArray(2 * 1024 * 1024)) }
            val archive = File(root, "fast.tar.gz")
            TarArchiveCreator.create(listOf(source), archive, "tar.gz")
            // BEST_SPEED still compresses highly repetitive content, unlike level 0 which
            // emits stored DEFLATE blocks and makes the .tar.gz almost as large as TAR.
            assertTrue(
                "GZIP should retain a useful compression ratio at the speed-first level",
                archive.length() < source.length() / 20L
            )
            val extracted = File(root, "extracted")
            TarArchiveExtractor.extract(archive, extracted)
            assertTrue(File(extracted, source.name).readBytes().all { it == 0.toByte() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationDoesNotPublishPartialTarArchive() {
        val root = createTestTempDir("tar-cancel-cleanup-")
        try {
            val source = File(root, "large.bin").apply { writeBytes(ByteArray(2 * 1024 * 1024) { it.toByte() }) }
            val output = File(root, "cancelled.tar")
            var callbacks = 0
            val failure = runCatching {
                TarArchiveCreator.create(
                    listOf(source), output, "tar",
                    isCancelled = { ++callbacks > 1 }
                )
            }.exceptionOrNull()
            assertTrue("cancellation must propagate as interruption", failure is InterruptedException)
            assertTrue("cancelled output must not be published", !output.exists())
            assertTrue("temporary TAR files must be cleaned", root.listFiles().orEmpty().none { it.name.endsWith(".partial") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedFormatBeforeWriting() {
        val root = createTestTempDir("tar-format-test-")
        try {
            val source = File(root, "input.txt").apply { writeText("x") }
            TarArchiveCreator.create(listOf(source), File(root, "out.tar"), "rar")
        } finally {
            root.deleteRecursively()
        }
    }
}
