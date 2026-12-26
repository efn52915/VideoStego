package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.core.DevicePerformanceProfile
import com.example.videostego.core.Sgcm4Engine
import com.example.videostego.core.StegoCrypto
import com.example.videostego.core.StegoVstEngine
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.GCMParameterSpec

/** ZIP/APK and versioned VST extraction engine independent from Activity and suitable for WorkManager. */
internal object ZipCarrierExtractEngine {
    private const val PAYLOAD_ENTRY = ZipCarrierEmbedEngine.PAYLOAD_ENTRY
    private val MAGIC_V4 = "SGCM0004".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V2 = "SGCM0002".toByteArray(Charsets.US_ASCII)
    private val MAGIC_V1 = "SGCM0001".toByteArray(Charsets.US_ASCII)
    private val VST_FORMAT_MARKER = "VIDEOSTEGO-VST-1".toByteArray(Charsets.US_ASCII)
    private const val HEADER_SIZE = 28L
    private const val FOOTER_SIZE = 16L

    data class ExtractedFile(val file: File, val size: Long)
    data class Progress(val percent: Int, val detail: String, val completedBytes: Long = 0L, val totalBytes: Long = 0L)

    fun extract(
        carrier: File,
        outputDirectory: File,
        password: CharArray,
        tag: String,
        hashIterations: Int,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit
    ): List<ExtractedFile> {
        require(carrier.isFile && carrier.length() > 0L) { "ZIP 载体不存在或为空" }
        require(tag.toByteArray(Charsets.UTF_8).size == 6) { "暗号必须是6字节" }
        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) throw IOException("无法创建提取暂存目录")
        val workDir = outputDirectory
        val payloadFile = File(workDir, "payload.bin")
        val outputDir = File(workDir, "files").apply { if (!mkdirs()) throw IOException("无法创建文件输出目录") }
        val bufferSize = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M)
        try {
            // Resolve VST-vs-ZIP and copy the payload in one ZipFile pass. The previous
            // implementation first called isVstContainer() (opening/scanning the APK), then
            // opened it again to locate and read the payload. Large APKs paid that directory
            // scan twice before decryption even began.
            ZipFile(carrier).use { zip ->
                val entries = zip.entries()
                var count = 0
                var zipPayload: ZipEntry? = null
                var zipPayloadMatches = 0
                var vstPayload: ZipEntry? = null
                var vstPayloadMatches = 0
                var markerEntry: ZipEntry? = null
                var markerMatches = 0
                while (entries.hasMoreElements()) {
                    checkCancelled(isCancelled)
                    val entry = entries.nextElement()
                    ArchiveSafetyPolicy.validateEntryCount(++count, "ZIP/VST 载体")
                    when (entry.name) {
                        PAYLOAD_ENTRY -> { zipPayload = entry; zipPayloadMatches++ }
                        StegoVstEngine.PAYLOAD_ENTRY -> { vstPayload = entry; vstPayloadMatches++ }
                        StegoVstEngine.MARKER_ENTRY -> { markerEntry = entry; markerMatches++ }
                    }
                }
                val marker = markerEntry
                val markerValid = markerMatches == 1 && marker != null && !marker.isDirectory &&
                    marker.size == VST_FORMAT_MARKER.size.toLong() &&
                    zip.getInputStream(marker).use { it.readBytes().contentEquals(VST_FORMAT_MARKER) }
                val isVstContainer = markerValid && vstPayloadMatches == 1
                val payloadEntry = if (isVstContainer) vstPayload else zipPayload
                val matches = if (isVstContainer) vstPayloadMatches else zipPayloadMatches
                if (matches != 1) {
                    throw IOException(if (matches == 0) "容器中没有隐藏数据" else "容器中存在重复隐藏数据条目")
                }
                val selectedEntry = payloadEntry ?: throw IOException("隐藏数据条目读取失败")
                if (selectedEntry.isDirectory || selectedEntry.size <= HEADER_SIZE + MAGIC_V2.size + FOOTER_SIZE) {
                    throw IOException("ZIP 隐藏数据长度无效")
                }
                ArchiveSafetyPolicy.validateDeclaredSize(selectedEntry.size, "ZIP 隐藏负载")
                val payloadEntrySize = selectedEntry.size
                zip.getInputStream(selectedEntry).use { input ->
                    FileOutputStream(payloadFile).use { output ->
                        copy(input, output, isCancelled) { done ->
                            onProgress(Progress(
                                (2 + (done * 8 / payloadEntrySize).toInt()).coerceIn(2, 10),
                                "正在读取 ZIP 隐藏数据", done, payloadEntrySize
                            ))
                        }
                    }
                }
            }

            val length = payloadFile.length()
            if (length < HEADER_SIZE + FOOTER_SIZE + 1) throw IOException("隐藏数据包不完整")
            val salt = ByteArray(16); val iv = ByteArray(12)
            var payloadLength: Long
            RandomAccessFile(payloadFile, "r").use { raf ->
                raf.seek(length - FOOTER_SIZE)
                val footer = ByteArray(16); raf.readFully(footer)
                if (!footer.copyOfRange(0, 6).contentEquals(tag.toByteArray(Charsets.UTF_8)) || footer[6] != 0x43.toByte() || footer[7] != 0x47.toByte())
                    throw IOException("暗号不匹配或隐藏数据尾标记损坏")
                payloadLength = ByteBuffer.wrap(footer, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                if (payloadLength <= 0 || payloadLength > length - HEADER_SIZE - FOOTER_SIZE) throw IOException("隐藏数据长度异常")
                val start = length - FOOTER_SIZE - payloadLength - HEADER_SIZE
                if (start != 0L) throw IOException("ZIP 隐藏数据包布局无效")
                raf.seek(0); raf.readFully(salt); raf.readFully(iv)
            }
            val results = mutableListOf<ExtractedFile>()
            try {
                val marker = ByteArray(8)
                RandomAccessFile(payloadFile, "r").use { it.seek(HEADER_SIZE); it.readFully(marker) }
                val isV4 = marker.contentEquals(MAGIC_V4)
                val useV2 = when {
                    isV4 -> true
                    marker.contentEquals(MAGIC_V2) -> true
                    marker.contentEquals(MAGIC_V1) -> false
                    else -> throw IOException("加密格式标记损坏或版本不受支持")
                }
                val key = StegoCrypto.deriveKey(password, salt, hashIterations, useV2)
                val cipherOffset = HEADER_SIZE + marker.size
                val cipherLength = payloadLength - marker.size
                val reserved = HashSet<String>()
                var totalBytes = 0L
                var entryCount = 0
                if (isV4) {
                    RandomAccessFile(payloadFile, "r").use { raf ->
                        raf.seek(cipherOffset)
                        val bounded = BoundedInputStream(raf, cipherLength)
                        val unpacked = Sgcm4Engine.decryptAndUnpack(
                            input = BufferedInputStream(bounded, bufferSize),
                            expectedBodyBytes = cipherLength,
                            outputDir = outputDir,
                            key = key,
                            baseIv = iv,
                            formatLabel = "ZIP/VST",
                            isCancelled = isCancelled,
                            onProgress = { done, total, name ->
                                val pct = (12L + done * 84L / total.coerceAtLeast(1L)).toInt().coerceIn(12, 96)
                                onProgress(Progress(pct, "SGCM0004 并行解密提取 $name（${done / (1024 * 1024)} / ${(total + 1024 * 1024 - 1) / (1024 * 1024)} MB）", done, total))
                            }
                        )
                        unpacked.forEach { (file, _) -> results += ExtractedFile(file, file.length()) }
                    }
                } else RandomAccessFile(payloadFile, "r").use { raf ->
                    raf.seek(cipherOffset)
                    val bounded = BoundedInputStream(raf, cipherLength)
                    val decrypted: InputStream = if (useV2) {
                        StegoCrypto.ChunkedGcmInputStream(bounded, key, iv)
                    } else {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                        CipherInputStream(bounded, cipher)
                    }
                    // 单趟解密并直接解包：彻底省去 decrypted.zip 中间落盘与二次回读。
                    ZipInputStream(BufferedInputStream(decrypted, bufferSize)).use { zis ->
                        val buffer = ByteArray(bufferSize)
                        try {
                            while (true) {
                                checkCancelled(isCancelled)
                                val entry = zis.nextEntry ?: break
                                ArchiveSafetyPolicy.validateEntryCount(++entryCount, "隐藏数据")
                                if (entry.isDirectory) {
                                    zis.closeEntry()
                                    continue
                                }
                                if (entry.size > 0L) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "隐藏文件 ${entry.name}")
                                val rawName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                                val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_"), reserved)
                                val target = File(outputDir, safeName)
                                var fileBytes = 0L
                                BufferedOutputStream(FileOutputStream(target), bufferSize).use { output ->
                                    while (true) {
                                        checkCancelled(isCancelled)
                                        val n = zis.read(buffer); if (n < 0) break
                                        if (n > 0) {
                                            ArchiveSafetyPolicy.validateIncomingBytes(fileBytes, totalBytes, n)
                                            output.write(buffer, 0, n)
                                            fileBytes += n
                                            totalBytes += n
                                            val currentPercent = (12L + totalBytes * 84L / cipherLength.coerceAtLeast(1L)).toInt().coerceIn(12, 96)
                                            onProgress(Progress(currentPercent, "正在一步解密并提取 ${target.name}（${totalBytes / (1024 * 1024)} / ${(cipherLength + 1024 * 1024 - 1) / (1024 * 1024)} MB）", totalBytes, cipherLength))
                                        }
                                    }
                                }
                                zis.closeEntry()
                                if (entry.size >= 0 && fileBytes != entry.size) throw IOException("隐藏文件长度校验失败：${entry.name}")
                                results += ExtractedFile(target, fileBytes)
                            }
                        } finally { buffer.fill(0) }
                    }
                }
            } finally { salt.fill(0); iv.fill(0) }
            if (results.isEmpty()) throw IOException("隐藏数据中没有可提取的文件")
            onProgress(Progress(98, "提取数据校验完成"))
            return results
        } catch (error: Exception) {
            workDir.deleteRecursively()
            throw error
        } finally {
            payloadFile.delete()
            password.fill('\u0000')
        }
    }

    private fun copy(input: InputStream, output: OutputStream, cancelled: () -> Boolean, progress: (Long) -> Unit) {
        val buffer = ByteArray(DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M)); var total = 0L
        try {
            while (true) {
                checkCancelled(cancelled)
                val n = input.read(buffer); if (n < 0) break
                if (n > 0) { output.write(buffer, 0, n); total += n; progress(total) }
            }
        } finally { buffer.fill(0) }
    }
    private fun checkCancelled(cancelled: () -> Boolean) { if (cancelled()) throw java.util.concurrent.CancellationException("用户取消 ZIP 提取任务") }
    private class BoundedInputStream(private val source: RandomAccessFile, length: Long) : InputStream() {
        private var remaining = length
        override fun read(): Int { if (remaining <= 0) return -1; val value = source.read(); if (value < 0) throw EOFException("隐藏密文提前结束"); remaining--; return value }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int { if (remaining <= 0) return -1; val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt()); if (count < 0) throw EOFException("隐藏密文提前结束"); remaining -= count; return count }
        override fun close() {}
    }
}
