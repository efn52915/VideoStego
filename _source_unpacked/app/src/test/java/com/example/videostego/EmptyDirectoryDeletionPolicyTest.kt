package com.example.videostego

import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmptyDirectoryDeletionPolicyTest {
    @Test fun deletesOnlyAnEmptyDirectory() {
        val root = Files.createTempDirectory("empty-delete-")
        try {
            val empty = Files.createDirectory(root.resolve("empty"))
            EmptyDirectoryDeletionPolicy.deleteIfEmpty(empty)
            assertFalse(Files.exists(empty))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun refusesDirectoryThatContainsAFile() {
        val root = Files.createTempDirectory("nonempty-delete-")
        try {
            val directory = Files.createDirectory(root.resolve("kept"))
            Files.write(directory.resolve("user-data.txt"), byteArrayOf(1, 2, 3))
            try {
                EmptyDirectoryDeletionPolicy.deleteIfEmpty(directory)
                throw AssertionError("non-empty directory was deleted")
            } catch (_: DirectoryNotEmptyException) {
                assertTrue(Files.exists(directory.resolve("user-data.txt")))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun refusesSymbolicLinkInsteadOfFollowingIt() {
        val root = Files.createTempDirectory("symlink-delete-")
        try {
            val target = Files.createDirectory(root.resolve("target"))
            val link = root.resolve("link")
            Files.createSymbolicLink(link, target.fileName)
            runCatching { EmptyDirectoryDeletionPolicy.deleteIfEmpty(link) }
                .onSuccess { throw AssertionError("symbolic link was accepted") }
            assertTrue(Files.isDirectory(target))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
