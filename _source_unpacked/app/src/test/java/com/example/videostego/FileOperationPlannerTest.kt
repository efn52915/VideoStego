package com.example.videostego

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class FileOperationPlannerTest {
    @Test fun autoRenamePreservesExtensionAndPlansDuplicatesSafely() {
        val root = Files.createTempDirectory("file-plan").toFile()
        try {
            val destination = root.resolve("dest").apply { mkdirs() }
            val sourceDir = root.resolve("src").apply { mkdirs() }
            val source = sourceDir.resolve("photo.jpg").apply { writeText("source") }
            destination.resolve("photo.jpg").writeText("existing")
            val result = FileOperationPlanner.plan(listOf(source, source), destination, FileOperationPlanner.CONFLICT_RENAME)
            assertEquals(1, result.plans.size)
            assertEquals("photo (1).jpg", result.plans.single().target.name)
            assertTrue(result.rejected.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun skipAndOverwriteAreExplicitAndDoNotOverwriteUnplannedCollisions() {
        val root = Files.createTempDirectory("file-plan").toFile()
        try {
            val destination = root.resolve("dest").apply { mkdirs() }
            val source = root.resolve("source.bin").apply { writeText("source") }
            val existing = destination.resolve("source.bin").apply { writeText("old") }
            val skip = FileOperationPlanner.plan(listOf(source), destination, FileOperationPlanner.CONFLICT_SKIP)
            assertTrue(skip.plans.isEmpty()); assertEquals(1, skip.rejected.size)
            val overwrite = FileOperationPlanner.plan(listOf(source), destination, FileOperationPlanner.CONFLICT_OVERWRITE)
            assertEquals(existing, overwrite.plans.single().target)
            assertTrue(overwrite.plans.single().overwrite)
            assertEquals("old", existing.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsDestinationInsideSourceDirectoryAndSymbolicLink() {
        val root = Files.createTempDirectory("file-plan").toFile()
        try {
            val source = root.resolve("source").apply { mkdirs() }
            val nested = source.resolve("nested").apply { mkdirs() }
            val invalid = FileOperationPlanner.plan(listOf(source), nested, FileOperationPlanner.CONFLICT_RENAME)
            assertTrue(invalid.plans.isEmpty())
            val outside = root.resolve("outside").apply { mkdirs() }
            val link = root.resolve("link")
            Files.createSymbolicLink(link.toPath(), source.toPath())
            val symlink = FileOperationPlanner.plan(listOf(link), outside, FileOperationPlanner.CONFLICT_RENAME)
            assertTrue(symlink.plans.isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun danglingSymlinkTargetsAreNeverPlannedAsFreeNames() {
        val root = Files.createTempDirectory("file-plan-dangling").toFile()
        try {
            val destination = root.resolve("dest").apply { mkdirs() }
            val source = root.resolve("source.bin").apply { writeText("source") }
            val dangling = destination.resolve("source.bin")
            Files.createSymbolicLink(dangling.toPath(), root.resolve("missing-target").toPath())

            val skip = FileOperationPlanner.plan(
                listOf(source), destination, FileOperationPlanner.CONFLICT_SKIP
            )
            assertTrue(skip.plans.isEmpty())
            assertEquals("目标路径包含符号链接，已跳过", skip.rejectionReasons[source.absolutePath])
            val overwrite = FileOperationPlanner.plan(
                listOf(source), destination, FileOperationPlanner.CONFLICT_OVERWRITE
            )
            assertTrue(overwrite.plans.isEmpty())

            val renamed = FileOperationPlanner.plan(
                listOf(source), destination, FileOperationPlanner.CONFLICT_RENAME
            )
            assertEquals(1, renamed.plans.size)
            assertEquals("source (1).bin", renamed.plans.single().target.name)
            assertFalse(Files.isSymbolicLink(renamed.plans.single().target.toPath()))
        } finally { root.deleteRecursively() }
    }

    @Test fun selectingParentDirectoryAndItsChildPlansOnlyParent() {
        val root = Files.createTempDirectory("file-plan-parent-child").toFile()
        try {
            val destination = root.resolve("dest").apply { mkdirs() }
            val sourceDir = root.resolve("source").apply { mkdirs() }
            val child = sourceDir.resolve("child.txt").apply { writeText("child") }
            val result = FileOperationPlanner.plan(
                listOf(child, sourceDir, child), destination, FileOperationPlanner.CONFLICT_RENAME
            )
            assertEquals(1, result.plans.size)
            assertEquals(sourceDir.canonicalFile, result.plans.single().source.canonicalFile)
            assertTrue(result.rejected.isEmpty())
        } finally { root.deleteRecursively() }
    }

}
