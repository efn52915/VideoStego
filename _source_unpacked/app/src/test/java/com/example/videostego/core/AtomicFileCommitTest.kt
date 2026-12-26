package com.example.videostego.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AtomicFileCommitTest {
    @Test
    fun failedStageDoesNotTouchExistingDestination() {
        val root = createTestTempDir("atomic_commit_test_")
        try {
            val destination = File(root, "result.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val staged = AtomicFileCommit.createSiblingTemp(destination)
            staged.writeBytes(byteArrayOf(9, 8))
            // Simulate cancellation/failure: no commit is attempted; cleanup is safe.
            assertArrayEquals(byteArrayOf(1, 2, 3), destination.readBytes())
            assertTrue(staged.delete())
            assertFalse(staged.exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun commitPublishesCompletedFileAndReplacesOldDestination() {
        val root = createTestTempDir("atomic_commit_test_")
        try {
            val destination = File(root, "result.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val staged = AtomicFileCommit.createSiblingTemp(destination)
            staged.writeBytes(byteArrayOf(4, 5, 6, 7))
            AtomicFileCommit.commit(staged, destination)
            assertArrayEquals(byteArrayOf(4, 5, 6, 7), destination.readBytes())
            assertFalse(staged.exists())
            assertEquals(4L, destination.length())
        } finally { root.deleteRecursively() }
    }
    @Test
    fun cleanupRemovesOnlyOldOwnedPartialOutputsFromCacheDirectory() {
        val root = createTestTempDir("atomic_cleanup_test_")
        try {
            val now = 100L * 24L * 60L * 60L * 1000L
            val oldOwned = File(root, "vdst_vst_output_old.partial").apply {
                writeText("stale")
                setLastModified(now - 8L * 24L * 60L * 60L * 1000L)
            }
            val recentOwned = File(root, "zip_output_recent.partial").apply {
                writeText("active")
                setLastModified(now - 1000L)
            }
            val abandonedPayload = File(root, "mp4_payload_old.tmp").apply {
                writeText("stale payload")
                setLastModified(1L)
            }
            val unrelated = File(root, "user-data.partial").apply {
                writeText("keep")
                setLastModified(1L)
            }
            val nested = File(root, "nested").apply { mkdirs() }
            val nestedOld = File(nested, "mp4_output_old.partial").apply {
                writeText("keep")
                setLastModified(1L)
            }

            val removed = AtomicFileCommit.cleanupExpiredTemps(root, now)

            assertEquals(2, removed)
            assertFalse(oldOwned.exists())
            assertFalse(abandonedPayload.exists())
            assertTrue(recentOwned.exists())
            assertTrue(unrelated.exists())
            assertTrue(nestedOld.exists())
        } finally { root.deleteRecursively() }
    }

}
