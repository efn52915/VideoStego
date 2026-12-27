package com.example.videostego.ui.fm

import com.example.videostego.FileRowMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class FileManagerCacheHubSnapshotTest {
    @Test
    fun directoryListAndMetadataAreRetainedAsOneSnapshot() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-snapshot")
        val file = File(directory, "large.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 4096L, 123L))

        FileManagerCacheHub.putSnapshot(directory.absolutePath, files, metadata)
        val restored = FileManagerCacheHub.getSnapshot(directory.absolutePath)

        assertNotNull(restored)
        assertEquals(files, restored!!.files)
        assertEquals(metadata, restored.metadata)
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun invalidatingDirectoryAlsoDropsItsMetadataSnapshot() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-snapshot-invalidate")
        val file = File(directory, "large.bin")
        FileManagerCacheHub.putSnapshot(
            directory.absolutePath,
            listOf(file),
            mapOf(file to FileRowMetadata(false, true, 1L, 1L))
        )

        FileManagerCacheHub.invalidateList(directory.absolutePath)

        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
    }

    @Test
    fun exceptionallyLargeDirectoryIsNotDuplicatedInLongLivedListCache() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-oversized-snapshot")
        val files = (0 until 16_001).map { File(directory, "item-$it.bin") }

        FileManagerCacheHub.putSnapshot(directory.absolutePath, files, emptyMap())

        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun sortedPresentationIsReusedOnlyForSameSourceAndSortSettings() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-sorted-snapshot")
        val first = File(directory, "first.txt")
        val second = File(directory, "second.txt")
        val source = listOf(second, first)
        val sorted = listOf(first, second)
        FileManagerCacheHub.putSnapshot(directory.absolutePath, source, emptyMap())
        FileManagerCacheHub.putSortedSnapshot(directory.absolutePath, source, sorted, 0, 0, false)

        val restored = FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, source, 0, false)
        assertNotNull(restored)
        assertEquals(sorted, restored!!.files)
        assertEquals(0, restored.folderCount)
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, source, 1, false))
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, source, 0, true))
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, source.toList(), 0, false))
        FileManagerCacheHub.clearAllLists()
    }


    @Test
    fun identicalRescanKeepsSnapshotIdentityAndSortedPresentation() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-identical-rescan")
        val first = File(directory, "first.txt")
        val second = File(directory, "second.txt")
        val originalFiles = listOf(second, first)
        val metadata = mapOf(
            first to FileRowMetadata(false, true, 10L, 100L),
            second to FileRowMetadata(false, true, 20L, 200L)
        )
        FileManagerCacheHub.putSnapshot(directory.absolutePath, originalFiles, metadata)
        FileManagerCacheHub.putSortedSnapshot(
            directory.absolutePath, originalFiles, listOf(first, second), 0, 0, false
        )

        // Enumeration order may differ between scans; metadata equality proves the same
        // path set and attributes because every scanned entry has exactly one map entry.
        val rescannedFiles = listOf(first, second)
        val reused = FileManagerCacheHub.putSnapshotIfChanged(
            directory.absolutePath, rescannedFiles, metadata
        )

        assertEquals(true, reused.files === originalFiles)
        assertNotNull(FileManagerCacheHub.getSortedSnapshot(
            directory.absolutePath, originalFiles, 0, false
        ))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun changedMetadataReplacesSnapshotAndInvalidatesSortedPresentation() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-changed-rescan")
        val file = File(directory, "item.bin")
        val source = listOf(file)
        FileManagerCacheHub.putSnapshot(
            directory.absolutePath, source,
            mapOf(file to FileRowMetadata(false, true, 10L, 100L))
        )
        val original = FileManagerCacheHub.getSnapshot(directory.absolutePath)!!
        FileManagerCacheHub.putSortedSnapshot(directory.absolutePath, source, source, 0, 0, false)

        val replacement = FileManagerCacheHub.putSnapshotIfChanged(
            directory.absolutePath, source,
            mapOf(file to FileRowMetadata(false, true, 11L, 100L))
        )

        assertEquals(false, replacement === original)
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, source, 0, false))
        FileManagerCacheHub.clearAllLists()
    }


    @Test
    fun changedEntrySetDoesNotReuseSnapshotEvenWhenCountMatches() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-entry-set-change")
        val originalFile = File(directory, "old.bin")
        val replacementFile = File(directory, "new.bin")
        val source = listOf(originalFile)
        val originalMetadata = mapOf(originalFile to FileRowMetadata(false, true, 1L, 1L))
        FileManagerCacheHub.putSnapshot(directory.absolutePath, source, originalMetadata)

        val replacement = FileManagerCacheHub.putSnapshotIfChanged(
            directory.absolutePath,
            listOf(replacementFile),
            originalMetadata
        )

        assertEquals(false, replacement.files === source)
        assertEquals(listOf(replacementFile), replacement.files)
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun replacingOrInvalidatingDirectorySnapshotDropsSortedPresentation() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-sorted-invalidate")
        val first = File(directory, "first.txt")
        val oldSource = listOf(first)
        FileManagerCacheHub.putSnapshot(directory.absolutePath, oldSource, emptyMap())
        FileManagerCacheHub.putSortedSnapshot(directory.absolutePath, oldSource, oldSource, 0, 0, false)

        val newSource = listOf(File(directory, "new.txt"))
        FileManagerCacheHub.putSnapshot(directory.absolutePath, newSource, emptyMap())
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, oldSource, 0, false))

        FileManagerCacheHub.putSortedSnapshot(directory.absolutePath, newSource, newSource, 0, 0, false)
        FileManagerCacheHub.invalidateList(directory.absolutePath)
        assertNull(FileManagerCacheHub.getSortedSnapshot(directory.absolutePath, newSource, 0, false))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun snapshotEquivalenceCanBeCheckedSeparatelyFromTheShortCommit() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-two-phase-snapshot")
        val first = File(directory, "first.bin")
        val second = File(directory, "second.bin")
        val originalFiles = listOf(first, second)
        val originalMetadata = mapOf(
            first to FileRowMetadata(false, true, 10L, 100L),
            second to FileRowMetadata(false, true, 20L, 200L)
        )
        FileManagerCacheHub.putSnapshot(directory.absolutePath, originalFiles, originalMetadata)
        val expected = FileManagerCacheHub.getSnapshot(directory.absolutePath)
        val rescannedFiles = listOf(second, first)

        val equivalent = FileManagerCacheHub.isEquivalentSnapshot(
            expected, rescannedFiles, originalMetadata
        )
        val reused = FileManagerCacheHub.putSnapshotIfExpected(
            directory.absolutePath, expected, rescannedFiles, originalMetadata, equivalent
        )

        assertEquals(true, equivalent)
        assertEquals(true, reused === expected)
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun staleComparisonCannotReuseAReplacedSnapshot() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-stale-two-phase-snapshot")
        val original = File(directory, "original.bin")
        val newer = File(directory, "newer.bin")
        val oldFiles = listOf(original)
        val oldMetadata = mapOf(original to FileRowMetadata(false, true, 1L, 1L))
        FileManagerCacheHub.putSnapshot(directory.absolutePath, oldFiles, oldMetadata)
        val expected = FileManagerCacheHub.getSnapshot(directory.absolutePath)
        val unchanged = FileManagerCacheHub.isEquivalentSnapshot(expected, oldFiles, oldMetadata)
        FileManagerCacheHub.putSnapshot(
            directory.absolutePath, listOf(newer),
            mapOf(newer to FileRowMetadata(false, true, 2L, 2L))
        )

        val result = FileManagerCacheHub.putSnapshotIfExpected(
            directory.absolutePath, expected, oldFiles, oldMetadata, unchanged
        )

        assertEquals(false, result === expected)
        assertEquals(listOf(newer), result.files)
        assertEquals(result, FileManagerCacheHub.getSnapshot(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun invalidationDuringOffLockComparisonDoesNotRepublishStaleSnapshot() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-invalidated-during-comparison")
        val originalFile = File(directory, "original.bin")
        val originalFiles = listOf(originalFile)
        val originalMetadata = mapOf(originalFile to FileRowMetadata(false, true, 1L, 1L))
        FileManagerCacheHub.putSnapshot(directory.absolutePath, originalFiles, originalMetadata)
        val expected = FileManagerCacheHub.getSnapshot(directory.absolutePath)
        val equivalent = FileManagerCacheHub.isEquivalentSnapshot(expected, originalFiles, originalMetadata)

        // Simulate a concurrent mutation invalidating the directory after comparison
        // but before the scan's short commit section.
        FileManagerCacheHub.invalidateList(directory.absolutePath)
        val result = FileManagerCacheHub.putSnapshotIfExpected(
            directory.absolutePath, expected, originalFiles, originalMetadata, equivalent
        )

        assertEquals(true, equivalent)
        assertEquals(originalFiles, result.files)
        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun invalidatedColdScanCommitIsRejectedSoCallerCanRetryInsteadOfPublishingStaleRows() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-cold-cache-rejected-commit")
        val file = File(directory, "created-during-scan.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 7L, 70L))
        val revision = FileManagerCacheHub.getSnapshotRevision(directory.absolutePath)

        FileManagerCacheHub.invalidateList(directory.absolutePath)
        val commit = FileManagerCacheHub.commitSnapshotIfExpected(
            directory.absolutePath, null, files, metadata, false, revision
        )

        assertEquals(false, commit.accepted)
        assertEquals(files, commit.snapshot.files)
        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun acceptedCommitReturnsRevisionAndLaterInvalidationChangesIt() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-commit-revision-gate")
        val file = File(directory, "fresh.bin")
        val revisionAtStart = FileManagerCacheHub.getSnapshotRevision(directory.absolutePath)
        val commit = FileManagerCacheHub.commitSnapshotIfExpected(
            directory.absolutePath, null, listOf(file),
            mapOf(file to FileRowMetadata(false, true, 2L, 20L)), false, revisionAtStart
        )
        assertEquals(true, commit.accepted)
        assertNotNull(commit.revision)
        assertEquals(commit.revision, FileManagerCacheHub.getSnapshotRevision(directory.absolutePath))

        FileManagerCacheHub.invalidateList(directory.absolutePath)
        assertEquals(false, commit.revision == FileManagerCacheHub.getSnapshotRevision(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun acceptedFreshScanCommitIsMarkedAccepted() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-cold-cache-accepted-commit")
        val file = File(directory, "fresh.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 9L, 90L))
        val revision = FileManagerCacheHub.getSnapshotRevision(directory.absolutePath)

        val commit = FileManagerCacheHub.commitSnapshotIfExpected(
            directory.absolutePath, null, files, metadata, false, revision
        )

        assertEquals(true, commit.accepted)
        assertEquals(files, FileManagerCacheHub.getSnapshot(directory.absolutePath)!!.files)
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun invalidationDuringColdCacheScanPreventsStaleSnapshotPublication() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-cold-cache-invalidation")
        val file = File(directory, "created-during-scan.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 7L, 70L))

        // No cache entry exists when the scan starts.
        val scanRevision = FileManagerCacheHub.getSnapshotRevision(directory.absolutePath)
        // A file operation invalidates this directory while enumeration is in flight.
        FileManagerCacheHub.invalidateList(directory.absolutePath)
        val result = FileManagerCacheHub.putSnapshotIfExpected(
            directory.absolutePath, null, files, metadata, false, scanRevision
        )

        assertEquals(files, result.files)
        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun unrelatedDirectoryRefreshDoesNotInvalidateCurrentScanToken() {
        FileManagerCacheHub.clearAllLists()
        val scanningDirectory = File("/tmp/fm-revision-isolation-scanning")
        val unrelatedDirectory = File("/tmp/fm-revision-isolation-unrelated")
        val file = File(scanningDirectory, "item.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 3L, 30L))
        val scanRevision = FileManagerCacheHub.getSnapshotRevision(scanningDirectory.absolutePath)

        // A separate directory finishes a scan while this directory is still enumerating.
        FileManagerCacheHub.putSnapshot(
            unrelatedDirectory.absolutePath,
            listOf(File(unrelatedDirectory, "other.bin")),
            emptyMap()
        )
        val result = FileManagerCacheHub.putSnapshotIfExpected(
            scanningDirectory.absolutePath, null, files, metadata, false, scanRevision
        )

        assertEquals(files, result.files)
        assertNotNull(FileManagerCacheHub.getSnapshot(scanningDirectory.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun childMutationInvalidatesParentScanToken() {
        FileManagerCacheHub.clearAllLists()
        val parent = File("/tmp/fm-revision-parent")
        val child = File(parent, "child")
        val file = File(parent, "existing.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 3L, 30L))
        val scanRevision = FileManagerCacheHub.getSnapshotRevision(parent.absolutePath)

        FileManagerCacheHub.invalidateList(child.absolutePath)
        val result = FileManagerCacheHub.putSnapshotIfExpected(
            parent.absolutePath, null, files, metadata, false, scanRevision
        )

        assertEquals(files, result.files)
        assertNull(FileManagerCacheHub.getSnapshot(parent.absolutePath))
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun sameDirectoryRefreshStillInvalidatesItsScanToken() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/fm-revision-same-directory")
        val file = File(directory, "item.bin")
        val files = listOf(file)
        val metadata = mapOf(file to FileRowMetadata(false, true, 4L, 40L))
        val scanRevision = FileManagerCacheHub.getSnapshotRevision(directory.absolutePath)
        FileManagerCacheHub.putSnapshot(directory.absolutePath, files, metadata)

        val result = FileManagerCacheHub.putSnapshotIfExpected(
            directory.absolutePath, null, files, metadata, false, scanRevision
        )

        assertEquals(files, result.files)
        assertEquals(true, FileManagerCacheHub.getSnapshot(directory.absolutePath)!!.files === files)
        FileManagerCacheHub.clearAllLists()
    }

    @Test
    fun directorySubtreeInvalidationDropsDescendantAndParentSnapshotsAndRejectsInflightScans() {
        FileManagerCacheHub.clearAllLists()
        val root = File("/tmp/fm-subtree-cache")
        val parent = root.resolve("parent")
        val directory = parent.resolve("folder")
        val descendant = directory.resolve("nested")
        val parentFile = File(parent, "folder")
        val childFile = File(descendant, "item.bin")
        val childFiles = listOf(childFile)
        FileManagerCacheHub.putSnapshot(parent.absolutePath, listOf(parentFile), emptyMap())
        FileManagerCacheHub.putSnapshot(directory.absolutePath, listOf(File(directory, "nested")), emptyMap())
        FileManagerCacheHub.putSnapshot(descendant.absolutePath, childFiles, emptyMap())
        FileManagerCacheHub.putSortedSnapshot(descendant.absolutePath, childFiles, childFiles, 0, 0, false)
        val revision = FileManagerCacheHub.getSnapshotRevision(descendant.absolutePath)

        FileManagerCacheHub.invalidateSubtree(directory)

        assertNull(FileManagerCacheHub.getSnapshot(parent.absolutePath))
        assertNull(FileManagerCacheHub.getSnapshot(directory.absolutePath))
        assertNull(FileManagerCacheHub.getSnapshot(descendant.absolutePath))
        assertNull(FileManagerCacheHub.getSortedSnapshot(descendant.absolutePath, childFiles, 0, false))
        assertFalse(FileManagerCacheHub.getSnapshotRevision(descendant.absolutePath) == revision)
        FileManagerCacheHub.clearAllLists()
    }

}
