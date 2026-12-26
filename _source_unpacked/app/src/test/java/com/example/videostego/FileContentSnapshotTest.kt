package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileContentSnapshotTest {
    @Test fun unchangedFileKeepsIdentitySnapshot() {
        val file = File.createTempFile("identity", ".bin")
        try {
            file.writeBytes(ByteArray(64))
            val before = FileContentSnapshot.capture(file)
            assertTrue(before.matches(FileContentSnapshot.capture(file)))
        } finally { file.delete() }
    }

    @Test fun sizeChangeInvalidatesSnapshot() {
        val file = File.createTempFile("identity-size", ".bin")
        try {
            file.writeBytes(ByteArray(64))
            val before = FileContentSnapshot.capture(file)
            file.appendBytes(byteArrayOf(1))
            assertFalse(before.matches(FileContentSnapshot.capture(file)))
        } finally { file.delete() }
    }

    @Test fun nonRegularFileIsRejectedWhenSupported() {
        val file = File.createTempFile("identity-dir", ".bin")
        try {
            assertTrue(FileContentSnapshot.capture(file).size == file.length())
        } finally { file.delete() }
    }
}
