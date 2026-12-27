package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class PersistentTaskExtractionStoreTest {
    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun completeExtractionCanBeRecoveredAfterProcessRestart() {
        val root = createTestTempDir("extract_resume_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val a = File(work, "a.txt").apply { writeText("alpha") }
            val b = File(work, "b.bin").apply { writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() }) }
            val committed = PersistentTaskExtractionStore.commit(root, id, "inputs-A", listOf(a to "a.txt", b to "b.bin"), { false }, ::digest)
            val recovered = PersistentTaskExtractionStore.load(root, id, "inputs-A", ::digest)
            assertEquals(2, recovered?.size)
            assertEquals(committed.map { it.sha256 }, recovered?.map { it.sha256 })
            assertEquals("b.bin", recovered?.get(1)?.displayName)
            PersistentTaskExtractionStore.setOutputName(root, id, 0, "published-a.txt")
            PersistentTaskExtractionStore.markPublished(root, id, 0, "content://provider/document/1", "published-a.txt")
            assertEquals("published-a.txt", PersistentTaskExtractionStore.outputName(root, id, 0))
            assertEquals("content://provider/document/1", PersistentTaskExtractionStore.publishedUri(root, id, 0))
            PersistentTaskExtractionStore.markPendingUri(root, id, 0, "content://provider/document/pending-1")
            assertEquals("content://provider/document/pending-1", PersistentTaskExtractionStore.pendingUri(root, id, 0))
            // A verified final receipt wins over a leftover pending marker after a crash.
            PersistentTaskExtractionStore.clearPendingUri(root, id, 0)
            assertNull(PersistentTaskExtractionStore.pendingUri(root, id, 0))
            PersistentTaskExtractionStore.clearPublished(root, id, 0)
            assertNull(PersistentTaskExtractionStore.publishedUri(root, id, 0))
            assertNull(PersistentTaskExtractionStore.load(root, id, "inputs-B", ::digest))
        } finally { root.deleteRecursively() }
    }


    @Test fun pendingSafPublicationUriSurvivesProcessRestart() {
        val root = createTestTempDir("extract_pending_uri_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val input = File(work, "source.txt").apply { writeText("payload") }
            PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(input to "source.txt"), { false }, ::digest)
            PersistentTaskExtractionStore.setOutputName(root, id, 0, "source.txt")
            PersistentTaskExtractionStore.markPendingUri(root, id, 0, "content://provider/document/task-owned-pending")

            // Reopening the task store must retain the exact URI needed for safe cleanup.
            assertEquals(
                "content://provider/document/task-owned-pending",
                PersistentTaskExtractionStore.pendingUri(root, id, 0)
            )
            PersistentTaskExtractionStore.clearPendingUri(root, id, 0)
            assertNull(PersistentTaskExtractionStore.pendingUri(root, id, 0))
        } finally { root.deleteRecursively() }
    }

    @Test fun tamperedExtractionArtifactIsRejected() {
        val root = createTestTempDir("extract_tamper_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val input = File(work, "source.txt").apply { writeText("verified") }
            val committed = PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(input to "source.txt"), { false }, ::digest)
            committed.single().file.appendText("tampered")
            assertNull(PersistentTaskExtractionStore.load(root, id, "inputs", ::digest))
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationDoesNotPublishManifest() {
        val root = createTestTempDir("extract_cancel_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val first = File(work, "first.txt").apply { writeText("first payload") }
            val second = File(work, "second.txt").apply { writeText("second payload") }
            var checks = 0
            val error = runCatching {
                PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(first to "first.txt", second to "second.txt"), { ++checks > 1 }, ::digest)
            }.exceptionOrNull()
            assertTrue(error is java.util.concurrent.CancellationException)
            assertNull(PersistentTaskExtractionStore.load(root, id, "inputs", ::digest))
            val fresh = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            assertTrue(fresh.isDirectory)
            assertFalse(File(root, "persistent_task_extractions/$id/item-00000.bin").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun commitRejectsFilesOutsideTaskWorkspace() {
        val root = createTestTempDir("extract_scope_")
        val id = UUID.randomUUID().toString()
        try {
            val outside = File(root, "user-file.txt").apply { writeText("do not move") }
            val error = runCatching {
                PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(outside to "user-file.txt"), { false }, ::digest)
            }.exceptionOrNull()
            assertTrue(error is java.io.IOException)
            assertTrue(outside.isFile)
            assertNull(PersistentTaskExtractionStore.load(root, id, "inputs", ::digest))
        } finally { root.deleteRecursively() }
    }

    @Test fun newAttemptRemovesOnlyItsIncompleteWorkspace() {
        val root = createTestTempDir("extract_reset_")
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        try {
            val oldWork = PersistentTaskExtractionStore.prepareWorkingDirectory(root, first)
            val abandoned = File(oldWork, "partial.bin").apply { writeText("partial") }
            val otherWork = PersistentTaskExtractionStore.prepareWorkingDirectory(root, second)
            val other = File(otherWork, "keep.bin").apply { writeText("keep") }
            val newWork = PersistentTaskExtractionStore.prepareWorkingDirectory(root, first)
            assertFalse(abandoned.exists())
            assertTrue(other.exists())
            assertTrue(newWork.isDirectory)
        } finally { root.deleteRecursively() }
    }

    @Test fun matchingInputSignaturePreservesIncompleteWorkAcrossAttempts() {
        val root = createTestTempDir("extract_work_resume_")
        val id = UUID.randomUUID().toString()
        try {
            val first = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id, "carrier-signature-A")
            val partial = File(first, "partial-output.bin").apply { writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() }) }
            val resumed = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id, "carrier-signature-A")
            assertEquals(first.canonicalFile, resumed.canonicalFile)
            assertTrue(partial.isFile)
            val changed = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id, "carrier-signature-B")
            assertFalse(partial.exists())
            assertTrue(changed.isDirectory)
            assertEquals("carrier-signature-B", File(root, "persistent_task_extractions/$id/work.signature").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationDuringCheckpointVerificationPreservesRecoverableExtraction() {
        val root = createTestTempDir("extract_verify_cancel_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val input = File(work, "large.bin").apply { writeBytes(ByteArray(256 * 1024) { (it % 239).toByte() }) }
            val committed = PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(input to "large.bin"), { false }, ::digest)
            val error = runCatching {
                PersistentTaskExtractionStore.load(root, id, "inputs") {
                    throw java.util.concurrent.CancellationException("user cancelled checkpoint verification")
                }
            }.exceptionOrNull()
            assertTrue(error is java.util.concurrent.CancellationException)
            assertTrue(committed.single().file.isFile)
            assertEquals(1, PersistentTaskExtractionStore.load(root, id, "inputs", ::digest)?.size)
        } finally { root.deleteRecursively() }
    }

    @Test fun clearIsTaskScoped() {
        val root = createTestTempDir("extract_isolation_")
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        try {
            val work1 = PersistentTaskExtractionStore.prepareWorkingDirectory(root, first)
            val input = File(work1, "source.txt").apply { writeText("payload") }
            PersistentTaskExtractionStore.commit(root, first, "inputs", listOf(input to "one.txt"), { false }, ::digest)
            val work2 = PersistentTaskExtractionStore.prepareWorkingDirectory(root, second)
            val input2 = File(work2, "source.txt").apply { writeText("payload") }
            val other = PersistentTaskExtractionStore.commit(root, second, "inputs", listOf(input2 to "two.txt"), { false }, ::digest)
            assertTrue(PersistentTaskExtractionStore.clear(root, first))
            assertTrue(other.single().file.exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun multipleSafDocumentsAreTrackedForProvidersWithoutRenameSupport() {
        val root = createTestTempDir("extract_pending_multi_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id)
            val input = File(work, "source.txt").apply { writeText("payload") }
            PersistentTaskExtractionStore.commit(root, id, "inputs", listOf(input to "source.txt"), { false }, ::digest)
            PersistentTaskExtractionStore.markPendingUri(root, id, 0, "content://provider/staging/one")
            PersistentTaskExtractionStore.markPendingUri(root, id, 0, "content://provider/final/two")
            assertEquals(
                listOf("content://provider/staging/one", "content://provider/final/two"),
                PersistentTaskExtractionStore.pendingUris(root, id, 0)
            )
            assertEquals("content://provider/final/two", PersistentTaskExtractionStore.pendingUri(root, id, 0))
            assertEquals(listOf(0), PersistentTaskExtractionStore.pendingUrisForTask(root, id).keys.toList())
            assertEquals(2, PersistentTaskExtractionStore.pendingUrisForTask(root, id).getValue(0).size)
            PersistentTaskExtractionStore.clearPendingUri(root, id, 0)
            assertTrue(PersistentTaskExtractionStore.pendingUrisForTask(root, id).isEmpty())
            assertTrue(PersistentTaskExtractionStore.pendingUris(root, id, 0).isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun safPublicationReceiptsSurviveCorruptPayloadManifestRebuild() {
        val root = createTestTempDir("extract_receipt_rebuild_")
        val id = UUID.randomUUID().toString()
        try {
            val work = PersistentTaskExtractionStore.prepareWorkingDirectory(root, id, "carrier-signature")
            val input = File(work, "source.txt").apply { writeText("payload") }
            val committed = PersistentTaskExtractionStore.commit(
                root, id, "carrier-signature", listOf(input to "source.txt"), { false }, ::digest
            )
            PersistentTaskExtractionStore.setOutputName(root, id, 0, "published-source.txt")
            PersistentTaskExtractionStore.markPendingUri(root, id, 0, "content://provider/staging/owned")
            PersistentTaskExtractionStore.markPublished(
                root, id, 0, "content://provider/document/published", "published-source.txt"
            )

            // Simulate process/storage damage after SAF publication but before task cleanup.
            committed.single().file.writeText("corrupted payload")
            assertNull(PersistentTaskExtractionStore.load(root, id, "carrier-signature", ::digest))

            PersistentTaskExtractionStore.prepareWorkingDirectory(root, id, "carrier-signature")
            assertEquals("published-source.txt", PersistentTaskExtractionStore.outputName(root, id, 0))
            assertEquals("content://provider/document/published", PersistentTaskExtractionStore.publishedUri(root, id, 0))
            assertEquals(
                listOf("content://provider/staging/owned"),
                PersistentTaskExtractionStore.pendingUris(root, id, 0)
            )
            assertEquals(listOf(0), PersistentTaskExtractionStore.pendingUrisForTask(root, id).keys.toList())
        } finally { root.deleteRecursively() }
    }

}
