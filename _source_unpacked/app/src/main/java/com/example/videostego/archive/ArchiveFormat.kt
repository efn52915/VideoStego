package com.example.videostego.archive

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/** Describes real capabilities currently wired to an engine. Unsupported operations stay false. */
data class ArchiveCapabilities(
    val browse: Boolean,
    val create: Boolean,
    val extract: Boolean,
    val updateEntries: Boolean = false,
    val encryptedRead: Boolean = false,
    val encryptedWrite: Boolean = false,
    val multiVolumeRead: Boolean = false,
    val multiVolumeWrite: Boolean = false,
    val testIntegrity: Boolean = false
)

enum class ArchiveFormat(
    val displayName: String,
    val extensions: Set<String>,
    val capabilities: ArchiveCapabilities
) {
    ZIP("ZIP", setOf("zip"), ArchiveCapabilities(true, true, true, updateEntries = true, encryptedRead = true, encryptedWrite = true, multiVolumeRead = true, multiVolumeWrite = true, testIntegrity = true)),
    SEVEN_ZIP("7Z", setOf("7z", "7z.001"), ArchiveCapabilities(true, true, true, updateEntries = true, encryptedRead = true, encryptedWrite = true, multiVolumeRead = true, multiVolumeWrite = true, testIntegrity = true)),
    RAR("RAR", setOf("rar"), ArchiveCapabilities(true, false, true, encryptedRead = true, encryptedWrite = false, multiVolumeRead = true, multiVolumeWrite = false, testIntegrity = true)),
    TAR("TAR", setOf("tar"), ArchiveCapabilities(true, true, true, testIntegrity = true)),
    TAR_GZIP("TAR.GZ", setOf("tgz", "tar.gz"), ArchiveCapabilities(true, true, true, testIntegrity = true)),
    TAR_BZIP2("TAR.BZ2", setOf("tbz2", "tbz", "tar.bz2"), ArchiveCapabilities(true, true, true, testIntegrity = true)),
    TAR_XZ("TAR.XZ", setOf("txz", "tar.xz"), ArchiveCapabilities(true, true, true, testIntegrity = true));

    companion object {
        fun fromFile(file: File): ArchiveFormat? {
            val name = file.name.lowercase(Locale.ROOT)
            if (name.endsWith(".7z.001")) return SEVEN_ZIP
            return values().sortedByDescending { it.extensions.maxOfOrNull(String::length) ?: 0 }
                .firstOrNull { format -> format.extensions.any { ext -> name.endsWith(".$ext") } }
        }

        /** Signature checks prevent trusting a renamed extension for ZIP/7Z/RAR. */
        fun verifySignature(file: File, format: ArchiveFormat): Boolean {
            if (!file.isFile || file.length() < 4) return false
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    val b = ByteArray(8)
                    val n = raf.read(b)
                    when (format) {
                        ZIP -> n >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4b.toByte() &&
                            (b[2] == 0x01.toByte() || b[2] == 0x03.toByte() || b[2] == 0x05.toByte() || b[2] == 0x07.toByte())
                        SEVEN_ZIP -> n >= 6 && b.copyOfRange(0, 6).contentEquals(byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c))
                        RAR -> n >= 7 && b.copyOfRange(0, 7).contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00)) ||
                            n >= 8 && b.copyOfRange(0, 8).contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00))
                        TAR -> {
                            if (n < 262) false else {
                                raf.seek(257L)
                                val magic = ByteArray(5)
                                raf.read(magic) == 5 && magic.contentEquals("ustar".toByteArray(Charsets.US_ASCII))
                            }
                        }
                        else -> true // Compressed TAR streams require stream-level validation.
                    }
                }
            } catch (_: Exception) { false }
        }
    }
}

/** Central registry used by future archive browser/actions; never advertises unsupported creation. */
object ArchiveRegistry {
    val supportedFormats: List<ArchiveFormat> = ArchiveFormat.values().toList()
    /** Detects common archive formats from their binary headers, even when the extension is wrong.
     * Compressed ArchiveFormat.TAR streams still rely on their conventional extension because their ArchiveFormat.TAR header
     * is inside the compression stream and must be validated by the format-specific reader.
     */
    fun detect(file: File): ArchiveFormat? {
        if (!file.isFile || !file.canRead()) return null
        val signatureFormat = try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(8)
                val n = raf.read(head)
                when {
                    n >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4b.toByte() &&
                        (head[2] == 0x01.toByte() || head[2] == 0x03.toByte() || head[2] == 0x05.toByte() || head[2] == 0x07.toByte()) -> ArchiveFormat.ZIP
                    n >= 6 && head.copyOfRange(0, 6).contentEquals(byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c)) -> ArchiveFormat.SEVEN_ZIP
                    n >= 7 && head.copyOfRange(0, 7).contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00)) -> ArchiveFormat.RAR
                    n >= 8 && head.contentEquals(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00)) -> ArchiveFormat.RAR
                    file.length() >= 262L -> {
                        raf.seek(257L)
                        val magic = ByteArray(5)
                        if (raf.read(magic) == 5 && magic.contentEquals("ustar".toByteArray(Charsets.US_ASCII))) ArchiveFormat.TAR else null
                    }
                    else -> null
                }
            }
        } catch (_: Exception) { null }
        if (signatureFormat != null) return signatureFormat
        val byName = ArchiveFormat.fromFile(file) ?: return null
        return if (byName in setOf(ArchiveFormat.TAR_GZIP, ArchiveFormat.TAR_BZIP2, ArchiveFormat.TAR_XZ) && ArchiveFormat.verifySignature(file, byName)) byName else null
    }
    fun creatableFormats(): List<ArchiveFormat> = supportedFormats.filter { it.capabilities.create }
    fun extractableFormats(): List<ArchiveFormat> = supportedFormats.filter { it.capabilities.extract }
}
