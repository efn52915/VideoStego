package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ZipArchiveEditorTest {
    @Test fun renamesAndRemovesDirectoryTreesWithoutLosingOtherEntries() {
        val archive = File.createTempFile("zip-edit", ".zip")
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("docs/")); zip.closeEntry()
                zip.putNextEntry(ZipEntry("docs/readme.txt")); zip.write("hello".toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("keep.txt")); zip.write("keep".toByteArray()); zip.closeEntry()
            }
            val rename = ZipArchiveEditor.rewrite(
                archive,
                rename = ZipArchiveEditor.Rename("docs/", "notes/", directory = true)
            )
            assertEquals(2, rename.renamedEntries)
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("notes/") != null)
                assertTrue(zip.getEntry("notes/readme.txt") != null)
                assertTrue(zip.getEntry("docs/readme.txt") == null)
            }
            val removal = ZipArchiveEditor.rewrite(archive, removeNames = setOf("notes/"))
            assertEquals(2, removal.removedEntries)
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("keep.txt") != null)
                assertEquals(1, zip.size())
            }
        } finally {
            archive.delete()
        }
    }
    @Test fun preservesStoredEntriesWhenRebuilding() {
        val archive = File.createTempFile("zip-edit-stored", ".zip")
        val payload = "stored-data".toByteArray()
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                val crc = java.util.zip.CRC32().apply { update(payload) }
                val entry = ZipEntry("stored.txt").apply {
                    method = ZipEntry.STORED
                    size = payload.size.toLong()
                    compressedSize = payload.size.toLong()
                    this.crc = crc.value
                }
                zip.putNextEntry(entry)
                zip.write(payload)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("remove.txt")); zip.write(byteArrayOf(1)); zip.closeEntry()
            }
            ZipArchiveEditor.rewrite(archive, removeNames = setOf("remove.txt"))
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("stored.txt")
                assertEquals(ZipEntry.STORED, entry.method)
                assertEquals(payload.toList(), zip.getInputStream(entry).use { it.readBytes().toList() })
            }
        } finally {
            archive.delete()
        }
    }

    @Test fun cancellationLeavesOriginalArchiveReadable() {
        val archive = File.createTempFile("zip-edit-cancel", ".zip")
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("keep.txt")); zip.write("original".toByteArray()); zip.closeEntry()
            }
            Thread.currentThread().interrupt()
            try {
                ZipArchiveEditor.rewrite(archive, removeNames = setOf("keep.txt"))
                throw AssertionError("Expected ZIP rewrite cancellation")
            } catch (_: InterruptedException) {
                // Expected.
            } finally {
                Thread.interrupted()
            }
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("keep.txt") != null)
            }
        } finally {
            archive.delete()
        }
    }


    @Test fun rejectsFileDirectoryConflictsWithoutDamagingOriginalArchive() {
        val archive = File.createTempFile("zip-edit-conflict", ".zip")
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("docs")); zip.write("file".toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("keep.txt")); zip.write("keep".toByteArray()); zip.closeEntry()
            }
            val before = archive.readBytes()
            try {
                ZipArchiveEditor.rewrite(
                    archive,
                    rename = ZipArchiveEditor.Rename("keep.txt", "docs/readme.txt", directory = false)
                )
                throw AssertionError("Expected file/directory conflict")
            } catch (_: java.io.IOException) { }
            assertTrue(before.contentEquals(archive.readBytes()))
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("docs") != null)
                assertTrue(zip.getEntry("keep.txt") != null)
            }
        } finally {
            archive.delete()
        }
    }

    @Test fun addsFilesByRebuildingAndPreservesExistingEntries() {
        val archive = File.createTempFile("zip-edit-add", ".zip")
        val addition = File.createTempFile("zip-add-source", ".txt")
        try {
            addition.writeText("new payload")
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("existing.txt")); zip.write("old payload".toByteArray()); zip.closeEntry()
            }
            val result = ZipArchiveEditor.rewrite(archive, addFiles = listOf(addition))
            assertEquals(1, result.addedEntries)
            ZipFile(archive).use { zip ->
                assertEquals("old payload", zip.getInputStream(zip.getEntry("existing.txt")).bufferedReader().use { it.readText() })
                assertEquals("new payload", zip.getInputStream(zip.getEntry(addition.name)).bufferedReader().use { it.readText() })
            }
        } finally {
            archive.delete()
            addition.delete()
        }
    }

    @Test fun duplicateAddedNameLeavesOriginalArchiveUnchanged() {
        val archive = File.createTempFile("zip-edit-add-dup", ".zip")
        val directory = java.nio.file.Files.createTempDirectory("zip-add-dup").toFile()
        val addition = File(directory, "existing.txt")
        try {
            addition.writeText("new payload")
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("existing.txt")); zip.write("old payload".toByteArray()); zip.closeEntry()
            }
            val before = archive.readBytes()
            try {
                ZipArchiveEditor.rewrite(archive, addFiles = listOf(addition))
                throw AssertionError("Expected duplicate path rejection")
            } catch (_: java.io.IOException) { }
            assertTrue(before.contentEquals(archive.readBytes()))
        } finally {
            archive.delete()
            directory.deleteRecursively()
        }
    }

    @Test fun addsDirectoryTreesRecursively() {
        val archive = File.createTempFile("zip-edit-add-dir", ".zip")
        val directory = java.nio.file.Files.createTempDirectory("zip-add-tree").toFile()
        try {
            ZipOutputStream(FileOutputStream(archive)).use { }
            val nested = File(directory, "nested").apply { mkdirs() }
            File(directory, "root.txt").writeText("root")
            File(nested, "child.txt").writeText("child")
            val result = ZipArchiveEditor.rewrite(archive, addFiles = listOf(directory))
            assertEquals(4, result.addedEntries)
            ZipFile(archive).use { zip ->
                assertTrue(zip.getEntry("${directory.name}/") != null)
                assertTrue(zip.getEntry("${directory.name}/root.txt") != null)
                assertTrue(zip.getEntry("${directory.name}/nested/") != null)
                assertTrue(zip.getEntry("${directory.name}/nested/child.txt") != null)
            }
        } finally {
            archive.delete()
            directory.deleteRecursively()
        }
    }
}
