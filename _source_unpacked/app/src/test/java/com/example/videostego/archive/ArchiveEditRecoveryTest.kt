package com.example.videostego.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ArchiveEditRecoveryTest {
    @Test
    fun missingTargetIsRestoredFromVerifiedBackup() {
        val root = Files.createTempDirectory("archive-recovery-restore-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives")
        archiveDir.mkdirs()
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.zip")
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.zip.$id.edit-backup")
        val restore = File(archiveDir, ".sample.zip.$id.restore")
        val original = byteArrayOf(1, 3, 5, 7, 9)
        try {
            backup.writeBytes(original)
            ArchiveEditRecovery.write(
                ArchiveEditRecovery.Journal(
                    id, target, backup, restore,
                    original.size.toLong(), ArchiveEditRecovery.crc32(backup),
                    4L, 0L, "PUBLISHING"
                )
            )
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(1, report.recovered)
            assertTrue(report.conflicts.isEmpty())
            assertArrayEquals(original, target.readBytes())
            assertTrue(!backup.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unknownExistingTargetIsNeverOverwritten() {
        val root = Files.createTempDirectory("archive-recovery-conflict-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives")
        archiveDir.mkdirs()
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.7z")
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.7z.$id.edit-backup")
        val restore = File(archiveDir, ".sample.7z.$id.restore")
        val original = byteArrayOf(2, 4, 6, 8)
        val external = byteArrayOf(11, 12, 13)
        try {
            backup.writeBytes(original)
            target.writeBytes(external)
            ArchiveEditRecovery.write(
                ArchiveEditRecovery.Journal(
                    id, target, backup, restore,
                    original.size.toLong(), ArchiveEditRecovery.crc32(backup),
                    5L, 1L, "PUBLISHING"
                )
            )
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(0, report.recovered)
            assertEquals(1, report.conflicts.size)
            assertArrayEquals(external, target.readBytes())
            assertTrue("verified backup must be retained", backup.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun alreadyPublishedNewArchiveIsAcceptedAndBackupCleaned() {
        val root = Files.createTempDirectory("archive-recovery-committed-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives")
        archiveDir.mkdirs()
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.zip")
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.zip.$id.edit-backup")
        val restore = File(archiveDir, ".sample.zip.$id.restore")
        val original = byteArrayOf(1, 2, 3)
        val updated = byteArrayOf(7, 8, 9, 10)
        try {
            target.writeBytes(updated)
            backup.writeBytes(original)
            ArchiveEditRecovery.write(
                ArchiveEditRecovery.Journal(
                    id, target, backup, restore,
                    original.size.toLong(), ArchiveEditRecovery.crc32(backup),
                    updated.size.toLong(), ArchiveEditRecovery.crc32(target), "PUBLISHING"
                )
            )
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(1, report.cleaned)
            assertTrue(report.conflicts.isEmpty())
            assertArrayEquals(updated, target.readBytes())
            assertTrue(!backup.exists())
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun failedBackupCleanupRetainsJournalForRetry() {
        val root = Files.createTempDirectory("archive-recovery-cleanup-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives")
        archiveDir.mkdirs()
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.zip")
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.zip.$id.edit-backup")
        val restore = File(archiveDir, ".sample.zip.$id.restore")
        val original = byteArrayOf(1, 2, 3)
        val updated = byteArrayOf(4, 5, 6, 7)
        try {
            target.writeBytes(updated)
            backup.writeBytes(original)
            val journal = ArchiveEditRecovery.Journal(
                id, target, backup, restore,
                original.size.toLong(), ArchiveEditRecovery.crc32(backup),
                updated.size.toLong(), ArchiveEditRecovery.crc32(target), "COMMITTED"
            )
            ArchiveEditRecovery.write(journal)
            val journalFile = File(journals, "$id.archive-edit.txn")
            // A directory at the backup path forces deletion to fail deterministically.
            assertTrue(backup.delete())
            assertTrue(backup.mkdir())
            File(backup, "keep.txt").writeText("prevent directory deletion")
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals("cleanup failure must be reported as a recovery conflict", 1, report.conflicts.size)
            assertTrue("journal must remain available for a later retry", journalFile.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun invalidTransactionPhaseIsReportedAsConflict() {
        val root = Files.createTempDirectory("archive-recovery-phase-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives")
        archiveDir.mkdirs()
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.zip")
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.zip.$id.edit-backup")
        val restore = File(archiveDir, ".sample.zip.$id.restore")
        try {
            target.writeBytes(byteArrayOf(1, 2, 3))
            backup.writeBytes(byteArrayOf(4, 5, 6))
            ArchiveEditRecovery.write(
                ArchiveEditRecovery.Journal(
                    id, target, backup, restore,
                    3L, ArchiveEditRecovery.crc32(backup),
                    3L, ArchiveEditRecovery.crc32(target), "UNKNOWN_PHASE"
                )
            )
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(1, report.conflicts.size)
            assertTrue(backup.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupRecoveryGateBlocksEditorsUntilRecoveryCompletes() {
        val root = Files.createTempDirectory("archive-recovery-gate-").toFile()
        val journals = File(root, "journals")
        val recoveryEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRecovery = java.util.concurrent.CountDownLatch(1)
        val editorStarted = java.util.concurrent.CountDownLatch(1)
        val editorFinished = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        try {
            ArchiveEditRecovery.initialize(journals) {
                recoveryEntered.countDown()
                releaseRecovery.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue("startup recovery callback should be reached", recoveryEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val editor = Thread {
                editorStarted.countDown()
                try {
                    ArchiveEditRecovery.awaitStartupRecovery()
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    editorFinished.countDown()
                }
            }
            editor.start()
            assertTrue(editorStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(
                "editor must remain blocked while startup recovery is active",
                !editorFinished.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)
            )
            releaseRecovery.countDown()
            assertTrue("editor should continue after recovery", editorFinished.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("editor gate should not fail", failure.get() == null)
            editor.join(1000)
        } finally {
            releaseRecovery.countDown()
            root.deleteRecursively()
        }
    }


    @Test
    fun symlinkJournalIsRejectedWithoutReadingItsTarget() {
        val root = Files.createTempDirectory("archive-recovery-journal-link-").toFile()
        val journals = File(root, "journals").apply { mkdirs() }
        val outside = File(root, "outside.txn").apply { writeText("must not be read") }
        val link = File(journals, "12345678-1234-1234-1234-123456789012.archive-edit.txn")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            ArchiveEditRecovery.configure(journals)
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(1, report.conflicts.size)
            assertTrue("journal symlink must be retained for inspection", Files.isSymbolicLink(link.toPath()))
            assertTrue(outside.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun symlinkBackupIsRejectedAndNeverUsedForRestore() {
        val root = Files.createTempDirectory("archive-recovery-backup-link-").toFile()
        val journals = File(root, "journals").apply { mkdirs() }
        val archiveDir = File(root, "archives").apply { mkdirs() }
        val target = File(archiveDir, "sample.zip")
        val outside = File(root, "outside.bin").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val id = "12345678-1234-1234-1234-123456789012"
        val backup = File(archiveDir, ".sample.zip.$id.edit-backup")
        val restore = File(archiveDir, ".sample.zip.$id.restore")
        try {
            Files.createSymbolicLink(backup.toPath(), outside.toPath())
            ArchiveEditRecovery.configure(journals)
            ArchiveEditRecovery.write(
                ArchiveEditRecovery.Journal(
                    id, target, backup, restore,
                    3L, ArchiveEditRecovery.crc32(outside),
                    4L, 1L, "PUBLISHING"
                )
            )
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(1, report.conflicts.size)
            assertTrue("target must not be restored from a linked backup", !target.exists())
            assertTrue("backup link must remain untouched", Files.isSymbolicLink(backup.toPath()))
            assertArrayEquals(byteArrayOf(9, 8, 7), outside.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun multiplePendingTransactionsForSameTargetAreQuarantinedWithoutMutation() {
        val root = Files.createTempDirectory("archive-recovery-duplicate-target-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives").apply { mkdirs() }
        ArchiveEditRecovery.configure(journals)
        val target = File(archiveDir, "sample.zip")
        val ids = listOf(
            "12345678-1234-1234-1234-123456789012",
            "22345678-1234-1234-1234-123456789012"
        )
        val backups = ids.map { File(archiveDir, ".sample.zip.$it.edit-backup") }
        val originals = listOf(byteArrayOf(1, 2, 3), byteArrayOf(7, 8, 9, 10))
        try {
            ids.forEachIndexed { index, id ->
                backups[index].writeBytes(originals[index])
                ArchiveEditRecovery.write(
                    ArchiveEditRecovery.Journal(
                        id, target, backups[index], File(archiveDir, ".sample.zip.$id.restore"),
                        originals[index].size.toLong(), ArchiveEditRecovery.crc32(backups[index]),
                        99L, 123L, "PUBLISHING"
                    )
                )
            }
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals("ambiguous target must not be restored by arbitrary iteration order", 0, report.recovered)
            assertEquals(2, report.conflicts.size)
            assertTrue("target must remain absent", !target.exists())
            backups.forEachIndexed { index, backup ->
                assertArrayEquals("each backup must remain untouched", originals[index], backup.readBytes())
                assertTrue(File(journals, "${ids[index]}.archive-edit.txn").exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun independentPendingTransactionsRecoverInOneScan() {
        val root = Files.createTempDirectory("archive-recovery-independent-").toFile()
        val journals = File(root, "journals")
        val archiveDir = File(root, "archives").apply { mkdirs() }
        ArchiveEditRecovery.configure(journals)
        val ids = listOf(
            "32345678-1234-1234-1234-123456789012",
            "42345678-1234-1234-1234-123456789012"
        )
        val originals = listOf(byteArrayOf(2, 4, 6), byteArrayOf(1, 3, 5, 7))
        val targets = listOf(File(archiveDir, "one.zip"), File(archiveDir, "two.7z"))
        try {
            ids.forEachIndexed { index, id ->
                val backup = File(archiveDir, ".${targets[index].name}.$id.edit-backup")
                backup.writeBytes(originals[index])
                ArchiveEditRecovery.write(
                    ArchiveEditRecovery.Journal(
                        id, targets[index], backup,
                        File(archiveDir, ".${targets[index].name}.$id.restore"),
                        originals[index].size.toLong(), ArchiveEditRecovery.crc32(backup),
                        88L, 99L, "PUBLISHING"
                    )
                )
            }
            val report = ArchiveEditRecovery.recoverAll()
            assertEquals(2, report.recovered)
            assertTrue(report.conflicts.isEmpty())
            targets.forEachIndexed { index, target ->
                assertArrayEquals(originals[index], target.readBytes())
            }
        } finally {
            root.deleteRecursively()
        }
    }

}
