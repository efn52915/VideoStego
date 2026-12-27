package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipIntegrityTesterTest {
    private fun createZip(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test
    fun verifiesEveryEntryAndReportsTotalBytes() {
        val file = File.createTempFile("zip-integrity", ".zip")
        try {
            val first = "hello".toByteArray()
            val second = ByteArray(8193) { (it % 251).toByte() }
            createZip(file, linkedMapOf("a.txt" to first, "folder/b.bin" to second))

            var progressCalls = 0
            val result = ZipIntegrityTester.test(file) { current, total, bytes, _ ->
                progressCalls++
                assertTrue(current in 1..total)
                assertTrue(bytes >= 0L)
            }

            assertEquals(2, result.entryCount)
            assertEquals((first.size + second.size).toLong(), result.bytesRead)
            assertEquals(2, progressCalls)
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsNonZipInput() {
        val file = File.createTempFile("not-a-zip", ".zip")
        try {
            file.writeText("not a zip archive")
            try {
                ZipIntegrityTester.test(file)
                throw AssertionError("Expected invalid ZIP to be rejected")
            } catch (_: java.io.IOException) {
                // Expected.
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun stopsWhenThreadIsAlreadyInterrupted() {
        val file = File.createTempFile("zip-cancel", ".zip")
        try {
            createZip(file, mapOf("a.txt" to byteArrayOf(1, 2, 3)))
            Thread.currentThread().interrupt()
            try {
                ZipIntegrityTester.test(file)
                throw AssertionError("Expected interruption")
            } catch (_: InterruptedException) {
                // Expected.
            } finally {
                Thread.interrupted() // Clear the flag so the test runner remains healthy.
            }
        } finally {
            file.delete()
        }
    }
}
