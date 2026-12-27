package com.example.videostego.core

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.TaskByteMath
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.Callable
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SGCM0004 极速并行加密打包引擎：
 * - 大分块（最高 16 MiB，按设备可用堆自动夹逼），大幅减少 cipher.init 与认证开销；
 * - 多线程并行 AES-GCM 加密/解密，按严格块序写出/还原；
 * - 二进制直打包（SG4F），完全绕过内层 ZipOutputStream 的 Deflater 与 CRC32 开销；
 * - 独立 Magic "SGCM0004"，与旧版 SGCM0001 / SGCM0002 / SGCM0003 并存兼容。
 */
internal object Sgcm4Engine {
    val MAGIC: ByteArray = "SGCM0004".toByteArray(Charsets.US_ASCII)
    private val INNER_MAGIC: ByteArray = "SG4F".toByteArray(Charsets.US_ASCII)
    private const val MIN_CHUNK = 4 * 1024 * 1024
    private const val MAX_CHUNK = 16 * 1024 * 1024
    private const val MAX_ALLOWED_CHUNK = 32 * 1024 * 1024
    private const val GCM_TAG_BYTES = 16

    data class Config(val chunkSize: Int, val threads: Int)

    fun autoConfig(): Config {
        val chunkSize = DevicePerformanceProfile.cryptoChunkBytes().coerceIn(MIN_CHUNK, MAX_CHUNK)
        val threads = DevicePerformanceProfile.cryptoThreads().coerceIn(1, 4)
        return Config(chunkSize, threads)
    }

    /** Exact SGCM0004 byte count for the current file metadata and selected chunk profile. */
    fun encodedLength(hiddenFiles: List<File>, config: Config = autoConfig()): Long {
        require(hiddenFiles.isNotEmpty()) { "没有可隐藏的文件" }
        val chunkSize = config.chunkSize.coerceIn(MIN_CHUNK, MAX_CHUNK).toLong()
        var plainLength = 8L // SG4F + file count
        for (file in hiddenFiles) {
            if (!file.isFile || file.length() < 0L) throw IOException("隐藏源文件无效：${file.name}")
            val nameLength = file.name.toByteArray(Charsets.UTF_8).size.toLong()
            plainLength = Math.addExact(plainLength, Math.addExact(12L, Math.addExact(nameLength, file.length())))
        }
        val chunks = (plainLength - 1L) / chunkSize + 1L
        // Outer SGCM0004 header (12), per chunk length + GCM tag (20), end marker (4).
        return Math.addExact(16L, Math.addExact(plainLength, Math.multiplyExact(chunks, 20L)))
    }

