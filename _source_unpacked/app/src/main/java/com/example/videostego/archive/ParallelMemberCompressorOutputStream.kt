package com.example.videostego.archive

import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded parallel encoder for formats that explicitly permit concatenated streams
 * (currently BZIP2 and XZ). Each input chunk becomes one complete independent member;
 * members are emitted in original byte order, so the decoded byte stream is unchanged.
 *
 * At most [parallelism] chunks are in flight. This bounds queued input, encoded output,
 * and codec working memory on mobile devices. The wrapped stream is not closed here;
 * its owner remains responsible for closing the outer file stream.
 */
internal class ParallelMemberCompressorOutputStream(
    private val target: OutputStream,
    chunkSizeBytes: Int,
    parallelism: Int,
    private val checkActive: () -> Unit,
    private val encodeMember: (ByteArray) -> ByteArray
) : OutputStream() {
    private val chunkSize = chunkSizeBytes.coerceAtLeast(MIN_CHUNK_BYTES)
    private val workerCount = parallelism.coerceIn(1, MAX_WORKERS)
    private val chunk = ByteArray(this.chunkSize)
    private val pending = ArrayDeque<Future<ByteArray>>(workerCount)
    private val executor: ExecutorService = Executors.newFixedThreadPool(workerCount, CodecThreadFactory())
    private var used = 0
    private var closed = false
    private var aborted = false

    override fun write(value: Int) {
        ensureWritable()
        chunk[used++] = value.toByte()
        if (used == chunk.size) submitChunk()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || length > bytes.size - offset) {
            throw IndexOutOfBoundsException("offset=$offset length=$length size=${bytes.size}")
        }
        ensureWritable()
        var cursor = offset
        var remaining = length
        while (remaining > 0) {
            checkActive()
            val copy = minOf(remaining, chunk.size - used)
            System.arraycopy(bytes, cursor, chunk, used, copy)
            cursor += copy
            remaining -= copy
            used += copy
            if (used == chunk.size) submitChunk()
        }
    }

    override fun flush() {
        ensureWritable()
        checkActive()
        if (used > 0) submitChunk()
        drainAll()
        target.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            // Do not encode or publish a final partial member after cancellation.
            if (Thread.currentThread().isInterrupted) {
                abortWorkers()
                return
            }
            try {
                checkActive()
            } catch (_: InterruptedException) {
                abortWorkers()
                return
            }
            if (used > 0) submitChunk()
            drainAll()
            target.flush()
            executor.shutdown()
            if (!executor.awaitTermination(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                throw IOException("归档并行编码线程未能及时退出")
            }
        } catch (error: Throwable) {
            abortWorkers()
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        } finally {
            chunk.fill(0)
        }
    }

    private fun ensureWritable() {
        check(!closed) { "归档压缩流已经关闭" }
        if (aborted) throw IOException("归档并行编码已经中止")
        checkActive()
    }

    private fun submitChunk() {
        if (used == 0) return
        checkActive()
        // Apply back-pressure before accepting another full chunk. The pending deque
        // never grows beyond the number of codec workers.
        if (pending.size >= workerCount) drainOne()
        val input = chunk.copyOf(used)
        chunk.fill(0, 0, used)
        used = 0
        try {
            pending.addLast(executor.submit<ByteArray> {
                try {
                    encodeMember(input)
                } finally {
                    input.fill(0)
                }
            })
        } catch (error: Throwable) {
            input.fill(0)
            throw IOException("无法提交归档并行编码任务", error)
        }
    }

    private fun drainAll() {
        while (pending.isNotEmpty()) {
            checkActive()
            drainOne()
        }
    }

    private fun drainOne() {
        val future = pending.removeFirst()
        val encoded = try {
            future.get()
        } catch (error: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("归档并行编码等待被中断").also { it.initCause(error) }
        } catch (error: ExecutionException) {
            val cause = error.cause ?: error
            if (cause is IOException) throw cause
            throw IOException("归档压缩成员编码失败", cause)
        }
        try {
            checkActive()
            target.write(encoded)
        } finally {
            encoded.fill(0)
        }
    }

    private fun abortWorkers() {
        if (aborted) return
        aborted = true
        pending.forEach { future ->
            val cancelled = future.cancel(true)
            // Completed futures may still retain a compressed byte array; clear it
            // immediately instead of waiting for the queue and task graph to be GC'd.
            if (!cancelled && future.isDone) runCatching { future.get().fill(0) }
        }
        pending.clear()
        executor.shutdownNow()
        chunk.fill(0)
        used = 0
    }

    private class CodecThreadFactory : ThreadFactory {
        private val sequence = AtomicInteger(1)
        override fun newThread(task: Runnable): Thread = Thread(task, "ArchiveCodec-${sequence.getAndIncrement()}").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    companion object {
        const val DEFAULT_CHUNK_BYTES = 1024 * 1024
        private const val MIN_CHUNK_BYTES = 256 * 1024
        private const val MAX_WORKERS = 2
        private const val CLOSE_TIMEOUT_SECONDS = 30L
    }
}
