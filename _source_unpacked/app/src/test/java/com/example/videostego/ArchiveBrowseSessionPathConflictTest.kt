package com.example.videostego.ui.fm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveBrowseSessionPathConflictTest {
    @Test fun rejectsCaseInsensitiveFileDirectoryConflicts() {
        val session = ArchiveBrowseSession("sample.zip", "ZIP", listOf(
            VirtualArchiveEntry("Media", "Media", false, 4),
            VirtualArchiveEntry("media/cover.jpg", "cover.jpg", false, 8)
        ))
        assertEquals(1, session.rejectedUnsafeEntryCount)
        assertEquals(1, session.totalFiles)
    }

    @Test fun rejectsCaseInsensitiveDuplicateFiles() {
        val session = ArchiveBrowseSession("sample.zip", "ZIP", listOf(
            VirtualArchiveEntry("Docs/readme.txt", "readme.txt", false, 4),
            VirtualArchiveEntry("docs/README.TXT", "README.TXT", false, 8)
        ))
        assertEquals(1, session.rejectedUnsafeEntryCount)
        assertEquals(1, session.totalFiles)
    }

    @Test fun keepsDistinctImplicitDirectorySpellingsNavigable() {
        val session = ArchiveBrowseSession("sample.zip", "ZIP", listOf(
            VirtualArchiveEntry("Media/a.jpg", "a.jpg", false, 4),
            VirtualArchiveEntry("media/b.jpg", "b.jpg", false, 8)
        ))
        assertEquals(0, session.rejectedUnsafeEntryCount)
        assertEquals("a.jpg", session.listChildren("Media").single().name)
        assertEquals("b.jpg", session.listChildren("media").single().name)
    }

    @Test fun rejectsDuplicateExplicitDirectoriesWithDifferentCase() {
        val session = ArchiveBrowseSession("sample.zip", "ZIP", listOf(
            VirtualArchiveEntry("Media/", "Media", true, 0),
            VirtualArchiveEntry("media/", "media", true, 0)
        ))
        assertEquals(1, session.rejectedUnsafeEntryCount)
        assertTrue(session.isDirectory("Media"))
    }
}
