package com.example.videostego.archive

import org.junit.Assert.assertThrows
import org.junit.Test

class ZipEditIntegrityTest {
    private fun entry(name: String, directory: Boolean = false, size: Long = 4L, crc: Long = 123L) =
        ZipEditIntegrity.EntryDigest(name, directory, size, crc)

    @Test fun acceptsSameEntriesInDifferentOrderAndDirectorySeparators() {
        ZipEditIntegrity.verify(
            listOf(entry("folder/", true, 0L, 0L), entry("folder/data.bin")),
            listOf(entry("folder/data.bin"), entry("folder", true, 0L, 0L))
        )
    }

    @Test fun rejectsMissingOrUnexpectedEntries() {
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a"), entry("b")), listOf(entry("a")))
        }
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a"), entry("b")))
        }
    }

    @Test fun rejectsDuplicateAndEmptyNames() {
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a"), entry("a/")), listOf(entry("a"), entry("b")))
        }
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("/")), listOf(entry("/")))
        }
    }

    @Test fun rejectsTypeSizeCrcAndInvalidDirectoryData() {
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", directory = true, size = 0L, crc = 0L)))
        }
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", size = 5L)))
        }
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", crc = 124L)))
        }
        assertThrows(java.io.IOException::class.java) {
            ZipEditIntegrity.verify(listOf(entry("dir", true, 1L, 0L)), listOf(entry("dir", true, 1L, 0L)))
        }
    }
}
