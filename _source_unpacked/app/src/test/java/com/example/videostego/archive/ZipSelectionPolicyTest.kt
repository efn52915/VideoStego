package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ZipSelectionPolicyTest {
    @Test fun normalizesSeparatorsAndDirectorySelection() {
        val selected = ZipSelectionPolicy.normalizeSelectedNames(listOf("folder\\sub"))
        assertTrue(ZipSelectionPolicy.isSelected("folder/sub/file.txt", false, selected))
        assertTrue(ZipSelectionPolicy.isSelected("folder/sub/", true, selected))
        assertFalse(ZipSelectionPolicy.isSelected("folder/other.txt", false, selected))
    }

    @Test fun acceptsOrdinaryNestedPaths() {
        assertEquals("folder/sub/file.txt", ZipSelectionPolicy.safeRelativePath("folder\\sub\\file.txt", false))
    }

    @Test fun rejectsTraversalAndAbsolutePaths() {
        listOf("../escape.txt", "folder/../../escape.txt", "/absolute.txt", "C:/outside.txt").forEach { path ->
            try {
                ZipSelectionPolicy.safeRelativePath(path, false)
                throw AssertionError("Expected path rejection: $path")
            } catch (_: IOException) { }
        }
    }

    @Test fun rejectsUnsafeDirectoryEntriesBeforeTheyCanBeSelectedInBrowser() {
        listOf("../outside/", "/rooted/", "folder//child/", "./current/").forEach { path ->
            try {
                ZipSelectionPolicy.safeRelativePath(path, true)
                throw AssertionError("Expected unsafe directory path rejection: $path")
            } catch (_: IOException) { }
        }
        assertEquals("folder/sub", ZipSelectionPolicy.safeRelativePath("folder\\sub/", true))
    }

    @Test fun rejectsControlCharactersAndOversizedComponents() {
        val control = "bad\u0001name.txt"
        // One component above the 512-byte UTF-8 budget, and an otherwise short path
        // whose second component exceeds it.
        val oversized = "a".repeat(600) + ".txt"
        listOf(control, oversized, "a/" + "b".repeat(600)).forEach { path ->
            try {
                ZipSelectionPolicy.safeRelativePath(path, false)
                throw AssertionError("Expected path rejection")
            } catch (_: IOException) { }
        }
    }

    @Test fun rejectsDuplicateAndFileDirectoryConflicts() {
        val guard = ZipSelectionPolicy.EntryPathGuard()
        guard.reserve("folder", true)
        guard.reserve("folder/file.txt", false)
        try {
            guard.reserve("FOLDER/file.txt", false)
            throw AssertionError("Expected duplicate rejection")
        } catch (_: IOException) { }
        val second = ZipSelectionPolicy.EntryPathGuard()
        second.reserve("node", false)
        try {
            second.reserve("node/child.txt", false)
            throw AssertionError("Expected file/directory conflict")
        } catch (_: IOException) { }
    }
    @Test fun shorteningLongNamesUsesUtf8BoundariesAndPreservesExtension() {
        val chinese = ZipSelectionPolicy.safeRelativePathForCreate("你".repeat(200) + ".txt", false)
        assertTrue(chinese.endsWith(".txt"))
        assertTrue(chinese.toByteArray(Charsets.UTF_8).size <= 512)
        assertTrue(chinese.length < 204)

        val emoji = ZipSelectionPolicy.safeRelativePathForCreate("😀".repeat(200) + ".gif", false)
        assertTrue(emoji.endsWith(".gif"))
        assertTrue(emoji.toByteArray(Charsets.UTF_8).size <= 512)
        assertTrue(emoji.length < 204)
    }

    @Test fun rejectsFileReplacingAnAlreadyReservedDirectoryPrefix() {
        val guard = ZipSelectionPolicy.EntryPathGuard()
        guard.reserve("folder/child.txt", false)
        try {
            guard.reserve("folder", false)
            throw AssertionError("Expected parent-file conflict")
        } catch (_: IOException) { }
        guard.reserve("folder", true)
    }

    @Test fun largeEntrySetsUsePrefixIndexWithoutChangingConflictRules() {
        val guard = ZipSelectionPolicy.EntryPathGuard()
        repeat(5_000) { index -> guard.reserve("root/item-$index.bin", false) }
        try {
            guard.reserve("ROOT", false)
            throw AssertionError("Expected directory-prefix conflict")
        } catch (_: IOException) { }
    }

}
