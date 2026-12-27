package com.example.videostego.core

import com.example.videostego.ArchiveSafetyPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * VST 通用容器引擎。此类不持有 Activity/UI 状态，所有取消、进度与诊断通过回调注入，
 * 因此可由 Activity 或后续 WorkManager Worker 复用。
 * 文件格式常量与既有 VST-1 格式保持逐字节一致。
 */
object StegoVstEngine {
    const val CARRIER_ENTRY = "container/original-carrier.bin"
    const val PAYLOAD_ENTRY = "container/encrypted-payload.vdsteg"
    const val MARKER_ENTRY = "META-INF/videostego/format.marker"
    private val FORMAT_MARKER = "VIDEOSTEGO-VST-1".toByteArray(Charsets.US_ASCII)
    private val CHUNK_FORMAT_MAGIC = "SGCM0002".toByteArray(Charsets.US_ASCII)

    data class Progress(val message: String, val percent: Int, val completedBytes: Long = 0L, val totalBytes: Long = 0L)

    /** Compatibility entry point for existing callers that still hold an immutable String. */
    @JvmOverloads
    fun embed(
        carrier: File,
        hiddenFiles: List<File>,
        outFile: File,
        password: String,
        tagBytes: ByteArray,
        cacheDir: File,
        hashIterations: Int = 150_000,
        bufferSize: Int = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {},
        onDiagnostic: (String, Throwable?) -> Unit = { _, _ -> },
        preEncryptedPayload: File? = null
    ) {
        val chars = password.toCharArray()
        try {
            embed(
                carrier, hiddenFiles, outFile, chars, tagBytes, cacheDir,
                hashIterations, bufferSize, isCancelled, onProgress, onDiagnostic, preEncryptedPayload
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    /** Preferred entry point: avoids creating another immutable password String in task workers. */
    @JvmOverloads
    fun embed(
        carrier: File,
        hiddenFiles: List<File>,
        outFile: File,
        password: CharArray,
        tagBytes: ByteArray,
        cacheDir: File,
        hashIterations: Int = 150_000,
        bufferSize: Int = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {},
        onDiagnostic: (String, Throwable?) -> Unit = { _, _ -> },
        preEncryptedPayload: File? = null
    ) {
        require(carrier.isFile) { "载体文件无效" }
        require(hiddenFiles.isNotEmpty()) { "请先选择要隐藏的文件" }
        require(tagBytes.size == 6) { "暗号必须是6字节" }
        if (preEncryptedPayload != null) {
            if (!preEncryptedPayload.isFile || preEncryptedPayload.length() <= 0L ||
                preEncryptedPayload.length() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) {
                throw IOException("SGCM0003 VST 隐藏负载长度无效或超过安全上限")
            }
        } else {
            var totalHidden = 0L
            hiddenFiles.forEach { file ->
                if (!file.isFile) throw IOException("隐藏源文件不存在：${file.name}")
                ArchiveSafetyPolicy.validateDeclaredSize(file.length(), "隐藏文件 ${file.name}")
                if (file.length() > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalHidden) {
                    throw IOException("VST 隐藏文件总量超过安全处理上限")
                }
                totalHidden += file.length()
            }
        }
        val stagedOutput = AtomicFileCommit.createSiblingTemp(outFile, "vdst_vst_output_")
        val directSalt = if (preEncryptedPayload == null) ByteArray(16).also { java.security.SecureRandom().nextBytes(it) } else null
        val directIv = if (preEncryptedPayload == null) ByteArray(12).also { java.security.SecureRandom().nextBytes(it) } else null
        val directPassword = if (preEncryptedPayload == null) password.copyOf() else null
        var directKeyDerivation: AsyncArgon2KeyDerivation? = null
        try {
            // Keep construction inside the protected region: even thread-creation or
            // crypto-provider failures must wipe the short-lived password copy.
            directKeyDerivation = if (directSalt != null && directPassword != null) {
                AsyncArgon2KeyDerivation(directPassword, directSalt, hashIterations)
            } else null
            directPassword?.fill('\u0000')
            if (preEncryptedPayload != null) {
                if (!preEncryptedPayload.isFile || preEncryptedPayload.length() <= 0L) throw IOException("SGCM0003 负载文件无效")
            }

            DirectZipWriter(stagedOutput, minOf(bufferSize, 4 * 1024 * 1024)).use { zip ->
                zip.addStoredEntry(MARKER_ENTRY) { it.write(FORMAT_MARKER) }
                zip.addStoredEntry(CARRIER_ENTRY) { entryOut ->
                    FileInputStream(carrier).use { input ->
                        val buffer = ByteArray(4 * 1024 * 1024)
                        var copied = 0L
                        var lastEmit = 0L
                        val cLen = carrier.length().coerceAtLeast(1L)
                        try {
                            while (true) {
                                checkCancelled(isCancelled)
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (n > 0) {
                                    entryOut.write(buffer, 0, n)
                                    copied += n
                                    val now = System.currentTimeMillis()
                                    if (lastEmit == 0L || now - lastEmit >= 80L || copied >= cLen) {
                                        lastEmit = now
                                        val percent = (1 + copied.toDouble() / cLen * 4).toInt().coerceIn(1, 5)
                                        onProgress(Progress("正在封装原始载体（${copied / 1048576} / ${(cLen + 1048575) / 1048576} MB）", percent, copied, cLen))
                                    }
                                }
                            }
                        } finally { buffer.fill(0) }
                        if (copied != cLen || carrier.length() != cLen) {
                            throw IOException("VST 载体在复制期间发生变化")
                        }
                    }
                }
                zip.addStoredEntry(PAYLOAD_ENTRY) { entryOut ->
                    if (preEncryptedPayload != null) {
                        FileInputStream(preEncryptedPayload).use { input ->
                            val buffer = ByteArray(1024 * 1024)
                            var payloadCopied = 0L
                            val pLen = preEncryptedPayload.length().coerceAtLeast(1L)
                            var lastEmit = 0L
                            try {
                                while (true) {
                                    checkCancelled(isCancelled)
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    if (n > 0) {
                                        entryOut.write(buffer, 0, n)
                                        payloadCopied += n
                                        val now = System.currentTimeMillis()
                                        if (lastEmit == 0L || now - lastEmit >= 80L || payloadCopied >= pLen) {
                                            lastEmit = now
                                            val percent = (6 + payloadCopied.toDouble() / pLen * 92).toInt().coerceIn(6, 98)
                                            onProgress(Progress("正在写入加密负载（${payloadCopied / 1048576} / ${(pLen + 1048575) / 1048576} MB）", percent, payloadCopied, pLen))
                                        }
                                    }
                                }
                            } finally { buffer.fill(0) }
                        }
                    } else {
                        val salt = directSalt ?: throw IOException("SGCM0004 salt 未初始化")
                        val iv = directIv ?: throw IOException("SGCM0004 nonce 未初始化")
                        val total = hiddenFiles.sumOf { it.length() }.coerceAtLeast(1L)
                        val cfg = Sgcm4Engine.autoConfig()
                        val key = directKeyDerivation?.await(isCancelled)
                            ?: throw IOException("SGCM0004 密钥初始化任务缺失")
                        onProgress(Progress("SGCM0004 极速直写（${cfg.chunkSize / (1024 * 1024)}MB×${cfg.threads}线程）写入 ${hiddenFiles.first().name}…", 6, 0L, total))
                        entryOut.write(salt)
                        entryOut.write(iv)
                        val encryptedLength = Sgcm4Engine.encryptAndPack(
                                hiddenFiles = hiddenFiles,
                                target = entryOut,
                            key = key,
                            baseIv = iv,
                            config = cfg,
                            isCancelled = isCancelled,
                            onProgress = { doneBytes, totalBytes, name ->
                                val percent = (6 + doneBytes.toDouble() / totalBytes.coerceAtLeast(1L) * 92).toInt().coerceIn(6, 98)
                                onProgress(Progress("SGCM0004 写入 $name（${doneBytes / 1048576} / ${(totalBytes + 1048575) / 1048576} MB）", percent, doneBytes, totalBytes))
                            }
                        )
                        entryOut.write(tagBytes)
                        entryOut.write(byteArrayOf(0x43, 0x47))
                        entryOut.write(java.nio.ByteBuffer.allocate(8).putLong(encryptedLength).array())
                    }
                }
                zip.finish()
            }
            checkCancelled(isCancelled)
            verifyVstOutput(stagedOutput)
            AtomicFileCommit.commit(stagedOutput, outFile)
        } catch (t: Throwable) {
            onDiagnostic("VST 通用载体写入失败", t)
            throw t
        } finally {
            directPassword?.fill('\u0000')
            directKeyDerivation?.close()
            directSalt?.fill(0)
            directIv?.fill(0)
            if (stagedOutput.exists()) stagedOutput.delete()
        }
    }

    private fun verifyVstOutput(file: File) {
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            var entryCount = 0
            var markerCount = 0
            var payloadCount = 0
            var marker: ZipEntry? = null
            var payload: ZipEntry? = null
            while (entries.hasMoreElements()) {
                ArchiveSafetyPolicy.validateEntryCount(++entryCount, "VST 输出容器")
                val entry = entries.nextElement()
                when (entry.name) {
                    MARKER_ENTRY -> { markerCount++; marker = entry }
                    PAYLOAD_ENTRY -> { payloadCount++; payload = entry }
                }
            }
            if (markerCount != 1 || payloadCount != 1) {
                throw IOException("VST 输出容器结构校验失败")
            }
            val markerEntry = marker ?: throw IOException("VST 输出缺少格式标记")
            val payloadEntry = payload ?: throw IOException("VST 输出缺少隐藏负载")
            if (markerEntry.isDirectory || markerEntry.size != FORMAT_MARKER.size.toLong() ||
                payloadEntry.isDirectory || payloadEntry.size <= 0L ||
                markerEntry.method != ZipEntry.STORED || payloadEntry.method != ZipEntry.STORED ||
                payloadEntry.compressedSize != payloadEntry.size || markerEntry.crc < 0L || payloadEntry.crc < 0L) {
                throw IOException("VST 输出条目无效")
            }
            val markerBytes = zip.getInputStream(markerEntry).use { it.readBytes() }
            if (!markerBytes.contentEquals(FORMAT_MARKER)) throw IOException("VST 输出格式标记校验失败")
            // DirectZipWriter calculates the payload CRC while streaming it to disk. Avoid
            // rereading multi-gigabyte payloads here; the enclosing persistent-artifact
            // commit performs one output digest pass before publication.
        }
    }

    @JvmOverloads
    fun extractPayload(
        container: File,
        cacheDir: File,
        bufferSize: Int = DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
        isCancelled: () -> Boolean = { false },
        onDiagnostic: (String, Throwable?) -> Unit = { _, _ -> }
    ): File? {
        if (!container.isFile || container.length() < 4L || !hasZipSignature(container)) return null
        val temp = File.createTempFile("vdst_vst_extract_", ".tmp", cacheDir)
        try {
            ZipFile(container).use { zip ->
                val entries = zip.entries()
                var markerCount = 0
                var markerEntry: ZipEntry? = null
                var payloadCount = 0
                var entryCount = 0
                while (entries.hasMoreElements()) {
                    ArchiveSafetyPolicy.validateEntryCount(++entryCount, "VST 容器")
                    val entry = entries.nextElement()
                    if (entry.name == MARKER_ENTRY) { markerCount++; markerEntry = entry }
                    if (entry.name == PAYLOAD_ENTRY) payloadCount++
                }
                if (markerCount == 0) {
                    temp.delete()
                    return null
                }
                if (markerCount != 1) throw IOException("VST 容器存在重复格式标记")
                val marker = markerEntry ?: throw IOException("VST 格式标记不存在")
                if (marker.size != FORMAT_MARKER.size.toLong()) throw IOException("VST 容器版本标记长度无效")
                val markerBytes = zip.getInputStream(marker).use { it.readBytes() }
                if (!markerBytes.contentEquals(FORMAT_MARKER)) throw IOException("VST 容器版本标记无效")
                if (payloadCount != 1) throw IOException(if (payloadCount == 0) "VST 容器缺少隐藏负载" else "VST 容器存在重复隐藏负载")
                val payloadEntry = zip.getEntry(PAYLOAD_ENTRY) ?: throw IOException("VST 隐藏负载不存在")
                if (payloadEntry.isDirectory || payloadEntry.size <= 0L) throw IOException("VST 隐藏负载为空")
                ArchiveSafetyPolicy.validateDeclaredSize(payloadEntry.size, "VST 隐藏负载")
                zip.getInputStream(payloadEntry).use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(bufferSize)
                        var copied = 0L
                        try {
                            while (true) {
                                checkCancelled(isCancelled)
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (n > 0) {
                                    ArchiveSafetyPolicy.validateIncomingBytes(copied, copied, n)
                                    output.write(buffer, 0, n)
                                    copied += n
                                }
                            }
                        } finally { buffer.fill(0) }
                        if (copied != payloadEntry.size) throw IOException("VST 隐藏负载长度不完整")
                    }
                }
            }
            return temp
        } catch (t: Throwable) {
            if (temp.exists()) temp.delete()
            onDiagnostic("VST 负载提取中断或失败", t)
            throw t
        }
    }

