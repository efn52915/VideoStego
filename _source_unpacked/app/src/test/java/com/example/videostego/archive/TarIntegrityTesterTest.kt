package com.example.videostego.archive

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

class TarIntegrityTesterTest {
    @Test fun readsPlainTarEntries() {
        val archive = File.createTempFile("tar-test", ".tar")
        try {
            writeTar(archive, gzip = false)
            val result = TarIntegrityTester.test(archive)
            assertEquals(1, result.entryCount)
            assertEquals(PAYLOAD.size.toLong(), result.bytesRead)
        } finally { archive.delete() }
    }

    @Test fun drainsGzipFooterAndDetectsCorruptTrailer() {
        val archive = File.createTempFile("tar-gzip-test", ".tar.gz")
        try {
            writeTar(archive, gzip = true)
            val result = TarIntegrityTester.test(archive)
            assertEquals(1, result.entryCount)
            assertEquals(PAYLOAD.size.toLong(), result.bytesRead)
            val bytes = archive.readBytes()
            // GZIP's final eight bytes are CRC32 (4 bytes) followed by ISIZE (4 bytes).
            // bytes.lastIndex - 8 points one byte before the trailer; use size - 8.
            val trailerStart = bytes.size - 8
            assertEquals(true, bytes.size >= 18)
            listOf(0 to "CRC32", 4 to "ISIZE").forEach { (offset, field) ->
                val corrupted = bytes.copyOf().apply {
                    this[trailerStart + offset] = (this[trailerStart + offset].toInt() xor 0x01).toByte()
                }
                archive.writeBytes(corrupted)
                val failure = runCatching { TarIntegrityTester.test(archive) }.exceptionOrNull()
                assertEquals("$field trailer corruption must be rejected", true, failure is java.io.IOException)
            }
        } finally { archive.delete() }
    }

    private fun writeTar(file: File, gzip: Boolean) {
        val target = FileOutputStream(file)
        val wrapped = if (gzip) GZIPOutputStream(target) else target
        TarArchiveOutputStream(wrapped).use { tar ->
            val entry = TarArchiveEntry("sample.txt")
            entry.size = PAYLOAD.size.toLong()
            tar.putArchiveEntry(entry)
            tar.write(PAYLOAD)
            tar.closeArchiveEntry()
        }
    }

    companion object { private val PAYLOAD = "tar integrity check".toByteArray() }
}
