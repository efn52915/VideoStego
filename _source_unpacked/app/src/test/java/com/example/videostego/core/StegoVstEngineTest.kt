package com.example.videostego.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipInputStream

class StegoVstEngineTest {
    @Test
    fun vstContainerRoundTripsHiddenPayloadAndCarrier() {
        val root = createTestTempDir("vst-engine-test-")
        try {
            val carrierBytes = ByteArray(128 * 1024) { (it * 13).toByte() }
            val hiddenBytes = ByteArray(1024 * 1024 + 19) { (it * 7).toByte() }
            val carrier = File(root, "carrier.bin").apply { writeBytes(carrierBytes) }
            val hidden = File(root, "hidden.dat").apply { writeBytes(hiddenBytes) }
            val output = File(root, "result.vst")
            val tag = "VDSTG1".toByteArray(Charsets.UTF_8)
            val password = "test-password"
            val passwordChars = password.toCharArray()

            StegoVstEngine.embed(
                carrier = carrier,
                hiddenFiles = listOf(hidden),
                outFile = output,
                password = passwordChars,
                tagBytes = tag,
                cacheDir = root,
                bufferSize = 64 * 1024
            )

            assertArrayEquals("CharArray caller retains ownership; the engine only wipes its private copy", password.toCharArray(), passwordChars)
            passwordChars.fill('\u0000')
            assertTrue(output.isFile)
            assertTrue("newly written VST container must be recognized by the format detector", StegoVstEngine.isVstContainer(output))
            val payloadFile = StegoVstEngine.extractPayload(output, root, bufferSize = 32 * 1024)
            assertNotNull(payloadFile)
            val payload = payloadFile!!.readBytes()
            // Payload layout: salt(16) + iv(12) + SGCM0004 chunk stream + tag(6) + 0x43 0x47 + bodyLength(8).
            assertTrue(payload.size > 36)
            val salt = payload.copyOfRange(0, 16)
            val iv = payload.copyOfRange(16, 28)
            assertEquals("SGCM0004", String(payload.copyOfRange(28, 36), Charsets.US_ASCII))
            val key = StegoCrypto.deriveKey(password, salt, 150_000, true)
            // The recorded body length also covers the 8-byte MAGIC; the chunk stream itself
            // starts after MAGIC, at the chunkSize field.
            val bodyBytes = payload.size - 36 - 6 - 2 - 8
            assertEquals(bodyBytes.toLong() + 8, java.nio.ByteBuffer.wrap(payload, payload.size - 8, 8).long)
            assertEquals("VDSTG1", String(payload.copyOfRange(payload.size - 16, payload.size - 10), Charsets.US_ASCII))
            val extracted = Sgcm4Engine.decryptAndUnpack(
                input = ByteArrayInputStream(payload, 36, bodyBytes),
                expectedBodyBytes = bodyBytes.toLong(),
                outputDir = File(root, "unpacked"),
                key = key,
                baseIv = iv,
                formatLabel = "VST",
                isCancelled = { false },
                onProgress = { _, _, _ -> }
            )
            val hiddenEntry = extracted.firstOrNull { it.second == "hidden.dat" }
            assertNotNull("hidden.dat must be unpacked from the VST payload", hiddenEntry)
            assertArrayEquals(hiddenBytes, hiddenEntry!!.first.readBytes())
            payloadFile.delete()

            // The carrier remains a byte-for-byte entry inside the VST container.
            val extractedCarrier = ByteArrayOutputStream()
            java.util.zip.ZipFile(output).use { zip ->
                zip.getInputStream(zip.getEntry(StegoVstEngine.CARRIER_ENTRY)).use { it.copyTo(extractedCarrier) }
            }
            assertArrayEquals(carrierBytes, extractedCarrier.toByteArray())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ordinaryZipWithoutVstMarkerIsNotClaimedAsVst() {
        val root = createTestTempDir("vst-detect-test-")
        try {
            val ordinaryZip = File(root, "ordinary.zip")
            java.util.zip.ZipOutputStream(ordinaryZip.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("readme.txt"))
                zip.write("ordinary".toByteArray())
                zip.closeEntry()
            }
            assertNull(StegoVstEngine.extractPayload(ordinaryZip, root))
            assertTrue(!StegoVstEngine.isVstContainer(ordinaryZip))
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun cancellationDuringPayloadEncryptionRemovesEncryptedPayloadTemp() {
        val root = createTestTempDir("vst-cancel-payload-")
        try {
            val carrier = File(root, "carrier.bin").apply { writeBytes(ByteArray(32 * 1024) { 7 }) }
            val hidden = File(root, "hidden.bin").apply { writeBytes(ByteArray(512 * 1024) { 9 }) }
            val output = File(root, "cancelled.vst")
            var cancelled = false
            try {
                StegoVstEngine.embed(
                    carrier = carrier,
                    hiddenFiles = listOf(hidden),
                    outFile = output,
                    password = "test-password",
                    tagBytes = "VDSTG1".toByteArray(Charsets.UTF_8),
                    cacheDir = root,
                    bufferSize = 32 * 1024,
                    onProgress = { progress ->
                        if (progress.percent >= 5) throw java.util.concurrent.CancellationException("test cancel")
                    }
                )
            } catch (_: java.util.concurrent.CancellationException) {
                cancelled = true
            }
            assertTrue("cancellation must propagate to the Worker", cancelled)
            assertTrue("encrypted payload temp must be removed", root.listFiles()!!
                .none { it.name.startsWith("vdst_vst_payload_") })
            assertTrue("output must not be published before payload encryption finishes", !output.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringCarrierPackagingRemovesEncryptedPayloadTemp() {
        val root = createTestTempDir("vst-cancel-carrier-")
        try {
            val carrier = File(root, "carrier.bin").apply { writeBytes(ByteArray(512 * 1024) { 3 }) }
            val hidden = File(root, "hidden.bin").apply { writeBytes(ByteArray(8 * 1024) { 5 }) }
            val output = File(root, "cancelled.vst")
            var cancelled = false
            try {
                StegoVstEngine.embed(
                    carrier = carrier,
                    hiddenFiles = listOf(hidden),
                    outFile = output,
                    password = "test-password",
                    tagBytes = "VDSTG1".toByteArray(Charsets.UTF_8),
                    cacheDir = root,
                    bufferSize = 32 * 1024,
                    onProgress = { progress ->
                        if (progress.percent >= 80) throw java.util.concurrent.CancellationException("test cancel")
                    }
                )
            } catch (_: java.util.concurrent.CancellationException) {
                cancelled = true
            }
            assertTrue("cancellation must propagate to the Worker", cancelled)
            assertTrue("encrypted payload temp must be removed", root.listFiles()!!
                .none { it.name.startsWith("vdst_vst_payload_") })
            // The Worker owns this caller-provided temporary output and deletes it in finally.
            output.delete()
            assertTrue(!output.exists())
        } finally {
            root.deleteRecursively()
        }
    }

}
