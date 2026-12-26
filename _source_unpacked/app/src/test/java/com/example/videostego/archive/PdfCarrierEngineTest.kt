package com.example.videostego.archive

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class PdfCarrierEngineTest {
    private fun createPdf(file: File) {
        PDDocument().use { document ->
            document.addPage(PDPage())
            document.save(file)
        }
    }

    @Test
    fun embeddedSgcm3PayloadRoundTripsByteForByte() {
        val root = createTestTempDir("pdf-carrier-roundtrip-")
        try {
            val carrier = File(root, "carrier.pdf")
            val payload = File(root, "bundle.sg3").apply {
                writeBytes("SG3BND01-pdf-payload-check".toByteArray(Charsets.US_ASCII))
            }
            val output = File(root, "output.pdf")
            val extracted = File(root, "extracted.sg3")
            createPdf(carrier)

            PdfCarrierEngine.embedPayload(
                carrier, payload, output, "videostego-hidden-payload.vdsteg", 64 * 1024,
                isCancelled = { false }, onProgress = {}
            )

            assertTrue(PdfCarrierEngine.extractPayload(
                output, extracted, "videostego-hidden-payload.vdsteg", 64 * 1024,
                isCancelled = { false }, onProgress = {}
            ))
            assertArrayEquals(payload.readBytes(), extracted.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringAttachmentCopyStopsBeforePublishingPdf() {
        val root = createTestTempDir("pdf-carrier-cancel-")
        try {
            val carrier = File(root, "carrier.pdf")
            val payload = File(root, "bundle.sg3").apply { writeBytes(ByteArray(256 * 1024) { (it * 11).toByte() }) }
            val output = File(root, "cancelled.pdf")
            createPdf(carrier)
            var cancelled = false
            try {
                PdfCarrierEngine.embedPayload(
                    carrier, payload, output, "videostego-hidden-payload.vdsteg", 64 * 1024,
                    isCancelled = { false },
                    onProgress = { progress ->
                        if (progress.percent >= 5) throw java.util.concurrent.CancellationException("test cancellation")
                    }
                )
            } catch (_: java.util.concurrent.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertFalse(output.exists())
            assertTrue(root.listFiles()!!.none { it.name.startsWith("vdst_pdf_stage_") || it.name.startsWith("vdst_pdf_output_") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun duplicateApplicationAttachmentIsRejectedWithoutReplacingOutput() {
        val root = createTestTempDir("pdf-carrier-duplicate-")
        try {
            val carrier = File(root, "carrier.pdf")
            val payload = File(root, "bundle.sg3").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val first = File(root, "first.pdf")
            val second = File(root, "second.pdf")
            createPdf(carrier)
            PdfCarrierEngine.embedPayload(
                carrier, payload, first, "videostego-hidden-payload.vdsteg", 64 * 1024,
                isCancelled = { false }, onProgress = {}
            )
            assertThrows(IOException::class.java) {
                PdfCarrierEngine.embedPayload(
                    first, payload, second, "videostego-hidden-payload.vdsteg", 64 * 1024,
                    isCancelled = { false }, onProgress = {}
                )
            }
            assertFalse(second.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
