package com.example.videostego.archive

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Bounded read-ahead for large archive entries. Disk reads can overlap codec/output work. */
internal object ArchiveReadPipeline {
    // One pipeline at a time bounds the extra three-buffer working set even when old
    // WorkManager tasks overlap a foreground archive operation. Waiting is interruptible.
    private val pipelinePermit = Semaphore(1, true)
    private sealed interface Message {
        data class Data(val buffer: ByteArray, val count: Int) : Message
        data class Failed(val error: Throwable) : Message
        data object End : Message
    }

    @Throws(IOException::class, InterruptedException::class)
    fun copy(
        file: File,
        bufferBytes: Int,
        checkCancelled: () -> Unit,
        write: (ByteArray, Int) -> Unit
    ): Long {
        val active = AtomicReference<InputStream?>()
        return copyFrom(bufferBytes, checkCancelled, write, { active.getAndSet(null)?.close() }, true) {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).also(active::set)
        }
    }

    /** Owns and closes [input]; suitable for decrypt/decompress streams as well as files. */
    @Throws(IOException::class, InterruptedException::class)
    fun copy(
        input: InputStream,
        bufferBytes: Int,
        checkCancelled: () -> Unit,
        write: (ByteArray, Int) -> Unit
    ): Long {
        val active = AtomicReference<InputStream?>(input)
        return copyFrom(bufferBytes, checkCancelled, write, { active.getAndSet(null)?.close() }, true) {
            input.also(active::set)
        }
    }

    /** Reads only the current archive entry and leaves the parent archive stream open on success. */
    @Throws(IOException::class, InterruptedException::class)
    fun copyCurrentEntry(
        input: InputStream,
        bufferBytes: Int,
        checkCancelled: () -> Unit,
        write: (ByteArray, Int) -> Unit
    ): Long {
        val active = AtomicReference<InputStream?>(input)
        return copyFrom(bufferBytes, checkCancelled, write, { active.getAndSet(null)?.close() }, false) {
            input.also(active::set)
        }
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun copyFrom(
        bufferBytes: Int,
        checkCancelled: () -> Unit,
        write: (ByteArray, Int) -> Unit,
        closeInput: () -> Unit,
        closeInputOnSuccess: Boolean,
        openInput: () -> InputStream
    ): Long {
        val permitTransferred = AtomicBoolean(false)
        try {
            // Cancellation may be signalled by the task token without interrupting
            // this thread. Do not wait indefinitely behind another pipeline.
            while (true) {
                checkCancelled()
                if (pipelinePermit.tryAcquire(100, TimeUnit.MILLISECONDS)) break
            }
        } catch (error: Throwable) {
            // InputStream overloads transfer ownership before acquiring the permit.
            runCatching(closeInput)
            throw error
        }
        try {
            return copyWithPermit(
                bufferBytes, checkCancelled, write, closeInput, closeInputOnSuccess, openInput,
                permitTransferred
            )
        } finally {
            // If a broken InputStream ignores both close() and interruption, its producer
            // may outlive the bounded join below. Keep the single-pipeline memory permit
            // owned by that producer until it really exits; otherwise repeated cancellations
            // could accumulate daemon threads and three-buffer heaps without a bound.
            if (!permitTransferred.get()) pipelinePermit.release()
        }
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun copyWithPermit(
        bufferBytes: Int,
        checkCancelled: () -> Unit,
        write: (ByteArray, Int) -> Unit,
        closeInput: () -> Unit,
        closeInputOnSuccess: Boolean,
        openInput: () -> InputStream,
        permitTransferred: AtomicBoolean
    ): Long {
        val size = ArchiveTurboPolicy.recommendedReadAheadBufferBytes(bufferBytes, bufferBytes)
        val ready = ArrayBlockingQueue<Message>(BUFFER_COUNT)
        val reusable = ArrayBlockingQueue<ByteArray>(BUFFER_COUNT)
        val producerFailure = AtomicReference<Throwable?>()
        val producerFinished = CountDownLatch(1)
        val permitHandoffLock = Any()
        var releasePermitWhenProducerFinishes = false
        val buffers = ArrayList<ByteArray>(BUFFER_COUNT)
        repeat(BUFFER_COUNT) {
            ByteArray(size).also { buffers += it; reusable.put(it) }
        }
        val producer = Thread({
            try {
                val input = openInput()
                while (!Thread.currentThread().isInterrupted) {
                    val buffer = reusable.take()
                    val count = readChunk(input, buffer)
                    if (count < 0) {
                        reusable.offer(buffer)
                        ready.put(Message.End)
                        return@Thread
                    }
                    ready.put(Message.Data(buffer, count))
                }
            } catch (error: InterruptedException) {
                // Keep the terminal error out-of-band as well as in the queue: offer()
                // can fail when the bounded queue is full, and the consumer must still
                // distinguish an interrupted producer from an unexplained early exit.
                producerFailure.compareAndSet(null, error)
                ready.offer(Message.Failed(error))
                Thread.currentThread().interrupt()
            } catch (error: Throwable) {
                producerFailure.compareAndSet(null, error)
                runCatching { ready.put(Message.Failed(error)) }
            } finally {
                synchronized(permitHandoffLock) {
                    producerFinished.countDown()
                    if (releasePermitWhenProducerFinishes) {
                        // The producer is now the final owner of these buffers. Wipe only
                        // after it has stopped touching them, then release the global slot.
                        buffers.forEach { it.fill(0) }
                        pipelinePermit.release()
                    }
                }
            }
        }, "archive-read-ahead").apply { isDaemon = true }

        var copied = 0L
        var completed = false
        producer.start()
        try {
            while (true) {
                checkCancelled()
                val next = ready.poll(100, TimeUnit.MILLISECONDS)
                if (next == null) {
                    // A producer can terminate without delivering End (e.g. interruption).
                    // Recheck after observing termination to avoid racing its final offer.
                    if (!producer.isAlive && ready.isEmpty()) {
                        val failure = producerFailure.get()
                        when (failure) {
                            is InterruptedException -> throw failure
                            is IOException -> throw failure
                            null -> throw IOException("归档读取线程意外结束")
                            else -> throw IOException("读取归档数据失败", failure)
                        }
                    }
                    continue
                }
                when (val message = next) {
                    is Message.Data -> {
                        try {
                            checkCancelled()
                            write(message.buffer, message.count)
                            copied = Math.addExact(copied, message.count.toLong())
                        } finally {
                            reusable.offer(message.buffer)
                        }
                    }
                    is Message.Failed -> {
                        val error = message.error
                        when (error) {
                            is InterruptedException -> throw error
                            is IOException -> throw error
                            else -> throw IOException("读取归档数据失败", error)
                        }
                    }
                    Message.End -> {
                        completed = true
                        return copied
                    }
                }
            }
        } finally {
            producer.interrupt()
            if (closeInputOnSuccess || !completed) runCatching(closeInput)
            // join() is interruptible. The archive task is commonly already interrupted
            // when this finally block runs, so a raw join would throw here and replace the
            // original cancellation/error with a second InterruptedException. Drain the
            // producer with a bounded, interrupt-preserving join instead.
            joinPreservingInterrupt(producer, 1500)
            // The producer may have been inside openInput() when cancellation first
            // attempted to close the stream. Recheck after the bounded join so a late
            // opened stream cannot remain blocked in read().
            if (producer.isAlive) {
                runCatching(closeInput)
                joinPreservingInterrupt(producer, 500)
            }
            reusable.clear()
            ready.clear()
            // Plaintext buffers are wiped after the producer has stopped. If a hostile or
            // broken stream remains blocked after close+interrupt, transfer the permit and
            // buffer cleanup to the producer's finally block instead of admitting another
            // pipeline while the old three-buffer working set is still live.
            synchronized(permitHandoffLock) {
                if (producerFinished.count == 0L) {
                    buffers.forEach { it.fill(0) }
                } else {
                    releasePermitWhenProducerFinishes = true
                    permitTransferred.set(true)
                }
            }
        }
    }


    /**
     * Some wrapped archive streams may legally return zero from a non-empty bulk read.
     * Fall back to a one-byte read so producer loops always make progress or reach EOF.
     */
    internal fun readChunk(input: InputStream, buffer: ByteArray): Int {
        val count = input.read(buffer)
        if (count != 0) return count
        val single = input.read()
        if (single < 0) return -1
        buffer[0] = single.toByte()
        return 1
    }

    private fun joinPreservingInterrupt(thread: Thread, timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = Thread.interrupted()
        try {
            while (thread.isAlive) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                try {
                    val millis = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)
                    thread.join(millis)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private const val BUFFER_COUNT = 3
}
