package com.example.videostego.archive

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class SevenZipPasswordWriteTest {
    @Test fun encryptedArchiveCanBeReadWithCorrectPassword() {
        val archive = File.createTempFile("seven-aes", ".7z")
        val source = File.createTempFile("seven-data", ".txt")
        val expected = "encrypted seven zip content · 中文".toByteArray(Charsets.UTF_8)
        val password = "correct horse battery staple".toCharArray()
        try {
            source.writeBytes(expected)
            SevenZOutputFile(archive, password).use { output ->
                output.setContentCompression(SevenZMethod.LZMA2)
                output.putArchiveEntry(output.createArchiveEntry(source, "payload.txt"))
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
            SevenZFile(archive, "correct horse battery staple".toCharArray()).use { input ->
                assertNotNull(input.nextEntry)
                val actual = ByteArray(expected.size)
                var offset = 0
                while (offset < actual.size) {
                    val count = input.read(actual, offset, actual.size - offset)
                    if (count < 0) break
                    offset += count
                }
                assertTrue(offset == expected.size)
                assertArrayEquals(expected, actual)
            }
        } finally {
            password.fill('\u0000')
            archive.delete()
            source.delete()
        }
    }

    @Test fun encryptedArchiveRejectsWrongPassword() {
        val archive = File.createTempFile("seven-aes-bad", ".7z")
        val source = File.createTempFile("seven-data-bad", ".txt")
        try {
            source.writeText("secret payload")
            SevenZOutputFile(archive, "right".toCharArray()).use { output ->
                output.putArchiveEntry(output.createArchiveEntry(source, "secret.txt"))
                source.inputStream().use { input ->
                    val buffer = ByteArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                output.closeArchiveEntry()
            }
            var rejected = false
            try {
                SevenZFile(archive, "wrong".toCharArray()).use { input ->
                    input.nextEntry
                    val buffer = ByteArray(1024)
                    while (input.read(buffer) >= 0) Unit
                }
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue("wrong password must fail during header or content decoding", rejected)
        } finally {
            archive.delete()
            source.delete()
        }
    }
}
