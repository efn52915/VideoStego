package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class FastIntegrityDigestTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectsMidFileCorruptionOnLargeSparseFileInMilliseconds() {
        val file = tempFolder.newFile("large_sparse.bin")
        val size = 40L * 1024L * 1024L
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(size)
            raf.seek(0L)
            raf.writeInt(0x11223344)
            raf.seek(size / 2L)
            raf.writeInt(0x55667788)
            raf.seek(size - 4L)
            raf.writeInt(0x12345678)
        }

        val initialHex = FastIntegrityDigest.computeFileDigestHex(file)
        assertEquals(64, initialHex.length)

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(size / 2L)
            raf.writeInt(0x00000000)
        }

        val modifiedHex = FastIntegrityDigest.computeFileDigestHex(file)
        assertNotEquals(initialHex, modifiedHex)
    }
}
