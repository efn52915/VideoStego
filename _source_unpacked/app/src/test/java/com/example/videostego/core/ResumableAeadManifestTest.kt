package com.example.videostego.core

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class ResumableAeadManifestTest {
    private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
    private val archiveId = ByteArray(16) { (it + 1).toByte() }

    @Test fun encryptedManifestRoundTripsUnicodePathsAndMetadata() {
        val entries = listOf(
            ResumableAeadManifest.Entry("视频/甘雨.mkv", "a1b2_payload.sgcm3", 123456789L, 1700000000000L, ByteArray(32) { it.toByte() }),
            ResumableAeadManifest.Entry("docs/readme.txt", "b2c3_payload.sgcm3", 0L, 0L, ByteArray(32) { (it * 3).toByte() })
        )
        val encoded = ResumableAeadManifest.encode(entries, archiveId, key)
        assertFalse(String(encoded, Charsets.ISO_8859_1).contains("甘雨"))
        val decoded = ResumableAeadManifest.decode(encoded, archiveId, key)
        assertEquals(entries.size, decoded.size)
        entries.zip(decoded).forEach { (expected, actual) ->
            assertEquals(expected.relativePath, actual.relativePath)
            assertEquals(expected.payloadName, actual.payloadName)
            assertEquals(expected.size, actual.size)
            assertEquals(expected.modifiedMillis, actual.modifiedMillis)
            assertArrayEquals(expected.sha256, actual.sha256)
        }
    }

    @Test fun wrongKeyAndWrongArchiveIdAreRejected() {
        val encoded = ResumableAeadManifest.encode(emptyList(), archiveId, key)
        try {
            ResumableAeadManifest.decode(encoded, archiveId, SecretKeySpec(ByteArray(32) { 9 }, "AES"))
            fail("wrong key must fail")
        } catch (_: java.io.IOException) { }
        try {
            ResumableAeadManifest.decode(encoded, ByteArray(16) { 8 }, key)
            fail("wrong archive id must fail")
        } catch (_: java.io.IOException) { }
    }

    @Test fun tamperedCiphertextAndTruncatedManifestAreRejected() {
        val encoded = ResumableAeadManifest.encode(
            listOf(ResumableAeadManifest.Entry("file.bin", "deadbeef_payload.sgcm3", 1, 1, ByteArray(32))),
            archiveId, key
        )
        val damaged = encoded.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        try {
            ResumableAeadManifest.decode(damaged, archiveId, key)
            fail("tampered manifest must fail")
        } catch (_: java.io.IOException) { }
        try {
            ResumableAeadManifest.decode(encoded.copyOf(encoded.size - 1), archiveId, key)
            fail("truncated manifest must fail")
        } catch (_: java.io.IOException) { }
    }

    @Test fun unsafePathsDuplicatePathsAndDuplicatePayloadsAreRejected() {
        val invalidPaths = listOf("../escape.txt", "/absolute.txt", "a//b.txt", "a/./b.txt", "C:/evil.txt", "a\\b.txt")
        invalidPaths.forEachIndexed { index, path ->
            try {
                ResumableAeadManifest.encode(
                    listOf(ResumableAeadManifest.Entry(path, "payload${index}_x.sgcm3", 1, 0, ByteArray(32))),
                    archiveId, key
                )
                fail("unsafe path should fail: $path")
            } catch (_: java.io.IOException) { }
        }
        val duplicatePath = listOf(
            ResumableAeadManifest.Entry("same.txt", "one_payload.sgcm3", 1, 0, ByteArray(32)),
            ResumableAeadManifest.Entry("same.txt", "two_payload.sgcm3", 1, 0, ByteArray(32))
        )
        try { ResumableAeadManifest.encode(duplicatePath, archiveId, key); fail("duplicate path") }
        catch (_: java.io.IOException) { }
        val duplicatePayload = listOf(
            ResumableAeadManifest.Entry("one.txt", "same_payload.sgcm3", 1, 0, ByteArray(32)),
            ResumableAeadManifest.Entry("two.txt", "same_payload.sgcm3", 1, 0, ByteArray(32))
        )
        try { ResumableAeadManifest.encode(duplicatePayload, archiveId, key); fail("duplicate payload") }
        catch (_: java.io.IOException) { }
    }
}
