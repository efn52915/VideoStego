package com.example.videostego.archive

import java.io.File
import java.io.RandomAccessFile
import com.example.videostego.core.StegoVstEngine

/**
 * Small, side-effect-free carrier signature detector shared by Activity and workers.
 * It deliberately identifies formats by bytes rather than filename extensions.
 */
internal object CarrierFormatDetector {
    private val PDF_SIGNATURE = "%PDF-".toByteArray(Charsets.US_ASCII)
    private val ZIP_SIGNATURES = listOf(
        byteArrayOf(0x50, 0x4b, 0x03, 0x04),
        byteArrayOf(0x50, 0x4b, 0x05, 0x06),
        byteArrayOf(0x50, 0x4b, 0x07, 0x08)
    )
    private val ISO_BMFF_TYPES = listOf(
        byteArrayOf(0x66, 0x74, 0x79, 0x70), // ftyp
        byteArrayOf(0x73, 0x74, 0x79, 0x70)  // styp
    )

    /** VST is ZIP-based, so callers must test this before the generic ZIP signature. */
    fun isVst(file: File): Boolean = StegoVstEngine.looksLikeVstContainer(file)

    fun isPdf(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < PDF_SIGNATURE.size) return false
        RandomAccessFile(file, "r").use { raf ->
            val count = minOf(raf.length(), 1024L).toInt()
            val head = ByteArray(count)
            raf.readFully(head)
            if (head.size < PDF_SIGNATURE.size) return false
            (0..head.size - PDF_SIGNATURE.size).any { offset ->
                PDF_SIGNATURE.indices.all { index -> head[offset + index] == PDF_SIGNATURE[index] }
            }
        }
    }.getOrDefault(false)

    fun isZip(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 4L) return false
        RandomAccessFile(file, "r").use { raf ->
            val signature = ByteArray(4)
            raf.readFully(signature)
            ZIP_SIGNATURES.any { signature.contentEquals(it) }
        }
    }.getOrDefault(false)

    fun isIsoBmff(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 8L) return false
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(4L)
            val type = ByteArray(4)
            raf.readFully(type)
            ISO_BMFF_TYPES.any { type.contentEquals(it) }
        }
    }.getOrDefault(false)
}
