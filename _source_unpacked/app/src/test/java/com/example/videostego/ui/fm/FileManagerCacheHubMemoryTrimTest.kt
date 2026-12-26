package com.example.videostego.ui.fm

import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class FileManagerCacheHubMemoryTrimTest {
    @Test
    fun memoryTrimReleasesRebuildableDirectorySnapshots() {
        FileManagerCacheHub.clearAllLists()
        val directory = File("/tmp/memory-trim")
        FileManagerCacheHub.putList(directory.absolutePath, listOf(File(directory, "one")))
        FileManagerCacheHub.trimForMemoryPressure()
        assertNull(FileManagerCacheHub.getList(directory.absolutePath))
    }

    @Test
    fun mutationInvalidatesChangedDirectoryAndItsParent() {
        FileManagerCacheHub.clearAllLists()
        val parent = File("/tmp/mutation-parent")
        val child = File(parent, "child")
        val parentRows = listOf(child)
        val childRows = listOf(File(child, "old.txt"))
        FileManagerCacheHub.putList(parent.absolutePath, parentRows)
        FileManagerCacheHub.putList(child.absolutePath, childRows)
        FileManagerCacheHub.putSortedSnapshot(child.absolutePath, childRows, childRows, 0, 0, false)

        FileManagerCacheHub.invalidateAfterMutation(child)

        assertNull(FileManagerCacheHub.getList(child.absolutePath))
        assertNull(FileManagerCacheHub.getList(parent.absolutePath))
        assertNull(FileManagerCacheHub.getSortedSnapshot(child.absolutePath, childRows, 0, false))
    }
}
