package com.example.videostego.ui.fm

import org.junit.Assert.assertTrue
import org.junit.Test

class FileManagerStableSortTest {
    @Test fun caseOnlyDifferencesHaveDeterministicOrder() {
        val forward = FileManagerStableSort.compareNames("Photo", "/d/Photo", "photo", "/d/photo", false)
        val backward = FileManagerStableSort.compareNames("photo", "/d/photo", "Photo", "/d/Photo", false)
        assertTrue(forward < 0)
        assertTrue(backward > 0)
    }

    @Test fun descendingReversesAllTieBreakers() {
        val ascending = FileManagerStableSort.compareNames("Photo", "/d/Photo", "photo", "/d/photo", false)
        val descending = FileManagerStableSort.compareNames("Photo", "/d/Photo", "photo", "/d/photo", true)
        assertTrue(ascending == -descending)
    }


    @Test fun pathComparatorMatchesNameOrderingWithoutBasenameAllocation() {
        val paths = listOf(
            "/storage/emulated/0/Alpha",
            "/storage/emulated/0/alpha",
            "/storage/emulated/0/beta",
            "/storage/emulated/0/Folder/child"
        )
        val sorted = paths.sortedWith(Comparator { left, right ->
            FileManagerStableSort.comparePaths(left, right, false)
        })
        assertTrue(sorted.indexOf("/storage/emulated/0/Alpha") < sorted.indexOf("/storage/emulated/0/alpha"))
        assertTrue(sorted.indexOf("/storage/emulated/0/alpha") < sorted.indexOf("/storage/emulated/0/beta"))
    }

    @Test fun pathComparatorDescendingIsExactReverseIncludingTieBreakers() {
        val left = "/d/Photo"
        val right = "/d/photo"
        val ascending = FileManagerStableSort.comparePaths(left, right, false)
        val descending = FileManagerStableSort.comparePaths(left, right, true)
        assertTrue(ascending == -descending)
    }

    @Test fun identicalBasenamesUseFullPathAsFinalTieBreaker() {
        assertTrue(FileManagerStableSort.comparePaths("/a/same", "/b/same", false) < 0)
    }

    @Test fun identicalNamesUsePathAsFinalTieBreaker() {
        val result = FileManagerStableSort.compareNames("same", "/a/same", "same", "/b/same", false)
        assertTrue(result < 0)
    }
    @Test fun largeFoldersSkipThePerFileSortNameMap() {
        assertTrue(FileManagerStableSort.shouldCacheSortNames(12_000))
        assertTrue(!FileManagerStableSort.shouldCacheSortNames(12_001))
        assertTrue(!FileManagerStableSort.shouldCacheSortNames(-1))
    }

    @Test fun extensionComparatorUsesPathSuffixWithoutAllocatingSuffixes() {
        assertTrue(FileManagerStableSort.comparePathExtensions("/d/a.TXT", "/d/b.zip") < 0)
        assertTrue(FileManagerStableSort.comparePathExtensions("/d/a.TXT", "/d/b.txt") == 0)
        assertTrue(FileManagerStableSort.comparePathExtensions("/d/no-extension", "/d/a.txt") < 0)
    }

}
