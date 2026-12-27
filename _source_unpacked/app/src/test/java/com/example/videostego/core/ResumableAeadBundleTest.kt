package com.example.videostego.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class ResumableAeadBundleTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun bundlePackagingReportsByteProgressInsteadOfAppearingStuckAfterEncryption() {
        val source = File(temporary.root, "large-source.bin").apply {
            writeBytes(ByteArray(3 * 1024 * 1024 + 73) { (it * 23).toByte() })
        }
        val bundle = File(temporary.root, "progress-bundle.sg3")
        val updates = mutableListOf<Pair<Long, Long>>()
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("large-source.bin", source)),
            bundle, File(temporary.root, "progress-work"), "bundle-progress",
            "progress password".toCharArray(), "ABC123", 150_000,
            onPackagingProgress = { done, total -> updates += done to total }
        )
        assertTrue("packaging phase must emit byte progress", updates.size > 1)
        assertEquals(0L, updates.first().first)
        assertEquals(updates.first().second, updates.last().first)
        assertTrue(updates.zipWithNext().all { (a, b) -> b.first >= a.first })
    }

    @Test fun multiFileBundleRoundTripsAndPreservesRelativePaths() {
        val inputRoot = temporary.newFolder("inputs")
        val first = File(inputRoot, "first.bin").apply { writeBytes(ByteArray(1_350_123) { (it * 7).toByte() }) }
        val second = File(inputRoot, "second.bin").apply { writeBytes(ByteArray(277_777) { (it * 13).toByte() }) }
        val bundle = File(temporary.root, "payload.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("folder/first.bin", first), ResumableAeadArchive.Input("second.bin", second)),
            bundle, File(temporary.root, "work"), "bundle-roundtrip", "correct horse".toCharArray(), "ABC123", 150_000
        )
        assertTrue(ResumableAeadBundle.isBundle(bundle))
        val output = File(temporary.root, "restored")
        ResumableAeadBundle.decrypt(
            bundle, output, File(temporary.root, "decrypt-work"), "bundle-extract", "correct horse".toCharArray(), "ABC123", 150_000
        )
        assertArrayEquals(first.readBytes(), File(output, "folder/first.bin").readBytes())
        assertArrayEquals(second.readBytes(), File(output, "second.bin").readBytes())
    }

    @Test fun wrongPasswordOrTagAndTamperedPayloadNeverPublishFiles() {
        val source = File(temporary.root, "secret.bin").apply { writeBytes(ByteArray(1_100_000) { it.toByte() }) }
        val bundle = File(temporary.root, "payload.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("secret.bin", source)), bundle,
            File(temporary.root, "work"), "bundle-auth", "correct horse".toCharArray(), "ABC123", 150_000
        )
        listOf("wrong password" to "ABC123", "correct horse" to "XYZ789").forEachIndexed { index, pair ->
            val output = File(temporary.root, "wrong-$index")
            try {
                ResumableAeadBundle.decrypt(
                    bundle, output, File(temporary.root, "wrong-work-$index"), "extract-$index",
                    pair.first.toCharArray(), pair.second, 150_000
                )
                fail("wrong credentials were accepted")
            } catch (_: Exception) { }
            assertFalse(output.exists())
        }
        val tampered = File(temporary.root, "tampered.sg3").apply {
            writeBytes(bundle.readBytes().also { bytes -> bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x20).toByte() })
        }
        val output = File(temporary.root, "tampered-output")
        try {
            ResumableAeadBundle.decrypt(
                tampered, output, File(temporary.root, "tamper-work"), "extract-tamper",
                "correct horse".toCharArray(), "ABC123", 150_000
            )
            fail("tampered payload was accepted")
        } catch (_: Exception) { }
        assertFalse(output.exists())
    }

    @Test fun cancelledBundleExtractionResumesAuthenticatedPlaintextBlocks() {
        val source = File(temporary.root, "decrypt-source.bin").apply {
            writeBytes(ByteArray(3 * 1024 * 1024 + 41) { (it * 19).toByte() })
        }
        val bundle = File(temporary.root, "decrypt-payload.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("nested/source.bin", source)), bundle,
            File(temporary.root, "encrypt-work"), "bundle-decrypt-resume-source",
            "resume password".toCharArray(), "ABC123", 150_000
        )
        val output = File(temporary.root, "decrypt-restored")
        val decryptWork = File(temporary.root, "decrypt-work")
        var cancelled = false
        try {
            ResumableAeadBundle.decrypt(
                bundle, output, decryptWork, "bundle-decrypt-resume",
                "resume password".toCharArray(), "ABC123", 150_000,
                cancelled = { cancelled },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancelled = true }
            )
            fail("expected extraction cancellation")
        } catch (_: CancellationException) { }
        assertFalse(output.exists())
        assertTrue(File(temporary.root, ".decrypt-restored.bundle-decrypt-resume.sg3-extracting").isDirectory)
        val packageDirectory = File(decryptWork, "package_bundle-decrypt-resume")
        assertTrue("completed encrypted transport package must survive pause/cancel", packageDirectory.isDirectory)
        assertTrue(File(packageDirectory, ".complete").isFile)
        val stagedPayload = packageDirectory.listFiles().orEmpty().first { it.name.endsWith(".sgcm3") }
        val stagedPayloadModified = stagedPayload.lastModified()
        var secondPause = false
        try {
            ResumableAeadBundle.decrypt(
                bundle, output, decryptWork, "bundle-decrypt-resume",
                "resume password".toCharArray(), "ABC123", 150_000,
                cancelled = { secondPause },
                onProgress = { secondPause = true }
            )
            fail("expected second pause")
        } catch (_: CancellationException) { }
        assertEquals("ready encrypted package is reused after another pause", stagedPayloadModified, stagedPayload.lastModified())
        ResumableAeadBundle.decrypt(
            bundle, output, decryptWork, "bundle-decrypt-resume",
            "resume password".toCharArray(), "ABC123", 150_000,
            cancelled = { false }
        )
        assertArrayEquals(source.readBytes(), File(output, "nested/source.bin").readBytes())
        assertFalse("successful extraction removes private encrypted package staging", packageDirectory.exists())
        // Re-entry after the archive directory was published is idempotent; a partial
        // outer extraction-store move is repaired from the authenticated bundle.
        ResumableAeadBundle.decrypt(
            bundle, output, decryptWork, "bundle-decrypt-resume",
            "resume password".toCharArray(), "ABC123", 150_000, cancelled = { false }
        )
        assertTrue(File(output, "nested/source.bin").delete())
        ResumableAeadBundle.decrypt(
            bundle, output, decryptWork, "bundle-decrypt-resume",
            "resume password".toCharArray(), "ABC123", 150_000, cancelled = { false }
        )
        assertArrayEquals(source.readBytes(), File(output, "nested/source.bin").readBytes())
    }

    @Test fun retryableBundleExtractionFailureKeepsPrivateWorkForRetry() {
        val source = File(temporary.root, "retry-source.bin").apply { writeBytes(ByteArray(2 * 1024 * 1024 + 7) { (it * 29).toByte() }) }
        val bundle = File(temporary.root, "retry-bundle.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("retry/source.bin", source)), bundle,
            File(temporary.root, "retry-encrypt-work"), "bundle-retry-source",
            "retry password".toCharArray(), "ABC123", 150_000
        )
        val output = File(temporary.root, "retry-bundle-output")
        val work = File(temporary.root, "retry-decrypt-work")
        var injected = false
        try {
            ResumableAeadBundle.decrypt(
                bundle, output, work, "bundle-retry-extract", "retry password".toCharArray(), "ABC123", 150_000,
                cancelled = { false },
                onProgress = { if (!injected && it.completedBytes >= 1024 * 1024) { injected = true; throw java.io.IOException("temporary I/O callback failure") } },
                preserveOnFailure = { it is java.io.IOException }
            )
            fail("expected transient I/O failure")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        assertTrue(File(temporary.root, ".retry-bundle-output.bundle-retry-extract.sg3-extracting").isDirectory)
        val packageDirectory = File(work, "package_bundle-retry-extract")
        assertTrue(packageDirectory.isDirectory)
        assertTrue(File(packageDirectory, ".complete").isFile)
        ResumableAeadBundle.decrypt(
            bundle, output, work, "bundle-retry-extract", "retry password".toCharArray(), "ABC123", 150_000,
            cancelled = { false }
        )
        assertArrayEquals(source.readBytes(), File(output, "retry/source.bin").readBytes())
        assertFalse("successful retry removes private encrypted package staging", packageDirectory.exists())
    }

    @Test fun cancelledBundleResumesCommittedPerFilePayloads() {
        val first = File(temporary.root, "first.bin").apply { writeBytes(ByteArray(1_200_000) { 1 }) }
        val second = File(temporary.root, "second.bin").apply { writeBytes(ByteArray(1_300_000) { 2 }) }
        val bundle = File(temporary.root, "payload.sg3")
        val work = File(temporary.root, "work")
        var cancelled = false
        try {
            ResumableAeadBundle.encrypt(
                listOf(ResumableAeadArchive.Input("first.bin", first), ResumableAeadArchive.Input("second.bin", second)),
                bundle, work, "bundle-resume", "pass".toCharArray(), "ABC123", 150_000,
                cancelled = { cancelled }, onProgress = { if (it.currentPath == "second.bin") cancelled = true }
            )
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertFalse(bundle.exists())
        assertTrue(File(work, "archive").listFiles().orEmpty().any { it.name.endsWith(".sgcm3") })
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("first.bin", first), ResumableAeadArchive.Input("second.bin", second)),
            bundle, work, "bundle-resume", "pass".toCharArray(), "ABC123", 150_000
        )
        assertTrue(bundle.isFile)
        val output = File(temporary.root, "restored")
        ResumableAeadBundle.decrypt(
            bundle, output, File(temporary.root, "decrypt-work"), "bundle-resume-extract",
            "pass".toCharArray(), "ABC123", 150_000
        )
        assertArrayEquals(first.readBytes(), File(output, "first.bin").readBytes())
        assertArrayEquals(second.readBytes(), File(output, "second.bin").readBytes())
    }
    @Test fun interruptedOuterPayloadCopyResumesFromDurableByteCheckpoint() {
        val source = File(temporary.root, "outer-copy-source.bin").apply {
            writeBytes(ByteArray(20 * 1024 * 1024 + 137) { (it * 31).toByte() })
        }
        val bundle = File(temporary.root, "outer-copy-bundle.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("large/source.bin", source)), bundle,
            File(temporary.root, "outer-copy-encrypt-work"), "outer-copy-source-task",
            "outer copy password".toCharArray(), "ABC123", 150_000
        )
        val output = File(temporary.root, "outer-copy-output")
        val work = File(temporary.root, "outer-copy-work")
        val packageDirectory = File(work, "package_outer-copy-extract")
        var injected = false
        try {
            ResumableAeadBundle.decrypt(
                bundle, output, work, "outer-copy-extract", "outer copy password".toCharArray(), "ABC123", 150_000,
                cancelled = { false },
                preserveOnFailure = { it is java.io.IOException },
                packageCopyFaultInjector = {
                    if (!injected && it == "payload_checkpoint") {
                        injected = true
                        throw java.io.IOException("simulated process interruption after durable package checkpoint")
                    }
                }
            )
            fail("expected injected package-copy interruption")
        } catch (_: java.io.IOException) { }
        assertTrue("fault must occur after a durable copy checkpoint", injected)
        val partial = packageDirectory.listFiles().orEmpty().first { it.name.endsWith(".part") && it.name != ".manifest.sg3m.part" }
        val journal = File(packageDirectory, ".${partial.name.removePrefix(".").removeSuffix(".part")}.resume")
        assertTrue("partial encrypted payload is retained", partial.isFile)
        assertTrue("durable byte journal is retained", journal.isFile)
        val committedLength = partial.length()
        assertTrue("copy stopped at an intermediate checkpoint", committedLength >= 8L * 1024L * 1024L)
        assertTrue("copy did not reach the complete payload", committedLength < bundle.length())

        ResumableAeadBundle.decrypt(
            bundle, output, work, "outer-copy-extract", "outer copy password".toCharArray(), "ABC123", 150_000,
            cancelled = { false }
        )
        assertArrayEquals(source.readBytes(), File(output, "large/source.bin").readBytes())
        assertFalse("successful extraction removes package staging", packageDirectory.exists())
    }

    @Test fun corruptedOuterPayloadCheckpointIsDiscardedAndSafelyRecopied() {
        val source = File(temporary.root, "corrupt-copy-source.bin").apply {
            writeBytes(ByteArray(10 * 1024 * 1024 + 29) { (it * 17).toByte() })
        }
        val bundle = File(temporary.root, "corrupt-copy-bundle.sg3")
        ResumableAeadBundle.encrypt(
            listOf(ResumableAeadArchive.Input("corrupt/source.bin", source)), bundle,
            File(temporary.root, "corrupt-copy-encrypt-work"), "corrupt-copy-source-task",
            "corrupt copy password".toCharArray(), "ABC123", 150_000
        )
        val output = File(temporary.root, "corrupt-copy-output")
        val work = File(temporary.root, "corrupt-copy-work")
        val packageDirectory = File(work, "package_corrupt-copy-extract")
        var injected = false
        try {
            ResumableAeadBundle.decrypt(
                bundle, output, work, "corrupt-copy-extract", "corrupt copy password".toCharArray(), "ABC123", 150_000,
                preserveOnFailure = { it is java.io.IOException },
                packageCopyFaultInjector = {
                    if (!injected && it == "payload_checkpoint") {
                        injected = true
                        throw java.io.IOException("simulated interruption")
                    }
                }
            )
            fail("expected interrupted package copy")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        val partial = packageDirectory.listFiles().orEmpty().first { it.name.endsWith(".part") && it.name != ".manifest.sg3m.part" }
        java.io.RandomAccessFile(partial, "rw").use { file ->
            file.seek(0L)
            file.writeByte(file.readByte().toInt() xor 0x55)
            file.fd.sync()
        }
        ResumableAeadBundle.decrypt(
            bundle, output, work, "corrupt-copy-extract", "corrupt copy password".toCharArray(), "ABC123", 150_000
        )
        assertArrayEquals(source.readBytes(), File(output, "corrupt/source.bin").readBytes())
        assertFalse(packageDirectory.exists())
    }

}
