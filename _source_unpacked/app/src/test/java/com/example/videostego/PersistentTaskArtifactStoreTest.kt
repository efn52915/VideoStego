package com.example.videostego

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

class PersistentTaskArtifactStoreTest {
    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun completedArtifactCanBeRecoveredForSameInputs() {
        val root = createTestTempDir("artifact_resume_")
        val id = UUID.randomUUID().toString()
        try {
            val building = PersistentTaskArtifactStore.buildingFile(root, id)
            val bytes = ByteArray(128 * 1024) { (it % 251).toByte() }
            building.writeBytes(bytes)
            val committed = PersistentTaskArtifactStore.commit(root, id, building, "inputs-A", ::digest)

            val recovered = PersistentTaskArtifactStore.findCompleted(root, id, "inputs-A", ::digest)
            assertEquals(committed.canonicalPath, recovered?.canonicalPath)
            assertArrayEquals(bytes, recovered!!.readBytes())
            assertNull(PersistentTaskArtifactStore.findCompleted(root, id, "inputs-B", ::digest))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun commitWithDigestReturnsTheAlreadyComputedDigestForPublication() {
        val root = createTestTempDir("artifact_digest_reuse_")
        val id = UUID.randomUUID().toString()
        try {
            val building = PersistentTaskArtifactStore.buildingFile(root, id).apply {
                writeBytes(ByteArray(512 * 1024) { (it % 239).toByte() })
            }
            var digestCalls = 0
            val committed = PersistentTaskArtifactStore.commitWithDigest(root, id, building, "inputs") {
                digestCalls++
                digest(it)
            }
            assertEquals(1, digestCalls)
            assertEquals(digest(committed.file), committed.sha256)
            // The caller can publish with committed.sha256 without another full artifact scan.
            assertEquals(1, digestCalls)
            assertTrue(committed.file.isFile)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun replacingCheckpointPublishesNewArtifactBeforeCleaningOld() {
        val root = createTestTempDir("artifact_atomic_replace_")
        val id = UUID.randomUUID().toString()
        try {
            val firstBuilding = PersistentTaskArtifactStore.buildingFile(root, id).apply { writeText("first-output") }
            val first = PersistentTaskArtifactStore.commitWithDigest(root, id, firstBuilding, "inputs", ::digest)
            val firstPath = first.file.canonicalPath
            assertTrue(first.file.isFile)

            val secondBuilding = PersistentTaskArtifactStore.buildingFile(root, id).apply { writeText("second-output") }
            val second = PersistentTaskArtifactStore.commitWithDigest(root, id, secondBuilding, "inputs", ::digest)
            assertTrue(second.file.isFile)
            assertTrue(second.file.canonicalPath != firstPath)
            assertFalse(File(firstPath).exists())
            assertEquals(second.file.canonicalPath,
                PersistentTaskArtifactStore.findCompleted(root, id, "inputs", ::digest)?.canonicalPath)
            assertArrayEquals("second-output".toByteArray(), second.file.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun legacyFixedNameCheckpointRemainsReadable() {
        val root = createTestTempDir("artifact_legacy_checkpoint_")
        val id = UUID.randomUUID().toString()
        try {
            val directory = PersistentTaskArtifactStore.taskDirectory(root, id).apply { mkdirs() }
            val artifact = File(directory, "core-output.bin").apply { writeText("legacy-output") }
            val properties = Properties().apply {
                setProperty("version", "1")
                setProperty("taskId", id)
                setProperty("inputSignature", "legacy-inputs")
                setProperty("length", artifact.length().toString())
                setProperty("sha256", digest(artifact))
            }
            File(directory, "checkpoint.properties").outputStream().use { properties.store(it, "legacy") }
            assertEquals(artifact.canonicalPath,
                PersistentTaskArtifactStore.findCompleted(root, id, "legacy-inputs", ::digest)?.canonicalPath)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun corruptedArtifactIsNeverRecovered() {
        val root = createTestTempDir("artifact_corrupt_")
        val id = UUID.randomUUID().toString()
        try {
            val building = PersistentTaskArtifactStore.buildingFile(root, id).apply { writeText("verified") }
            val committed = PersistentTaskArtifactStore.commit(root, id, building, "inputs", ::digest)
            committed.appendText("tampered")
            assertNull(PersistentTaskArtifactStore.findCompleted(root, id, "inputs", ::digest))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun interruptedBuildIsDiscardedWithoutTouchingOtherTasks() {
        val root = createTestTempDir("artifact_isolation_")
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        try {
            val incomplete = PersistentTaskArtifactStore.buildingFile(root, first).apply { writeText("partial") }
            val other = PersistentTaskArtifactStore.buildingFile(root, second).apply { writeText("other") }
            PersistentTaskArtifactStore.discardIncomplete(root, first)
            assertFalse(incomplete.exists())
            assertTrue(other.exists())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun cancellationDuringCheckpointVerificationPreservesCompletedArtifact() {
        val root = createTestTempDir("artifact_verify_cancel_")
        val id = UUID.randomUUID().toString()
        try {
            val building = PersistentTaskArtifactStore.buildingFile(root, id).apply { writeBytes(ByteArray(256 * 1024) { (it % 241).toByte() }) }
            val committed = PersistentTaskArtifactStore.commit(root, id, building, "inputs", ::digest)
            val error = runCatching {
                PersistentTaskArtifactStore.findCompleted(root, id, "inputs") {
                    throw java.util.concurrent.CancellationException("user cancelled checkpoint verification")
                }
            }.exceptionOrNull()
            assertTrue(error is java.util.concurrent.CancellationException)
            assertTrue(committed.isFile)
            assertEquals(committed.canonicalPath, PersistentTaskArtifactStore.findCompleted(root, id, "inputs", ::digest)?.canonicalPath)
        } finally { root.deleteRecursively() }
    }


    @Test
    fun embedSafPublicationReceiptSurvivesRestartAndCanBeClearedSafely() {
        val root = createTestTempDir("artifact_saf_publish_")
        val id = UUID.randomUUID().toString()
        try {
            val building = PersistentTaskArtifactStore.buildingFile(root, id).apply { writeText("verified carrier") }
            PersistentTaskArtifactStore.commit(root, id, building, "inputs", ::digest)
            PersistentTaskArtifactStore.markPendingUri(root, id, "content://provider/document/staging")
            PersistentTaskArtifactStore.markPendingUri(root, id, "content://provider/document/final")
            assertEquals(2, PersistentTaskArtifactStore.pendingUris(root, id).size)
            PersistentTaskArtifactStore.markPublishedUri(root, id, "content://provider/document/final")
            assertEquals("content://provider/document/final", PersistentTaskArtifactStore.publishedUri(root, id))
            // A verified receipt is authoritative even when the process restarted.
            PersistentTaskArtifactStore.clearPendingUris(root, id)
            assertTrue(PersistentTaskArtifactStore.pendingUris(root, id).isEmpty())
            assertEquals("content://provider/document/final", PersistentTaskArtifactStore.publishedUri(root, id))
            PersistentTaskArtifactStore.clearPublication(root, id)
            assertNull(PersistentTaskArtifactStore.publishedUri(root, id))
            assertTrue(PersistentTaskArtifactStore.pendingUris(root, id).isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun clearRemovesOnlyTheSpecifiedTaskWorkspace() {
        val root = createTestTempDir("artifact_clear_")
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        try {
            PersistentTaskArtifactStore.buildingFile(root, first).writeText("one")
            val other = PersistentTaskArtifactStore.buildingFile(root, second).apply { writeText("two") }
            assertTrue(PersistentTaskArtifactStore.clear(root, first))
            assertFalse(PersistentTaskArtifactStore.taskDirectory(root, first).exists())
            assertTrue(other.exists())
        } finally { root.deleteRecursively() }
    }
}
