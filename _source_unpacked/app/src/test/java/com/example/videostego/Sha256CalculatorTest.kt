package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class Sha256CalculatorTest {
    @Test fun calculatesKnownSha256UsingStreamingReads() {
        val file = File.createTempFile("sha256-test", ".bin")
        try {
            file.writeText("abc")
            val result = Sha256Calculator.calculate(file, bufferSize = 16 * 1024)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result.hex)
            assertEquals(3L, result.bytesRead)
        } finally {
            file.delete()
        }
    }

    @Test fun rejectsFilesChangedDuringCalculation() {
        val file = File.createTempFile("sha256-mutated", ".bin")
        try {
            file.writeBytes(ByteArray(32 * 1024))
            try {
                Sha256Calculator.calculate(file, bufferSize = 16 * 1024, onBytesRead = { bytes ->
                    if (bytes == 16 * 1024L) file.appendBytes(byteArrayOf(1, 2, 3))
                })
                throw AssertionError("Expected file mutation to be rejected")
            } catch (error: java.io.IOException) {
                assertEquals(true, error.message!!.contains("发生变化"))
            }
        } finally {
            file.delete()
        }
    }

    @Test fun respondsToThreadInterruption() {
        val file = File.createTempFile("sha256-cancel", ".bin")
        try {
            file.writeBytes(ByteArray(1))
            Thread.currentThread().interrupt()
            try {
                Sha256Calculator.calculate(file)
                throw AssertionError("Expected cancellation")
            } catch (_: InterruptedException) {
                // Expected.
            } finally {
                Thread.interrupted()
            }
        } finally {
            file.delete()
        }
    }
}
