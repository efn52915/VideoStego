package com.example.videostego

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class StorageZeroCopyTransferTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun copyFileZeroCopyCopiesExactBytesAndReportsProgress() {
        val source = tempFolder.newFile("source.bin")
        val target = File(tempFolder.root, "target.bin")
        val payload = ByteArray(150_000) { (it % 251).toByte() }
        source.writeBytes(payload)

        var lastCopied = 0L
        var lastTotal = 0L
        val result = StorageStreamTransfer.copyFileZeroCopy(
            source = source,
            target = target,
            onProgress = { copied, total ->
                lastCopied = copied
                lastTotal = total
            },
            calculateSha256 = false
        )

        assertEquals(payload.size.toLong(), result.bytesCopied)
        assertEquals(payload.size.toLong(), lastCopied)
        assertEquals(payload.size.toLong(), lastTotal)
        assertArrayEquals(payload, target.readBytes())
    }

    @Test(expected = CancellationException::class)
    fun copyFileZeroCopyHonorsCancellation() {
        val source = tempFolder.newFile("cancel_src.bin")
        val target = File(tempFolder.root, "cancel_dst.bin")
        source.writeBytes(ByteArray(1024))

        StorageStreamTransfer.copyFileZeroCopy(
            source = source,
            target = target,
            isCancelled = { true },
            calculateSha256 = false
        )
        assertTrue(false)
    }
    @Test
    fun copyFileWithDigestReturnsSha256AndPersistsExactBytes() {
        val source = tempFolder.newFile("digest_src.bin")
        val target = File(tempFolder.root, "digest_dst.bin")
        val payload = ByteArray(512 * 1024 + 37) { ((it * 13) % 251).toByte() }
        source.writeBytes(payload)

        val result = StorageStreamTransfer.copyFileZeroCopy(
            source = source,
            target = target,
            calculateSha256 = true
        )

        val expected = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
        assertEquals(payload.size.toLong(), result.bytesCopied)
        assertArrayEquals(expected, result.sha256)
        assertArrayEquals(payload, target.readBytes())
    }

}
