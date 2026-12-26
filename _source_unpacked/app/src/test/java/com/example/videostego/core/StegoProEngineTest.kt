package com.example.videostego.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class StegoProEngineTest {
    @Test fun adaptiveBufferStaysWithinSafeBounds() {
        assertTrue(StegoProEngine.chooseBufferSize(1024) in 256 * 1024..4 * 1024 * 1024)
        assertTrue(StegoProEngine.chooseBufferSize(10L * 1024 * 1024) in 256 * 1024..4 * 1024 * 1024)
    }

    @Test fun argon2idDerivesStableKeyForSameInputs() {
        val salt = ByteArray(16) { it.toByte() }
        val password = "test-password".toCharArray()
        val a = StegoProEngine.deriveArgon2id(password, salt)
        val b = StegoProEngine.deriveArgon2id("test-password".toCharArray(), salt)
        assertEquals(32, a.size)
        assertArrayEquals(a, b)
        assertTrue("密码字符数组应在派生后清零", password.all { it == '\u0000' })
    }

    @Test fun argon2idClearsPasswordWhenValidationFails() {
        val password = "sensitive".toCharArray()
        try {
            StegoProEngine.deriveArgon2id(password, ByteArray(8))
            fail("短 salt 应被拒绝")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertTrue("参数校验失败时也应清除密码字符数组", password.all { it == '\u0000' })
    }

    @Test fun sha256MatchesKnownDigest() {
        val file = File.createTempFile("stego-sha", ".txt")
        try {
            file.writeText("abc")
            val digest = StegoProEngine.sha256(file)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", StegoProEngine.sha256Hex(file))
            assertTrue(StegoProEngine.verifySha256(file, digest))
            assertFalse(StegoProEngine.verifySha256(file, ByteArray(32)))
        } finally { file.delete() }
    }

    @Test fun resumableCopyVerifiesSourceAndDestination() {
        val source = File.createTempFile("stego-source", ".bin")
        val destination = File.createTempFile("stego-dest", ".bin")
        val journalFile = File.createTempFile("stego-journal", ".bin")
        try {
            source.writeBytes(ByteArray(1024 * 1024) { (it % 251).toByte() })
            val journal = StegoProEngine.ResumeJournal(journalFile)
            assertEquals(source.length(), StegoProEngine.copyResumable(source, destination, journal))
            assertArrayEquals(StegoProEngine.sha256(source), StegoProEngine.sha256(destination))
        } finally { source.delete(); destination.delete(); journalFile.delete() }
    }
    @Test fun resumableCopyContinuesFromLastDurableCheckpointAfterCancellation() {
        val source = File.createTempFile("stego-resume-source", ".bin")
        val destination = File.createTempFile("stego-resume-dest", ".bin")
        val journalFile = File.createTempFile("stego-resume-journal", ".bin")
        try {
            source.writeBytes(ByteArray(24 * 1024 * 1024) { (it % 239).toByte() })
            val journal = StegoProEngine.ResumeJournal(journalFile)
            var cancellationRequested = false
            try {
                StegoProEngine.copyResumable(
                    source, destination, journal,
                    cancelled = { cancellationRequested },
                    onProgress = { copied, _ -> if (copied >= 9L * 1024 * 1024) cancellationRequested = true }
                )
                fail("请求取消后应中断复制")
            } catch (_: java.util.concurrent.CancellationException) {
                // Expected: only the last fsynced journal offset is resumable.
            }

            val checkpoint = journal.loadFor(source)
            assertNotNull("中断后应保留恢复日志", checkpoint)
            assertTrue("检查点应落在已写入数据范围内", checkpoint!!.copiedBytes in (8L * 1024 * 1024)..destination.length())
            val resumed = StegoProEngine.copyResumable(source, destination, journal)
            assertEquals(source.length(), resumed)
            assertArrayEquals(StegoProEngine.sha256(source), StegoProEngine.sha256(destination))
            assertFalse("完成后应清除恢复日志", journalFile.exists())
        } finally {
            source.delete(); destination.delete(); journalFile.delete()
        }
    }

    @Test fun resumeJournalAtomicallyReplacesAnExistingCheckpoint() {
        val source = File.createTempFile("stego-journal-source", ".bin")
        val journalFile = File.createTempFile("stego-journal-existing", ".bin")
        try {
            source.writeBytes(ByteArray(1024 * 1024) { (it % 197).toByte() })
            val hash = StegoProEngine.sha256(source)
            val journal = StegoProEngine.ResumeJournal(journalFile)
            journal.save(StegoProEngine.ResumeJournal.State(source.length(), source.lastModified(), 128 * 1024L, hash))
            journal.save(StegoProEngine.ResumeJournal.State(source.length(), source.lastModified(), 256 * 1024L, hash))
            assertEquals(256 * 1024L, journal.loadFor(source)!!.copiedBytes)
            assertFalse(File(journalFile.parentFile, journalFile.name + ".tmp").exists())
        } finally { source.delete(); journalFile.delete() }
    }

    @Test fun resumeJournalPropagatesThreadCancellationDuringSourceHash() {
        val source = File.createTempFile("stego-journal-cancel-source", ".bin")
        val journalFile = File.createTempFile("stego-journal-cancel", ".resume")
        try {
            source.writeBytes(ByteArray(1024 * 1024) { (it % 173).toByte() })
            val journal = StegoProEngine.ResumeJournal(journalFile)
            journal.save(StegoProEngine.ResumeJournal.State(
                source.length(), source.lastModified(), 256 * 1024L, StegoProEngine.sha256(source)
            ))

            Thread.currentThread().interrupt()
            try {
                journal.loadFor(source)
                fail("线程中断应作为取消传播，而不是被误判为无效检查点")
            } catch (_: java.util.concurrent.CancellationException) {
                // expected
            } finally {
                // Clear the interrupt flag so the test runner thread remains reusable.
                Thread.interrupted()
            }

            assertTrue("取消时不得删除或改写恢复日志", journalFile.isFile)
            assertNotNull("取消后仍应能正常读取检查点", journal.loadFor(source))
        } finally {
            Thread.interrupted()
            source.delete()
            journalFile.delete()
        }
    }

    @Test fun resumeJournalRejectsCheckpointWhenSourceChanges() {
        val source = File.createTempFile("stego-journal-mutated", ".bin")
        val journalFile = File.createTempFile("stego-journal-mutated", ".resume")
        try {
            source.writeBytes(ByteArray(1024 * 1024) { (it % 181).toByte() })
            val journal = StegoProEngine.ResumeJournal(journalFile)
            journal.save(StegoProEngine.ResumeJournal.State(
                source.length(), source.lastModified(), 512 * 1024L, StegoProEngine.sha256(source)
            ))
            source.appendBytes(byteArrayOf(1, 2, 3, 4))
            assertNull("源文件变化后不得沿用旧偏移", journal.loadFor(source))
        } finally { source.delete(); journalFile.delete() }
    }

    @Test fun sha256ChecksCancellationDuringLargeFileReads() {
        val source = File.createTempFile("stego-hash-cancel", ".bin")
        try {
            source.writeBytes(ByteArray(8 * 1024 * 1024) { (it % 223).toByte() })
            var cancelled = false
            try {
                FileInputStream(source).use { input ->
                    StegoProEngine.sha256(input, onProgress = { if (it >= 1024 * 1024L) cancelled = true }, cancelled = { cancelled })
                }
                fail("取消请求后 SHA-256 应中断")
            } catch (_: java.util.concurrent.CancellationException) {
                // expected
            }
        } finally { source.delete() }
    }

    @Test fun resumableCopyReportsHashingProgressBeforeCopyProgress() {
        val source = File.createTempFile("stego-hash-progress", ".bin")
        val destination = File.createTempFile("stego-hash-progress-out", ".bin")
        val journalFile = File.createTempFile("stego-hash-progress-journal", ".bin")
        try {
            source.writeBytes(ByteArray(2 * 1024 * 1024) { (it % 211).toByte() })
            var hashed = 0L
            StegoProEngine.copyResumable(
                source, destination, StegoProEngine.ResumeJournal(journalFile),
                onHashProgress = { current, total ->
                    assertEquals(source.length(), total)
                    hashed = current
                }
            )
            assertTrue("应报告源文件哈希进度", hashed >= source.length())
        } finally { source.delete(); destination.delete(); journalFile.delete() }
    }

}
