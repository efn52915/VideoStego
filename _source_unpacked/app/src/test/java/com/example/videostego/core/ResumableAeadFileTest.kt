package com.example.videostego.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import javax.crypto.spec.SecretKeySpec

class ResumableAeadFileTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun key(seed: Int = 7) = SecretKeySpec(ByteArray(32) { (it * 13 + seed).toByte() }, "AES")

    private fun source(name: String, size: Int): File {
        val file = File(temporary.root, name)
        FileOutputStream(file).use { output ->
            val buffer = ByteArray(64 * 1024)
            var position = 0
            while (position < size) {
                val count = minOf(buffer.size, size - position)
                for (i in 0 until count) buffer[i] = ((position + i) * 31 + 17).toByte()
                output.write(buffer, 0, count)
                position += count
            }
        }
        return file
    }

    private fun bytes(file: File) = FileInputStream(file).use { it.readBytes() }

    @Test fun encryptDecryptRoundTripAcrossMultipleChunks() {
        val input = source("input.bin", 2 * 1024 * 1024 + 12345)
        val encrypted = File(temporary.root, "payload.sgcm")
        val decrypted = File(temporary.root, "restored.bin")
        ResumableAeadFile.encrypt(input, encrypted, "task-roundtrip", key())
        ResumableAeadFile.decrypt(encrypted, decrypted, key())
        assertArrayEquals(bytes(input), bytes(decrypted))
    }

    @Test fun cancellationKeepsCheckpointAndNextCallResumes() {
        val input = source("resume.bin", 3 * 1024 * 1024 + 77)
        val encrypted = File(temporary.root, "resume.sgcm")
        var cancel = false
        try {
            ResumableAeadFile.encrypt(input, encrypted, "task-resume", key(),
                cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true })
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertTrue(File(temporary.root, ".resume.sgcm.task-resume.sgcm3.part").isFile)
        assertTrue(File(temporary.root, ".resume.sgcm.task-resume.sgcm3.resume").isFile)
        cancel = false
        ResumableAeadFile.encrypt(input, encrypted, "task-resume", key(), cancelled = { false })
        val restored = File(temporary.root, "resume-restored.bin")
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun changedSourceDoesNotReuseOldCheckpoint() {
        val input = source("mutable.bin", 2 * 1024 * 1024)
        val encrypted = File(temporary.root, "mutable.sgcm")
        var cancel = false
        try {
            ResumableAeadFile.encrypt(input, encrypted, "task-mutable", key(),
                cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true })
        } catch (_: CancellationException) { }
        RandomAccessFileCompat.overwriteByte(input, 0, 99)
        ResumableAeadFile.encrypt(input, encrypted, "task-mutable", key(), cancelled = { false })
        val restored = File(temporary.root, "mutable-restored.bin")
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun tamperedCommittedCiphertextForcesFreshEncryption() {
        val input = source("tamper.bin", 2 * 1024 * 1024)
        val encrypted = File(temporary.root, "tamper.sgcm")
        var cancel = false
        try {
            ResumableAeadFile.encrypt(input, encrypted, "task-tamper", key(),
                cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true })
        } catch (_: CancellationException) { }
        val part = File(temporary.root, ".tamper.sgcm.task-tamper.sgcm3.part")
        java.io.RandomAccessFile(part, "rw").use { file ->
            val offset = ResumableAeadFileTestHeader.SIZE.toLong() + 8L + 5L
            file.seek(offset)
            val original = file.read()
            file.seek(offset)
            file.write((original xor 0x40) and 0xff)
        }
        ResumableAeadFile.encrypt(input, encrypted, "task-tamper", key(), cancelled = { false })
        val restored = File(temporary.root, "tamper-restored.bin")
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun wrongKeyAndCiphertextTamperingAreRejected() {
        val input = source("auth.bin", 128 * 1024)
        val encrypted = File(temporary.root, "auth.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-auth", key())
        try {
            ResumableAeadFile.decrypt(encrypted, File(temporary.root, "wrong.bin"), key(99))
            fail("wrong key must fail authentication")
        } catch (_: java.io.IOException) { }
        val damaged = File(temporary.root, "damaged.sgcm")
        bytes(encrypted).also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }.let { damaged.writeBytes(it) }
        try {
            ResumableAeadFile.decrypt(damaged, File(temporary.root, "damaged.bin"), key())
            fail("tampered ciphertext must fail authentication")
        } catch (_: java.io.IOException) { }
    }


    @Test fun nonceReservationSurvivesBothCrashWindowsWithoutReuse() {
        listOf("nonce_reserved", "block_synced").forEachIndexed { index, crashPoint ->
            val input = source("crash-$index.bin", 2 * 1024 * 1024 + 3)
            val encrypted = File(temporary.root, "crash-$index.sgcm")
            var injected = false
            try {
                ResumableAeadFile.encrypt(
                    input, encrypted, "crash-$index", key(),
                    cancelled = { false },
                    faultInjector = { event ->
                        if (!injected && event == crashPoint) {
                            injected = true
                            throw java.io.IOException("simulated process crash at $event")
                        }
                    }
                )
                fail("expected injected failure")
            } catch (_: java.io.IOException) { }
            assertTrue("fault point was reached", injected)
            ResumableAeadFile.encrypt(input, encrypted, "crash-$index", key(), cancelled = { false })
            java.io.RandomAccessFile(encrypted, "r").use { file ->
                file.seek(ResumableAeadFileTestHeader.SIZE.toLong())
                assertEquals("reserved nonce must be skipped", 1L, file.readInt().toLong())
            }
            val restored = File(temporary.root, "crash-$index-restored.bin")
            ResumableAeadFile.decrypt(encrypted, restored, key())
            assertArrayEquals(bytes(input), bytes(restored))
        }
    }


    @Test fun completionCrashWindowsAreRecoverable() {
        listOf("footer_synced", "complete_journal_committed").forEachIndexed { index, crashPoint ->
            val input = source("final-$index.bin", 1024 * 1024 + 19)
            val encrypted = File(temporary.root, "final-$index.sgcm")
            var injected = false
            try {
                ResumableAeadFile.encrypt(
                    input, encrypted, "final-$index", key(),
                    cancelled = { false },
                    faultInjector = { event ->
                        if (!injected && event == crashPoint) {
                            injected = true
                            throw java.io.IOException("simulated completion crash at $event")
                        }
                    }
                )
                fail("expected injected failure")
            } catch (_: java.io.IOException) { }
            assertTrue("completion fault point was reached", injected)
            ResumableAeadFile.encrypt(input, encrypted, "final-$index", key(), cancelled = { false })
            assertTrue(encrypted.isFile)
            val restored = File(temporary.root, "final-$index-restored.bin")
            ResumableAeadFile.decrypt(encrypted, restored, key())
            assertArrayEquals(bytes(input), bytes(restored))
        }
    }

    @Test fun decryptCancellationKeepsAuthenticatedPrefixAndResumes() {
        val input = source("decrypt-resume.bin", 3 * 1024 * 1024 + 91)
        val encrypted = File(temporary.root, "decrypt-resume.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-decrypt-source", key())
        val restored = File(temporary.root, "decrypt-resume-restored.bin")
        var cancel = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "task-decrypt", key(),
                cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true }
            )
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertFalse(restored.exists())
        assertTrue(File(temporary.root, ".decrypt-resume-restored.bin.task-decrypt.sgcm3.decrypt.part").isFile)
        val decryptJournal = File(temporary.root, ".decrypt-resume-restored.bin.task-decrypt.sgcm3.decrypt.resume")
        assertTrue(decryptJournal.isFile)
        java.io.DataInputStream(FileInputStream(decryptJournal)).use { input ->
            assertEquals(0x53473344, input.readInt())
            assertEquals("new decrypt checkpoints use header identity v2", 2, input.readInt())
        }
        ResumableAeadFile.decryptResumable(encrypted, restored, "task-decrypt", key(), cancelled = { false })
        assertArrayEquals(bytes(input), bytes(restored))
        assertFalse(File(temporary.root, ".decrypt-resume-restored.bin.task-decrypt.sgcm3.decrypt.resume").exists())
    }

    @Test fun decryptTransientIoFailureKeepsCheckpointWhenCallerMarksRetryable() {
        val input = source("decrypt-io-retry.bin", 2 * 1024 * 1024 + 19)
        val encrypted = File(temporary.root, "decrypt-io-retry.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-decrypt-io-source", key())
        val restored = File(temporary.root, "decrypt-io-retry-restored.bin")
        var injected = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "task-decrypt-io", key(), cancelled = { false },
                faultInjector = { event ->
                    if (!injected && event == "decrypt_block_committed") {
                        injected = true
                        throw java.io.IOException("temporary I/O read failure")
                    }
                },
                preserveOnFailure = { it is java.io.IOException }
            )
            fail("expected transient I/O failure")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        assertTrue(File(temporary.root, ".decrypt-io-retry-restored.bin.task-decrypt-io.sgcm3.decrypt.resume").isFile)
        ResumableAeadFile.decryptResumable(encrypted, restored, "task-decrypt-io", key(), cancelled = { false })
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun decryptTruncatesSyncedButUncommittedPlaintextTailAfterCrash() {
        val input = source("decrypt-crash.bin", 2 * 1024 * 1024 + 33)
        val encrypted = File(temporary.root, "decrypt-crash.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-decrypt-crash-source", key())
        val restored = File(temporary.root, "decrypt-crash-restored.bin")
        var injected = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "task-decrypt-crash", key(), cancelled = { false },
                faultInjector = { event ->
                    if (!injected && event == "decrypt_block_synced") {
                        injected = true
                        throw CancellationException("simulated interruption after plaintext sync")
                    }
                }
            )
            fail("expected simulated interruption")
        } catch (_: CancellationException) { }
        assertTrue(injected)
        val part = File(temporary.root, ".decrypt-crash-restored.bin.task-decrypt-crash.sgcm3.decrypt.part")
        assertEquals(1024L * 1024L, part.length())
        ResumableAeadFile.decryptResumable(encrypted, restored, "task-decrypt-crash", key(), cancelled = { false })
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun decryptCompleteJournalCrashReauthenticatesBeforePublishing() {
        val input = source("decrypt-complete-crash.bin", 2 * 1024 * 1024 + 71)
        val encrypted = File(temporary.root, "decrypt-complete-crash.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-decrypt-complete-source", key())
        val restored = File(temporary.root, "decrypt-complete-crash-restored.bin")
        var injected = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "task-decrypt-complete-crash", key(), cancelled = { false },
                faultInjector = { event ->
                    if (!injected && event == "decrypt_complete_journal") {
                        injected = true
                        throw java.io.IOException("simulated process death after complete journal")
                    }
                },
                preserveOnFailure = { it is java.io.IOException }
            )
            fail("expected simulated complete-journal interruption")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        assertFalse(restored.exists())
        ResumableAeadFile.decryptResumable(encrypted, restored, "task-decrypt-complete-crash", key(), cancelled = { false })
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun decryptRejectsChangedEncryptedSourceAndRestartsSafely() {
        val input = source("decrypt-change.bin", 2 * 1024 * 1024 + 5)
        val encrypted = File(temporary.root, "decrypt-change.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "task-decrypt-change-source", key())
        val restored = File(temporary.root, "decrypt-change-restored.bin")
        var cancel = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "task-decrypt-change", key(), cancelled = { cancel },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true }
            )
        } catch (_: CancellationException) { }
        val damaged = File(temporary.root, "changed-encrypted.sgcm")
        bytes(encrypted).also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }.let { damaged.writeBytes(it) }
        try {
            ResumableAeadFile.decryptResumable(damaged, restored, "task-decrypt-change", key(), cancelled = { false })
            fail("tampered encrypted source must fail authentication")
        } catch (_: java.io.IOException) { }
        assertFalse(restored.exists())
        assertFalse(File(temporary.root, ".decrypt-change-restored.bin.task-decrypt-change.sgcm3.decrypt.resume").exists())
    }


    @Test fun batchedNonceReservationSurvivesCrashWithoutReusingReservedIndexes() {
        val input = source("batch-crash.bin", 6 * 1024 * 1024 + 17)
        val encrypted = File(temporary.root, "batch-crash.sgcm")
        var injected = false
        try {
            ResumableAeadFile.encrypt(
                input, encrypted, "batch-crash", key(), cancelled = { false }, syncBatchChunks = 4,
                faultInjector = { event ->
                    if (!injected && event == "block_synced") {
                        injected = true
                        throw java.io.IOException("simulated crash after batch sync")
                    }
                }
            )
            fail("expected injected failure")
        } catch (_: java.io.IOException) { }
        assertTrue(injected)
        ResumableAeadFile.encrypt(input, encrypted, "batch-crash", key(), cancelled = { false }, syncBatchChunks = 4)
        java.io.RandomAccessFile(encrypted, "r").use { file ->
            file.seek(ResumableAeadFileTestHeader.SIZE.toLong())
            assertEquals("all nonces from uncommitted batch must be skipped", 4, file.readInt())
        }
        val restored = File(temporary.root, "batch-crash-restored.bin")
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun batchedDecryptCancellationResumesWithoutPublishingPartialOutput() {
        val input = source("batch-decrypt.bin", 5 * 1024 * 1024 + 23)
        val encrypted = File(temporary.root, "batch-decrypt.sgcm")
        ResumableAeadFile.encrypt(input, encrypted, "batch-decrypt-source", key(), syncBatchChunks = 4)
        val restored = File(temporary.root, "batch-decrypt-restored.bin")
        var cancel = false
        try {
            ResumableAeadFile.decryptResumable(
                encrypted, restored, "batch-decrypt", key(), cancelled = { cancel }, syncBatchChunks = 4,
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancel = true }
            )
            fail("expected cancellation")
        } catch (_: CancellationException) { }
        assertFalse(restored.exists())
        ResumableAeadFile.decryptResumable(encrypted, restored, "batch-decrypt", key(), cancelled = { false }, syncBatchChunks = 4)
        assertArrayEquals(bytes(input), bytes(restored))
    }


    @Test fun eightChunkBatchReducesDurableSyncsAndStillAuthenticatesRoundTrip() {
        val input = source("batch-sync.bin", 9 * 1024 * 1024 + 31)
        val encrypted = File(temporary.root, "batch-sync.sgcm")
        var encryptSyncs = 0
        var encryptReservations = 0
        ResumableAeadFile.encrypt(
            input, encrypted, "batch-sync", key(), cancelled = { false }, syncBatchChunks = 8,
            faultInjector = { event ->
                if (event == "block_synced") encryptSyncs++
                if (event == "nonce_reserved") encryptReservations++
            }
        )
        assertEquals("9 MiB should commit in two batches", 2, encryptSyncs)
        assertEquals("nonce ranges should be reserved once per batch", 2, encryptReservations)
        val restored = File(temporary.root, "batch-sync-restored.bin")
        var decryptSyncs = 0
        ResumableAeadFile.decryptResumable(
            encrypted, restored, "batch-sync-decrypt", key(), cancelled = { false }, syncBatchChunks = 8,
            faultInjector = { event -> if (event == "decrypt_block_synced" || event == "decrypt_footer_synced") decryptSyncs++ }
        )
        assertEquals("9 MiB should decrypt in two durable batches", 2, decryptSyncs)
        assertArrayEquals(bytes(input), bytes(restored))
    }

    @Test fun emptyFileRoundTrips() {
        val input = File(temporary.root, "empty.bin").apply { writeBytes(ByteArray(0)) }
        val encrypted = File(temporary.root, "empty.sgcm")
        val restored = File(temporary.root, "empty-restored.bin")
        ResumableAeadFile.encrypt(input, encrypted, "task-empty", key())
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertEquals(0L, restored.length())
    }


    @Test fun oversizedResumeJournalsAreRejectedBeforeAllocationAndRestartSafely() {
        val input = source("oversized-journal.bin", 2 * 1024 * 1024 + 37)
        val encrypted = File(temporary.root, "oversized-journal.sgcm")
        var cancelEncrypt = false
        try {
            ResumableAeadFile.encrypt(input, encrypted, "task-oversized-journal", key(),
                cancelled = { cancelEncrypt },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancelEncrypt = true })
        } catch (_: CancellationException) { }
        val encryptJournal = File(temporary.root, ".oversized-journal.sgcm.task-oversized-journal.sgcm3.resume")
        assertTrue(encryptJournal.isFile)
        FileOutputStream(encryptJournal, true).use { it.write(ByteArray(2 * 1024 * 1024)) }
        ResumableAeadFile.encrypt(input, encrypted, "task-oversized-journal", key(), cancelled = { false })
        val restored = File(temporary.root, "oversized-journal-restored.bin")
        ResumableAeadFile.decrypt(encrypted, restored, key())
        assertArrayEquals(bytes(input), bytes(restored))

        val decryptTarget = File(temporary.root, "oversized-decrypt-restored.bin")
        var cancelDecrypt = false
        try {
            ResumableAeadFile.decryptResumable(encrypted, decryptTarget, "task-oversized-decrypt", key(),
                cancelled = { cancelDecrypt },
                onProgress = { if (it.completedBytes >= 1024 * 1024) cancelDecrypt = true })
        } catch (_: CancellationException) { }
        val decryptJournal = File(temporary.root, ".oversized-decrypt-restored.bin.task-oversized-decrypt.sgcm3.decrypt.resume")
        assertTrue(decryptJournal.isFile)
        FileOutputStream(decryptJournal, true).use { it.write(ByteArray(2 * 1024 * 1024)) }
        ResumableAeadFile.decryptResumable(encrypted, decryptTarget, "task-oversized-decrypt", key(), cancelled = { false })
        assertArrayEquals(bytes(input), bytes(decryptTarget))
    }
}

private object ResumableAeadFileTestHeader {
    // SGCM0003 header: magic(8) + archiveId(16) + noncePrefix(8) + chunkSize(4) + digest(32)
    const val SIZE = 68
}

private object RandomAccessFileCompat {
    fun overwriteByte(file: File, offset: Long, value: Int) {
        java.io.RandomAccessFile(file, "rw").use { raf -> raf.seek(offset); raf.write(value) }
    }


}
