package com.example.videostego.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.spec.SecretKeySpec

class Sgcm4EngineTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun directPayloadRoundTripsWithoutChangingTheFastPathFormat() {
        val first = File(temporary.root, "first.bin").apply {
            writeBytes(ByteArray(512 * 1024 + 19) { (it * 17).toByte() })
        }
        val second = File(temporary.root, "second.bin").apply {
            writeBytes(ByteArray(73 * 1024 + 7) { (it * 29).toByte() })
        }
        val key = SecretKeySpec(ByteArray(32) { (it * 3).toByte() }, "AES")
        val iv = ByteArray(12) { (it * 5).toByte() }
        val encoded = ByteArrayOutputStream()
        val encodedLength = Sgcm4Engine.encryptAndPack(
            hiddenFiles = listOf(first, second),
            target = encoded,
            key = key,
            baseIv = iv,
            config = Sgcm4Engine.Config(4 * 1024 * 1024, 1),
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        val bytes = encoded.toByteArray()
        assertEquals(Sgcm4Engine.encodedLength(listOf(first, second), Sgcm4Engine.Config(4 * 1024 * 1024, 1)), encodedLength)
        assertEquals(encodedLength, bytes.size.toLong())
        assertArrayEquals(Sgcm4Engine.MAGIC, bytes.copyOfRange(0, Sgcm4Engine.MAGIC.size))

        val output = File(temporary.root, "restored")
        val restored = Sgcm4Engine.decryptAndUnpack(
            input = ByteArrayInputStream(bytes, Sgcm4Engine.MAGIC.size, bytes.size - Sgcm4Engine.MAGIC.size),
            expectedBodyBytes = (bytes.size - Sgcm4Engine.MAGIC.size).toLong(),
            outputDir = output,
            key = key,
            baseIv = iv,
            formatLabel = "test",
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        assertEquals(2, restored.size)
        assertArrayEquals(first.readBytes(), restored[0].first.readBytes())
        assertArrayEquals(second.readBytes(), restored[1].first.readBytes())
    }

    @Test fun parallelMultiChunkPayloadRoundTripsAndMatchesPrecomputedLength() {
        val first = File(temporary.root, "parallel-first.bin").apply {
            writeBytes(ByteArray(9 * 1024 * 1024 + 123) { (it * 17).toByte() })
        }
        val second = File(temporary.root, "parallel-second.dat").apply {
            writeBytes(ByteArray(2 * 1024 * 1024 + 91) { (it * 31).toByte() })
        }
        val files = listOf(first, second)
        val config = Sgcm4Engine.Config(4 * 1024 * 1024, 2)
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val iv = ByteArray(12) { (it * 3).toByte() }
        val encoded = ByteArrayOutputStream()
        val actualLength = Sgcm4Engine.encryptAndPack(
            hiddenFiles = files,
            target = encoded,
            key = key,
            baseIv = iv,
            config = config,
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        val bytes = encoded.toByteArray()
        assertEquals(Sgcm4Engine.encodedLength(files, config), actualLength)
        assertEquals(actualLength, bytes.size.toLong())

        val restored = Sgcm4Engine.decryptAndUnpack(
            input = ByteArrayInputStream(bytes, Sgcm4Engine.MAGIC.size, bytes.size - Sgcm4Engine.MAGIC.size),
            expectedBodyBytes = (bytes.size - Sgcm4Engine.MAGIC.size).toLong(),
            outputDir = File(temporary.root, "parallel-restored"),
            key = key,
            baseIv = iv,
            formatLabel = "test",
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        assertEquals(2, restored.size)
        assertArrayEquals(first.readBytes(), restored[0].first.readBytes())
        assertArrayEquals(second.readBytes(), restored[1].first.readBytes())
    }

    @Test fun pdfAttachmentEnvelopeUsesSgcm4AndCanBeExtractedFromTheCarrierLayout() {
        val source = File(temporary.root, "pdf-attachment-source.bin").apply {
            writeBytes(ByteArray(384 * 1024 + 31) { (it * 23).toByte() })
        }
        val salt = ByteArray(16) { (it * 7).toByte() }
        val iv = ByteArray(12) { (it * 13).toByte() }
        val tag = "123456".toByteArray(Charsets.UTF_8)
        val key = SecretKeySpec(ByteArray(32) { (it * 5).toByte() }, "AES")
        val config = Sgcm4Engine.Config(4 * 1024 * 1024, 1)
        val payload = File(temporary.root, "pdf-payload.bin")
        val encodedLength: Long
        java.io.FileOutputStream(payload).use { raw ->
            java.io.BufferedOutputStream(raw).use { out ->
                out.write(salt)
                out.write(iv)
                encodedLength = Sgcm4Engine.encryptAndPack(
                    hiddenFiles = listOf(source),
                    target = out,
                    key = key,
                    baseIv = iv,
                    config = config,
                    isCancelled = { false },
                    onProgress = { _, _, _ -> }
                )
                out.write(tag)
                out.write(byteArrayOf(0x43, 0x47))
                out.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(encodedLength).array())
            }
        }
        assertEquals(28L + encodedLength + 16L, payload.length())
        java.io.RandomAccessFile(payload, "r").use { raf ->
            raf.seek(28L)
            val marker = ByteArray(8).also(raf::readFully)
            assertArrayEquals(Sgcm4Engine.MAGIC, marker)
            raf.seek(raf.length() - 16L)
            val footer = ByteArray(16).also(raf::readFully)
            assertArrayEquals(tag, footer.copyOfRange(0, 6))
            assertEquals(0x43.toByte(), footer[6])
            assertEquals(0x47.toByte(), footer[7])
            assertEquals(encodedLength, java.nio.ByteBuffer.wrap(footer, 8, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long)
        }
        val outputDir = File(temporary.root, "pdf-restored")
        val restored = java.io.FileInputStream(payload).use { input ->
            input.skip(36L)
            Sgcm4Engine.decryptAndUnpack(
                input = input,
                expectedBodyBytes = encodedLength - Sgcm4Engine.MAGIC.size,
                outputDir = outputDir,
                key = key,
                baseIv = iv,
                formatLabel = "PDF",
                isCancelled = { false },
                onProgress = { _, _, _ -> }
            )
        }
        assertEquals(1, restored.size)
        assertArrayEquals(source.readBytes(), restored.single().first.readBytes())
    }

    @Test fun autoConfigStaysWithinSupportedMemoryAndConcurrencyBounds() {
        val config = Sgcm4Engine.autoConfig()
        assertTrue(config.chunkSize in (4 * 1024 * 1024)..(16 * 1024 * 1024))
        assertTrue(config.threads in 1..3)
    }

    @Test fun rejectsWrongKeyAndTamperedAuthenticatedChunk() {
        val source = File(temporary.root, "authenticated-source.bin").apply {
            writeBytes(ByteArray(128 * 1024 + 37) { (it * 41).toByte() })
        }
        val key = SecretKeySpec(ByteArray(32) { (it * 5).toByte() }, "AES")
        val wrongKey = SecretKeySpec(ByteArray(32) { (it * 9).toByte() }, "AES")
        val iv = ByteArray(12) { (it * 7).toByte() }
        val encoded = ByteArrayOutputStream()
        Sgcm4Engine.encryptAndPack(
            hiddenFiles = listOf(source), target = encoded, key = key, baseIv = iv,
            config = Sgcm4Engine.Config(4 * 1024 * 1024, 1),
            isCancelled = { false }, onProgress = { _, _, _ -> }
        )
        val valid = encoded.toByteArray()

        fun assertRejected(bytes: ByteArray, candidateKey: SecretKeySpec, folder: String) {
            val error = runCatching {
                Sgcm4Engine.decryptAndUnpack(
                    input = ByteArrayInputStream(bytes, Sgcm4Engine.MAGIC.size, bytes.size - Sgcm4Engine.MAGIC.size),
                    expectedBodyBytes = (bytes.size - Sgcm4Engine.MAGIC.size).toLong(),
                    outputDir = File(temporary.root, folder), key = candidateKey, baseIv = iv,
                    formatLabel = "test", isCancelled = { false }, onProgress = { _, _, _ -> }
                )
            }.exceptionOrNull()
            assertTrue("authentication failure must reject the payload", error is java.io.IOException)
        }

        assertRejected(valid, wrongKey, "wrong-key-output")
        val tampered = valid.copyOf().also { it[it.size - 12] = (it[it.size - 12].toInt() xor 0x40).toByte() }
        assertRejected(tampered, key, "tampered-output")
    }

    @Test fun rejectsTrailingBytesAfterAuthenticatedEndMarker() {
        val source = File(temporary.root, "source.bin").apply { writeBytes(ByteArray(32 * 1024) { it.toByte() }) }
        val key = SecretKeySpec(ByteArray(32) { (it * 7).toByte() }, "AES")
        val iv = ByteArray(12) { (it * 11).toByte() }
        val encoded = ByteArrayOutputStream()
        Sgcm4Engine.encryptAndPack(
            hiddenFiles = listOf(source),
            target = encoded,
            key = key,
            baseIv = iv,
            config = Sgcm4Engine.Config(4 * 1024 * 1024, 1),
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        val tampered = encoded.toByteArray() + byteArrayOf(0x55, 0x66)
        try {
            Sgcm4Engine.decryptAndUnpack(
                input = ByteArrayInputStream(tampered, Sgcm4Engine.MAGIC.size, tampered.size - Sgcm4Engine.MAGIC.size),
                expectedBodyBytes = (tampered.size - Sgcm4Engine.MAGIC.size).toLong(),
                outputDir = File(temporary.root, "tampered-output"),
                key = key,
                baseIv = iv,
                formatLabel = "test",
                isCancelled = { false },
                onProgress = { _, _, _ -> }
            )
            fail("trailing bytes after the authenticated end marker must be rejected")
        } catch (expected: java.io.IOException) {
            // Expected: the end marker did not consume the complete declared body.
        }
    }
}
