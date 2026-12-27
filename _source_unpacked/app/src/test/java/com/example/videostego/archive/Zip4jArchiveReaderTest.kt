package com.example.videostego.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.Zip4jConfig
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.model.AESExtraDataRecord
import net.lingala.zip4j.model.enums.AesVersion
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Zip4jArchiveReaderTest {
    private fun createZip(file: File, entries: LinkedHashMap<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Rewrites a small valid ZIP's end records to the ZIP64 sentinel form. */
    private fun promoteEndRecordsToZip64(file: File) {
        val bytes = file.readBytes()
        val minimum = maxOf(0, bytes.size - 65_557)
        var endOffset = -1
        for (index in bytes.size - 22 downTo minimum) {
            if (readUInt(bytes, index) == 0x06054b50L) {
                val commentLength = readUShort(bytes, index + 20)
                if (index + 22 + commentLength == bytes.size) {
                    endOffset = index
                    break
                }
            }
        }
        check(endOffset >= 0) { "ZIP end record not found" }
        val disk = readUShort(bytes, endOffset + 4)
        val centralDisk = readUShort(bytes, endOffset + 6)
        val diskEntries = readUShort(bytes, endOffset + 8)
        val totalEntries = readUShort(bytes, endOffset + 10)
        val centralSize = readUInt(bytes, endOffset + 12)
        val centralOffset = readUInt(bytes, endOffset + 16)

        val zip64End = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06064b50)
            putLong(44L)
            putShort(45)
            putShort(45)
            putInt(disk)
            putInt(centralDisk)
            putLong(diskEntries.toLong())
            putLong(totalEntries.toLong())
            putLong(centralSize)
            putLong(centralOffset)
        }.array()
        val locator = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x07064b50)
            putInt(0)
            putLong(endOffset.toLong())
            putInt(1)
        }.array()
        val classicEnd = bytes.copyOfRange(endOffset, bytes.size).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(8, 0xffff.toShort())
                putShort(10, 0xffff.toShort())
                putInt(12, -1)
                putInt(16, -1)
            }
        }
        file.outputStream().use { output ->
            output.write(bytes, 0, endOffset)
            output.write(zip64End)
            output.write(locator)
            output.write(classicEnd)
        }
    }

    private fun readUShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun readUInt(bytes: ByteArray, offset: Int): Long =
        (readUShort(bytes, offset).toLong()) or (readUShort(bytes, offset + 2).toLong() shl 16)

    @Test
    fun progressPermilleHandlesLargeValuesWithoutOverflow() {
        assertEquals(0L, Zip4jArchiveReader.progressPermille(0L, Long.MAX_VALUE))
        assertEquals(500L, Zip4jArchiveReader.progressPermille(Long.MAX_VALUE / 2L, Long.MAX_VALUE))
        assertEquals(1000L, Zip4jArchiveReader.progressPermille(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(1000L, Zip4jArchiveReader.progressPermille(1L, 0L))
        assertEquals(0L, Zip4jArchiveReader.progressPermille(-1L, 100L))
    }

    @Test
    fun selectedExtractionReportsMonotonicProgressForSelectedEntriesOnly() {
        val root = createTestTempDir("zip-reader-progress-")
        val archive = File(root, "input.zip")
        val destination = File(root, "out")
        try {
            createZip(archive, linkedMapOf(
                "skip-a.bin" to ByteArray(256 * 1024) { 1 },
                "wanted-a.bin" to ByteArray(256 * 1024) { 2 },
                "skip-b.bin" to ByteArray(256 * 1024) { 3 },
                "wanted-b.bin" to ByteArray(256 * 1024) { 4 }
            ))
            val reports = mutableListOf<Pair<Int, String>>()
            val result = Zip4jArchiveReader.extract(
                archive = archive,
                destination = destination,
                password = null,
                selectedNames = setOf("wanted-a.bin", "wanted-b.bin")
            ) { percent, name, _ -> reports += percent to name }

            assertEquals(2, result.entryCount)
            assertTrue(File(destination, "wanted-a.bin").isFile)
            assertTrue(File(destination, "wanted-b.bin").isFile)
            assertTrue(!File(destination, "skip-a.bin").exists())
            assertTrue(reports.isNotEmpty())
            assertTrue(reports.all { it.second == "wanted-a.bin" || it.second == "wanted-b.bin" })
            assertEquals(reports.map { it.first }.sorted(), reports.map { it.first })
            assertEquals(100, reports.last().first)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun progressUsesSelectedBytesForUnevenEntries() {
        val root = createTestTempDir("zip-reader-weighted-")
        try {
            val archive = File(root, "input.zip")
            createZip(archive, linkedMapOf(
                "small.bin" to ByteArray(1024),
                "large.bin" to ByteArray(1024 * 1024),
                "ignored.bin" to ByteArray(1024 * 1024)
            ))
            val reports = mutableListOf<Pair<Int, String>>()
            Zip4jArchiveReader.extract(archive, File(root, "out"), null,
                selectedNames = setOf("small.bin", "large.bin")) { percent, name, _ ->
                reports += percent to name
            }
            assertTrue(reports.filter { it.second == "small.bin" }.all { it.first < 10 })
            assertEquals(100, reports.last().first)
            assertEquals(reports.map { it.first }.sorted(), reports.map { it.first })
        } finally { root.deleteRecursively() }
    }

    @Test
    fun publishRaceDoesNotDeleteDestinationCreatedByAnotherActor() {
        val root = createTestTempDir("zip-reader-publish-race-")
        val archive = File(root, "input.zip")
        val destination = File(root, "out")
        try {
            createZip(archive, linkedMapOf("payload.bin" to byteArrayOf(1, 2, 3)))
            var publishFailed = false
            try {
                Zip4jArchiveReader.extract(archive, destination, null) { _, _, _ ->
                    if (!destination.exists()) {
                        assertTrue(destination.mkdir())
                        File(destination, "owned-by-other.txt").writeText("keep")
                    }
                }
            } catch (_: java.io.IOException) {
                publishFailed = true
            }
            assertTrue("Expected destination publish collision", publishFailed)
            assertTrue(File(destination, "owned-by-other.txt").isFile)
            assertEquals("keep", File(destination, "owned-by-other.txt").readText())
            assertTrue(root.listFiles().orEmpty().none {
                it.name.startsWith(".out.extracting-")
            })
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun unmatchedSelectionFailsWithoutPublishingOrLeavingStagingDirectory() {
        val root = createTestTempDir("zip-reader-no-selection-")
        val archive = File(root, "input.zip")
        val destination = File(root, "out")
        try {
            createZip(archive, linkedMapOf("present.bin" to byteArrayOf(1, 2, 3)))
            var failed = false
            try {
                Zip4jArchiveReader.extract(
                    archive = archive,
                    destination = destination,
                    password = null,
                    selectedNames = setOf("missing.bin")
                )
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue("Expected missing selection to fail", failed)
            assertTrue(!destination.exists())
            assertTrue(root.listFiles().orEmpty().none {
                it.name.startsWith(".out.extracting-")
            })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun interruptedExtractionRemovesPrivateStagingDirectoryAndDoesNotPublishDestination() {
        val root = createTestTempDir("zip-reader-cancel-")
        val archive = File(root, "input.zip")
        val destination = File(root, "out")
        try {
            createZip(archive, linkedMapOf("payload.bin" to ByteArray(1024) { 7 }))
            Thread.currentThread().interrupt()
            try {
                Zip4jArchiveReader.extract(archive, destination, null)
                throw AssertionError("Expected extraction cancellation")
            } catch (_: InterruptedException) {
                // Expected.
            } finally {
                Thread.interrupted()
            }
            assertTrue(!destination.exists())
            assertTrue(root.listFiles().orEmpty().none {
                it.name.startsWith(".out.extracting-")
            })
        } finally {
            Thread.interrupted()
            root.deleteRecursively()
        }
    }
    @Test
    fun largeEncryptedStoreEntryExtractsThroughReadAheadPipeline() {
        val root = createTestTempDir("zip-reader-read-ahead-")
        try {
            val source = File(root, "movie.mp4")
            val expected = java.security.MessageDigest.getInstance("SHA-256")
            source.outputStream().buffered(1024 * 1024).use { out ->
                val block = ByteArray(1024 * 1024) { index -> ((index * 17 + 3) and 0xff).toByte() }
                repeat(33) {
                    out.write(block)
                    expected.update(block)
                }
            }
            val archive = File(root, "encrypted.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 1, "read-ahead-password".toCharArray())
            val destination = File(root, "extracted")
            val result = Zip4jArchiveReader.extract(archive, destination, "read-ahead-password".toCharArray())
            assertEquals(source.length(), result.bytesRead)
            val actual = java.security.MessageDigest.getInstance("SHA-256")
                .digest(File(destination, "movie.mp4").readBytes())
            assertTrue(java.security.MessageDigest.isEqual(expected.digest(), actual))
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun providerBackedAes128DecryptsAndVerifiesPayload() {
        val root = createTestTempDir("zip-reader-aes128-provider-")
        try {
            val source = File(root, "payload.bin").apply {
                writeBytes(ByteArray(3 * 1024 * 1024 + 13) { index -> ((index * 43 + 19) and 0xff).toByte() })
            }
            val archive = File(root, "aes128.zip")
            val password = "aes128-provider-test".toCharArray()
            Zip4jArchiveCreator.createWithProgress(
                archive, listOf(source), 0, password, null, source.length(), null,
                { _, _ -> }, encryptionMode = 2
            )
            val destination = File(root, "out")
            val result = Zip4jArchiveReader.extract(archive, destination, "aes128-provider-test".toCharArray())
            assertEquals(source.length(), result.bytesRead)
            assertArrayEquals(source.readBytes(), File(destination, source.name).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun configuredEntryStreamUsesRequestedBufferAndValidatesEncryptedPayload() {
        val root = createTestTempDir("zip-reader-configured-buffer-")
        try {
            val source = File(root, "payload.bin")
            val payload = ByteArray(5 * 1024 * 1024 + 29) { index -> ((index * 61 + 23) and 0xff).toByte() }
            source.writeBytes(payload)
            val archive = File(root, "aes256.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 0, "configured-buffer-password".toCharArray())

            val readPassword = "configured-buffer-password".toCharArray()
            val reader = ZipFile(archive, readPassword).apply { setCharset(java.nio.charset.StandardCharsets.UTF_8) }
            try {
                val header = reader.fileHeaders.single()
                val stream = Zip4jConfiguredEntryStream.open(reader, header, readPassword, 2 * 1024 * 1024)
                val configField = ZipInputStream::class.java.getDeclaredField("zip4jConfig").apply { isAccessible = true }
                val config = configField.get(stream) as Zip4jConfig
                assertEquals("configured entry stream must not fall back to Zip4j's 4 KiB default", 2 * 1024 * 1024, config.bufferSize)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(2 * 1024 * 1024)
                var total = 0L
                stream.use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        total += count.toLong()
                    }
                }
                assertEquals(payload.size.toLong(), total)
                assertTrue(java.security.MessageDigest.isEqual(
                    java.security.MessageDigest.getInstance("SHA-256").digest(payload), digest.digest()
                ))
            } finally {
                reader.close()
                readPassword.fill('\u0000')
            }
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun configuredEntryStreamSupportsStandardSplitAesZip() {
        val root = createTestTempDir("zip-reader-configured-split-")
        try {
            val source = File(root, "payload.bin")
            val payload = ByteArray(5 * 1024 * 1024 + 71) { index -> ((index * 29 + 41) and 0xff).toByte() }
            source.writeBytes(payload)
            val archive = File(root, "split.zip")
            Zip4jArchiveCreator.create(
                archive, listOf(source), 0, "split-config-password".toCharArray(),
                2L * 1024L * 1024L
            )

            val readPassword = "split-config-password".toCharArray()
            val reader = ZipFile(archive, readPassword)
            try {
                assertTrue("test archive should be split", reader.isSplitArchive)
                val header = reader.fileHeaders.single()
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val input = Zip4jConfiguredEntryStream.open(reader, header, readPassword, 1024 * 1024)
                input.use { stream ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                assertTrue(java.security.MessageDigest.isEqual(
                    java.security.MessageDigest.getInstance("SHA-256").digest(payload), digest.digest()
                ))
            } finally {
                reader.close()
                readPassword.fill('\u0000')
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun crcPolicySkipsOnlyWinZipAesVersionTwo() {
        val zipCrypto = FileHeader().apply { isEncrypted = true }
        assertTrue(Zip4jArchiveReader.shouldValidateCrc(zipCrypto))

        val aesV1 = FileHeader().apply {
            isEncrypted = true
            aesExtraDataRecord = AESExtraDataRecord().apply { aesVersion = AesVersion.ONE }
        }
        assertTrue(Zip4jArchiveReader.shouldValidateCrc(aesV1))

        val aesV2 = FileHeader().apply {
            isEncrypted = true
            aesExtraDataRecord = AESExtraDataRecord().apply { aesVersion = AesVersion.TWO }
        }
        assertFalse(Zip4jArchiveReader.shouldValidateCrc(aesV2))
    }

    @Test
    fun listingRefreshesIndexAfterArchiveContentsChange() {
        val root = createTestTempDir("zip-reader-index-cache-")
        val archive = File(root, "index.zip")
        try {
            createZip(archive, linkedMapOf("first.txt" to ByteArray(11) { 1 }))
            assertEquals(listOf("first.txt"), Zip4jArchiveReader.list(archive).map { it.name })

            createZip(archive, linkedMapOf("replacement-longer.txt" to ByteArray(4096) { 2 }))
            assertEquals(listOf("replacement-longer.txt"), Zip4jArchiveReader.list(archive).map { it.name })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pathTraversalEntryIsRejectedAndNothingIsPublished() {
        val root = createTestTempDir("zip-reader-slip-")
        val archive = File(root, "malicious.zip")
        val destination = File(root, "out")
        val escaped = File(root.parentFile, "${root.name}-escaped.txt")
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("../${escaped.name}"))
                zip.write("must-not-escape".toByteArray())
                zip.closeEntry()
            }
            var rejected = false
            try {
                Zip4jArchiveReader.extract(archive, destination, null)
            } catch (_: java.io.IOException) {
                rejected = true
            }
            assertTrue("Expected path traversal to be rejected", rejected)
            assertFalse(destination.exists())
            assertFalse(escaped.exists())
            assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".out.extracting-") })
        } finally {
            escaped.delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptedAesCiphertextIsRejectedByAuthenticationCode() {
        val root = createTestTempDir("zip-reader-aes-mac-")
        try {
            val source = File(root, "payload.bin").apply {
                writeBytes(ByteArray(256 * 1024) { index -> ((index * 29 + 7) and 0xff).toByte() })
            }
            for (mode in 2..3) {
                val archive = File(root, "aes-$mode.zip")
                val password = "aes-mode-$mode-auth-test"
                val writerPassword = password.toCharArray()
                try {
                    Zip4jArchiveCreator.createWithProgress(
                        archive, listOf(source), 0, writerPassword, null, source.length(), null,
                        { _, _ -> }, encryptionMode = mode
                    )
                } finally {
                    writerPassword.fill('\u0000')
                }

                java.io.RandomAccessFile(archive, "rw").use { random ->
                    random.seek(26L)
                    val nameLength = readLittleEndianShort(random)
                    val extraLength = readLittleEndianShort(random)
                    val encryptedDataOffset = 30L + nameLength + extraLength
                    val saltLength = if (mode == 2) 8L else 16L
                    val position = encryptedDataOffset + saltLength + 2L + 37L
                    random.seek(position)
                    val original = random.readUnsignedByte()
                    random.seek(position)
                    random.writeByte(original xor 0x20)
                }

                val verificationPassword = password.toCharArray()
                val verificationFailure = try {
                    runCatching { Zip4jArchiveReader.test(archive, verificationPassword) }.exceptionOrNull()
                } finally {
                    verificationPassword.fill('\u0000')
                }
                assertTrue("AES mode $mode must reject modified ciphertext through HMAC validation", verificationFailure is Exception)

                val destination = File(root, "out-$mode")
                val extractionPassword = password.toCharArray()
                val extractionFailure = try {
                    runCatching { Zip4jArchiveReader.extract(archive, destination, extractionPassword) }.exceptionOrNull()
                } finally {
                    extractionPassword.fill('\u0000')
                }
                assertTrue("AES mode $mode extraction must reject modified ciphertext", extractionFailure is Exception)
                assertFalse("AES mode $mode must not publish partial output", destination.exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptedZipCryptoPayloadIsRejectedByCrcValidation() {
        val root = createTestTempDir("zip-reader-zipcrypto-crc-")
        try {
            val source = File(root, "payload.bin").apply {
                writeBytes(ByteArray(256 * 1024) { index -> ((index * 29 + 7) and 0xff).toByte() })
            }
            val archive = File(root, "zipcrypto.zip")
            val password = "zipcrypto-crc-test".toCharArray()
            Zip4jArchiveCreator.createWithProgress(
                archive, listOf(source), 0, password, null, source.length(), null,
                { _, _ -> }, encryptionMode = 1
            )

            java.io.RandomAccessFile(archive, "rw").use { random ->
                random.seek(26L)
                val nameLength = readLittleEndianShort(random)
                val extraLength = readLittleEndianShort(random)
                val encryptedDataOffset = 30L + nameLength + extraLength
                // Skip the 12-byte traditional ZipCrypto header and flip payload data.
                val position = encryptedDataOffset + 12L + 37L
                random.seek(position)
                val original = random.readUnsignedByte()
                random.seek(position)
                random.writeByte(original xor 0x20)
            }

            var rejected = false
            try {
                Zip4jArchiveReader.test(archive, "zipcrypto-crc-test".toCharArray())
            } catch (_: Exception) {
                rejected = true
            }
            assertTrue("Corrupt ZipCrypto member must fail CRC validation", rejected)
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun corruptedZipCryptoPayloadIsRejectedDuringExtractionWithoutPublishingPartialOutput() {
        val root = createTestTempDir("zip-reader-extract-crc-")
        val destination = File(root, "extracted")
        try {
            val source = File(root, "payload.bin").apply {
                writeBytes(ByteArray(512 * 1024) { index -> ((index * 31 + 11) and 0xff).toByte() })
            }
            val archive = File(root, "zipcrypto-extract.zip")
            Zip4jArchiveCreator.createWithProgress(
                archive, listOf(source), 0, "extract-crc-test".toCharArray(), null, source.length(), null,
                { _, _ -> }, encryptionMode = 1
            )
            java.io.RandomAccessFile(archive, "rw").use { random ->
                random.seek(26L)
                val nameLength = readLittleEndianShort(random)
                val extraLength = readLittleEndianShort(random)
                val encryptedDataOffset = 30L + nameLength + extraLength
                val position = encryptedDataOffset + 12L + 97L
                random.seek(position)
                val original = random.readUnsignedByte()
                random.seek(position)
                random.writeByte(original xor 0x40)
            }

            var rejected = false
            try {
                Zip4jArchiveReader.extract(archive, destination, "extract-crc-test".toCharArray())
            } catch (_: Exception) {
                rejected = true
            }
            assertTrue("Corrupt ZipCrypto member must fail Zip4j's built-in CRC check", rejected)
            assertFalse("Failed extraction must not publish a partial destination", destination.exists())
            assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".extracted.extracting-") })
        } finally {
            root.deleteRecursively()
        }
    }

    private fun readLittleEndianShort(file: java.io.RandomAccessFile): Int {
        val low = file.readUnsignedByte()
        val high = file.readUnsignedByte()
        return low or (high shl 8)
    }

    @Test
    fun readsZip64EndRecordsThroughJdkAndProjectZipReaders() {
        val root = createTestTempDir("zip64-cross-reader-")
        try {
            val archive = File(root, "zip64.zip")
            val expected = ByteArray(256 * 1024 + 19) { ((it * 37 + it / 113) and 0xff).toByte() }
            createZip(archive, linkedMapOf("payload.bin" to expected))
            promoteEndRecordsToZip64(archive)

            java.util.zip.ZipFile(archive).use { zip ->
                val entry = zip.getEntry("payload.bin")
                assertTrue("JDK reader must recognize the ZIP64 end records", entry != null)
                assertArrayEquals(expected, zip.getInputStream(entry).use { it.readBytes() })
            }

            val entries = Zip4jArchiveReader.list(archive)
            assertTrue(entries.any { it.name == "payload.bin" })
            val destination = File(root, "project-opened")
            val result = Zip4jArchiveReader.extract(archive, destination, null)
            assertEquals(expected.size.toLong(), result.bytesRead)
            assertArrayEquals(expected, File(destination, "payload.bin").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readsZip64EndRecordsTogetherWithAes256Encryption() {
        val root = createTestTempDir("zip64-aes256-")
        try {
            val source = File(root, "encrypted-payload.bin")
            val expected = ByteArray(512 * 1024 + 7) { ((it * 19 + it / 71) and 0xff).toByte() }
            source.writeBytes(expected)
            val archive = File(root, "zip64-aes256.zip")
            val password = "zip64-aes256-test-password"
            val created = Zip4jArchiveCreator.create(archive, listOf(source), 0, password.toCharArray())
            assertTrue(created.encrypted)
            promoteEndRecordsToZip64(archive)

            assertTrue(Zip4jArchiveReader.hasEncryptedEntries(archive))
            val verified = Zip4jArchiveReader.test(archive, password.toCharArray())
            assertEquals(expected.size.toLong(), verified.bytesRead)
            val destination = File(root, "aes-opened")
            val extracted = Zip4jArchiveReader.extract(archive, destination, password.toCharArray())
            assertEquals(expected.size.toLong(), extracted.bytesRead)
            assertArrayEquals(expected, File(destination, source.name).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

}
