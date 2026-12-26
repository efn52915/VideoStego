package com.example.videostego.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.CancellationException

class ResumableAeadArchiveTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun key() = SecretKeySpec(ByteArray(32) { (it * 11 + 3).toByte() }, "AES")

    @Test fun multiFileRoundTripPublishesOnlyCompleteDirectory() {
        val root = temporary.newFolder("inputs")
        val first = File(root, "first.bin").apply { writeBytes(ByteArray(1_500_123) { (it * 7).toByte() }) }
        val second = File(root, "second.bin").apply { writeBytes(ByteArray(333_777) { (it * 13).toByte() }) }
        val packageDir = File(temporary.root, "package")
        val result = ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("视频/第一.bin", first), ResumableAeadArchive.Input("docs/second.bin", second)),
            packageDir, "archive-roundtrip", key()
        )
        assertTrue(result.manifest.isFile)
        assertEquals(2, result.payloads.size)
        val output = File(temporary.root, "restored")
        ResumableAeadArchive.decrypt(packageDir, output, "extract-roundtrip", key())
        assertArrayEquals(first.readBytes(), File(output, "视频/第一.bin").readBytes())
        assertArrayEquals(second.readBytes(), File(output, "docs/second.bin").readBytes())
    }

    @Test fun cancelledArchiveCanResumeWithoutReencryptingCommittedPayloads() {
        val a = File(temporary.root, "a.bin").apply { writeBytes(ByteArray(1_200_000) { 1 }) }
        val b = File(temporary.root, "b.bin").apply { writeBytes(ByteArray(1_300_000) { 2 }) }
        val packageDir = File(temporary.root, "package")
        var cancel = false
        try {
            ResumableAeadArchive.encrypt(
                listOf(ResumableAeadArchive.Input("a.bin", a), ResumableAeadArchive.Input("b.bin", b)),
                packageDir, "archive-resume", key(), cancelled = { cancel },
                onProgress = { if (it.currentPath == "b.bin") cancel = true }
            )
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertFalse(File(packageDir, "manifest.sg3m").exists())
        val completedPayloads = packageDir.listFiles()?.filter { it.name.endsWith(".sgcm3") }?.size ?: 0
        assertEquals(1, completedPayloads)
        val result = ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("a.bin", a), ResumableAeadArchive.Input("b.bin", b)),
            packageDir, "archive-resume", key(), cancelled = { false }
        )
        assertTrue(result.manifest.isFile)
        assertEquals(2, result.payloads.size)
    }

    @Test fun cancelledExtractionResumesIntoTheSamePrivateDirectory() {
        val source = File(temporary.root, "resume-extract.bin").apply { writeBytes(ByteArray(3 * 1024 * 1024 + 17) { (it * 5).toByte() }) }
        val packageDir = File(temporary.root, "resume-extract-package")
        ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("nested/resume.bin", source)), packageDir, "archive-extract-source", key()
        )
        val destination = File(temporary.root, "resume-extract-output")
        var cancel = false
        try {
            ResumableAeadArchive.decrypt(
                packageDir, destination, "archive-extract-resume", key(), cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true }
            )
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertFalse(destination.exists())
        val staging = File(temporary.root, ".resume-extract-output.archive-extract-resume.sg3-extracting")
        assertTrue(staging.isDirectory)
        assertTrue(File(staging, "nested/.resume.bin.archive-extract-resume_" +
            java.security.MessageDigest.getInstance("SHA-256").digest("nested/resume.bin".toByteArray()).joinToString("") { "%02x".format(it) }.take(24) +
            ".sgcm3.decrypt.resume").isFile)
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-extract-resume", key(), cancelled = { false })
        assertArrayEquals(source.readBytes(), File(destination, "nested/resume.bin").readBytes())
    }

    @Test fun retryableArchiveFailurePreservesCompletedFileForNextAttempt() {
        val source = File(temporary.root, "retry-archive.bin").apply { writeBytes(ByteArray(1_500_000) { (it * 23).toByte() }) }
        val packageDir = File(temporary.root, "retry-archive-package")
        ResumableAeadArchive.encrypt(listOf(ResumableAeadArchive.Input("retry.bin", source)), packageDir, "archive-io-source", key())
        val destination = File(temporary.root, "retry-archive-output")
        var injected = false
        try {
            ResumableAeadArchive.decrypt(
                packageDir, destination, "archive-io-retry", key(), cancelled = { false },
                onProgress = { if (!injected && it.completedBytes >= it.totalBytes) { injected = true; throw java.io.IOException("temporary I/O publication failure") } },
                preserveOnFailure = { it is java.io.IOException }
            )
            fail("expected transient I/O failure")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        val staging = File(temporary.root, ".retry-archive-output.archive-io-retry.sg3-extracting")
        assertTrue(staging.isDirectory)
        assertTrue(staging.walkTopDown().any { it.name.endsWith(".decrypt.resume") })
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-io-retry", key(), cancelled = { false })
        assertArrayEquals(source.readBytes(), File(destination, "retry.bin").readBytes())
    }

    @Test fun completedDirectoryIsRecoveredAndPartialPostCommitDirectoryIsRepaired() {
        val first = File(temporary.root, "crash-first.bin").apply { writeBytes(ByteArray(1_100_000) { (it * 3).toByte() }) }
        val second = File(temporary.root, "crash-second.bin").apply { writeBytes(ByteArray(1_300_000) { (it * 7).toByte() }) }
        val packageDir = File(temporary.root, "crash-publish-package")
        ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("first.bin", first), ResumableAeadArchive.Input("second.bin", second)),
            packageDir, "archive-crash-publish", key()
        )
        val destination = File(temporary.root, "crash-publish-output")
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-crash-publish-extract", key())
        // A retry after directory rename but before the outer checkpoint commit is idempotent.
        assertEquals(destination.canonicalFile, ResumableAeadArchive.decrypt(
            packageDir, destination, "archive-crash-publish-extract", key()
        ).canonicalFile)
        // Simulate the outer extraction store moving one file before process death.
        assertTrue(File(destination, "first.bin").delete())
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-crash-publish-extract", key())
        assertArrayEquals(first.readBytes(), File(destination, "first.bin").readBytes())
        assertArrayEquals(second.readBytes(), File(destination, "second.bin").readBytes())
    }

    @Test fun existingDestinationWithSameLengthCorruptionIsNotAcceptedAsComplete() {
        val source = File(temporary.root, "same-length-source.bin").apply {
            writeBytes(ByteArray(512 * 1024 + 37) { (it * 19 + 5).toByte() })
        }
        val packageDir = File(temporary.root, "same-length-package")
        ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("same-length.bin", source)),
            packageDir, "archive-same-length", key()
        )
        val destination = File(temporary.root, "same-length-output")
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-same-length-extract", key())
        val restored = File(destination, "same-length.bin")
        val corrupted = restored.readBytes()
        corrupted[corrupted.lastIndex / 2] = (corrupted[corrupted.lastIndex / 2].toInt() xor 0x55).toByte()
        restored.writeBytes(corrupted)
        assertEquals("tampering keeps the same length", source.length(), restored.length())

        // Re-entry must hash the already-published directory, detect the corruption, and repair it.
        ResumableAeadArchive.decrypt(packageDir, destination, "archive-same-length-extract", key())
        assertArrayEquals(source.readBytes(), restored.readBytes())
    }

    @Test fun damagedManifestNeverPublishesPlaintext() {
        val source = File(temporary.root, "secret.bin").apply { writeBytes(ByteArray(900_000) { it.toByte() }) }
        val packageDir = File(temporary.root, "package")
        ResumableAeadArchive.encrypt(
            listOf(ResumableAeadArchive.Input("secret.bin", source)), packageDir, "archive-tamper", key()
        )
        val manifest = File(packageDir, "manifest.sg3m")
        val bytes = manifest.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x40).toByte()
        manifest.writeBytes(bytes)
        val destination = File(temporary.root, "restored")
        try {
            ResumableAeadArchive.decrypt(packageDir, destination, "archive-tamper", key())
            fail("expected authentication failure")
        } catch (_: Exception) { }
        assertFalse(destination.exists())
        assertFalse(File(temporary.root, ".restored.archive-tamper.sg3-extracting").exists())
    }

    @Test fun rejectsPathPrefixConflictsAndDuplicatePathsBeforeWriting() {
        val file = File(temporary.root, "input.bin").apply { writeText("x") }
        val output = File(temporary.root, "package")
        try {
            ResumableAeadArchive.encrypt(
                listOf(ResumableAeadArchive.Input("a", file), ResumableAeadArchive.Input("a/b", file)),
                output, "archive-path", key()
            )
            fail("expected path conflict")
        } catch (_: Exception) { }
        assertFalse(File(output, "manifest.sg3m").exists())
    }
}
