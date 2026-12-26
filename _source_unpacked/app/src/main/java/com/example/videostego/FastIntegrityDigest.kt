package com.example.videostego

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * 大文件快速完整性摘要：
 * - 普通文件 <= 32 MiB：全量 SHA-256；更大文件：长度 + 首/中/尾各 2 MiB 采样 SHA-256。
 * - URI <= 32 MiB：重新打开内容流进行两遍全量 SHA-256；更大 URI 使用文件描述符做两遍有界采样。
 * 两种大文件路径均使用固定大小缓冲区，避免为数 GB 内容分配大数组或进行二次全盘读取。
 * 注：加密载荷本身的机密性与防篡改由 SGCM0002/0003 逐块 AES-GCM 认证标签保证。
 */
internal object FastIntegrityDigest {
    private const val FULL_HASH_THRESHOLD_BYTES = 32L * 1024L * 1024L
    private const val SAMPLE_WINDOW_BYTES = 2 * 1024 * 1024

    fun computeFileDigestHex(file: File, isCancelled: () -> Boolean = { false }): String {
        val initial = FileContentSnapshot.capture(file)
        val len = initial.size
        if (len <= FULL_HASH_THRESHOLD_BYTES) {
            return Sha256Calculator.calculate(file, isCancelled = isCancelled).hex
        }
        val digest = MessageDigest.getInstance("SHA-256")
        updateLengthHeader(digest, len)
        val buffer = ByteArray(SAMPLE_WINDOW_BYTES)
        try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() != len) throw java.io.IOException("文件在校验前发生变化：${file.name}")
                for (offset in sampleOffsets(len)) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        throw java.util.concurrent.CancellationException("完整性校验已取消")
                    }
                    raf.seek(offset)
                    val toRead = minOf(SAMPLE_WINDOW_BYTES.toLong(), len - offset).toInt()
                    var readTotal = 0
                    while (readTotal < toRead) {
                        if (isCancelled() || Thread.currentThread().isInterrupted) {
                            throw java.util.concurrent.CancellationException("完整性校验已取消")
                        }
                        val n = raf.read(buffer, readTotal, toRead - readTotal)
                        if (n < 0) throw java.io.IOException("文件在校验过程中被截断：${file.name}")
                        if (n == 0) continue
                        readTotal += n
                    }
                    digest.update(buffer, 0, readTotal)
                }
                if (raf.length() != len || !initial.matches(FileContentSnapshot.capture(file))) {
                    throw java.io.IOException("文件在校验过程中发生变化：${file.name}")
                }
            }
            val result = digest.digest()
            try {
                return result.toLowerHex()
            } finally {
                result.fill(0)
            }
        } finally {
            buffer.fill(0)
            digest.reset()
        }
    }

    fun matchesUriDigest(
        context: Context,
        uri: Uri,
        expectedLength: Long,
        expectedHex: String,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (expectedLength <= FULL_HASH_THRESHOLD_BYTES) {
            return matchesStreamFull(context, uri, expectedLength, expectedHex, isCancelled)
        }
        val pfdResult = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val actualLen = pfd.statSize
                if (actualLen >= 0L && actualLen != expectedLength) return@use false
                val digest = MessageDigest.getInstance("SHA-256")
                val confirmationDigest = MessageDigest.getInstance("SHA-256")
                updateLengthHeader(digest, expectedLength)
                updateLengthHeader(confirmationDigest, expectedLength)
                val channel = FileInputStream(pfd.fileDescriptor).channel
                val channelSize = channel.size()
                if (channelSize != expectedLength) return@use false
                val buf = ByteBuffer.allocate(SAMPLE_WINDOW_BYTES)
                try {
                    // Two bounded passes detect sampled content changing during provider-backed
                    // verification, including same-length edits that statSize cannot reveal.
                    repeat(2) { pass ->
                        val targetDigest = if (pass == 0) digest else confirmationDigest
                        for (offset in sampleOffsets(expectedLength)) {
                            if (isCancelled() || Thread.currentThread().isInterrupted) {
                                throw java.util.concurrent.CancellationException("校验已取消")
                            }
                            channel.position(offset)
                            val toRead = minOf(SAMPLE_WINDOW_BYTES.toLong(), expectedLength - offset).toInt()
                            buf.clear()
                            buf.limit(toRead)
                            while (buf.hasRemaining()) {
                                if (isCancelled() || Thread.currentThread().isInterrupted) {
                                    throw java.util.concurrent.CancellationException("校验已取消")
                                }
                                val n = channel.read(buf)
                                if (n < 0) return@use false
                                if (n == 0) continue
                            }
                            buf.flip()
                            if (buf.remaining() != toRead) return@use false
                            targetDigest.update(buf)
                        }
                        if (channel.size() != expectedLength ||
                            (pfd.statSize >= 0L && pfd.statSize != expectedLength)
                        ) return@use false
                    }
                    val firstResult = digest.digest()
                    val confirmationResult = confirmationDigest.digest()
                    try {
                        firstResult.contentEquals(confirmationResult) &&
                            firstResult.toLowerHex().equals(expectedHex, ignoreCase = true)
                    } finally {
                        firstResult.fill(0)
                        confirmationResult.fill(0)
                    }
                } finally {
                    if (buf.hasArray()) buf.array().fill(0)
                    digest.reset()
                    confirmationDigest.reset()
                }
            }
        }
        pfdResult.exceptionOrNull()?.let { if (it is java.util.concurrent.CancellationException) throw it }
        val pfdMatched = pfdResult.getOrNull()
        if (pfdMatched != null) return pfdMatched
        return false
    }

    private fun matchesStreamFull(
        context: Context,
        uri: Uri,
        expectedLength: Long,
        expectedHex: String,
        isCancelled: () -> Boolean
    ): Boolean {
        var firstPassDigest: ByteArray? = null
        val buffer = ByteArray(1024 * 1024)
        try {
            // Re-open provider-backed content for a second bounded-memory pass. This catches
            // same-length changes from mutable/cloud document providers that cannot expose a
            // stable file descriptor or reliable modification timestamp.
            repeat(2) { pass ->
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    throw java.util.concurrent.CancellationException("校验已取消")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                try {
                    val input = context.contentResolver.openInputStream(uri) ?: return false
                    input.use { stream ->
                        while (true) {
                            if (isCancelled() || Thread.currentThread().isInterrupted) {
                                throw java.util.concurrent.CancellationException("校验已取消")
                            }
                            val n = stream.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            digest.update(buffer, 0, n)
                            count = if (Long.MAX_VALUE - count < n.toLong()) Long.MAX_VALUE else count + n.toLong()
                        }
                    }
                    if (count != expectedLength) return false
                    val result = digest.digest()
                    try {
                        if (!result.toLowerHex().equals(expectedHex, ignoreCase = true)) return false
                        if (pass == 0) {
                            firstPassDigest = result.copyOf()
                        } else {
                            val first = firstPassDigest ?: return false
                            if (!first.contentEquals(result)) return false
                        }
                    } finally {
                        result.fill(0)
                    }
                } finally {
                    digest.reset()
                    buffer.fill(0)
                }
            }
            return firstPassDigest != null
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            firstPassDigest?.fill(0)
            buffer.fill(0)
        }
    }

    internal fun sampleOffsets(length: Long): LongArray {
        if (length <= SAMPLE_WINDOW_BYTES) return longArrayOf(0L)
        val mid = ((length / 2L) - (SAMPLE_WINDOW_BYTES / 2L)).coerceAtLeast(0L)
        val tail = (length - SAMPLE_WINDOW_BYTES).coerceAtLeast(0L)
        return longArrayOf(0L, mid, tail)
    }

    private fun updateLengthHeader(digest: MessageDigest, length: Long) {
        val lenBytes = ByteBuffer.allocate(8).putLong(length).array()
        try {
            digest.update(lenBytes)
        } finally {
            lenBytes.fill(0)
        }
    }

    private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
        val alphabet = "0123456789abcdef"
        for (byte in this@toLowerHex) {
            val value = byte.toInt() and 0xff
            append(alphabet[value ushr 4])
            append(alphabet[value and 0x0f])
        }
    }
}
