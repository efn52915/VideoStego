package com.example.videostego.archive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.example.videostego.core.StegoVstEngine

class CarrierFormatDetectorTest {
    private fun temp(bytes: ByteArray): File = File.createTempFile("carrier-signature-", ".bin").apply { writeBytes(bytes) }

    @Test fun detectsPdfSignatureWithinAllowedLeadingBytes() {
        val file = temp(ByteArray(24) { 0x20 }.also { "%PDF-".toByteArray(Charsets.US_ASCII).copyInto(it, 12) })
        try { assertTrue(CarrierFormatDetector.isPdf(file)) } finally { file.delete() }
    }

    @Test fun rejectsPdfSignatureBeyondFirstKilobyte() {
        val bytes = ByteArray(1100) { 0x20 }
        "%PDF-".toByteArray(Charsets.US_ASCII).copyInto(bytes, 1025)
        val file = temp(bytes)
        try { assertFalse(CarrierFormatDetector.isPdf(file)) } finally { file.delete() }
    }

    @Test fun recognizesZipLocalHeaderEmptyArchiveAndDataDescriptorSignatures() {
        val signatures = listOf(
            byteArrayOf(0x50, 0x4b, 0x03, 0x04),
            byteArrayOf(0x50, 0x4b, 0x05, 0x06),
            byteArrayOf(0x50, 0x4b, 0x07, 0x08)
        )
        signatures.forEach { signature ->
            val file = temp(signature)
            try { assertTrue(CarrierFormatDetector.isZip(file)) } finally { file.delete() }
        }
    }

    @Test fun recognizesIsoBmffFtypAndStypBoxes() {
        listOf("ftyp", "styp").forEach { type ->
            val file = temp(byteArrayOf(0, 0, 0, 16) + type.toByteArray(Charsets.US_ASCII) + ByteArray(8))
            try { assertTrue(CarrierFormatDetector.isIsoBmff(file)) } finally { file.delete() }
        }
    }

    @Test fun identifiesVstBeforeGenericZipClassification() {
        val file = File.createTempFile("carrier-vst-", ".vst")
        try {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                val marker = "VIDEOSTEGO-VST-1".toByteArray(Charsets.US_ASCII)
                val crc = java.util.zip.CRC32().apply { update(marker) }.value
                zip.putNextEntry(ZipEntry(StegoVstEngine.MARKER_ENTRY).apply {
                    method = ZipEntry.STORED
                    size = marker.size.toLong()
                    compressedSize = marker.size.toLong()
                    this.crc = crc
                })
                zip.write(marker)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(StegoVstEngine.PAYLOAD_ENTRY))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
            assertTrue(CarrierFormatDetector.isZip(file))
            assertTrue(CarrierFormatDetector.isVst(file))
        } finally { file.delete() }
    }

    @Test fun genericZipIsNotMisidentifiedAsVst() {
        val file = File.createTempFile("carrier-zip-", ".zip")
        try {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("ordinary.txt"))
                zip.write("ordinary".toByteArray())
                zip.closeEntry()
            }
            assertTrue(CarrierFormatDetector.isZip(file))
            assertFalse(CarrierFormatDetector.isVst(file))
        } finally { file.delete() }
    }

    @Test fun rejectsShortAndUnrecognizedFiles() {
        val short = temp(byteArrayOf(0x50, 0x4b, 0x03))
        val unknown = temp("NOT-A-CARRIER".toByteArray(Charsets.US_ASCII))
        try {
            assertFalse(CarrierFormatDetector.isZip(short))
            assertFalse(CarrierFormatDetector.isPdf(short))
            assertFalse(CarrierFormatDetector.isIsoBmff(short))
            assertFalse(CarrierFormatDetector.isPdf(unknown))
            assertFalse(CarrierFormatDetector.isZip(unknown))
            assertFalse(CarrierFormatDetector.isIsoBmff(unknown))
        } finally { short.delete(); unknown.delete() }
    }
}
