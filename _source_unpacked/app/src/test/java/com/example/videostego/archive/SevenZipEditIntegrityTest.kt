package com.example.videostego.archive

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SevenZipEditIntegrityTest {
    private fun entry(name: String, size: Long = 4L, crc: Long = 123L, directory: Boolean = false) =
        SevenZipEditIntegrity.EntryDigest(name, directory, size, crc)

    @Test fun acceptsIdenticalManifestRegardlessOfEntryOrder() {
        SevenZipEditIntegrity.verify(
            listOf(entry("docs/" , 0L, 0L, true), entry("docs/a.txt")),
            listOf(entry("docs/a.txt"), entry("docs/", 0L, 0L, true))
        )
    }

    @Test fun rejectsMissingAndUnexpectedEntries() {
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a"), entry("b")), listOf(entry("a"))) }
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a"), entry("b"))) }
    }

    @Test fun rejectsChangedContentLengthTypeAndDuplicateNames() {
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", size = 5L))) }
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", crc = 999L))) }
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a", directory = true))) }
        assertRejected { SevenZipEditIntegrity.verify(listOf(entry("a")), listOf(entry("a"), entry("a/"))) }
    }

    private fun assertRejected(block: () -> Unit) {
        try { block(); throw AssertionError("Expected integrity rejection") }
        catch (_: IOException) { assertTrue(true) }
    }
}
