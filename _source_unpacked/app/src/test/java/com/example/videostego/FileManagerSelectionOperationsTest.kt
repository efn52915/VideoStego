package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileManagerSelectionOperationsTest {
    @Test fun parentSelectionSuppressesDescendantsAndDuplicates() {
        val root = Files.createTempDirectory("fm-selection").toFile()
        try {
            val parent = File(root, "folder").apply { mkdirs() }
            val child = File(parent, "child.txt").apply { writeText("x") }
            val other = File(root, "other.txt").apply { writeText("y") }
            val result = FileManagerSelectionOperations.topLevelSelectedFiles(listOf(child, parent, child, other))
            assertEquals(listOf(parent, other), result)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun selectedSymlinkDoesNotCollapseIntoItsTarget() {
        val root = Files.createTempDirectory("fm-selection-link").toFile()
        try {
            val target = File(root, "target.txt").apply { writeText("x") }
            val link = File(root, "link.txt")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            val result = FileManagerSelectionOperations.topLevelSelectedFiles(listOf(link, target))
            assertEquals(2, result.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun excessiveSelectionIsRejectedBeforeAllocatingPlan() {
        val tooMany = List(100_001) { File("/tmp/item-$it") }
        assertThrows(IllegalArgumentException::class.java) {
            FileManagerSelectionOperations.topLevelSelectedFiles(tooMany)
        }
    }

    @Test fun cancellationInterruptsSelectionPlanning() {
        var checks = 0
        assertThrows(InterruptedException::class.java) {
            FileManagerSelectionOperations.topLevelSelectedFiles(
                listOf(File("/tmp/a"), File("/tmp/b")),
                cancelled = { ++checks > 1 }
            )
        }
    }
}