    /**
     * 将 [hiddenFiles] 以 SG4F 二进制格式打包并按 [chunkSize] 分块并行 AES-GCM 加密写入 [target]。
     * 调用方需预先写入 outer salt(16B) 与 iv(12B)，本方法返回从 MAGIC 开始到 4B 结束标记为止的总字节数。
     */
    fun encryptAndPack(
        hiddenFiles: List<File>,
        target: OutputStream,
        key: SecretKeySpec,
        baseIv: ByteArray,
        config: Config = autoConfig(),
        isCancelled: () -> Boolean,
        onProgress: (doneBytes: Long, totalBytes: Long, currentName: String) -> Unit
    ): Long {
        require(baseIv.size == 12) { "AES-GCM nonce长度错误" }
        require(hiddenFiles.isNotEmpty()) { "没有可隐藏的文件" }
        val ivCopy = baseIv.copyOf()
        val chunkSize = config.chunkSize.coerceIn(MIN_CHUNK, MAX_CHUNK)
        val threads = config.threads.coerceIn(1, 4)
        val totalBytes = hiddenFiles.sumOf { it.length() }.coerceAtLeast(1L)

        var writtenCount = 0L
        val intBuf = ByteArray(4)
        val longBuf = ByteArray(8)

        fun writeInt(dst: OutputStream, v: Int) {
            intBuf[0] = (v ushr 24).toByte()
            intBuf[1] = (v ushr 16).toByte()
            intBuf[2] = (v ushr 8).toByte()
            intBuf[3] = v.toByte()
            dst.write(intBuf, 0, 4)
        }

        // 写入 SGCM0004 头部：MAGIC(8) + chunkSize(4)
        target.write(MAGIC)
        writeInt(target, chunkSize)
        writtenCount += MAGIC.size + 4L

        // All hide/extract jobs share one bounded process-wide scheduler. Even a one-thread
        // profile submits through it, so simultaneous jobs remain globally bounded.
        // Cipher is chunk-local so shared workers never retain a previous task's key.

        val inFlight = ArrayDeque<Future<EncryptedChunk>>()
        var chunkIndex = 0L
        var doneBytes = 0L
        var lastEmitAt = 0L
        var currentFileName = hiddenFiles.first().name
        var currentPlain = ByteArray(chunkSize)
        var currentPos = 0

        var encryptedDoneBytes = 0L
        fun drainOne() {
            val future = inFlight.removeFirst()
            var waitedSec = 0
            var resolved: EncryptedChunk? = null
            while (resolved == null) {
                checkCancelled(isCancelled)
                try {
                    resolved = future.get(3L, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    waitedSec += 3
                    onProgress(
                        maxOf(encryptedDoneBytes, doneBytes.coerceAtMost(totalBytes)),
                        totalBytes,
                        "等待加密块完成（已等 ${waitedSec}s）· $currentFileName"
                    )
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("SGCM0004 加密等待已中断")
                } catch (e: java.util.concurrent.ExecutionException) {
                    propagateWorkerFailure("SGCM0004 并行加密失败", e.cause ?: e)
                } catch (e: CancellationException) {
                    throw e
                }
            }
            val enc = resolved
            val writeStart = System.currentTimeMillis()
            writeInt(target, enc.plainLength)
            target.write(enc.cipherBytes, 0, enc.cipherLength)
            val writeElapsed = System.currentTimeMillis() - writeStart
            writtenCount += 4L + enc.cipherLength
            encryptedDoneBytes = minOf(totalBytes, encryptedDoneBytes + enc.plainLength)
            val now = System.currentTimeMillis()
            val label = if (writeElapsed >= 2000L) "写盘偏慢(${writeElapsed}ms)·$currentFileName" else currentFileName
            if (lastEmitAt == 0L || now - lastEmitAt >= 80L || encryptedDoneBytes >= totalBytes || writeElapsed >= 2000L) {
                lastEmitAt = now
                onProgress(maxOf(encryptedDoneBytes, doneBytes.coerceAtMost(totalBytes)), totalBytes, label)
            }
            enc.cipherBytes.fill(0)
        }

        fun flushChunk(finalChunk: Boolean) {
            if (currentPos <= 0) return
            if (chunkIndex > 0xffffffffL) throw IOException("SGCM0004 数据块数量超出限制")
            val plain = currentPlain
            val plainLen = currentPos
            val idx = chunkIndex++
            currentPlain = if (finalChunk) ByteArray(0) else ByteArray(chunkSize)
            currentPos = 0

            // Per-job window plus process-wide permits bound both memory and CPU concurrency.
            while (inFlight.size >= threads) {
                checkCancelled(isCancelled)
                drainOne()
            }
            inFlight.addLast(StegoComputeScheduler.submit(Callable {
                try {
                    encryptChunk(plain, plainLen, idx, key, ivCopy, Cipher.getInstance("AES/GCM/NoPadding"))
                } finally {
                    plain.fill(0)
                }
            }))
        }

        fun appendBytes(src: ByteArray, offset: Int, length: Int, fileBytesDelta: Long) {
            var pos = offset
            var left = length
            while (left > 0) {
                checkCancelled(isCancelled)
                val space = chunkSize - currentPos
                val take = minOf(left, space)
                System.arraycopy(src, pos, currentPlain, currentPos, take)
                currentPos += take
                pos += take
                left -= take
                if (currentPos == chunkSize) {
                    flushChunk(finalChunk = false)
                }
            }
            if (fileBytesDelta > 0L) {
                doneBytes += fileBytesDelta
                val now = System.currentTimeMillis()
                if (lastEmitAt == 0L || now - lastEmitAt >= 80L || doneBytes >= totalBytes) {
                    lastEmitAt = now
                    onProgress(doneBytes, totalBytes, currentFileName)
                }
            }
        }

        fun putIntToChunk(v: Int) {
            val b = byteArrayOf(
                (v ushr 24).toByte(),
                (v ushr 16).toByte(),
                (v ushr 8).toByte(),
                v.toByte()
            )
            appendBytes(b, 0, 4, 0L)
        }

        fun putLongToChunk(v: Long) {
            longBuf[0] = (v ushr 56).toByte()
            longBuf[1] = (v ushr 48).toByte()
            longBuf[2] = (v ushr 40).toByte()
            longBuf[3] = (v ushr 32).toByte()
            longBuf[4] = (v ushr 24).toByte()
            longBuf[5] = (v ushr 16).toByte()
            longBuf[6] = (v ushr 8).toByte()
            longBuf[7] = v.toByte()
            appendBytes(longBuf, 0, 8, 0L)
        }

        val readBuf = ByteArray(minOf(4 * 1024 * 1024, chunkSize))
        try {
            // SG4F 内部清单头：MAGIC(4) + fileCount(4)
            appendBytes(INNER_MAGIC, 0, INNER_MAGIC.size, 0L)
            putIntToChunk(hiddenFiles.size)

            for (file in hiddenFiles) {
                checkCancelled(isCancelled)
                currentFileName = file.name
                val nameBytes = file.name.toByteArray(Charsets.UTF_8)
                putIntToChunk(nameBytes.size)
                appendBytes(nameBytes, 0, nameBytes.size, 0L)
                val declaredFileLength = file.length()
                putLongToChunk(declaredFileLength)
                var actualFileLength = 0L
                FileInputStream(file).use { input ->
                    while (true) {
                        checkCancelled(isCancelled)
                        val n = input.read(readBuf)
                        if (n < 0) break
                        if (n > 0) {
                            appendBytes(readBuf, 0, n, n.toLong())
                            actualFileLength = Math.addExact(actualFileLength, n.toLong())
                        }
                    }
                }
                if (actualFileLength != declaredFileLength || file.length() != declaredFileLength) {
                    throw IOException("隐藏源文件在读取期间发生变化：${file.name}")
                }
            }
            flushChunk(finalChunk = true)
            while (inFlight.isNotEmpty()) {
                checkCancelled(isCancelled)
                drainOne()
            }
            // 0 长度记录表示密文块结束
            writeInt(target, 0)
            writtenCount += 4L
            target.flush()
            return writtenCount
        } catch (t: Throwable) {
            inFlight.forEach { it.cancel(true) }
            throw t
        } finally {
            currentPlain.fill(0)
            readBuf.fill(0)
            ivCopy.fill(0)
        }
    }

    /**
     * 解密并直接解包 SGCM0004 数据流到 [outputDir]。
     * 调用方需定位到 [MAGIC] 之后的字节（即 chunkSize 字段起始处）。
     */
    fun decryptAndUnpack(
        input: InputStream,
        expectedBodyBytes: Long,
        outputDir: File,
        key: SecretKeySpec,
        baseIv: ByteArray,
        formatLabel: String,
        isCancelled: () -> Boolean,
        onProgress: (doneBytes: Long, totalBytes: Long, currentName: String) -> Unit
    ): List<Pair<File, String>> {
        require(baseIv.size == 12) { "AES-GCM nonce长度错误" }
        if (!outputDir.exists() && !outputDir.mkdirs()) throw IOException("无法创建 $formatLabel 提取目录")
        val ivCopy = baseIv.copyOf()
        var consumedBodyBytes = 0L
        val countedInput = object : FilterInputStream(input) {
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) consumedBodyBytes++
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count > 0) consumedBodyBytes += count.toLong()
                return count
            }
        }
        val dataIn = DataInputStream(countedInput)
        val chunkSize = try {
            dataIn.readInt()
        } catch (e: EOFException) {
            throw IOException("SGCM0004 分块头意外结束", e)
        }
        if (chunkSize <= 0 || chunkSize > MAX_ALLOWED_CHUNK) {
            throw IOException("SGCM0004 分块大小无效：$chunkSize")
        }

        val config = autoConfig()
        val threads = config.threads.coerceIn(1, 4)
        // Cipher instances are chunk-local so shared worker threads never retain task keys.

        val inFlight = ArrayDeque<Future<ByteArray>>()
        var nextIndex = 0L
        var eofReached = false

        fun readNextEncrypted(): Boolean {
            if (eofReached) return false
            val plainLength = try {
                dataIn.readInt()
            } catch (e: EOFException) {
                throw IOException("SGCM0004 密文块提前结束", e)
            }
            if (plainLength == 0) {
                eofReached = true
                return false
            }
            if (plainLength < 0 || plainLength > chunkSize) {
                throw IOException("SGCM0004 数据块长度无效：$plainLength")
            }
            val encBytes = ByteArray(plainLength + GCM_TAG_BYTES)
            dataIn.readFully(encBytes)
            val idx = nextIndex++
            inFlight.addLast(StegoComputeScheduler.submit(Callable {
                try {
                    decryptChunk(encBytes, plainLength, idx, key, ivCopy, Cipher.getInstance("AES/GCM/NoPadding"))
                } finally {
                    encBytes.fill(0)
                }
            }))
            return true
        }

        var currentPlain = ByteArray(0)
        var pos = 0

        fun ensurePlain(): Boolean {
            while (pos >= currentPlain.size) {
                currentPlain.fill(0)
                currentPlain = ByteArray(0)
                pos = 0
                while (!eofReached && inFlight.size < threads) {
                    if (!readNextEncrypted()) break
                }
                if (inFlight.isEmpty()) return false
                val future = inFlight.removeFirst()
                currentPlain = try {
                    future.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("SGCM0004 解密等待已中断")
                } catch (e: java.util.concurrent.ExecutionException) {
                    propagateWorkerFailure("SGCM0004 并行解密失败", e.cause ?: e)
                } catch (e: CancellationException) {
                    throw e
                }
            }
            return true
        }

        fun readExact(dst: ByteArray, length: Int) {
            var offset = 0
            while (offset < length) {
                checkCancelled(isCancelled)
                if (!ensurePlain()) throw EOFException("SGCM0004 明文流提前结束")
                val take = minOf(length - offset, currentPlain.size - pos)
                System.arraycopy(currentPlain, pos, dst, offset, take)
                pos += take
                offset += take
            }
        }

        val intBuf = ByteArray(4)
        val longBuf = ByteArray(8)
        fun readIntBE(): Int {
            readExact(intBuf, 4)
            return ((intBuf[0].toInt() and 0xff) shl 24) or
                ((intBuf[1].toInt() and 0xff) shl 16) or
                ((intBuf[2].toInt() and 0xff) shl 8) or
                (intBuf[3].toInt() and 0xff)
        }
        fun readLongBE(): Long {
            readExact(longBuf, 8)
            var r = 0L
            for (i in 0 until 8) r = (r shl 8) or (longBuf[i].toLong() and 0xffL)
            return r
        }

        val results = mutableListOf<Pair<File, String>>()
        val reserved = mutableSetOf<String>()
        var totalWritten = 0L
        var lastEmitAt = 0L
        val totalEstimate = expectedBodyBytes.coerceAtLeast(1L)

        try {
            val magic = ByteArray(4)
            readExact(magic, 4)
            if (!magic.contentEquals(INNER_MAGIC)) throw IOException("SGCM0004 内部打包格式损坏")
            val fileCount = readIntBE()
            if (fileCount <= 0 || fileCount > 100_000) throw IOException("SGCM0004 文件数量异常：$fileCount")

            for (i in 1..fileCount) {
                checkCancelled(isCancelled)
                val nameLen = readIntBE()
                if (nameLen <= 0 || nameLen > 4096) throw IOException("SGCM0004 文件名长度异常")
                val nameBytes = ByteArray(nameLen)
                readExact(nameBytes, nameLen)
                val rawName = String(nameBytes, Charsets.UTF_8)
                    .substringAfterLast('/').substringAfterLast('\\')
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val safeName = ArchiveSafetyPolicy.reserveUniqueName(rawName.ifBlank { "extracted_file_$i" }, reserved)
                val fileSize = readLongBE()
                if (fileSize < 0L) throw IOException("SGCM0004 文件大小异常：$safeName")
                ArchiveSafetyPolicy.validateDeclaredSize(fileSize, "$formatLabel 隐藏文件 $safeName")

                val target = File(outputDir, "entry_${i}_$safeName")
                var remaining = fileSize
                BufferedOutputStream(FileOutputStream(target), 4 * 1024 * 1024).use { output ->
                    while (remaining > 0L) {
                        checkCancelled(isCancelled)
                        if (!ensurePlain()) throw EOFException("SGCM0004 隐藏文件提前结束：$safeName")
                        val take = minOf(remaining, (currentPlain.size - pos).toLong()).toInt()
                        ArchiveSafetyPolicy.validateIncomingBytes(fileSize - remaining, totalWritten, take)
                        output.write(currentPlain, pos, take)
                        pos += take
                        remaining -= take.toLong()
                        totalWritten = TaskByteMath.add(totalWritten, take.toLong())
                        val now = System.currentTimeMillis()
                        if (lastEmitAt == 0L || now - lastEmitAt >= 80L || remaining == 0L) {
                            lastEmitAt = now
                            onProgress(totalWritten, totalEstimate, safeName)
                        }
                    }
                }
                results += target to safeName
            }
            // The declared file table must consume the complete authenticated plaintext
            // stream. This is a constant-time boundary check: it does not reread or hash
            // the payload and therefore does not reduce the direct-write fast path.
            if (pos < currentPlain.size || ensurePlain()) {
                throw IOException("SGCM0004 文件清单后存在未声明数据")
            }
            if (consumedBodyBytes != expectedBodyBytes) {
                throw IOException("SGCM0004 负载长度与结束标记不匹配")
            }
            if (results.isEmpty()) throw IOException("$formatLabel 隐藏数据中没有可提取文件")
            return results
        } catch (t: Throwable) {
            inFlight.forEach { it.cancel(true) }
            throw t
        } finally {
            currentPlain.fill(0)
            ivCopy.fill(0)
        }
    }

    private fun propagateWorkerFailure(message: String, cause: Throwable): Nothing = when (cause) {
        is CancellationException -> throw cause
        is IOException -> throw cause
        is InterruptedException -> {
            Thread.currentThread().interrupt()
            throw CancellationException("$message：工作线程已中断")
        }
        is RuntimeException -> throw cause
        else -> throw IOException("$message：${cause.message}", cause)
    }

    private data class EncryptedChunk(val plainLength: Int, val cipherBytes: ByteArray, val cipherLength: Int)

    private fun encryptChunk(
        plain: ByteArray,
        plainLength: Int,
        index: Long,
        key: SecretKeySpec,
        baseIv: ByteArray,
        cipher: Cipher
    ): EncryptedChunk {
        val nonce = makeNonce(baseIv, index)
        val aad = makeAad(index, plainLength)
        return try {
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val out = ByteArray(plainLength + GCM_TAG_BYTES)
            val outLen = cipher.doFinal(plain, 0, plainLength, out, 0)
            EncryptedChunk(plainLength, out, outLen)
        } finally {
            nonce.fill(0)
            aad.fill(0)
        }
    }

    private fun decryptChunk(
        encrypted: ByteArray,
        plainLength: Int,
        index: Long,
        key: SecretKeySpec,
        baseIv: ByteArray,
        cipher: Cipher
    ): ByteArray {
        val nonce = makeNonce(baseIv, index)
        val aad = makeAad(index, plainLength)
        return try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val out = cipher.doFinal(encrypted)
            if (out.size != plainLength) throw IOException("SGCM0004 解密块长度不匹配")
            out
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("SGCM0004 第 ${index + 1} 块认证失败，密码错误或文件已损坏", e)
        } finally {
            nonce.fill(0)
            aad.fill(0)
        }
    }

    private fun makeNonce(baseIv: ByteArray, index: Long): ByteArray {
        val nonce = baseIv.copyOf()
        val baseCounter = ((nonce[8].toInt() and 0xff) shl 24) or
            ((nonce[9].toInt() and 0xff) shl 16) or
            ((nonce[10].toInt() and 0xff) shl 8) or
            (nonce[11].toInt() and 0xff)
        val mixed = baseCounter xor index.toInt()
        nonce[8] = (mixed ushr 24).toByte()
        nonce[9] = (mixed ushr 16).toByte()
        nonce[10] = (mixed ushr 8).toByte()
        nonce[11] = mixed.toByte()
        return nonce
    }

    private fun makeAad(index: Long, plainLength: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x53474334) // "SGC4"
            .putInt(index.toInt())
            .putInt(plainLength)
            .array()

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("SGCM0004 任务已取消")
        }
    }
}
