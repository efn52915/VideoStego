package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PersistentStegoTaskRequestStoreTest {
    @Test fun taskCleanupDeletesOnlyTaskOwnedInputsAndPreservesWorkspaceSources() {
        val root = createTestTempDir("task_cleanup_owner_")
        val taskId = "123e4567-e89b-12d3-a456-426614174000"
        try {
            val taskInput = File(root, "${taskId}_0_carrier.bin").apply { writeText("task-owned") }
            val taskPartial = File(root, ".${taskId}_1_payload.bin.part").apply { writeText("partial") }
            val workspaceSource = File(root, "user-selected-carrier.bin").apply { writeText("workspace") }
            val foreignInput = File(root, "other-task_0.bin").apply { writeText("foreign") }
            val outside = File(root.parentFile, "${root.name}_outside.bin").apply { writeText("outside") }
            val symlink = File(root, "${taskId}_symlink.bin")
            val symlinkCreated = runCatching { java.nio.file.Files.createSymbolicLink(symlink.toPath(), outside.toPath()) }.isSuccess

            val cleaned = TaskInputCleanup.cleanupTaskOwnedInputs(
                root,
                taskId,
                listOf(taskInput.absolutePath, workspaceSource.absolutePath)
            )

            assertTrue(cleaned)
            assertFalse(taskInput.exists())
            assertFalse(taskPartial.exists())
            assertTrue("sourceFiles are saved workspace selections", workspaceSource.exists())
            assertTrue(foreignInput.exists())
            if (symlinkCreated) assertTrue(outside.exists())
            outside.delete()
        } finally { root.deleteRecursively(); File(root.parentFile, "${root.name}_outside.bin").delete() }
    }
}
