package com.example.videostego.archive

import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SevenZipArchiveCreatorTest {
    @Test
    fun createsAndExtractsPlainArchive() {
        val root = createTestTempDir("7z-create-test-")
        try {
            val sourceDir = File(root, "source").apply { mkdirs() }
            File(sourceDir, "hello.txt").writeText("persistent archive task")
            val output = File(root, "plain.7z")
            val created = SevenZipArchiveCreator.create(listOf(sourceDir), output, null, null)
            assertTrue(output.isFile)
            assertEquals(2, created.entryCount)
            val destination = File(root, "extracted")
            val extracted = SevenZipArchiveExtractor.extract(output, destination, null)
            assertEquals(created.entryCount, extracted.entryCount)
            assertEquals("persistent archive task", File(destination, "source/hello.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun largeVideoCopyEntryUsesReadAheadAndRoundTripsExactly() {
        val root = createTestTempDir("7z-video-read-ahead-")
        try {
            val source = File(root, "large-video.mp4")
            val expected = ByteArray(33 * 1024 * 1024 + 19) { ((it * 31 + it / 97) and 0xff).toByte() }
            source.writeBytes(expected)
            val archive = File(root, "video.7z")
            SevenZipArchiveCreator.create(
                listOf(source), archive, null, null,
                contentCompression = org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY
            )
            val destination = File(root, "opened")
            SevenZipArchiveExtractor.extract(archive, destination, null)
            assertTrue(expected.contentEquals(File(destination, source.name).readBytes()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun selected7zCompressionMethodsCreateAndExtractRoundTrip() {
        val root = createTestTempDir("7z-methods-roundtrip-")
        try {
            val source = File(root, "payload.bin").apply {
                writeBytes(ByteArray(384 * 1024) { index -> ((index * 31 + index / 19) and 0xff).toByte() })
            }
            val expected = source.readBytes()
            val methods = listOf(
                org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2,
                org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA,
                org.apache.commons.compress.archivers.sevenz.SevenZMethod.BZIP2,
                org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY
            )
            methods.forEachIndexed { index, method ->
                val archive = File(root, "method-$index.7z")
                val created = SevenZipArchiveCreator.create(
                    listOf(source), archive, null, null, contentCompression = method
                )
                assertTrue("$method should create a non-empty archive", archive.isFile && archive.length() > 0L)
                assertEquals(expected.size.toLong(), created.totalBytes)
                val destination = File(root, "opened-$index")
                SevenZipArchiveExtractor.extract(archive, destination, null)
                assertTrue("$method must preserve the source bytes", expected.contentEquals(File(destination, source.name).readBytes()))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun wipesPasswordWhenPreflightFailsBeforeScanningSources() {
        val password = "must-be-wiped".toCharArray()
        val root = createTestTempDir("7z-secret-preflight-")
        try {
            val output = File(root, "invalid.7z")
            runCatching {
                SevenZipArchiveCreator.create(emptyList(), output, password, null)
            }.onSuccess { throw AssertionError("empty source list must be rejected") }
            assertTrue("creator owns and wipes the supplied password even on preflight failure", password.all { it == '\u0000' })
        } finally {
            password.fill('\u0000')
            root.deleteRecursively()
        }
    }

    @Test
    fun selectiveExtractionProgressCountsSequentiallyConsumedSkippedEntries() {
        val root = createTestTempDir("7z-selected-progress-")
        try {
            val skipped = File(root, "a-skip.bin").apply {
                writeBytes(ByteArray(5 * 1024 * 1024) { ((it * 19 + 7) and 0xff).toByte() })
            }
            val selected = File(root, "b-keep.txt").apply { writeText("keep this entry") }
            val archive = File(root, "selection.7z")
            SevenZipArchiveCreator.create(listOf(skipped, selected), archive, null, null)

            val reports = mutableListOf<Long>()
            val destination = File(root, "selected-output")
            val result = SevenZipArchiveExtractor.extract(
                archive, destination, null, setOf(selected.name),
                onProgress = { _, processedBytes, _ -> reports += processedBytes }
            )

            assertEquals(selected.length(), result.bytesWritten)
            assertEquals("keep this entry", File(destination, selected.name).readText())
            assertTrue("the skipped entry must still contribute to sequential decode progress", reports.isNotEmpty())
            assertTrue("processed bytes must include the skipped entry", (reports.maxOrNull() ?: 0L) >= skipped.length() + selected.length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun createsAndExtractsEncryptedArchive() {
        val root = createTestTempDir("7z-encrypted-test-")
        try {
            val source = File(root, "secret.txt").apply { writeText("secret payload") }
            val output = File(root, "encrypted.7z")
            val created = SevenZipArchiveCreator.create(listOf(source), output, "correct horse".toCharArray(), null)
            assertTrue(created.encrypted)
            val destination = File(root, "opened")
            SevenZipArchiveExtractor.extract(output, destination, "correct horse".toCharArray())
            assertEquals("secret payload", File(destination, "secret.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun createsStandardSplitVolumesThatCanBeExtracted() {
        val root = createTestTempDir("7z-volume-test-")
        try {
            val source = File(root, "random.bin")
            val bytes = Random(42).nextBytes(220 * 1024)
            source.writeBytes(bytes)
            val output = File(root, "split.7z")
            val created = SevenZipArchiveCreator.create(listOf(source), output, null, 64L * 1024L)
            assertTrue(created.volumeCount > 1)
            val firstVolume = File(root, "split.7z.001")
            assertTrue(firstVolume.isFile)
            val destination = File(root, "split-opened")
            SevenZipArchiveExtractor.extract(firstVolume, destination, null)
            assertTrue(bytes.contentEquals(File(destination, "random.bin").readBytes()))
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun solidModeRejectsUnsupportedJavaFallbackInsteadOfSilentlyIgnoringSetting() {
        val root = createTestTempDir("7z-solid-fallback-")
        try {
            val source = File(root, "payload.bin").apply { writeText("solid-mode-test") }
            val output = File(root, "solid-fallback.7z")
            val error = runCatching {
                SevenZipArchiveCreator.create(
                    listOf(source), output, null, null,
                    contentCompression = org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY,
                    solidMode = true
                )
            }.exceptionOrNull()
            assertTrue("unsupported solid-mode fallback must fail explicitly", error is java.io.IOException)
            assertTrue("failed solid-mode creation must not publish an archive", !output.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sevenZipLevelZeroUsesStoreMethodInJavaFallback() {
        val root = createTestTempDir("7z-level-zero-")
        try {
            val source = File(root, "payload.bin").apply { writeBytes(ByteArray(16 * 1024) { it.toByte() }) }
            val archive = File(root, "stored.7z")
            SevenZipArchiveCreator.create(
                listOf(source), archive, null, null,
                contentCompression = org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2,
                compressionLevel = 0
            )
            org.apache.commons.compress.archivers.sevenz.SevenZFile(archive).use { reader ->
                val entry = reader.nextEntry
                assertTrue(entry != null)
                assertTrue(entry.contentMethods.any { it.method == org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY })
            }
        } finally {
            root.deleteRecursively()
        }
    }

}
