package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Bounded-memory stream transfer shared by filesystem and SAF adapters. */
internal object StorageStreamTransfer {
    data class Result(val bytesCopied: Long, val sha256: ByteArray)

    fun copy(
        input: InputStream,
        output: OutputStream,
        expectedLength: Long? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> },
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
        calculateSha256: Boolean = true
    ): Result {
        require(expectedLength == null || expectedLength >= 0L) { "expectedLength must be non-negative" }
        require(bufferSize in MIN_BUFFER_SIZE..MAX_BUFFER_SIZE) { "bufferSize out of range" }
        // Hashing is optional for pure copy paths. Callers that verify a destination by
        // reading it back, or already calculated the expected digest, must not hash every
        // copied byte a second time without consuming the result.
        val digest = if (calculateSha256) MessageDigest.getInstance("SHA-256") else null
        val buffer = ByteArray(bufferSize)
        var copied = 0L
        var lastReported = 0L
        try {
            while (true) {
                if (isCancelled()) throw CancellationException("文件传输已取消")
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                output.write(buffer, 0, count)
                digest?.update(buffer, 0, count)
                copied = Math.addExact(copied, count.toLong())
                if (copied - lastReported >= PROGRESS_INTERVAL || expectedLength == copied) {
                    lastReported = copied
                    onProgress(copied, expectedLength)
                }
            }
            if (isCancelled()) throw CancellationException("文件传输已取消")
            if (expectedLength != null && copied != expectedLength) {
                throw java.io.IOException("传输长度不一致：$copied/$expectedLength")
            }
            output.flush()
            if (lastReported != copied) onProgress(copied, expectedLength)
            return Result(copied, digest?.digest() ?: ByteArray(0))
        } finally {
            buffer.fill(0)
        }
    }

    fun copyFileZeroCopy(
        source: File,
        target: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
        calculateSha256: Boolean = false
    ): Result {
        if (calculateSha256) {
            val total = source.length().coerceAtLeast(0L)
            return FileInputStream(source).use { input ->
                FileOutputStream(target).use { output ->
                    val result = copy(
                        input = input,
                        output = output,
                        expectedLength = total,
                        isCancelled = isCancelled,
                        onProgress = { copied, len -> onProgress(copied, len ?: total) },
                        calculateSha256 = true
                    )
                    // A successful stream/hash is not enough for a durable staging file:
                    // force its contents before the caller independently reads it back.
                    output.fd.sync()
                    result
                }
            }
        }
        val total = source.length().coerceAtLeast(0L)
        var position = 0L
        var lastReported = 0L
        FileInputStream(source).channel.use { srcChannel ->
            FileOutputStream(target).channel.use { dstChannel ->
                while (position < total) {
                    if (isCancelled()) throw CancellationException("文件传输已取消")
                    val remaining = total - position
                    val chunk = minOf(ZERO_COPY_CHUNK_BYTES, remaining)
                    val transferred = srcChannel.transferTo(position, chunk, dstChannel)
                    if (transferred <= 0L) break
                    position = Math.addExact(position, transferred)
                    if (position - lastReported >= PROGRESS_INTERVAL || position == total) {
                        lastReported = position
                        onProgress(position, total)
                    }
                }
                if (isCancelled()) throw CancellationException("文件传输已取消")
                if (position != total) {
                    throw java.io.IOException("零拷贝传输长度不一致：$position/$total")
                }
                dstChannel.force(false)
            }
        }
        if (lastReported != position || total == 0L) onProgress(position, total)
        return Result(position, ByteArray(0))
    }

    private const val ZERO_COPY_CHUNK_BYTES = 8L * 1024L * 1024L
    private const val DEFAULT_BUFFER_SIZE = 256 * 1024
    private const val MIN_BUFFER_SIZE = 8 * 1024
    private const val MAX_BUFFER_SIZE = 4 * 1024 * 1024
    private const val PROGRESS_INTERVAL = 4L * 1024L * 1024L
}
