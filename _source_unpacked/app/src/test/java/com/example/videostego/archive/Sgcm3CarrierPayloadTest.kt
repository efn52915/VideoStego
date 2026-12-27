package com.example.videostego.archive

import com.example.videostego.core.ResumableAeadArchive
import com.example.videostego.core.ResumableAeadBundle
import com.example.videostego.core.StegoVstEngine
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class Sgcm3CarrierPayloadTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun createBundle(): Pair<File, File> {
        val source = File(temporary.root, "hidden.bin").apply { writeBytes(ByteArray(400_123) { (it * 19).toByte() }) }
        val bundle = File(temporary.root, "bundle.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input(source.name, source)), bundle,
            File(temporary.root, "sgcm3-work"), "carrier-test", "password".toCharArray(), "ABC123", 150_000
        )
        return source to bundle
    }

    private fun createZipCarrier(): File = File(temporary.root, "carrier.zip").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("carrier.txt"))
            zip.write("carrier-content".toByteArray())
            zip.closeEntry()
        }
    }

    @Test fun zipCarrierStoresOpaqueSgcm3BundleWithoutLegacyReEncryption() {
        val (_, bundle) = createBundle()
        val output = File(temporary.root, "out.zip")
        ZipCarrierEmbedEngine.embed(
            createZipCarrier(), listOf(bundle), output, "unused".toCharArray(), "ABC123", 150_000,
            isCancelled = { false }, onProgress = {}, preEncryptedPayload = bundle
        )
        ZipFile(output).use { zip ->
            val entry = zip.getEntry(ZipCarrierEmbedEngine.PAYLOAD_ENTRY) ?: throw IllegalStateException("missing payload")
            val marker = zip.getInputStream(entry).use { it.readNBytes(8) }
            assertArrayEquals("SG3BND01".toByteArray(Charsets.US_ASCII), marker)
        }
    }

    @Test fun mp4CarrierRoundTripsOpaqueSgcm3Bundle() {
        val (_, bundle) = createBundle()
        val carrier = File(temporary.root, "carrier.mp4")
        carrier.writeBytes(
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putInt(16).put("ftyp".toByteArray()).put("isom".toByteArray()).putInt(0).array()
        )
        val output = File(temporary.root, "out.mp4")
        Mp4CarrierEngine.embed(
            carrier, listOf(bundle), output, "unused".toCharArray(), "ABC123", 150_000,
            isCancelled = { false }, onProgress = {}, preEncryptedPayload = bundle
        )
        val extracted = File(temporary.root, "mp4_payload.sg3")
        assertTrue(Mp4CarrierEngine.extractPayload(output, extracted, isCancelled = { false }, onProgress = {}))
        assertArrayEquals(bundle.readBytes(), extracted.readBytes())
    }

    @Test fun vstCarrierRoundTripsOpaqueSgcm3Bundle() {
        val (_, bundle) = createBundle()
        val output = File(temporary.root, "out.vst")
        StegoVstEngine.embed(
            carrier = createZipCarrier(), hiddenFiles = listOf(bundle), outFile = output,
            password = "", tagBytes = "ABC123".toByteArray(), cacheDir = temporary.root,
            isCancelled = { false }, onProgress = {}, preEncryptedPayload = bundle
        )
        val extracted = StegoVstEngine.extractPayload(output, temporary.root)
        assertNotNull(extracted)
        assertArrayEquals(bundle.readBytes(), extracted!!.readBytes())
    }
}
