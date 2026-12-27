package com.example.videostego.archive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ArchiveEditLockTest {
    @Test
    fun sameArchiveEditsAreSerialized() {
        val archive = Files.createTempFile("archive-edit-lock-", ".zip").toFile()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val overlap = AtomicBoolean(false)
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val first = Thread {
            ArchiveEditLock.withArchiveLock(archive) {
                active.incrementAndGet()
                firstEntered.countDown()
                try {
                    releaseFirst.await(3, TimeUnit.SECONDS)
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val second = Thread {
            ArchiveEditLock.withArchiveLock(archive) {
                if (active.incrementAndGet() > 1) overlap.set(true)
                active.decrementAndGet()
                secondEntered.countDown()
            }
        }
        try {
            first.start()
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            second.start()
            assertFalse("second edit must wait for the first edit", secondEntered.await(150, TimeUnit.MILLISECONDS))
            releaseFirst.countDown()
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            first.join(2000)
            second.join(2000)
            assertFalse(overlap.get())
        } finally {
            releaseFirst.countDown()
            first.join(2000)
            second.join(2000)
            archive.delete()
        }
    }

    @Test
    fun snapshotDetectsReplacementEvenWhenLengthAndTimestampMatch() {
        val dir = Files.createTempDirectory("archive-snapshot-").toFile()
        val archive = File(dir, "source.zip")
        val replacement = File(dir, "replacement.zip")
        try {
            archive.writeBytes(byteArrayOf(1, 2, 3, 4))
            val snapshot = ArchiveEditLock.snapshot(archive)
            replacement.writeBytes(byteArrayOf(4, 3, 2, 1))
            replacement.setLastModified(archive.lastModified())
            Files.move(replacement.toPath(), archive.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            if (snapshot.fileKey != null) {
                assertFalse(snapshot.stillMatches(archive))
            } else {
                // Some Android filesystems do not expose fileKey; size/time remain the fallback.
                assertTrue(snapshot.stillMatches(archive))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
