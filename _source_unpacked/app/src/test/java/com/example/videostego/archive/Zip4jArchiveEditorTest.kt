package com.example.videostego.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Zip4jArchiveEditorTest {
    @Test
    fun renamesAndAddsEntriesToAes256Archive() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-aes-").toFile()
        try {
            val original = File(root, "secret.txt").apply { writeText("original payload") }
            val archive = File(root, "secure.zip")
            Zip4jArchiveCreator.create(archive, listOf(original), 1, "edit-password".toCharArray())

            val renameResult = Zip4jArchiveEditor.rewrite(
                archive,
                "edit-password".toCharArray(),
                rename = ZipArchiveEditor.Rename("secret.txt", "renamed.txt", false)
            )
            assertEquals(1, renameResult.renamedEntries)
            assertTrue(Zip4jArchiveReader.hasEncryptedEntries(archive))

            val addition = File(root, "added.txt").apply { writeText("added payload") }
            val addResult = Zip4jArchiveEditor.rewrite(
                archive,
                "edit-password".toCharArray(),
                addFiles = listOf(addition)
            )
            assertEquals(1, addResult.addedEntries)

            val extracted = File(root, "extracted")
            Zip4jArchiveReader.extract(archive, extracted, "edit-password".toCharArray())
            assertEquals("original payload", File(extracted, "renamed.txt").readText())
            assertEquals("added payload", File(extracted, "added.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsWrongPasswordAndDuplicateAdditionsWithoutChangingOriginal() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-guard-").toFile()
        try {
            val original = File(root, "same.txt").apply { writeText("original") }
            val archive = File(root, "secure.zip")
            Zip4jArchiveCreator.create(archive, listOf(original), 1, "correct".toCharArray())
            val before = archive.readBytes()

            var wrongPasswordRejected = false
            try {
                Zip4jArchiveEditor.rewrite(archive, "incorrect".toCharArray(), removeNames = setOf("same.txt"))
            } catch (_: Exception) { wrongPasswordRejected = true }
            assertTrue(wrongPasswordRejected)
            assertArrayEquals(before, archive.readBytes())

            val duplicate = File(root, "duplicate/same.txt").apply { parentFile?.mkdirs(); writeText("duplicate") }
            var duplicateRejected = false
            try {
                Zip4jArchiveEditor.rewrite(
                    archive,
                    "correct".toCharArray(),
                    addFiles = listOf(duplicate)
                )
            } catch (_: Exception) { duplicateRejected = true }
            assertTrue(duplicateRejected)
            assertArrayEquals(before, archive.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun removesEntriesFromEncryptedArchive() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-remove-").toFile()
        try {
            val keep = File(root, "keep.txt").apply { writeText("keep") }
            val remove = File(root, "remove.txt").apply { writeText("remove") }
            val archive = File(root, "secure.zip")
            Zip4jArchiveCreator.create(archive, listOf(keep, remove), 1, "remove-password".toCharArray())
            val result = Zip4jArchiveEditor.rewrite(archive, "remove-password".toCharArray(), removeNames = setOf("remove.txt"))
            assertEquals(1, result.removedEntries)
            val extracted = File(root, "out")
            Zip4jArchiveReader.extract(archive, extracted, "remove-password".toCharArray())
            assertTrue(File(extracted, "keep.txt").isFile)
            assertFalse(File(extracted, "remove.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun editsUnencryptedZipWithoutPassword() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-plain-").toFile()
        try {
            val source = File(root, "before.txt").apply { writeText("plain payload") }
            val archive = File(root, "plain.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 1, null)
            val result = Zip4jArchiveEditor.rewrite(
                archive,
                password = null,
                rename = ZipArchiveEditor.Rename("before.txt", "after.txt", false)
            )
            assertEquals(1, result.renamedEntries)
            assertFalse(Zip4jArchiveReader.hasEncryptedEntries(archive))
            val extracted = File(root, "plain-out")
            Zip4jArchiveReader.extract(archive, extracted, null)
            assertEquals("plain payload", File(extracted, "after.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifiesNestedDirectoryAndBinaryPayloadAfterEncryptedRewrite() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-manifest-").toFile()
        try {
            val nested = File(root, "nested").apply { mkdirs() }
            val source = File(nested, "payload.bin").apply {
                writeBytes(ByteArray(96 * 1024) { ((it * 31) % 251).toByte() })
            }
            val archive = File(root, "manifest.zip")
            Zip4jArchiveCreator.create(archive, listOf(nested), 1, "manifest-pass".toCharArray())
            val extra = File(root, "extra.dat").apply {
                writeBytes(ByteArray(32 * 1024) { ((it * 17) % 253).toByte() })
            }

            Zip4jArchiveEditor.rewrite(archive, "manifest-pass".toCharArray(), addFiles = listOf(extra))

            val extracted = File(root, "verified-output")
            Zip4jArchiveReader.extract(archive, extracted, "manifest-pass".toCharArray())
            assertArrayEquals(source.readBytes(), File(extracted, "nested/payload.bin").readBytes())
            assertArrayEquals(extra.readBytes(), File(extracted, "extra.dat").readBytes())
            assertTrue(File(extracted, "nested").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationKeepsOriginalZipAndRemovesRewriteTemporaryFile() {
        val root = java.nio.file.Files.createTempDirectory("zip4j-edit-cancel-").toFile()
        try {
            val source = File(root, "large.bin").apply {
                writeBytes(ByteArray(2 * 1024 * 1024) { (it % 251).toByte() })
            }
            val archive = File(root, "cancel.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 0, null)
            val originalBytes = archive.readBytes()
            var cancelled = false
            try {
                Zip4jArchiveEditor.rewrite(archive, null, rename = ZipArchiveEditor.Rename("large.bin", "renamed.bin", false)) { _, _, _ ->
                    if (!cancelled) {
                        cancelled = true
                        Thread.currentThread().interrupt()
                    }
                }
            } catch (_: InterruptedException) {
                // Expected: cancellation is checked inside the streaming loop.
            } finally {
                Thread.interrupted()
            }
            assertTrue("progress callback should have triggered cancellation", cancelled)
            assertArrayEquals(originalBytes, archive.readBytes())
            assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".rewrite.zip") })
        } finally {
            Thread.interrupted()
            root.deleteRecursively()
        }
    }

}
