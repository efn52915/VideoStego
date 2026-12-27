package com.example.videostego.archive

import net.lingala.zip4j.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets

class Zip4jArchiveCreatorTest {
    @Test
    fun createsAes256ZipAndCanReadPayloadWithPassword() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-aes-test-").toFile()
        try {
            val source = File(root, "secret.txt").apply { writeText("AES ZIP payload", StandardCharsets.UTF_8) }
            val output = File(root, "encrypted.zip")
            val password = "test-password-256".toCharArray()

            val result = Zip4jArchiveCreator.create(output, listOf(source), 1, password)

            assertTrue(result.encrypted)
            assertTrue(result.entryCount >= 1)
            assertTrue(result.volumeCount == 1)
            assertTrue(output.isFile && output.length() > 0L)
            assertTrue(Zip4jArchiveReader.hasEncryptedEntries(output))
            assertEquals(result.entryCount, Zip4jArchiveReader.verifyCreatedStructure(output, result.entryCount).size)
            Zip4jArchiveReader.verifyCreatedPassword(output, "test-password-256".toCharArray())
            var invalidSelfCheckRejected = false
            try { Zip4jArchiveReader.verifyCreatedPassword(output, "wrong-password".toCharArray()) }
            catch (_: java.io.IOException) { invalidSelfCheckRejected = true }
            assertTrue(invalidSelfCheckRejected)
            var wrongPasswordRejected = false
            try { Zip4jArchiveReader.test(output, "wrong-password".toCharArray()) }
            catch (_: Exception) { wrongPasswordRejected = true }
            assertTrue(wrongPasswordRejected)
            val readResult = Zip4jArchiveReader.test(output, "test-password-256".toCharArray())
            assertTrue(readResult.bytesRead > 0L)
            val extracted = File(root, "extracted")
            Zip4jArchiveReader.extract(output, extracted, "test-password-256".toCharArray())
            assertTrue(File(extracted, "secret.txt").readText(StandardCharsets.UTF_8) == "AES ZIP payload")
            val zip = ZipFile(output, "test-password-256".toCharArray())
            try {
                assertTrue(zip.isValidZipFile)
                val header = zip.fileHeaders.single { !it.isDirectory }
                zip.getInputStream(header).use { input ->
                    assertArrayEquals("AES ZIP payload".toByteArray(StandardCharsets.UTF_8), input.readBytes())
                }
            } finally {
                zip.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun zipCryptoAes128AndAes256AllRoundTripWithTheirCreationPasswords() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-encryption-modes-").toFile()
        try {
            val source = File(root, "\u4e2d\u6587\u6587\u4ef6\u540d.txt").apply { writeText("multi-mode archive payload", StandardCharsets.UTF_8) }
            val expected = source.readBytes()
            val passwordText = "mode-specific-password"

            // UI mode values are 1=ZipCrypto, 2=AES-128, and 3=AES-256.
            for (mode in 1..3) {
                val archive = File(root, "mode-$mode.zip")
                val writerPassword = passwordText.toCharArray()
                val created = Zip4jArchiveCreator.createWithProgress(
                    output = archive,
                    sources = listOf(source),
                    compressionLevel = 0,
                    password = writerPassword,
                    splitSizeBytes = null,
                    estimatedTotalBytes = source.length(),
                    onByteProgress = null,
                    onProgress = { _, _ -> },
                    encryptionMode = mode
                )
                assertTrue("mode $mode should create an encrypted archive", created.encrypted)
                assertTrue(Zip4jArchiveReader.hasEncryptedEntries(archive))
                Zip4jArchiveReader.verifyCreatedPassword(archive, passwordText.toCharArray())
                val destination = File(root, "opened-$mode")
                Zip4jArchiveReader.extract(archive, destination, passwordText.toCharArray())
                assertArrayEquals("mode $mode round trip", expected, File(destination, source.name).readBytes())

                var wrongPasswordRejected = false
                try {
                    Zip4jArchiveReader.test(archive, "definitely-wrong".toCharArray())
                } catch (_: Exception) {
                    wrongPasswordRejected = true
                }
                assertTrue("mode $mode must reject a wrong password", wrongPasswordRejected)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fastCreatedStructureCheckValidatesDirectoryWithoutReadingPayloadAndKeepsFullTestAvailable() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-structure-check-").toFile()
        try {
            val source = File(root, "payload.bin").apply { writeBytes(ByteArray(2 * 1024 * 1024) { (it * 17).toByte() }) }
            val output = File(root, "structure.zip")
            val created = Zip4jArchiveCreator.create(output, listOf(source), 0, null)

            val entries = Zip4jArchiveReader.verifyCreatedStructure(output, created.entryCount)
            assertEquals(created.entryCount, entries.size)
            assertEquals(source.length(), entries.single { !it.directory }.size)

            var wrongCountRejected = false
            try { Zip4jArchiveReader.verifyCreatedStructure(output, created.entryCount + 1) }
            catch (_: java.io.IOException) { wrongCountRejected = true }
            assertTrue(wrongCountRejected)

            // Explicit full integrity testing remains available when the user requests it.
            assertEquals(source.length(), Zip4jArchiveReader.test(output, null).bytesRead)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun standardAndFastestModesStorePrecompressedFilesButKeepDocumentsDeflated() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-auto-store-").toFile()
        try {
            val video = File(root, "movie.mp4").apply { writeBytes(ByteArray(256 * 1024) { (it * 17).toByte() }) }
            val document = File(root, "notes.txt").apply { writeText("plain document payload") }
            val standard = File(root, "standard.zip")
            Zip4jArchiveCreator.create(standard, listOf(video, document), 1, null)
            ZipFile(standard).use { zip ->
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.STORE,
                    zip.fileHeaders.single { it.fileName == "movie.mp4" }.compressionMethod)
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.DEFLATE,
                    zip.fileHeaders.single { it.fileName == "notes.txt" }.compressionMethod)
            }

            val fastest = File(root, "fastest.zip")
            Zip4jArchiveCreator.create(fastest, listOf(video), 3, null)
            ZipFile(fastest).use { zip ->
                assertEquals("fastest mode should store precompressed media",
                    net.lingala.zip4j.model.enums.CompressionMethod.STORE,
                    zip.fileHeaders.single { it.fileName == "movie.mp4" }.compressionMethod)
            }

            val maximum = File(root, "maximum.zip")
            Zip4jArchiveCreator.create(maximum, listOf(video), 2, null)
            ZipFile(maximum).use { zip ->
                assertEquals("explicit maximum compression remains DEFLATE",
                    net.lingala.zip4j.model.enums.CompressionMethod.DEFLATE,
                    zip.fileHeaders.single { it.fileName == "movie.mp4" }.compressionMethod)
            }
            val extracted = File(root, "opened")
            Zip4jArchiveReader.extract(standard, extracted, null)
            assertArrayEquals(video.readBytes(), File(extracted, video.name).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsOutputInsideSelectedDirectoryBeforeWriting() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-output-inside-source-").toFile()
        try {
            val source = File(root, "payload").apply { mkdirs() }
            File(source, "data.txt").writeText("source")
            val output = File(source, "nested.zip")
            var rejected = false
            try {
                Zip4jArchiveCreator.create(output, listOf(source), 1, null)
            } catch (_: java.io.IOException) {
                rejected = true
            }
            assertTrue("output inside source directory must be rejected", rejected)
            assertFalse(output.exists())
            assertTrue(source.listFiles().orEmpty().none { it.name.endsWith(".partial") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsDuplicateNamesBeforeCreatingOutput() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-duplicate-test-").toFile()
        try {
            val firstDir = File(root, "one").apply { mkdirs() }
            val secondDir = File(root, "two").apply { mkdirs() }
            val first = File(firstDir, "same.txt").apply { writeText("1") }
            val second = File(secondDir, "same.txt").apply { writeText("2") }
            val output = File(root, "duplicate.zip")
            var failed = false
            try {
                Zip4jArchiveCreator.create(output, listOf(first, second), 1, null)
            } catch (_: Exception) {
                failed = true
            }
            assertTrue(failed)
            assertFalse(output.exists())
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun createsStandardZipSplitVolumes() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-split-test-").toFile()
        try {
            val payload = ByteArray(220 * 1024) { index -> ((index * 31 + 17) and 0xff).toByte() }
            val source = File(root, "large.bin").apply { writeBytes(payload) }
            val output = File(root, "split.zip")

            val result = Zip4jArchiveCreator.create(output, listOf(source), 0, null, 128L * 1024L)

            assertTrue(result.volumeCount > 1)
            assertTrue(Zip4jArchiveReader.isSplitArchive(output))
            assertTrue(File(root, "split.z01").isFile)
            assertTrue(output.isFile)
            val readResult = Zip4jArchiveReader.test(output, null)
            assertTrue(readResult.bytesRead == payload.size.toLong())
            val extracted = File(root, "split_extracted")
            Zip4jArchiveReader.extract(output, extracted, null)
            assertArrayEquals(payload, File(extracted, "large.bin").readBytes())
            val zip = ZipFile(output)
            try {
                assertTrue(zip.isValidZipFile)
                val header = zip.fileHeaders.single { !it.isDirectory }
                zip.getInputStream(header).use { input -> assertArrayEquals(payload, input.readBytes()) }
            } finally {
                zip.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun rejectsSplitVolumesSmallerThan128KiBBeforeCreatingOutput() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-split-min-test-").toFile()
        try {
            val source = File(root, "small.bin").apply { writeBytes(ByteArray(1024) { 7 }) }
            val output = File(root, "too-small.zip")
            var rejected = false
            try {
                Zip4jArchiveCreator.create(output, listOf(source), 0, null, 64L * 1024L)
            } catch (error: java.io.IOException) {
                rejected = error.message?.contains("128 KiB") == true
            }
            assertTrue("64 KiB split size must be rejected", rejected)
            assertFalse(output.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reportsMonotonicRealByteProgressWhenTotalIsProvided() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-byte-progress-").toFile()
        try {
            val payload = ByteArray(3 * 1024 * 1024 + 17) { index -> ((index * 13 + 5) and 0xff).toByte() }
            val source = File(root, "payload.bin").apply { writeBytes(payload) }
            val output = File(root, "progress.zip")
            val values = mutableListOf<Long>()

            val result = Zip4jArchiveCreator.createWithProgress(
                output = output,
                sources = listOf(source),
                compressionLevel = 0,
                password = null,
                splitSizeBytes = null,
                estimatedTotalBytes = payload.size.toLong(),
                onByteProgress = { done, total, _, _ ->
                    assertTrue(done in 0L..total)
                    values += done
                },
                onProgress = { _, _ -> }
            )

            assertEquals(payload.size.toLong(), result.totalBytes)
            assertTrue(values.isNotEmpty())
            assertTrue(values.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(payload.size.toLong(), values.last())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun preservesNestedAndEmptyDirectoriesAndSupportsSelectiveExtraction() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-folder-test-").toFile()
        try {
            val source = File(root, "payload").apply { mkdirs() }
            File(source, "empty").mkdirs()
            File(source, "nested").mkdirs()
            File(source, "nested/keep.txt").writeText("keep")
            File(source, "nested/skip.txt").writeText("skip")
            val output = File(root, "folders.zip")
            Zip4jArchiveCreator.create(output, listOf(source), 1, null)

            val full = File(root, "full")
            Zip4jArchiveReader.extract(output, full, null)
            assertTrue(File(full, "payload/empty").isDirectory)
            assertTrue(File(full, "payload/nested/keep.txt").readText() == "keep")

            val selected = File(root, "selected")
            Zip4jArchiveReader.extract(output, selected, null, setOf("payload/nested/keep.txt"))
            assertTrue(File(selected, "payload/nested/keep.txt").isFile)
            assertFalse(File(selected, "payload/nested/skip.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun extractionProgressRatioDoesNotOverflowForHugeDeclaredSizes() {
        assertEquals(0L, Zip4jArchiveReader.progressPermille(0L, Long.MAX_VALUE))
        assertEquals(500L, Zip4jArchiveReader.progressPermille(Long.MAX_VALUE / 2L, Long.MAX_VALUE))
        assertEquals(1000L, Zip4jArchiveReader.progressPermille(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(1000L, Zip4jArchiveReader.progressPermille(1L, 0L))
        assertEquals(0L, Zip4jArchiveReader.progressPermille(-1L, Long.MAX_VALUE))
        assertEquals(0L, Zip4jArchiveReader.progressPermille(-1L, 0L))
    }

    @Test
    fun selectiveExtractionProgressIsMonotonicAndUsesSelectedEntriesOnly() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-selected-progress-").toFile()
        try {
            val source = File(root, "payload").apply { mkdirs() }
            File(source, "skip-a.bin").writeBytes(ByteArray(128 * 1024))
            File(source, "keep-a.bin").writeBytes(ByteArray(256 * 1024))
            File(source, "skip-b.bin").writeBytes(ByteArray(128 * 1024))
            File(source, "keep-b.bin").writeBytes(ByteArray(256 * 1024))
            val archive = File(root, "selection.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 0, null)
            val progress = mutableListOf<Int>()
            val destination = File(root, "selected-output")
            val result = Zip4jArchiveReader.extract(
                archive, destination, null,
                setOf("payload/keep-a.bin", "payload/keep-b.bin")
            ) { percent, _, _ -> progress += percent }
            assertEquals(2, result.entryCount)
            assertTrue(progress.isNotEmpty())
            assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(100, progress.last())
            assertFalse(File(destination, "payload/skip-a.bin").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancelledExtractionRemovesPrivateStagingAndDoesNotPublishDestination() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-cancel-cleanup-").toFile()
        try {
            val source = File(root, "source.txt").apply { writeText("cancel me") }
            val archive = File(root, "cancel.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 0, null)
            val destination = File(root, "cancel-output")
            Thread.currentThread().interrupt()
            var cancelled = false
            try {
                Zip4jArchiveReader.extract(archive, destination, null)
            } catch (_: InterruptedException) {
                cancelled = true
            } finally {
                Thread.interrupted() // clear the test thread's interrupt flag
            }
            assertTrue(cancelled)
            assertFalse(destination.exists())
            assertTrue(root.listFiles().orEmpty().none {
                it.name.startsWith(".cancel-output.extracting-")
            })
        } finally {
            Thread.interrupted()
            root.deleteRecursively()
        }
    }

    @Test
    fun largeDeflateEntryUsesReadAheadAndRoundTripsExactly() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-large-deflate-read-ahead-").toFile()
        try {
            val payload = ByteArray(17 * 1024 * 1024 + 37) { index ->
                ((index * 37 + index / 113 + (index ushr 7)) and 0xff).toByte()
            }
            val source = File(root, "large-deflate.bin").apply { writeBytes(payload) }
            val archive = File(root, "large-deflate.zip")
            val created = Zip4jArchiveCreator.create(archive, listOf(source), 1, null)
            assertEquals(payload.size.toLong(), created.totalBytes)

            val zip = ZipFile(archive)
            try {
                assertTrue(zip.isValidZipFile)
                val header = zip.fileHeaders.single { !it.isDirectory }
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.DEFLATE, header.compressionMethod)
            } finally {
                zip.close()
            }

            val destination = File(root, "large-deflate-opened")
            val extracted = Zip4jArchiveReader.extract(archive, destination, null)
            assertEquals(1, extracted.entryCount)
            assertEquals(payload.size.toLong(), extracted.bytesRead)
            assertArrayEquals(payload, File(destination, source.name).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun largeVideoStoreEntryUsesReadAheadAndAes256RoundTrips() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-video-read-ahead-").toFile()
        try {
            val source = File(root, "sample.mp4")
            val expectedDigest = java.security.MessageDigest.getInstance("SHA-256")
            source.outputStream().buffered(1024 * 1024).use { output ->
                val block = ByteArray(1024 * 1024) { index -> ((index * 31 + 7) and 0xff).toByte() }
                repeat(34) {
                    output.write(block)
                    expectedDigest.update(block)
                }
                output.write(byteArrayOf(1, 2, 3, 4, 5))
                expectedDigest.update(byteArrayOf(1, 2, 3, 4, 5))
            }
            val archive = File(root, "video-aes.zip")
            // Level 0 is the explicit STORE mode; level 1 intentionally requests DEFLATE.
            val created = Zip4jArchiveCreator.create(archive, listOf(source), 0, "read-ahead-test".toCharArray())
            assertTrue(created.encrypted)
            assertTrue(Zip4jArchiveReader.hasEncryptedEntries(archive))

            val zip = ZipFile(archive, "read-ahead-test".toCharArray())
            try {
                val header = zip.fileHeaders.single { !it.isDirectory }
                assertEquals(
                    net.lingala.zip4j.model.enums.CompressionMethod.STORE,
                    header.aesExtraDataRecord?.compressionMethod ?: header.compressionMethod
                )
                zip.getInputStream(header).use { input ->
                    val actual = java.security.MessageDigest.getInstance("SHA-256")
                    val bytes = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        actual.update(bytes, 0, count)
                    }
                    assertTrue(java.security.MessageDigest.isEqual(expectedDigest.digest(), actual.digest()))
                }
            } finally {
                zip.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun manySmallFilesRoundTripWithoutPerEntryBufferSideEffects() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-many-small-files-").toFile()
        try {
            val source = File(root, "many-files").apply { mkdirs() }
            val expected = LinkedHashMap<String, ByteArray>()
            repeat(1200) { index ->
                val relative = "dir-${index / 100}/file-${index.toString().padStart(4, '0')}.txt"
                val bytes = "entry=$index;中文归档测试".toByteArray(StandardCharsets.UTF_8)
                val file = File(source, relative)
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                expected["many-files/$relative"] = bytes
            }
            val output = File(root, "many-small.zip")
            val created = Zip4jArchiveCreator.create(output, listOf(source), 1, null)
            assertEquals(1213, created.entryCount) // root + 12 directories + 1200 files
            val reader = ZipFile(output)
            try {
                assertTrue(reader.isValidZipFile)
                val files = reader.fileHeaders.filterNot { it.isDirectory }
                assertEquals(expected.size, files.size)
                files.forEach { header ->
                    val wanted = expected[header.fileName]
                        ?: throw AssertionError("unexpected ZIP entry: ${header.fileName}")
                    reader.getInputStream(header).use { input ->
                        assertArrayEquals("${header.fileName}", wanted, input.readBytes())
                    }
                }
            } finally {
                reader.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun selectedCompressionModeIsPreservedForAlreadyCompressedMedia() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-selected-mode-").toFile()
        try {
            val media = File(root, "clip.mp4").apply {
                writeBytes(ByteArray(512 * 1024) { ((it * 31 + 13) and 0xff).toByte() })
            }
            val compressed = File(root, "selected-deflate.zip")
            Zip4jArchiveCreator.create(compressed, listOf(media), 2, null)
            val deflated = ZipFile(compressed)
            try {
                val header = deflated.fileHeaders.single { !it.isDirectory }
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.DEFLATE, header.compressionMethod)
            } finally { deflated.close() }

            val standard = File(root, "selected-standard.zip")
            Zip4jArchiveCreator.create(standard, listOf(media), 1, null)
            val standardZip = ZipFile(standard)
            try {
                val header = standardZip.fileHeaders.single { !it.isDirectory }
                // Standard mode stores already-compressed media to avoid wasting CPU.
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.STORE, header.compressionMethod)
            } finally { standardZip.close() }

            val stored = File(root, "selected-store.zip")
            Zip4jArchiveCreator.create(stored, listOf(media), 0, null)
            val storedZip = ZipFile(stored)
            try {
                val header = storedZip.fileHeaders.single { !it.isDirectory }
                assertEquals(net.lingala.zip4j.model.enums.CompressionMethod.STORE, header.compressionMethod)
            } finally { storedZip.close() }
        } finally {
            root.deleteRecursively()
        }
    }

}
