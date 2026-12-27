package com.example.videostego.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.attribute.FileTime

class ArchiveEditPublisherTest {
    @Test
    fun successfulPublishReplacesArchiveAndRemovesBackup() {
        val dir = Files.createTempDirectory("archive-publish-ok-").toFile()
        val archive = File(dir, "sample.zip")
        val rebuilt = File(dir, "sample.rewrite")
        try {
            archive.writeBytes(byteArrayOf(1, 2, 3))
            rebuilt.writeBytes(byteArrayOf(7, 8, 9, 10))
            val snapshot = ArchiveEditLock.snapshot(archive)
            ArchiveEditPublisher.publish(rebuilt, archive, snapshot)
            assertArrayEquals(byteArrayOf(7, 8, 9, 10), archive.readBytes())
            assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".edit-backup") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedNonAtomicPublishRestoresOriginalAndCleansBackup() {
        val dir = Files.createTempDirectory("archive-publish-rollback-").toFile()
        val archive = File(dir, "sample.7z")
        val rebuilt = File(dir, "sample.rewrite")
        val original = byteArrayOf(11, 12, 13, 14, 15)
        try {
            archive.writeBytes(original)
            rebuilt.writeBytes(byteArrayOf(21, 22, 23))
            val snapshot = ArchiveEditLock.snapshot(archive)
            var calls = 0
            var failed = false
            try {
                ArchiveEditPublisher.publish(rebuilt = rebuilt, target = archive, expectedSource = snapshot) { source, target, _ ->
                    when (++calls) {
                        1 -> throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "forced fallback")
                        2 -> throw IOException("forced replacement failure")
                        else -> Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            } catch (_: IOException) {
                failed = true
            }
            assertTrue("publish failure must be reported", failed)
            assertArrayEquals("original archive must be restored", original, archive.readBytes())
            assertFalse("successful rollback must remove backup", dir.listFiles().orEmpty().any { it.name.endsWith(".edit-backup") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun externalChangeAfterAtomicFallbackIsNotOverwritten() {
        val dir = Files.createTempDirectory("archive-publish-external-").toFile()
        val archive = File(dir, "sample.zip")
        val rebuilt = File(dir, "sample.rewrite")
        val externalBytes = byteArrayOf(31, 32, 33, 34)
        try {
            archive.writeBytes(byteArrayOf(1, 2, 3, 4))
            rebuilt.writeBytes(byteArrayOf(8, 9, 10))
            val snapshot = ArchiveEditLock.snapshot(archive)
            var failed = false
            try {
                ArchiveEditPublisher.publish(rebuilt, archive, snapshot) { _, _, _ ->
                    archive.writeBytes(externalBytes)
                    Files.setLastModifiedTime(archive.toPath(), FileTime.fromMillis(snapshot.modifiedMillis + 10_000L))
                    throw AtomicMoveNotSupportedException("source", "target", "forced fallback")
                }
            } catch (_: IOException) {
                failed = true
            }
            assertTrue("external source change must reject fallback publication", failed)
            assertArrayEquals(externalBytes, archive.readBytes())
            assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".edit-backup") })
        } finally {
            dir.deleteRecursively()
        }
    }
    @Test
    fun interruptedBeforeAtomicCommitPreservesOriginal() {
        val dir = Files.createTempDirectory("archive-publish-cancel-").toFile()
        val archive = File(dir, "sample.zip")
        val rebuilt = File(dir, "sample.rewrite")
        val original = byteArrayOf(1, 4, 9, 16)
        try {
            archive.writeBytes(original)
            rebuilt.writeBytes(byteArrayOf(2, 3, 5, 7))
            val snapshot = ArchiveEditLock.snapshot(archive)
            Thread.currentThread().interrupt()
            var cancelled = false
            try {
                ArchiveEditPublisher.publish(rebuilt, archive, snapshot)
            } catch (_: InterruptedException) {
                cancelled = true
            } finally {
                Thread.interrupted()
            }
            assertTrue("interrupted publish must report cancellation", cancelled)
            assertArrayEquals("original archive must remain unchanged", original, archive.readBytes())
            assertTrue("rebuilt temp must remain available for caller cleanup", rebuilt.exists())
        } finally {
            Thread.interrupted()
            dir.deleteRecursively()
        }
    }


    @Test
    fun verifiedPublishWithBackupCleanupFailureKeepsNewArchiveAndJournal() {
        val dir = Files.createTempDirectory("archive-publish-cleanup-failure-").toFile()
        val archive = File(dir, "sample.zip")
        val rebuilt = File(dir, "sample.rewrite")
        val journals = File(dir, "journals")
        val previousJournalDirectory = ArchiveEditRecovery.journalDirectory()
        val original = byteArrayOf(1, 2, 3, 4)
        val updated = byteArrayOf(7, 8, 9, 10, 11)
        try {
            ArchiveEditRecovery.configure(journals)
            archive.writeBytes(original)
            rebuilt.writeBytes(updated)
            val snapshot = ArchiveEditLock.snapshot(archive)
            var moveCalls = 0
            var reportedCommittedCleanupFailure = false
            try {
                ArchiveEditPublisher.publish(rebuilt, archive, snapshot) { source, target, atomic ->
                    moveCalls++
                    if (atomic) {
                        throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "forced fallback")
                    }
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                    val backup = dir.listFiles().orEmpty().single { it.name.endsWith(".edit-backup") }
                    assertTrue(backup.delete())
                    assertTrue(backup.mkdir())
                    File(backup, "keep.txt").writeText("force cleanup failure")
                }
            } catch (error: IOException) {
                reportedCommittedCleanupFailure = error.message.orEmpty().contains("新归档已发布并通过完整性校验")
            }
            assertTrue("cleanup failure must be distinguished from failed publication", reportedCommittedCleanupFailure)
            assertArrayEquals("verified new archive must not be rolled back", updated, archive.readBytes())
            val journalFile = journals.listFiles().orEmpty().single { it.name.endsWith(".archive-edit.txn") }
            val retainedBackup = dir.listFiles().orEmpty().single { it.name.endsWith(".edit-backup") && it.isDirectory }
            assertTrue("backup artifact must be retained when cleanup cannot remove it", retainedBackup.isDirectory)
            assertTrue("the fallback publication path must be exercised", moveCalls >= 2)
            assertTrue(File(retainedBackup, "keep.txt").delete())
            val recovery = ArchiveEditRecovery.recoverAll()
            assertTrue("startup recovery should clean the retained transaction", recovery.cleaned == 1 && recovery.conflicts.isEmpty())
            assertFalse("startup recovery should remove the stale journal", journalFile.exists())
            assertFalse("startup recovery should remove the retained backup", retainedBackup.exists())
            assertArrayEquals("startup cleanup must not alter the verified new archive", updated, archive.readBytes())
        } finally {
            ArchiveEditRecovery.configure(previousJournalDirectory)
            dir.deleteRecursively()
        }
    }

    @Test
    fun symbolicLinkRebuiltArchiveIsRejected() {
        val dir = Files.createTempDirectory("archive-publish-link-").toFile()
        val archive = File(dir, "sample.zip")
        val real = File(dir, "real.rewrite")
        val link = File(dir, "sample.rewrite")
        val original = byteArrayOf(3, 6, 9)
        try {
            archive.writeBytes(original)
            real.writeBytes(byteArrayOf(8, 8, 8))
            try {
                Files.createSymbolicLink(link.toPath(), real.toPath())
            } catch (_: UnsupportedOperationException) {
                return
            } catch (_: java.nio.file.FileSystemException) {
                return
            }
            var rejected = false
            try {
                ArchiveEditPublisher.publish(link, archive, ArchiveEditLock.snapshot(archive))
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue("symbolic link temp must be rejected", rejected)
            assertArrayEquals(original, archive.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

}
