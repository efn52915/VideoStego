package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class FileManagerRecursiveSearchEngineTest {
    @Test fun searchesNestedFilesAndReturnsMetadataWithoutFollowingLinks() {
        val root = Files.createTempDirectory("fm-recursive-search").toFile()
        try {
            val nested = root.resolve("one/two").apply { mkdirs() }
            val match = nested.resolve("Needle.TXT").apply { writeText("hello") }
            val ignored = nested.resolve("other.txt").apply { writeText("no") }
            val outside = Files.createTempDirectory("fm-search-outside").toFile()
            val outsideMatch = outside.resolve("needle-outside.txt").apply { writeText("outside") }
            runCatching { Files.createSymbolicLink(root.resolve("linked").toPath(), outside.toPath()) }
            val result = FileManagerRecursiveSearchEngine.search(root, "needle")
            assertEquals(listOf(match.absoluteFile), result.matches)
            assertEquals(5L, result.metadata[match]?.length)
            assertTrue(result.directoriesVisited >= 3)
            assertFalse(result.matches.contains(outsideMatch))
            assertFalse(result.matches.contains(ignored))
            outside.deleteRecursively()
        } finally { root.deleteRecursively() }
    }

    @Test fun enforcesEntryAndMatchBudgetsAndReportsTruncation() {
        val root = Files.createTempDirectory("fm-search-budget").toFile()
        try {
            repeat(20) { root.resolve("match-$it.bin").writeText("x") }
            val result = FileManagerRecursiveSearchEngine.search(
                root, "match", FileManagerRecursiveSearchEngine.Limits(maxEntries = 5, maxMatches = 20)
            )
            assertTrue(result.truncated)
            assertTrue(result.entriesVisited <= 5)
            assertTrue(result.matches.size <= 5)
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationStopsTraversalWithoutThrowing() {
        val root = Files.createTempDirectory("fm-search-cancel").toFile()
        try {
            repeat(20) { root.resolve("match-$it.bin").writeText("x") }
            val result = FileManagerRecursiveSearchEngine.search(root, "match", shouldStop = { true })
            assertTrue(result.matches.isEmpty())
            assertEquals(0, result.entriesVisited)
        } finally { root.deleteRecursively() }
    }
}
