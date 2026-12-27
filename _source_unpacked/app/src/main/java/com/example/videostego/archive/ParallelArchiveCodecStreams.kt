package com.example.videostego.archive

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream

/** Parallel independent-member encoders for formats whose specifications allow concatenation. */
internal object ParallelArchiveCodecStreams {
    private const val MAX_WORKERS = 2
    private const val MIN_PARALLEL_HEAP_BYTES = 256L * 1024L * 1024L

    fun bzip2(target: OutputStream, isCancelled: () -> Boolean): OutputStream {
        val workers = workerCount()
        if (workers == 1) return BZip2CompressorOutputStream(target, 1)
        return ParallelMemberCompressorOutputStream(
            target = target,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = workers,
            checkActive = { checkActive(isCancelled, "BZIP2") },
            encodeMember = { bytes ->
                val encoded = ByteArrayOutputStream(bytes.size)
                BZip2CompressorOutputStream(encoded, 1).use { it.write(bytes) }
                encoded.toByteArray()
            }
        )
    }

    fun xz(target: OutputStream, isCancelled: () -> Boolean): OutputStream {
        val workers = workerCount()
        if (workers == 1) return XZCompressorOutputStream(target, 0)
        return ParallelMemberCompressorOutputStream(
            target = target,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = workers,
            checkActive = { checkActive(isCancelled, "XZ") },
            encodeMember = { bytes ->
                val encoded = ByteArrayOutputStream(bytes.size)
                XZCompressorOutputStream(encoded, 0).use { it.write(bytes) }
                encoded.toByteArray()
            }
        )
    }

    /**
     * Two workers use a second core while keeping codec working memory bounded.
     * Devices with a small application heap or only one CPU core stay on the original
     * single-stream path to avoid memory pressure and parallel-dispatch overhead.
     */
    fun workerCount(
        availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory()
    ): Int = if (availableProcessors >= 2 && maxHeapBytes >= MIN_PARALLEL_HEAP_BYTES) MAX_WORKERS else 1

    private fun checkActive(isCancelled: () -> Boolean, codec: String) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("$codec 归档压缩已取消")
        }
    }
}
