package com.example.videostego

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class FileManagerSelectionResultPolicyTest {
    @Test
    fun removesOnlyConfirmedSuccessfulPathsAndDirectoryDescendants() {
        val root = Files.createTempDirectory("selection-reconcile").toFile()
        try {
            val goodDir = root.resolve("good").apply { mkdirs() }
            val goodChild = goodDir.resolve("child.txt")
            val failed = root.resolve("failed.txt")
            val unrelated = root.resolve("unrelated.txt")
            val selected = listOf(goodDir, goodChild, failed, unrelated)
            val remaining = FileManagerSelectionResultPolicy.reconcile(
                selected,
                listOf(FileManagerSelectionMutation(goodDir, sourceIsDirectory = true))
            )
            assertEquals(listOf(failed, unrelated), remaining)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedItemsRemainSelectedWhenOnlySuccessfulItemsAreReconciled() {
        val root = Files.createTempDirectory("selection-partial").toFile()
        try {
            val success = root.resolve("success.txt")
            val failure = root.resolve("failure.txt")
            val remaining = FileManagerSelectionResultPolicy.reconcile(
                listOf(success, failure),
                listOf(FileManagerSelectionMutation(success))
            )
            assertEquals(listOf(failure), remaining)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun renameMovesSelectionToNewPathAndRebasesSelectedDescendants() {
        val root = Files.createTempDirectory("selection-rename").toFile()
        try {
            val oldDir = root.resolve("old").apply { mkdirs() }
            val oldChild = oldDir.resolve("child.txt")
            val newDir = root.resolve("new")
            val remaining = FileManagerSelectionResultPolicy.reconcile(
                listOf(oldDir, oldChild),
                listOf(FileManagerSelectionMutation(oldDir, newDir, sourceIsDirectory = true))
            )
            assertEquals(listOf(newDir, newDir.resolve("child.txt")), remaining)
        } finally {
            root.deleteRecursively()
        }
    }
}
