package com.example.videostego.archive

import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class SevenZipIntegrityTesterTest {
    @Test fun readsAllEntriesAndChecksTheirContent() {
        val archive = File.createTempFile("seven-test", ".7z")
        val source = File.createTempFile("seven-source", ".bin")
        val corrupted = File.createTempFile("seven-corrupt", ".7z")
        try {
            // A payload larger than the 7Z header keeps the corruption below inside the
            // packed stream instead of the index.
            source.writeBytes(ByteArray(256 * 1024) { index -> ((index * 31) xor (index ushr 3)).toByte() })
            SevenZOutputFile(archive).use { output ->
                output.setContentCompression(SevenZMethod.LZMA2)
                val entry = output.createArchiveEntry(source, "sample.bin")
                output.putArchiveEntry(entry)
                source.inputStream().use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                output.closeArchiveEntry()
            }
            val result = SevenZipIntegrityTester.test(archive)
            assertEquals(1, result.entryCount)
            assertEquals(source.length(), result.bytesRead)

            // Entry-level CRC values stay unavailable for solid folders written by
            // commons-compress (one CRC per folder, no SubStreams digest), so integrity is
            // proven by the reader rejecting a damaged packed stream instead.
            val bytes = archive.readBytes()
            assertTrue(bytes.size > 3)
            bytes[bytes.size / 3] = (bytes[bytes.size / 3].toInt() xor 0x5A).toByte()
            corrupted.writeBytes(bytes)
            var rejected = false
            try {
                SevenZipIntegrityTester.test(corrupted)
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue("damaged 7Z payload must fail integrity verification", rejected)
        } finally {
            archive.delete()
            source.delete()
            corrupted.delete()
        }
    }
}
