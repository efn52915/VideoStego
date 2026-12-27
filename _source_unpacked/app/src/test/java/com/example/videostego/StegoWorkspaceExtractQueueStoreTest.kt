package com.example.videostego

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StegoWorkspaceExtractQueueStoreTest {
    private fun tempDir(): File = Files.createTempDirectory("stego-extract-queue-test").toFile()
    private fun source(dir: File, name: String, text: String = "carrier"): File =
        File(dir, name).apply { writeText(text) }

    @Test fun restoresOrderedFilesAndExactStamps() {
        val root = tempDir()
        val first = source(root, "first.vst")
        val second = source(root, "second.mp4")
        StegoWorkspaceExtractQueueStore.save(root, listOf(first, second))
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(0, restored.discardedFiles)
        assertEquals(listOf(first.canonicalPath, second.canonicalPath), restored.files.map { it.canonicalPath })
    }

    @Test fun removesOnlyChangedOrMissingSources() {
        val root = tempDir()
        val first = source(root, "first.vst")
        val second = source(root, "second.pdf")
        StegoWorkspaceExtractQueueStore.save(root, listOf(first, second))
        second.appendText("changed")
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(1, restored.discardedFiles)
        assertEquals(listOf(first.canonicalPath), restored.files.map { it.canonicalPath })
    }

    @Test fun rejectsDuplicateCanonicalInputs() {
        val root = tempDir()
        val file = source(root, "same.vst")
        var rejected = false
        try {
            StegoWorkspaceExtractQueueStore.save(root, listOf(file, File(root, "./same.vst")))
        } catch (_: java.io.IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test fun rejectsChecksumTamperingAndClearsCorruptQueue() {
        val root = tempDir()
        val file = source(root, "carrier.vst")
        StegoWorkspaceExtractQueueStore.save(root, listOf(file))
        val queue = File(root, "workspace_extract_queue.bin")
        val bytes = queue.readBytes()
        bytes[bytes.lastIndex - 9] = (bytes[bytes.lastIndex - 9].toInt() xor 0x20).toByte()
        queue.writeBytes(bytes)
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertTrue(restored.wasCorrupt)
        assertTrue(restored.files.isEmpty())
        assertFalse(queue.exists())
    }

    @Test fun completedItemIsRemovedOnlyAfterUpdatedSnapshotIsCommitted() {
        val root = tempDir()
        val first = source(root, "first.vst")
        val second = source(root, "second.mp4")
        val original = listOf(first, second)
        StegoWorkspaceExtractQueueStore.save(root, original)

        val updated = StegoWorkspaceExtractQueueStore.commitCompleted(root, original, first)

        assertEquals(listOf(second.canonicalPath), updated.map { it.canonicalPath })
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(listOf(second.canonicalPath), restored.files.map { it.canonicalPath })
    }

    @Test fun failedCompletionCommitLeavesPreviouslyCommittedQueueIntact() {
        val root = tempDir()
        val completed = source(root, "completed.vst")
        val retained = source(root, "retained.mp4")
        val original = listOf(completed, retained)
        StegoWorkspaceExtractQueueStore.save(root, original)
        retained.delete()

        var failed = false
        try {
            StegoWorkspaceExtractQueueStore.commitCompleted(root, original, completed)
        } catch (_: java.io.IOException) {
            failed = true
        }

        assertTrue(failed)
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        // The completed item remains in the durable snapshot: a failed commit must not
        // silently advance the queue and lose the record of a published extraction.
        assertEquals(listOf(completed.canonicalPath), restored.files.map { it.canonicalPath })
    }


    @Test fun refusesToAdvanceWhenCompletedFileIsNotInQueue() {
        val root = tempDir()
        val queued = source(root, "queued.vst")
        val unrelated = source(root, "unrelated.vst")
        StegoWorkspaceExtractQueueStore.save(root, listOf(queued))

        var rejected = false
        try {
            StegoWorkspaceExtractQueueStore.commitCompleted(root, listOf(queued), unrelated)
        } catch (_: java.io.IOException) {
            rejected = true
        }

        assertTrue(rejected)
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(listOf(queued.canonicalPath), restored.files.map { it.canonicalPath })
    }

    @Test fun clearRemovesQueueAndRecoveryArtifacts() {
        val root = tempDir()
        val file = source(root, "carrier.vst")
        StegoWorkspaceExtractQueueStore.save(root, listOf(file))
        StegoWorkspaceExtractQueueStore.clear(root)
        assertFalse(StegoWorkspaceExtractQueueStore.hasRecord(root))
        assertTrue(StegoWorkspaceExtractQueueStore.load(root).files.isEmpty())
    }

    @Test fun restoresVerifiedBackupWhenCommittedQueueIsCorrupt() {
        val root = tempDir()
        val file = source(root, "carrier.vst")
        StegoWorkspaceExtractQueueStore.save(root, listOf(file))
        val target = File(root, "workspace_extract_queue.bin")
        File(root, ".workspace_extract_queue.bak").writeBytes(target.readBytes())
        target.writeBytes(byteArrayOf(1, 2, 3))
        val restored = StegoWorkspaceExtractQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(listOf(file.canonicalPath), restored.files.map { it.canonicalPath })
        assertTrue(target.length() > 16L)
    }

    @Test fun rejectsSymbolicLinkInput() {
        val root = tempDir()
        val file = source(root, "carrier.vst")
        val link = File(root, "carrier-link.vst")
        Files.createSymbolicLink(link.toPath(), file.toPath())
        var rejected = false
        try { StegoWorkspaceExtractQueueStore.save(root, listOf(link)) }
        catch (_: java.io.IOException) { rejected = true }
        assertTrue(rejected)
    }

}
