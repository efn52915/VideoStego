package com.example.videostego

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class FileChunkOperationsTest {
    @Test fun splitThenMergeRestoresExactBytesAndManifestHash() {
        val dir = createTestTempDir("file-chunk-roundtrip")
        val source = File(dir, "recording.mp4")
        val bytes = ByteArray(2 * 1024 * 1024 + 137) { ((it * 31) xor (it ushr 5)).toByte() }
        source.writeBytes(bytes)

        val split = FileChunkOperations.split(source, 1024L * 1024L, { false }) { _, _ -> }
        assertTrue(split.output.isFile)
        assertEquals(3, split.partCount)
        assertEquals(bytes.size.toLong(), split.byteCount)
        assertEquals(64, split.sha256.length)
        assertTrue(source.exists())
        assertArrayEquals(bytes, source.readBytes())

        val manifest = JSONObject(split.output.readText())
        assertEquals("recording.mp4", manifest.getString("originalName"))
        assertEquals(bytes.size.toLong(), manifest.getLong("originalSize"))
        assertEquals(3, manifest.getJSONArray("parts").length())

        val merged = FileChunkOperations.merge(split.output, "recording-restored.mp4", { false }) { _, _ -> }
        assertEquals(bytes.size.toLong(), merged.byteCount)
        assertEquals(split.sha256, merged.sha256)
        assertArrayEquals(bytes, merged.output.readBytes())
    }

    @Test fun cancellationRemovesPartialPartsAndLeavesSourceUntouched() {
        val dir = createTestTempDir("file-chunk-cancel")
        val source = File(dir, "large.bin")
        source.writeBytes(ByteArray(3 * 1024 * 1024 + 5) { (it % 239).toByte() })
        val before = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
        val cancelled = AtomicBoolean(false)

        runCatching {
            FileChunkOperations.split(source, 1024L * 1024L, { cancelled.get() }) { percent, _ ->
                if (percent > 0) cancelled.set(true)
            }
        }.onSuccess { throw AssertionError("expected cancellation") }

        assertArrayEquals(before, MessageDigest.getInstance("SHA-256").digest(source.readBytes()))
        assertFalse(File(dir, "large.bin.parts.json").exists())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".partial") || it.name.matches(Regex("large\\.bin\\.part\\d+")) })
    }

    @Test fun corruptPartIsRejectedWithoutPublishingAnOutput() {
        val dir = createTestTempDir("file-chunk-integrity")
        val source = File(dir, "payload.dat").apply { writeBytes(ByteArray(1024 * 1024 + 17) { it.toByte() }) }
        val split = FileChunkOperations.split(source, 1024L * 1024L, { false }) { _, _ -> }
        val firstPartName = JSONObject(split.output.readText()).getJSONArray("parts")
            .getJSONObject(0).getString("name")
        File(dir, firstPartName).appendBytes(byteArrayOf(1, 2, 3))

        val failure = runCatching {
            FileChunkOperations.merge(split.output, "should-not-exist.dat", { false }) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(File(dir, "should-not-exist.dat").exists())
    }
}
