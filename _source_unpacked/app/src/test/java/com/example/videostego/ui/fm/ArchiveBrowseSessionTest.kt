package com.example.videostego.ui.fm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveBrowseSessionTest {
    private fun session() = ArchiveBrowseSession(
        archiveName = "sample.zip",
        formatLabel = "ZIP",
        rawEntries = listOf(
            VirtualArchiveEntry("docs/a.txt", "a.txt", false, 10),
            VirtualArchiveEntry("docs/b.txt", "b.txt", false, 20),
            VirtualArchiveEntry("docs/sub/c.txt", "c.txt", false, 30),
            VirtualArchiveEntry("images/p.png", "p.png", false, 40),
            VirtualArchiveEntry("root.txt", "root.txt", false, 5)
        )
    )

    @Test fun listsImmediateChildrenAndFiltersWithSingleResultOrdering() {
        val browse = session()
        assertEquals(listOf("docs", "images", "root.txt"), browse.listChildren("").map { it.name })
        assertEquals(listOf("sub", "a.txt", "b.txt"), browse.listChildren("docs").map { it.name })
        assertTrue(browse.listChildren("", query = "sub").any { it.fullPath == "docs/sub" })
        assertEquals(5, browse.totalFiles)
        assertEquals(105L, browse.totalBytes)
    }

    @Test fun expandsSelectedDirectoriesByPrefixAndDeduplicatesFiles() {
        val browse = session()
        assertEquals(
            listOf("docs/a.txt", "docs/b.txt", "docs/sub/c.txt"),
            browse.expandSelectedFiles(listOf("docs", "docs/a.txt"))
        )
        assertEquals(listOf("root.txt"), browse.expandSelectedFiles(listOf("root.txt")))
    }

    @Test fun sizeSortRemainsDescendingWithinDirectoryGroups() {
        val names = session().listChildren("docs", sortField = ArchiveSortField.SIZE, ascending = false).map { it.name }
        assertEquals(listOf("sub", "b.txt", "a.txt"), names)
    }
    @Test fun expandsLargeDirectoryFromSortedPrefixRange() {
        val entries = (0 until 20_000).map { index ->
            VirtualArchiveEntry("bulk/file-$index.bin", "file-$index.bin", false, index.toLong())
        }
        val browse = ArchiveBrowseSession("large.zip", "ZIP", entries)
        val expanded = browse.expandSelectedFiles(listOf("bulk"))
        assertEquals(20_000, expanded.size)
        assertTrue(expanded.first().startsWith("bulk/file-"))
        assertTrue(expanded.last().startsWith("bulk/file-"))
    }

    @Test fun rejectsUnsafeArchivePathsAndReportsThem() {
        val browse = ArchiveBrowseSession(
            archiveName = "hostile.zip",
            formatLabel = "ZIP",
            rawEntries = listOf(
                VirtualArchiveEntry("../outside.txt", "outside.txt", false, 10),
                VirtualArchiveEntry("/rooted.txt", "rooted.txt", false, 10),
                VirtualArchiveEntry("safe/ok.txt", "ok.txt", false, 5)
            )
        )
        assertEquals(1, browse.totalFiles)
        assertEquals(2, browse.rejectedUnsafeEntryCount)
        assertEquals(listOf("safe"), browse.listChildren("").map { it.name })
    }

    @Test fun selectedDirectoryNamesKeepPrefixMarkerAndDropNestedDuplicates() {
        val browse = session()
        assertEquals(
            listOf("docs/", "root.txt"),
            browse.selectedEntryNames(listOf("docs", "docs/a.txt", "root.txt"))
        )
    }

    @Test fun conflictingFileAncestorDoesNotLeaveOrphanVirtualDirectories() {
        val browse = ArchiveBrowseSession(
            archiveName = "conflict.zip",
            formatLabel = "ZIP",
            rawEntries = listOf(
                VirtualArchiveEntry("node", "node", false, 1),
                VirtualArchiveEntry("node/child/grandchild.txt", "grandchild.txt", false, 2),
                VirtualArchiveEntry("safe/ok.txt", "ok.txt", false, 3)
            )
        )
        assertEquals(listOf("safe", "node"), browse.listChildren("").map { it.name })
        assertEquals(2, browse.totalFiles)
        assertEquals(1, browse.rejectedUnsafeEntryCount)
        assertTrue(browse.listChildren("node").isEmpty())
    }

    @Test fun selectedNestedDirectoriesKeepOnlyHighestSelectedAncestor() {
        val browse = session()
        assertEquals(listOf("docs/"), browse.selectedEntryNames(listOf("docs", "docs/sub", "docs/sub/c.txt")))
    }

    @Test fun directoryListingUsesOnlyImmediateChildrenForDeepTrees() {
        val entries = (0 until 12_000).map { index ->
            VirtualArchiveEntry("root/branch-$index/deep/item.txt", "item.txt", false, 1L)
        }
        val browse = ArchiveBrowseSession("deep.zip", "ZIP", entries)
        assertEquals(12_000, browse.listChildren("root").size)
        assertEquals(1, browse.listChildren("root/branch-11999/deep").size)
        assertTrue(browse.listChildren("root/branch-11999").single().isDirectory)
    }

    @Test fun totalByteCountSaturatesInsteadOfOverflowing() {
        val browse = ArchiveBrowseSession(
            "huge.zip", "ZIP", listOf(
                VirtualArchiveEntry("a.bin", "a.bin", false, Long.MAX_VALUE),
                VirtualArchiveEntry("b.bin", "b.bin", false, 1L)
            )
        )
        assertEquals(Long.MAX_VALUE, browse.totalBytes)
    }

}
