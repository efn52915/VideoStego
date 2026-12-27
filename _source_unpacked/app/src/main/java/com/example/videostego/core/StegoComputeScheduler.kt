package com.example.videostego.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide bounded CPU scheduler shared by concurrent hide/extract jobs.
 * Per-job pipelines may request up to four chunks, but all jobs together can
 * hold at most four submitted/running chunks, preventing thread and heap spikes.
 */
internal object StegoComputeScheduler {
    private const val MAX_GLOBAL_CHUNKS = 4
    private val permits = Semaphore(MAX_GLOBAL_CHUNKS, true)
    private val outstanding = AtomicInteger(0)
    private val completed = AtomicInteger(0)
    private val threadIds = AtomicInteger(0)
    private val executor = ThreadPoolExecutor(
        MAX_GLOBAL_CHUNKS,
        MAX_GLOBAL_CHUNKS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_GLOBAL_CHUNKS),
        ThreadFactory { task ->
            Thread(task, "stego-compute-${threadIds.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(false) }

    data class Snapshot(val activeOrQueuedChunks: Int, val completedChunks: Int, val globalLimit: Int)

    fun snapshot(): Snapshot = Snapshot(
        outstanding.get().coerceAtLeast(0), completed.get().coerceAtLeast(0), MAX_GLOBAL_CHUNKS
    )

    fun <T> submit(task: Callable<T>): Future<T> {
        try {
            permits.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.util.concurrent.CancellationException("等待隐写计算资源时已取消")
        }
        outstanding.incrementAndGet()
        val future = object : FutureTask<T>(task) {
            override fun done() {
                outstanding.decrementAndGet()
                if (!isCancelled) completed.incrementAndGet()
                permits.release()
            }
        }
        try {
            executor.execute(future)
        } catch (e: RejectedExecutionException) {
            future.cancel(false) // done() releases the acquired permit exactly once.
            throw e
        }
        return future
    }
}
