package com.example.videostego.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class StegoComputeSchedulerTest {
    @Test fun simultaneousJobsShareOneGlobalFourChunkLimit() {
        val callers = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        try {
            val jobs = (1..16).map {
                callers.submit<Int> {
                    start.await()
                    StegoComputeScheduler.submit(Callable {
                        val current = active.incrementAndGet()
                        peak.updateAndGet { old -> maxOf(old, current) }
                        try { Thread.sleep(25); current }
                        finally { active.decrementAndGet() }
                    }).get(5, TimeUnit.SECONDS)
                }
            }
            start.countDown()
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
            assertTrue("global worker limit exceeded: ${peak.get()}", peak.get() <= 4)
            // Future.get() may wake before FutureTask.done() finishes its
            // outstanding-counter callback. Wait briefly for scheduler accounting
            // to settle instead of racing that completion callback.
            val idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (StegoComputeScheduler.snapshot().activeOrQueuedChunks != 0 &&
                System.nanoTime() < idleDeadline) {
                Thread.yield()
            }
            assertEquals(0, StegoComputeScheduler.snapshot().activeOrQueuedChunks)
        } finally {
            callers.shutdownNow()
        }
    }

    @Test fun cancellationReleasesGlobalAdmissionSlot() {
        val gate = CountDownLatch(1)
        val cancelled = StegoComputeScheduler.submit(Callable { gate.await(); 1 })
        assertTrue(cancelled.cancel(true))
        gate.countDown()
        val next = StegoComputeScheduler.submit(Callable { 42 })
        assertEquals(42, next.get(5, TimeUnit.SECONDS))
    }
}
