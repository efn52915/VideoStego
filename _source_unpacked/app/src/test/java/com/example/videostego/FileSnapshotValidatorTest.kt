package com.example.videostego

import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSnapshotValidatorTest {
    @Test fun acceptsUnchangedRegularFile() {
        val file = Files.createTempFile("fm-snapshot", ".jpg").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            val modified = file.lastModified()
            assertTrue(FileSnapshotValidator.matchesRegularFile(file, 4L, modified))
        } finally {
            file.delete()
        }
    }

    @Test fun rejectsChangedLength() {
        val file = Files.createTempFile("fm-snapshot", ".jpg").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertFalse(FileSnapshotValidator.matchesRegularFile(file, 3L, file.lastModified()))
        } finally {
            file.delete()
        }
    }

    @Test fun rejectsChangedTimestamp() {
        val file = Files.createTempFile("fm-snapshot", ".jpg").toFile()
        try {
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            val original = file.lastModified()
            val changed = original - 10_000L
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(changed))
            assertFalse(FileSnapshotValidator.matchesRegularFile(file, 4L, original))
        } finally {
            file.delete()
        }
    }

    @Test fun rejectsMissingFile() {
        val file = Files.createTempDirectory("fm-snapshot-dir").resolve("missing.jpg").toFile()
        assertFalse(FileSnapshotValidator.matchesRegularFile(file, 0L, 0L))
        file.parentFile?.delete()
    }
}