    /**
     * Fast format hint for routing only. ZipFile's name index can locate the two
     * signature entries without walking every central-directory record. The strict
     * validator below remains responsible for duplicate-entry checks before VST data
     * is actually extracted or accepted as a finished VST output.
     */
    fun looksLikeVstContainer(container: File): Boolean {
        if (!container.isFile || container.length() < 4L || !hasZipSignature(container)) return false
        return runCatching {
            ZipFile(container).use { zip ->
                val marker = zip.getEntry(MARKER_ENTRY) ?: return@use false
                val payload = zip.getEntry(PAYLOAD_ENTRY) ?: return@use false
                if (marker.isDirectory || marker.size != FORMAT_MARKER.size.toLong() ||
                    payload.isDirectory || payload.size <= 0L) return@use false
                val bytes = zip.getInputStream(marker).use { input ->
                    val result = ByteArray(FORMAT_MARKER.size)
                    var offset = 0
                    while (offset < result.size) {
                        val count = input.read(result, offset, result.size - offset)
                        if (count < 0) break
                        if (count > 0) offset += count
                    }
                    if (offset == result.size) result else ByteArray(0)
                }
                bytes.contentEquals(FORMAT_MARKER)
            }
        }.getOrDefault(false)
    }

    /** True only for this app's versioned VST container, not an arbitrary ZIP file. */
    fun isVstContainer(container: File): Boolean {
        if (!container.isFile || container.length() < 4L || !hasZipSignature(container)) return false
        return runCatching {
            ZipFile(container).use { zip ->
                val entries = zip.entries()
                var markerCount = 0
                var payloadCount = 0
                var markerEntry: ZipEntry? = null
                var entryCount = 0
                while (entries.hasMoreElements()) {
                    ArchiveSafetyPolicy.validateEntryCount(++entryCount, "VST 容器")
                    val entry = entries.nextElement()
                    if (entry.name == MARKER_ENTRY) { markerCount++; markerEntry = entry }
                    if (entry.name == PAYLOAD_ENTRY) payloadCount++
                }
                if (markerCount != 1 || payloadCount != 1) return@use false
                val marker = markerEntry ?: return@use false
                if (marker.isDirectory || marker.size != FORMAT_MARKER.size.toLong()) return@use false
                val bytes = zip.getInputStream(marker).use { it.readBytes() }
                bytes.contentEquals(FORMAT_MARKER)
            }
        }.getOrDefault(false)
    }

    private fun hasZipSignature(file: File): Boolean = FileInputStream(file).use { input ->
        val head = ByteArray(4)
        input.read(head) == 4 && head.contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("用户取消了隐写任务")
    }

    private class NonClosingOutputStream(out: java.io.OutputStream) : java.io.FilterOutputStream(out) {
        override fun close() { flush() }
    }
    private class CountingOutputStream(private val target: java.io.OutputStream) : java.io.OutputStream() {
        var count: Long = 0L
            private set
        override fun write(value: Int) { target.write(value); count++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { target.write(bytes, offset, length); count += length }
        override fun flush() = target.flush()
    }
}
