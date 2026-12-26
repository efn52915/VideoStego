package com.example.videostego.archive

import com.example.videostego.core.StegoCrypto
import com.example.videostego.core.StegoVstEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

// Covers ZIP-carrier round trips, including the original carrier entries.
class ZipCarrierExtractEngineTest {
    @Test fun extractsLegacyGcmPayloadFromZipCarrier() {
        val root = createTestTempDir("zip_extract_test_")
        try {
            val carrier = File(root, "carrier.zip")
            val output = File(root, "work")
            createCarrier(carrier, "secret", "VDSTG1", "hello.txt", "hello worker")
            val files = ZipCarrierExtractEngine.extract(
                carrier, output, "secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            assertEquals(1, files.size)
            assertEquals("hello.txt", files.single().file.name)
            assertEquals("hello worker", files.single().file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun extractsChunkedGcmPayloadFromZipCarrier() {
        val root = createTestTempDir("zip_extract_v2_test_")
        try {
            val carrier = File(root, "carrier.zip")
            val output = File(root, "work")
            createCarrier(carrier, "secret", "VDSTG1", "chunked.txt", "chunked worker", useV2 = true)
            val files = ZipCarrierExtractEngine.extract(
                carrier, output, "secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            assertEquals("chunked worker", files.single().file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun extractsVersionedVstContainerDespiteItsZipSignature() {
        val root = createTestTempDir("vst_worker_extract_test_")
        try {
            val carrier = File(root, "carrier.bin").apply { writeBytes(ByteArray(24 * 1024) { (it * 3).toByte() }) }
            val hidden = File(root, "from_vst.txt").apply { writeText("VST worker extraction") }
            val vst = File(root, "result.vst")
            StegoVstEngine.embed(
                carrier = carrier,
                hiddenFiles = listOf(hidden),
                outFile = vst,
                password = "secret",
                tagBytes = "VDSTG1".toByteArray(Charsets.UTF_8),
                cacheDir = root,
                bufferSize = 32 * 1024
            )
            assertTrue(StegoVstEngine.isVstContainer(vst))
            val files = ZipCarrierExtractEngine.extract(
                vst, File(root, "work"), "secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            assertEquals(1, files.size)
            assertEquals("VST worker extraction", files.single().file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun twoIndependentApkCarriersBothReceiveAndExtractTheSamePayload() {
        val root = createTestTempDir("two_apk_round_trip_")
        try {
            val payload = File(root, "shared-secret.txt").apply { writeText("same payload for both APK carriers") }
            val apkA = createApkCarrier(File(root, "first.apk"), "base-a.txt", "original apk A")
            val apkB = createApkCarrier(File(root, "second.apk"), "base-b.txt", "original apk B")
            val outputA = File(root, "first_hidden.apk")
            val outputB = File(root, "second_hidden.apk")

            listOf(apkA to outputA, apkB to outputB).forEach { (carrier, output) ->
                ZipCarrierEmbedEngine.embed(
                    carrier = carrier,
                    hiddenFiles = listOf(payload),
                    output = output,
                    password = "secret".toCharArray(),
                    tag = "VDSTG1",
                    hashIterations = 150_000,
                    bufferSize = 1024 * 1024,
                    isCancelled = { false },
                    onProgress = {}
                )
            }

            assertTrue(outputA.isFile && outputA.length() > 0L)
            assertTrue(outputB.isFile && outputB.length() > 0L)
            ZipFile(outputA).use { zip ->
                assertEquals("original apk A", zip.getInputStream(zip.getEntry("base-a.txt")).bufferedReader().use { it.readText() })
                assertTrue(zip.getEntry(ZipCarrierEmbedEngine.PAYLOAD_ENTRY) != null)
            }
            ZipFile(outputB).use { zip ->
                assertEquals("original apk B", zip.getInputStream(zip.getEntry("base-b.txt")).bufferedReader().use { it.readText() })
                assertTrue(zip.getEntry(ZipCarrierEmbedEngine.PAYLOAD_ENTRY) != null)
            }

            val extractedA = ZipCarrierExtractEngine.extract(
                outputA, File(root, "extract-a"), "secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            val extractedB = ZipCarrierExtractEngine.extract(
                outputB, File(root, "extract-b"), "secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            assertEquals("same payload for both APK carriers", extractedA.single().file.readText())
            assertEquals("same payload for both APK carriers", extractedB.single().file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun multiFilePayloadRoundTripsWithOriginalCarrierAndUniqueNames() {
        val root = createTestTempDir("zip_extract_multi_file_")
        try {
            val carrier = createApkCarrier(File(root, "multi.apk"), "base.txt", "original carrier")
            val first = File(root, "first.txt").apply { writeText("first payload") }
            val second = File(root, "second.bin").apply { writeBytes(ByteArray(96 * 1024 + 17) { (it * 13).toByte() }) }
            val output = File(root, "multi_hidden.apk")
            ZipCarrierEmbedEngine.embed(
                carrier = carrier,
                hiddenFiles = listOf(first, second),
                output = output,
                password = "multi-secret".toCharArray(),
                tag = "VDSTG1",
                hashIterations = 150_000,
                bufferSize = 1024 * 1024,
                isCancelled = { false },
                onProgress = {}
            )

            ZipFile(output).use { zip ->
                assertEquals("original carrier", zip.getInputStream(zip.getEntry("base.txt")).bufferedReader().use { it.readText() })
            }
            val restored = ZipCarrierExtractEngine.extract(
                output, File(root, "multi-work"), "multi-secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            ).associateBy { it.file.name }
            assertEquals(2, restored.size)
            assertEquals("first payload", restored.getValue("first.txt").file.readText())
            assertTrue(restored.getValue("second.bin").file.readBytes().contentEquals(second.readBytes()))
        } finally { root.deleteRecursively() }
    }

    @Test fun vstContainerRoundTripsAnEmptyHiddenFile() {
        val root = createTestTempDir("vst_empty_hidden_file_")
        try {
            val carrier = File(root, "carrier.bin").apply { writeBytes(ByteArray(32 * 1024) { (it * 7).toByte() }) }
            val empty = File(root, "empty.txt").apply { writeBytes(ByteArray(0)) }
            val output = File(root, "empty.vst")
            StegoVstEngine.embed(
                carrier = carrier,
                hiddenFiles = listOf(empty),
                outFile = output,
                password = "empty-secret",
                tagBytes = "VDSTG1".toByteArray(Charsets.UTF_8),
                cacheDir = root,
                bufferSize = 64 * 1024
            )
            val restored = ZipCarrierExtractEngine.extract(
                output, File(root, "empty-work"), "empty-secret".toCharArray(), "VDSTG1", 150_000,
                isCancelled = { false }, onProgress = {}
            )
            assertEquals(1, restored.size)
            assertEquals("empty.txt", restored.single().file.name)
            assertEquals(0L, restored.single().file.length())
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsWrongPasswordWithoutPublishingFiles() {
        val root = createTestTempDir("zip_extract_bad_password_")
        try {
            val carrier = File(root, "carrier.zip")
            val output = File(root, "work")
            createCarrier(carrier, "correct", "VDSTG1", "secret.txt", "private")
            val error = runCatching {
                ZipCarrierExtractEngine.extract(carrier, output, "wrong".toCharArray(), "VDSTG1", 150_000, { false }, {})
            }.exceptionOrNull()
            assertTrue(error != null)
            assertTrue(!File(output, "files/secret.txt").exists())
        } finally { root.deleteRecursively() }
    }

    private fun createApkCarrier(carrier: File, entryName: String, content: String): File {
        ZipOutputStream(FileOutputStream(carrier)).use { zip ->
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(content.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write("Manifest-Version: 1.0\n\n".toByteArray())
            zip.closeEntry()
        }
        return carrier
    }

    private fun createCarrier(carrier: File, password: String, tag: String, fileName: String, content: String, useV2: Boolean = false) {
        val inner = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry(fileName)); zip.write(content.toByteArray()); zip.closeEntry()
            }
        }.toByteArray()
        val salt = ByteArray(16) { (it + 1).toByte() }
        val iv = ByteArray(12) { (it + 11).toByte() }
        val key = StegoCrypto.deriveKey(password, salt, 150_000, useV2)
        val encrypted = if (useV2) {
            ByteArrayOutputStream().also { bytes ->
                StegoCrypto.ChunkedGcmOutputStream(bytes, key, iv).use { it.write(inner) }
            }.toByteArray()
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            }
            cipher.doFinal(inner)
        }
        val marker = (if (useV2) "SGCM0002" else "SGCM0001").toByteArray(Charsets.US_ASCII)
        val payloadLength = marker.size + encrypted.size.toLong()
        val payload = ByteArrayOutputStream().apply {
            write(salt); write(iv); write(marker); write(encrypted)
            write(tag.toByteArray(Charsets.UTF_8)); write(byteArrayOf(0x43, 0x47))
            write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(payloadLength).array())
        }.toByteArray()
        ZipOutputStream(FileOutputStream(carrier)).use { zip ->
            zip.putNextEntry(ZipEntry(ZipCarrierEmbedEngine.PAYLOAD_ENTRY)); zip.write(payload); zip.closeEntry()
        }
    }
}
