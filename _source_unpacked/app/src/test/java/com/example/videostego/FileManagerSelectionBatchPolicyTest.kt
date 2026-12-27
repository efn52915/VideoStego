package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class FileManagerSelectionBatchPolicyTest {
    @Test fun successfulDeleteRemovesOnlyConfirmedSelection() {
        val root = File("/storage/emulated/0/Movies")
        val selected = listOf(File(root, "a.mp4"), File(root, "b.mp4"), File(root, "c.mp4"))
        val result = FileManagerSelectionResultPolicy.reconcile(
            selected,
            listOf(FileManagerSelectionMutation(File(root, "b.mp4")))
        )
        assertEquals(listOf(File(root, "a.mp4"), File(root, "c.mp4")), result)
    }

    @Test fun movingDirectoryRebasesSelectedDescendants() {
        val root = File("/storage/emulated/0/Movies")
        val source = File(root, "Old")
        val target = File(root, "New")
        val selected = listOf(File(source, "one.mp4"), File(source, "nested/two.mp4"), File(root, "keep.mp4"))
        val result = FileManagerSelectionResultPolicy.reconcile(
            selected,
            listOf(FileManagerSelectionMutation(source, target, sourceIsDirectory = true))
        )
        assertEquals(
            listOf(File(target, "one.mp4"), File(target, "nested/two.mp4"), File(root, "keep.mp4")),
            result
        )
    }

    @Test fun failedAndCancelledItemsRemainSelectedWhenNotInSuccessManifest() {
        val root = File("/storage/emulated/0/Download")
        val selected = listOf(File(root, "ok.zip"), File(root, "denied.zip"), File(root, "cancelled.zip"))
        val result = FileManagerSelectionResultPolicy.reconcile(
            selected,
            listOf(FileManagerSelectionMutation(File(root, "ok.zip")))
        )
        assertEquals(listOf(File(root, "denied.zip"), File(root, "cancelled.zip")), result)
    }

    @Test fun duplicateSelectionsAreCollapsedWithoutChangingOrder() {
        val root = File("/storage/emulated/0/Download")
        val first = File(root, "one.zip")
        val second = File(root, "two.zip")
        val result = FileManagerSelectionResultPolicy.reconcile(
            listOf(first, second, File(root, "./one.zip")),
            emptyList()
        )
        assertEquals(listOf(first, second), result)
    }
}
