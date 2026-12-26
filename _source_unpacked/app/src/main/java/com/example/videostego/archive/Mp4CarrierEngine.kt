package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.core.Sgcm4Engine
import com.example.videostego.core.AsyncArgon2KeyDerivation
import com.example.videostego.core.AtomicFileCommit
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** ISO-BMFF uuid-box carrier adapter. Existing MP4 media boxes are copied byte-for-byte. */
object Mp4CarrierEngine {
    data class Progress(val percent: Int, val detail: String, val completedBytes: Long = 0L, val totalBytes: Long = 0L)

    private val UUID_USER_TYPE = byteArrayOf(
        0x56, 0x44, 0x53, 0x54, 0x45, 0x47, 0x4f, 0x2d,
        0x4d, 0x50, 0x34, 0x2d, 0x48, 0x49, 0x44, 0x45
    )
    private val CHUNK_MAGIC = "SGCM0002".toByteArray(Charsets.US_ASCII)

    fun embed(
        carrier: File,
        hiddenFiles: List<File>,
        output: File,
        password: CharArray,
        tag: String,
        hashIterations: Int,
        bufferSize: Int = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(16 * 1024 * 1024),
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        preEncryptedPayload: File? = null
    ) {
        require(carrier.isFile && carrier.length() > 0L) { "MP4 载体不存在或为空" }
        require(hiddenFiles.isNotEmpty()) { "请选择隐藏文件" }
        require(hiddenFiles.all { it.isFile && it.length() >= 0L }) { "隐藏文件不存在" }
        if (preEncryptedPayload != null) {
            if (!preEncryptedPayload.isFile || preEncryptedPayload.length() <= 0L ||
                preEncryptedPayload.length() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) {
                throw IOException("SGCM0003 MP4 隐藏负载长度无效或超过安全上限")
            }
        } else {
            var totalHidden = 0L
            hiddenFiles.forEach { file ->
                ArchiveSafetyPolicy.validateDeclaredSize(file.length(), "隐藏文件 ${file.name}")
                if (file.length() > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - totalHidden) {
                    throw IOException("MP4 隐藏文件总量超过安全处理上限")
                }
                totalHidden += file.length()
            }
        }
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        require(tagBytes.size == 6) { "暗号必须是6字节" }
        validateTopLevelBoxes(carrier, rejectExistingPayload = true, isCancelled = isCancelled)

        val stagedOutput = AtomicFileCommit.createSiblingTemp(output, "mp4_output_")
        try {
            if (preEncryptedPayload != null) {
                if (!preEncryptedPayload.isFile || preEncryptedPayload.length() <= 0L) throw IOException("SGCM0003 负载文件无效")
                val boxLength = 32L + preEncryptedPayload.length()
                if (boxLength < 32L) throw IOException("MP4 隐藏数据长度溢出")
                FileOutputStream(stagedOutput).use { destination ->
                    FileInputStream(carrier).use { source ->
                        copyCancellable(source, destination, carrier.length(), 2, 15, "正在复制 MP4 视频数据", bufferSize, isCancelled, onProgress)
                    }
                    val header = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
                        .putInt(1).put(byteArrayOf(0x75, 0x75, 0x69, 0x64))
                        .putLong(boxLength).put(UUID_USER_TYPE).array()
                    destination.write(header)
                    FileInputStream(preEncryptedPayload).use { source ->
                        copyCancellable(source, destination, preEncryptedPayload.length(), 15, 98, "正在写入 MP4 隐藏 Box", bufferSize, isCancelled, onProgress)
                    }
                    destination.flush()
                    destination.fd.sync()
                }
            } else {
                // 单趟直写：在复制载体期间并行执行 Argon2id，预先计算 Box 长度，避免
                // KDF 串行等待及 RandomAccessFile 回填造成的二次随机写。
                val carrierLength = carrier.length()
                val ioBufferSize = minOf(bufferSize, 4 * 1024 * 1024).coerceAtLeast(256 * 1024)
                val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val cfg = Sgcm4Engine.autoConfig()
                val expectedEncryptedLength = Sgcm4Engine.encodedLength(hiddenFiles, cfg)
                val expectedBoxLength = try {
                    Math.addExact(76L, expectedEncryptedLength) // 32B uuid header + salt/iv + footer
                } catch (e: ArithmeticException) {
                    throw IOException("MP4 隐藏数据长度溢出", e)
                }
                val keyDerivation = AsyncArgon2KeyDerivation(password, salt, hashIterations)
                try {
                    val totalHidden = hiddenFiles.sumOf { it.length() }.coerceAtLeast(1L)
                    onProgress(Progress(6, "正在复制视频并行初始化 Argon2id 密钥…", 0L, totalHidden))
                    FileOutputStream(stagedOutput).use { destination ->
                        BufferedOutputStream(destination, ioBufferSize).use { bufferedDest ->
                            FileInputStream(carrier).use { source ->
                                val copied = copyCancellable(
                                    source, bufferedDest, carrierLength, 1, 10,
                                    "正在复制 MP4 视频数据", ioBufferSize, isCancelled, onProgress
                                )
                                if (copied != carrierLength) throw IOException("MP4 载体在处理期间发生变化")
                            }
                            val boxHeader = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
                                .putInt(1).put(byteArrayOf(0x75, 0x75, 0x69, 0x64))
                                .putLong(expectedBoxLength).put(UUID_USER_TYPE).array()
                            bufferedDest.write(boxHeader)
                            bufferedDest.write(salt)
                            bufferedDest.write(iv)

                            val key = keyDerivation.await(isCancelled)
                            val encryptedLength = Sgcm4Engine.encryptAndPack(
                                hiddenFiles = hiddenFiles,
                                target = bufferedDest,
                                key = key,
                                baseIv = iv,
                                config = cfg,
                                isCancelled = isCancelled,
                                onProgress = { done, total, name ->
                                    onProgress(Progress((10 + done * 88 / total.coerceAtLeast(1L)).toInt().coerceIn(10, 98), "SGCM0004 写入 $name（${done / 1048576} / ${(total + 1048575) / 1048576} MB）", done, total))
                                }
                            )
                            if (encryptedLength != expectedEncryptedLength) {
                                throw IOException("SGCM0004 输出长度与预计算不一致，源文件可能在处理期间变化")
                            }
                            bufferedDest.write(tagBytes)
                            bufferedDest.write(byteArrayOf(0x43, 0x47))
                            bufferedDest.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(encryptedLength).array())
                            bufferedDest.flush()
                            destination.fd.sync()
                        }
                    }
                    val actualBoxLength = stagedOutput.length() - carrierLength
                    if (actualBoxLength != expectedBoxLength) {
                        throw IOException("MP4 隐藏 Box 长度校验失败：期望 $expectedBoxLength，实际 $actualBoxLength")
                    }
                } finally {
                    keyDerivation.close()
                    salt.fill(0)
                    iv.fill(0)
                    password.fill('\u0000')
                }
            }
            checkCancelled(isCancelled)
            if (stagedOutput.length() <= carrier.length()) throw IOException("MP4 输出长度异常")
            validateTopLevelBoxes(stagedOutput, rejectExistingPayload = false, isCancelled = isCancelled)
            AtomicFileCommit.commit(stagedOutput, output)
            onProgress(Progress(99, "MP4 隐藏数据 Box 写入完成"))
        } finally {
            tagBytes.fill(0)
            stagedOutput.delete()
        }
    }

    fun extractPayload(
        carrier: File,
        outputPayload: File,
        bufferSize: Int = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(16 * 1024 * 1024),
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit
    ): Boolean {
        if (outputPayload.exists() && !outputPayload.delete()) throw IOException("无法清理上次 MP4 提取暂存文件")
        if (!carrier.isFile || carrier.length() < 8L) return false
        var found = false
        try {
            // Validate the complete top-level ISO-BMFF structure before trusting any uuid box.
            // Extraction accepts a legal size=0 final box; embed intentionally does not.
            validateTopLevelBoxes(carrier, rejectExistingPayload = false, isCancelled = isCancelled, allowToEndBox = true)
            RandomAccessFile(carrier, "r").use { raf ->
                val length = raf.length()
                var position = 0L
                var matches = 0
                while (position + 8L <= length) {
                    checkCancelled(isCancelled)
                    raf.seek(position)
                    val size32 = raf.readInt().toLong() and 0xffffffffL
                    val type = ByteArray(4).also { raf.readFully(it) }
                    val headerSize: Long
                    val boxSize: Long
                    when (size32) {
                        0L -> { boxSize = length - position; headerSize = 8L }
                        1L -> {
                            if (position + 16L > length) throw EOFException("MP4 largesize Box 头不完整")
                            boxSize = raf.readLong()
                            headerSize = 16L
                        }
                        else -> { boxSize = size32; headerSize = 8L }
                    }
                    if (boxSize < headerSize || boxSize > length - position) throw IOException("MP4 Box 长度异常")
                    if (type.contentEquals(UUID_BOX_TYPE)) {
                        if (boxSize < headerSize + 16L) throw IOException("MP4 uuid Box 长度异常")
                        val userType = ByteArray(16)
                        raf.readFully(userType)
                        if (userType.contentEquals(UUID_USER_TYPE)) {
                            matches++
                            if (matches > 1) throw IOException("MP4 中存在重复隐藏 Box，已拒绝提取")
                            val payloadStart = position + headerSize + 16L
                            val payloadLength = boxSize - headerSize - 16L
                            if (payloadLength <= 0L) throw IOException("MP4 隐藏 Box 内容为空")
                            if (payloadLength > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) throw IOException("MP4 隐藏负载超过安全处理上限")
                            raf.seek(payloadStart)
                            FileOutputStream(outputPayload).use { out ->
                                val buffer = ByteArray(bufferSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
                                var remaining = payloadLength
                                var copied = 0L
                                try {
                                    while (remaining > 0L) {
                                        checkCancelled(isCancelled)
                                        val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                        if (n < 0) throw EOFException("MP4 隐藏 Box 数据不完整")
                                        out.write(buffer, 0, n)
                                        remaining -= n
                                        copied += n
                                        val percent = (5 + copied * 15 / payloadLength).toInt().coerceIn(5, 20)
                                        onProgress(Progress(percent, "正在读取 MP4 隐藏数据（${copied / 1048576} / ${(payloadLength + 1048575) / 1048576} MB）", copied, payloadLength))
                                    }
                                    out.fd.sync()
                                } finally { buffer.fill(0) }
                            }
                            found = true
                        }
                    }
                    position += boxSize
                    if (size32 == 0L) break
                }
                if (position != length) throw IOException("MP4 顶层 Box 结构不完整")
            }
            if (!found) outputPayload.delete()
            return found
        } catch (error: Exception) {
            outputPayload.delete()
            throw error
        }
    }

    private fun validateTopLevelBoxes(
        file: File,
        rejectExistingPayload: Boolean,
        isCancelled: () -> Boolean,
        allowToEndBox: Boolean = false
    ) {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            var position = 0L
            var isIsoBmff = false
            while (position + 8L <= length) {
                checkCancelled(isCancelled)
                raf.seek(position)
                val size32 = raf.readInt().toLong() and 0xffffffffL
                val type = ByteArray(4).also { raf.readFully(it) }
                if (position == 0L && (type.contentEquals("ftyp".toByteArray()) || type.contentEquals("styp".toByteArray()))) isIsoBmff = true
                if (size32 == 0L && !allowToEndBox) throw IOException("该 MP4 含有延伸至文件末尾的 Box，暂不支持安全追加")
                val header = if (size32 == 1L) 16L else 8L
                if (position + header > length) throw IOException("MP4 Box 头损坏")
                val size = when (size32) {
                    0L -> length - position
                    1L -> raf.readLong()
                    else -> size32
                }
                if (size < header || size > length - position) throw IOException("MP4 Box 长度异常")
                if (rejectExistingPayload && type.contentEquals(UUID_BOX_TYPE)) {
                    if (size < header + 16L) throw IOException("MP4 uuid Box 长度异常")
                    val saved = raf.filePointer
                    raf.seek(position + header)
                    val userType = ByteArray(16).also { raf.readFully(it) }
                    raf.seek(saved)
                    if (userType.contentEquals(UUID_USER_TYPE)) throw IOException("该 MP4 已包含本应用隐藏数据，请先提取或更换载体")
                }
                position += size
            }
            if (!isIsoBmff) throw IOException("MP4/ISO-BMFF 载体无效：未找到 ftyp/styp Box")
            if (position != length) throw IOException("MP4 文件末尾存在不完整 Box")
        }
    }

    private fun copyCancellable(
        input: InputStream, output: OutputStream, total: Long, start: Int, end: Int,
        label: String, bufferSize: Int, isCancelled: () -> Boolean, onProgress: (Progress) -> Unit
    ): Long {
        val buffer = ByteArray(bufferSize.coerceIn(64 * 1024, 16 * 1024 * 1024))
        var copied = 0L
        try {
            while (true) {
                checkCancelled(isCancelled)
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) {
                    output.write(buffer, 0, n)
                    copied = Math.addExact(copied, n.toLong())
                    val percent = (start + copied * (end - start) / total.coerceAtLeast(1L)).toInt().coerceIn(start, end)
                    onProgress(Progress(percent, "$label（${copied / 1048576} / ${(total + 1048575) / 1048576} MB）", copied, total))
                }
            }
            if (copied != total) throw IOException("$label 时源文件长度发生变化：期望 $total，实际 $copied")
            return copied
        } catch (e: ArithmeticException) {
            throw IOException("$label 数据长度溢出", e)
        } finally { buffer.fill(0) }
    }

    private fun checkCancelled(check: () -> Boolean) {
        if (check()) throw java.util.concurrent.CancellationException("用户取消 MP4 载体任务")
    }

    private class CountingNonClosingOutputStream(output: OutputStream) : FilterOutputStream(output) {
        var count: Long = 0L
            private set
        override fun write(value: Int) { out.write(value); count++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { out.write(bytes, offset, length); count += length }
        override fun close() { flush() }
    }

    private val UUID_BOX_TYPE = byteArrayOf(0x75, 0x75, 0x69, 0x64)
}
