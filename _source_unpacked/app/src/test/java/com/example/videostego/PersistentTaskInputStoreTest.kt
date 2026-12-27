package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class PersistentTaskInputStoreTest {
    @Test fun byteProgressArithmeticSaturatesInsteadOfOverflowing() {
        assertEquals(Long.MAX_VALUE, saturatingAddBytes(Long.MAX_VALUE - 4L, 10L))
        assertEquals(12L, saturatingAddBytes(5L, 7L))
        assertEquals(Long.MAX_VALUE, saturatingAddBytes(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(10, scaledProgress(Long.MAX_VALUE, Long.MAX_VALUE, 10))
        assertEquals(0, scaledProgress(0L, Long.MAX_VALUE, 10))
        assertEquals(5, scaledProgress(Long.MAX_VALUE / 2L, Long.MAX_VALUE, 10))
    }

    @Test fun cleanupDeletesOnlyOldAbandonedTemporaryFiles() {
        val root = createTestTempDir("task_input_cleanup_")
        try {
            val now = 10_000_000_000L
            val cutoff = now - 24L * 60L * 60L * 1000L
            val orphanOwner = "123e4567-e89b-12d3-a456-426614174001"
            val journalOwner = "123e4567-e89b-12d3-a456-426614174002"
            val referencedOwner = "123e4567-e89b-12d3-a456-426614174003"
            val resumableOwner = "123e4567-e89b-12d3-a456-426614174004"
            val recentOwner = "123e4567-e89b-12d3-a456-426614174005"
            val safToken = "abcdef0123456789abcdef01"
            val orphanPart = File(root, ".${orphanOwner}_0_carrier.part").apply { writeText("partial"); setLastModified(cutoff - 1) }
            val orphanJournal = File(root, ".${journalOwner}_0_file.resume").apply { writeText("stale journal"); setLastModified(cutoff - 1) }
            val committedWorkspaceInput = File(root, "user-selected.bin").apply { writeText("keep even when old"); setLastModified(cutoff - 1) }
            val committedResumeNamedInput = File(root, "${orphanOwner}_user-file.resume").apply { writeText("keep user file"); setLastModified(cutoff - 1) }
            val arbitraryPart = File(root, ".user-data.part").apply { writeText("keep"); setLastModified(cutoff - 1) }
            val referencedTemp = File(root, ".${referencedOwner}_0_payload.part").apply { writeText("keep"); setLastModified(cutoff - 1) }
            val resumablePart = File(root, ".${resumableOwner}_0_payload.part").apply { writeText("checkpointed"); setLastModified(cutoff - 1) }
            File(root, ".${resumableOwner}_0_payload.resume").writeText("valid checkpoint")
            val recent = File(root, ".${recentOwner}_0_payload.part").apply { writeText("recent"); setLastModified(now - 1000) }
            val orphanSafPart = File(root, ".saf_${safToken}_orphan.bin.part").apply { writeText("old saf partial"); setLastModified(cutoff - 1) }
            val resumableSafPart = File(root, ".saf_${safToken}_resume.bin.part").apply { writeText("checkpointed saf partial"); setLastModified(cutoff - 1) }
            File(root, ".saf_${safToken}_resume.bin.resume").apply { writeText("valid saf checkpoint"); setLastModified(cutoff - 1) }
            val nested = File(root, "nested").apply { mkdirs() }
            File(nested, ".${orphanOwner}_nested.part").writeText("outside direct child")

            val progress = mutableListOf<Pair<Int, Int>>()
            val report = PersistentTaskInputStore.cleanupOrphanedFilesDetailed(
                root,
                setOf(referencedTemp.canonicalPath),
                cutoff
            ) { inspected, total -> progress += inspected to total }
            val deleted = report.deleted

            assertEquals(3, deleted)
            assertEquals(0, report.failed)
            // Inspected counts every entry seen before deletion, so compare against the
            // entries that existed at scan time rather than the post-cleanup listing.
            val remaining = root.listFiles()?.size ?: 0
            assertEquals(deleted + remaining, report.inspected)
            assertTrue("progress must reach the final inspected item", progress.lastOrNull()?.first == report.inspected)
            assertFalse(orphanPart.exists())
            assertFalse(orphanJournal.exists())
            assertFalse(orphanSafPart.exists())
            assertTrue(resumableSafPart.exists())
            assertTrue("saved workspace input must never be age-deleted", committedWorkspaceInput.exists())
            assertTrue("committed file with .resume extension must not be deleted", committedResumeNamedInput.exists())
            assertTrue("arbitrary user .part file must not be deleted", arbitraryPart.exists())
            assertTrue(referencedTemp.exists())
            assertTrue(resumablePart.exists())
            assertTrue(recent.exists())
            assertTrue(File(nested, ".${orphanOwner}_nested.part").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun cleanupDoesNotDeleteSymlinkTargets() {
        val root = createTestTempDir("task_input_symlink_")
        try {
            val outside = File(root.parentFile, "${root.name}_outside").apply { mkdirs() }
            val target = File(outside, "target.bin").apply { writeText("keep") }
            val link = File(root, ".link.part")
            val linked = runCatching {
                java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
            }.isSuccess
            if (!linked) return
            target.setLastModified(1L)
            PersistentTaskInputStore.cleanupOrphanedFiles(root, emptySet(), System.currentTimeMillis())
            assertTrue(target.exists())
        } finally {
            root.deleteRecursively()
            File(root.parentFile, "${root.name}_outside").deleteRecursively()
        }
    }
    @Test fun sequentialStreamImportResumesAfterDurableCheckpoint() {
        val root = createTestTempDir("saf_stream_resume_")
        try {
            val bytes = ByteArray(12 * 1024 * 1024 + 137) { (it * 31).toByte() }
            val identity = MessageDigest.getInstance("SHA-256").digest("provider://document/1|file.bin|${bytes.size}".toByteArray())
            val token = identity.take(12).joinToString("") { "%02x".format(it) }
            val part = File(root, ".saf_${token}_file.bin.part")
            val journal = File(root, ".saf_${token}_file.bin.resume")

            val cancelled = runCatching {
                ResumableStreamStager.copy(
                    root, identity, "file.bin", bytes.size.toLong(), 64 * 1024,
                    openSource = { ByteArrayInputStream(bytes) },
                    cancelled = { part.length() >= 8L * 1024L * 1024L }
                )
            }.exceptionOrNull()
            assertTrue("cancellation must propagate", cancelled is CancellationException)
            assertTrue("partial data must be retained", part.isFile && part.length() >= 8L * 1024L * 1024L)
            assertTrue("durable resume journal must be retained", journal.isFile)

            // Simulate a crash after data reached disk but before its journal advanced.
            part.appendBytes(byteArrayOf(9, 8, 7, 6))
            val result = ResumableStreamStager.copy(
                root, identity, "file.bin", bytes.size.toLong(), 64 * 1024,
                openSource = { ByteArrayInputStream(bytes) }
            )
            assertTrue(result.isFile)
            assertEquals(bytes.size.toLong(), result.length())
            assertTrue(result.readBytes().contentEquals(bytes))
            assertFalse(part.exists())
            assertFalse(journal.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sequentialStreamImportRejectsChangedPrefixAndRestartsSafely() {
        val root = createTestTempDir("saf_stream_changed_")
        try {
            val original = ByteArray(10 * 1024 * 1024) { (it * 17).toByte() }
            val changed = original.copyOf().also { it[12345] = (it[12345].toInt() xor 0x7f).toByte() }
            val identity = MessageDigest.getInstance("SHA-256").digest("stable-uri-metadata".toByteArray())
            val token = identity.take(12).joinToString("") { "%02x".format(it) }
            val part = File(root, ".saf_${token}_changed.bin.part")

            runCatching {
                ResumableStreamStager.copy(
                    root, identity, "changed.bin", original.size.toLong(), 64 * 1024,
                    openSource = { ByteArrayInputStream(original) },
                    cancelled = { part.length() >= 8L * 1024L * 1024L }
                )
            }
            assertTrue(part.isFile)
            val result = ResumableStreamStager.copy(
                root, identity, "changed.bin", changed.size.toLong(), 64 * 1024,
                openSource = { ByteArrayInputStream(changed) }
            )
            assertTrue(result.readBytes().contentEquals(changed))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun sequentialStreamImportDoesNotPublishSizeMismatch() {
        val root = createTestTempDir("saf_stream_size_")
        try {
            val identity = MessageDigest.getInstance("SHA-256").digest("size-mismatch".toByteArray())
            val error = runCatching {
                ResumableStreamStager.copy(
                    root, identity, "short.bin", 100L, 8192,
                    openSource = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
                )
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertTrue(root.listFiles().orEmpty().none { !it.name.startsWith(".") })
        } finally {
            root.deleteRecursively()
        }
    }

}
