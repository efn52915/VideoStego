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
            bytes[bytes.lastIndex - 8] = (bytes[bytes.lastIndex - 8].toInt() xor 0x01).toByte()
            archive.writeBytes(bytes)
            try {
                TarIntegrityTester.test(archive)
                throw AssertionError("Expected gzip trailer corruption to be detected")
            } catch (_: java.io.IOException) {
                // Expected: consuming the outer stream validates the gzip trailer.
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
