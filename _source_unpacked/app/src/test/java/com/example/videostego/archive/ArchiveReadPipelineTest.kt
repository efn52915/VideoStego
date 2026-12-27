package com.example.videostego.archive

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveReadPipelineTest {
    @Test
    fun readAheadPreservesLargeFileBytesAndOrder() {
        val root = createTestTempDir("archive-read-ahead-")
        try {
            val source = File(root, "movie.mp4")
            val expected = Random(731).nextBytes(19 * 1024 * 1024 + 113)
            source.writeBytes(expected)
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            ArchiveReadPipeline.copy(source, 4 * 1024 * 1024, {}) { bytes, length ->
                digest.update(bytes, 0, length)
                count += length
            }
            assertEquals(expected.size.toLong(), count)
            assertTrue(MessageDigest.isEqual(
                MessageDigest.getInstance("SHA-256").digest(expected), digest.digest()
            ))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun zeroLengthBulkReadsFallBackToSingleByteReadsWithoutStalling() {
        val payload = ByteArray(8193) { ((it * 37 + 9) and 0xff).toByte() }
        val input = object : java.io.InputStream() {
            private var offset = 0
            private var zeroBulkReads = 3
            override fun read(): Int = if (offset >= payload.size) -1 else payload[offset++].toInt() and 0xff
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (zeroBulkReads > 0) {
                    zeroBulkReads--
                    return 0
                }
                if (offset >= payload.size) return -1
                val count = minOf(len, payload.size - offset)
                payload.copyInto(buffer, off, offset, offset + count)
                offset += count
                return count
            }
        }
        val output = java.io.ByteArrayOutputStream()
        val copied = ArchiveReadPipeline.copy(input, 256 * 1024, {}) { bytes, count ->
            output.write(bytes, 0, count)
        }
        assertEquals(payload.size.toLong(), copied)
        assertTrue(payload.contentEquals(output.toByteArray()))
    }

    @Test
    fun producerInterruptionDoesNotLeaveConsumerWaiting() {
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw InterruptedException("producer interrupted")
            override fun read(bytes: ByteArray, off: Int, len: Int): Int =
                throw InterruptedException("producer interrupted")
        }
        val failure = runCatching {
            ArchiveReadPipeline.copy(input, 256 * 1024, {}) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(failure is InterruptedException)
    }

    @Test
    fun cancellationWhileWaitingForMemoryPermitClosesOwnedInput() {
        val producerStarted = CountDownLatch(1)
        val releaseProducer = CountDownLatch(1)
        val firstInput = object : java.io.InputStream() {
            override fun read(): Int {
                producerStarted.countDown()
                releaseProducer.await()
                return -1
            }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                producerStarted.countDown()
                releaseProducer.await()
                return -1
            }
        }
        val firstFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val first = Thread {
            runCatching { ArchiveReadPipeline.copy(firstInput, 256 * 1024, {}) { _, _ -> } }
                .exceptionOrNull()?.let(firstFailure::set)
        }
        first.start()
        assertTrue("first pipeline should acquire the global permit", producerStarted.await(3, TimeUnit.SECONDS))

        val closeCount = AtomicInteger()
        val secondInput = object : java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun close() { closeCount.incrementAndGet(); super.close() }
        }
        val callStarted = CountDownLatch(1)
        val secondFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val second = Thread {
            callStarted.countDown()
            runCatching { ArchiveReadPipeline.copy(secondInput, 256 * 1024, {}) { _, _ -> } }
                .exceptionOrNull()?.let(secondFailure::set)
        }
        second.start()
        assertTrue(callStarted.await(3, TimeUnit.SECONDS))
        Thread.sleep(100)
        second.interrupt()
        second.join(3000)
        releaseProducer.countDown()
        first.join(3000)

        assertTrue("second pipeline should stop while waiting", !second.isAlive)
        assertTrue(secondFailure.get() is InterruptedException)
        assertEquals("ownership transfers before waiting for the permit", 1, closeCount.get())
        assertTrue("first pipeline should finish after its input is released", !first.isAlive)
        assertEquals(null, firstFailure.get())
    }

    @Test
    fun cancellationStopsReadAhead() {
        val root = createTestTempDir("archive-read-ahead-cancel-")
        try {
            val source = File(root, "large.bin")
            source.writeBytes(Random(19).nextBytes(12 * 1024 * 1024))
            var calls = 0
            val result = runCatching {
                ArchiveReadPipeline.copy(source, 1024 * 1024, { if (++calls > 1) throw InterruptedException("cancel") }) { _, _ -> }
            }
            assertTrue(result.exceptionOrNull() is InterruptedException)
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun currentEntryCopyLeavesParentArchiveStreamOpen() {
        val first = Random(11).nextBytes(4 * 1024 * 1024 + 5)
        val second = Random(12).nextBytes(97)
        val stream = object : java.io.InputStream() {
            private var segment = 0
            private var offset = 0
            var closed = false
                private set
            fun nextEntry() { segment++; offset = 0 }
            private fun current(): ByteArray? = when (segment) { 0 -> first; 1 -> second; else -> null }
            override fun read(): Int {
                val bytes = current() ?: return -1
                if (offset >= bytes.size) return -1
                return bytes[offset++].toInt() and 0xff
            }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                val bytes = current() ?: return -1
                if (offset >= bytes.size) return -1
                val count = minOf(len, bytes.size - offset)
                bytes.copyInto(buffer, off, offset, offset + count)
                offset += count
                return count
            }
            override fun close() { closed = true }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        ArchiveReadPipeline.copyCurrentEntry(stream, 1024 * 1024, {}) { bytes, length -> digest.update(bytes, 0, length) }
        assertTrue(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(first), digest.digest()))
        assertTrue(!stream.closed)
        stream.nextEntry()
        assertEquals(second.size, stream.read(ByteArray(second.size)))

        var abortedStreamClosed = false
        val abortedStream = object : java.io.ByteArrayInputStream(first) {
            override fun close() { abortedStreamClosed = true; super.close() }
        }
        val failed = runCatching {
            ArchiveReadPipeline.copyCurrentEntry(abortedStream, 1024 * 1024, {}) { _, _ ->
                throw IllegalStateException("destination write failed")
            }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertTrue("failed current-entry copy must close the parent stream to unblock its reader", abortedStreamClosed)
    }

    @Test
    fun interruptedConsumerKeepsOriginalCancellationAndRestoresInterruptFlag() {
        val payload = Random(1201).nextBytes(4 * 1024 * 1024)
        val thread = Thread.currentThread()
        val result = runCatching {
            ArchiveReadPipeline.copyCurrentEntry(java.io.ByteArrayInputStream(payload), 1024 * 1024, {}) { _, _ ->
                thread.interrupt()
                throw InterruptedException("original task cancellation")
            }
        }
        assertTrue(result.exceptionOrNull() is InterruptedException)
        assertEquals("original task cancellation", result.exceptionOrNull()?.message)
        assertTrue("interrupt status must be restored after bounded producer cleanup", thread.isInterrupted)
        Thread.interrupted()
    }

    @Test
    fun suppliedStreamIsClosedExactlyOnce() {
        val payload = Random(57).nextBytes(3 * 1024 * 1024 + 7)
        var closeCount = 0
        val input = object : java.io.ByteArrayInputStream(payload) {
            override fun close() {
                closeCount++
                super.close()
            }
        }
        var total = 0L
        ArchiveReadPipeline.copy(input, 1024 * 1024, {}) { _, length -> total += length }
        assertEquals(payload.size.toLong(), total)
        assertEquals(1, closeCount)
    }

    @Test
    fun streamOverloadPreservesBytesAndPropagatesConsumerFailure() {
        val payload = Random(991).nextBytes(5 * 1024 * 1024 + 29)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        ArchiveReadPipeline.copy(java.io.ByteArrayInputStream(payload), 1024 * 1024, {}) { bytes, length ->
            digest.update(bytes, 0, length)
            total += length
        }
        assertEquals(payload.size.toLong(), total)
        assertTrue(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), digest.digest()))

        val failed = runCatching {
            ArchiveReadPipeline.copy(java.io.ByteArrayInputStream(payload), 1024 * 1024, {}) { _, _ ->
                throw IllegalStateException("consumer failed")
            }
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun stuckProducerRetainsGlobalPermitUntilItActuallyExits() {
        val producerEnteredRead = CountDownLatch(1)
        val releaseProducer = CountDownLatch(1)
        val uncooperativeInput = object : java.io.InputStream() {
            override fun read(): Int {
                producerEnteredRead.countDown()
                while (true) {
                    try {
                        releaseProducer.await()
                        return -1
                    } catch (_: InterruptedException) {
                        // Simulate a broken wrapper which ignores both close and interruption.
                    }
                }
            }
            override fun read(buffer: ByteArray, off: Int, len: Int): Int = read()
            override fun close() { /* deliberately does not unblock read() */ }
        }

        val firstFailure = runCatching {
            ArchiveReadPipeline.copy(uncooperativeInput, 256 * 1024, {
                // Cancellation is checked before acquiring the permit as well as
                // while consuming. Only cancel after the producer has entered read().
                if (producerEnteredRead.count == 0L) {
                    throw InterruptedException("cancel first pipeline")
                }
            }) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(firstFailure is InterruptedException)

        val secondFinished = CountDownLatch(1)
        val second = Thread {
            runCatching {
                ArchiveReadPipeline.copy(java.io.ByteArrayInputStream(byteArrayOf(1, 2, 3)), 256 * 1024, {}) { _, _ -> }
            }
            secondFinished.countDown()
        }
        second.start()
        assertTrue("second pipeline must wait while the old producer still owns its buffers", !secondFinished.await(200, TimeUnit.MILLISECONDS))

        releaseProducer.countDown()
        assertTrue("producer exit should release the permit", secondFinished.await(3, TimeUnit.SECONDS))
        second.join(1000)
    }

}
