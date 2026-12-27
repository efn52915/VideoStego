package com.example.videostego

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class StegoWorkspaceQueuePolicyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun source(name: String) = File(temp.root, name).apply { writeText(name) }

    @Test fun pairsMultipleCarriersAndPayloadsOneToOneInSelectionOrder() {
        val carriers = listOf(source("a.apk"), source("b.apk"))
        val payloads = listOf(source("one.mp4"), source("two.mp4"))
        val jobs = StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), carriers, payloads)
        assertEquals(2, jobs.size)
        assertEquals(carriers[0].canonicalPath, jobs[0].carrier.canonicalPath)
        assertEquals(payloads[0].canonicalPath, jobs[0].payloads.single().canonicalPath)
        assertEquals(carriers[1].canonicalPath, jobs[1].carrier.canonicalPath)
        assertEquals(payloads[1].canonicalPath, jobs[1].payloads.single().canonicalPath)
    }

    @Test fun rejectsAmbiguousManyToManyCountsWithoutPartialQueueMutation() {
        val carriers = listOf(source("a.apk"), source("b.apk"))
        val payloads = listOf(source("one.mp4"), source("two.mp4"), source("three.mp4"))
        try {
            StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), carriers, payloads)
            fail("Expected mismatched many-to-many counts to fail")
        } catch (_: IOException) { }
    }

    @Test fun duplicatePairsAreSkippedWithoutDuplicatingPendingJobs() {
        val carrier = source("a.apk")
        val payload = source("one.mp4")
        val first = StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), listOf(carrier), listOf(payload))
        val second = StegoWorkspaceQueuePolicy.appendCarriersSkippingDuplicates(first, listOf(carrier), listOf(payload))
        assertEquals(1, second.size)
    }
    @Test fun oneCarrierCanReceiveAllPayloadsAsOneIndependentJob() {
        val carrier = source("single.apk")
        val payloads = listOf(source("one.mp4"), source("two.mp4"), source("three.mp4"))
        val jobs = StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), listOf(carrier), payloads)
        assertEquals(1, jobs.size)
        assertEquals(payloads.map { it.canonicalPath }.toSet(), jobs.single().payloads.map { it.canonicalPath }.toSet())
    }

    @Test fun onePayloadCanBeCopiedToEveryCarrierAsIndependentJobs() {
        val carriers = listOf(source("a.apk"), source("b.apk"), source("c.apk"))
        val payload = source("same.mp4")
        val jobs = StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), carriers, listOf(payload))
        assertEquals(3, jobs.size)
        assertTrue(jobs.all { it.payloads.single().canonicalPath == payload.canonicalPath })
    }

    @Test fun duplicateBatchItemsAreSkippedAndQueueLimitIsEnforcedAtomically() {
        val carrier = source("limit-carrier.apk")
        val payload = source("limit-payload.mp4")
        val initial = StegoWorkspaceQueuePolicy.appendCarriers(emptyList(), listOf(carrier), listOf(payload))
        val repeated = StegoWorkspaceQueuePolicy.appendCarriersSkippingDuplicates(initial, listOf(carrier), listOf(payload))
        assertEquals(initial, repeated)
        val full = (0 until StegoWorkspaceQueuePolicy.MAX_PENDING_ITEMS).map { index ->
            StegoWorkspaceQueuePolicy.Candidate(source("carrier-$index.apk"), listOf(source("payload-$index.mp4")))
        }
        try {
            StegoWorkspaceQueuePolicy.appendCarriersSkippingDuplicates(full, listOf(source("overflow.apk")), listOf(source("overflow.mp4")))
            fail("Expected queue limit to reject overflow")
        } catch (_: IOException) { }
        assertEquals(StegoWorkspaceQueuePolicy.MAX_PENDING_ITEMS, full.size)
    }

}
