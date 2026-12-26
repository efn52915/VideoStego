package com.example.videostego.archive

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelMemberCompressorOutputStreamTest {
    @Test
    fun completedMembersAreWrittenInInputOrderEvenWhenWorkersFinishOutOfOrder() {
        val chunkSize = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES
        val source = ByteArray(chunkSize * 3 + 97) { index ->
            when (index / chunkSize) {
                0 -> 0x11
                1 -> 0x22
                else -> 0x33
            }.toByte()
        }
        val output = ByteArrayOutputStream()
        val stream = ParallelMemberCompressorOutputStream(
            target = output,
            chunkSizeBytes = chunkSize,
            parallelism = 2,
            checkActive = {},
            encodeMember = { member ->
                // Make the first member slower than the second; output must still be ordered.
                if (member[0] == 0x11.toByte()) Thread.sleep(80)
                member.copyOf()
            }
        )
        stream.use { it.write(source) }
        assertArrayEquals(source, output.toByteArray())
    }


    @Test
    fun twoCodecWorkersCanEncodeAtTheSameTime() {
        val chunkSize = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val output = ByteArrayOutputStream()
        val stream = ParallelMemberCompressorOutputStream(
            target = output,
            chunkSizeBytes = chunkSize,
            parallelism = 2,
            checkActive = {},
            encodeMember = { member ->
                val current = active.incrementAndGet()
                peak.updateAndGet { old -> maxOf(old, current) }
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                    member.copyOf()
                } finally {
                    active.decrementAndGet()
                }
            }
        )
        stream.write(ByteArray(chunkSize * 2) { index -> if (index < chunkSize) 1 else 2 })
        val bothStarted = started.await(5, TimeUnit.SECONDS)
        release.countDown()
        stream.close()
        assertTrue("both workers should start before either member is released", bothStarted)
        assertEquals(2, peak.get())
    }

    @Test
    fun cancellationDoesNotPublishCompletedOrBufferedMembers() {
        val active = AtomicBoolean(true)
        val output = ByteArrayOutputStream()
        val stream = ParallelMemberCompressorOutputStream(
            target = output,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = 2,
            checkActive = { if (!active.get()) throw InterruptedException("cancelled") },
            encodeMember = { it.copyOf() }
        )
        stream.write(ByteArray(ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES) { 7 })
        active.set(false)
        stream.close()
        assertEquals("cancelled members must never be written to the target", 0, output.size())
    }

    @Test
    fun workerLimitUsesAtMostTwoCoresAndDoesNotInventParallelismOnSingleCore() {
        assertEquals(1, ParallelArchiveCodecStreams.workerCount(1, 1024L * 1024L * 1024L))
        assertEquals(1, ParallelArchiveCodecStreams.workerCount(8, 128L * 1024L * 1024L))
        assertEquals(2, ParallelArchiveCodecStreams.workerCount(2, 512L * 1024L * 1024L))
        assertEquals(2, ParallelArchiveCodecStreams.workerCount(8, 1024L * 1024L * 1024L))
        assertTrue(ParallelArchiveCodecStreams.workerCount() in 1..2)
    }
}
