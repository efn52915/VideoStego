package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class FileManagerAdapterSnapshotTest {
    @Test
    fun replaceKeepsRowsAndDirectoryIdentityTogether() {
        val state = FileManagerAdapterSnapshot()
        val rows = listOf(File("/storage/emulated/0/Download/a.txt"))

        state.replace(rows, "/storage/emulated/0/Download")

        assertEquals(rows, state.items)
        assertEquals("/storage/emulated/0/Download", state.directoryPath)
    }

    @Test
    fun nullPathUpdateDoesNotEraseLastCommittedDirectory() {
        val state = FileManagerAdapterSnapshot()
        state.replace(emptyList(), "/storage/emulated/0/Documents")
        state.replace(listOf(File("/storage/emulated/0/Documents/a.txt")), null)

        assertEquals("/storage/emulated/0/Documents", state.directoryPath)
    }

    @Test
    fun stableIdsAreDeterministicAndPathSpecific() {
        val first = FileManagerAdapterSnapshot.stableId("/a/file.txt")
        assertEquals(first, FileManagerAdapterSnapshot.stableId("/a/file.txt"))
        assertNotEquals(first, FileManagerAdapterSnapshot.stableId("/b/file.txt"))
        assertNotEquals(-1L, first)
        assertNotNull(first)
    }
}
