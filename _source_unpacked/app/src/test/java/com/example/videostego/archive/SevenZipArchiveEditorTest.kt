package com.example.videostego.archive

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class SevenZipArchiveEditorTest {
    @Test fun renamesAndRemovesDirectoryTreesWithoutLosingOtherEntries() {
        val root = java.nio.file.Files.createTempDirectory("7z-edit-test-").toFile()
        try {
            val source = File(root, "source").apply { mkdirs() }
            File(source, "docs").mkdirs()
            File(source, "docs/readme.txt").writeText("hello seven zip")
            File(source, "keep.txt").writeText("keep")
            val archive = File(root, "sample.7z")
            createArchive(archive, source)

            val renamed = SevenZipArchiveEditor.rewrite(
                archive, null,
                rename = SevenZipArchiveEditor.Rename("docs/", "notes/", directory = true)
            )
            assertTrue(renamed.renamedEntries >= 2)
            assertEquals("hello seven zip", readEntry(archive, "notes/readme.txt"))
            assertEquals("keep", readEntry(archive, "keep.txt"))

            val removed = SevenZipArchiveEditor.rewrite(archive, null, removeNames = setOf("notes/"))
            assertTrue(removed.removedEntries >= 2)
            assertFalse(hasEntry(archive, "notes/readme.txt"))
            assertEquals("keep", readEntry(archive, "keep.txt"))
        } finally { root.deleteRecursively() }
    }

    @Test fun addsFilesAndNestedDirectoriesWithoutLosingExistingEntries() {
        val root = java.nio.file.Files.createTempDirectory("7z-edit-add-").toFile()
        try {
            val original = File(root, "keep.txt").apply { writeText("keep-me") }
            val archive = File(root, "add.7z")
            createArchive(archive, original)
            val additions = File(root, "new-folder").apply { mkdirs() }
            File(additions, "nested.txt").writeText("new-content")
            File(additions, "empty").mkdirs()
            val progress = ArrayList<Pair<Int, Int>>()
            val result = SevenZipArchiveEditor.rewrite(
                archive, null, addFiles = listOf(additions),
                onProgress = { completed, total, _ -> progress += completed to total }
            )
            assertEquals(3, result.addedEntries)
            val writeProgress = progress.filter { it.second >= 0 }
            assertEquals(listOf(1, 2, 3, 4), writeProgress.map { it.first })
            assertTrue(writeProgress.all { it.second == 4 })
            assertEquals("keep-me", readEntry(archive, "keep.txt"))
            assertEquals("new-content", readEntry(archive, "new-folder/nested.txt"))
            assertTrue(hasEntry(archive, "new-folder/empty/"))
        } finally { root.deleteRecursively() }
    }

    @Test fun rewrittenArchivePassesIndependentFullCrcIntegrityTest() {
        val root = java.nio.file.Files.createTempDirectory("7z-edit-crc-").toFile()
        try {
            val payload = File(root, "payload.bin")
            val expected = ByteArray(512 * 1024) { index -> ((index * 31) xor (index ushr 3)).toByte() }
            payload.writeBytes(expected)
            val archive = File(root, "crc.7z")
            createArchive(archive, payload)
            val note = File(root, "note.txt").apply { writeText("integrity-check") }
            val result = SevenZipArchiveEditor.rewrite(archive, null, addFiles = listOf(note))
            assertEquals(1, result.addedEntries)
            val integrity = SevenZipIntegrityTester.test(archive)
            assertEquals(2, integrity.entryCount)
            assertEquals(expected.size.toLong() + note.length(), integrity.bytesRead)
            // commons-compress stores one CRC per solid folder and writes no SubStreams
            // digest, so entry-level CRC checks stay at zero; corruption of the packed
            // stream is still rejected by the reader (see SevenZipIntegrityTesterTest).
        } finally { root.deleteRecursively() }
    }

    @Test fun refusesToAddParentFolderContainingTheArchive() {
        val root = java.nio.file.Files.createTempDirectory("7z-edit-self-").toFile()
        try {
            val original = File(root, "keep.txt").apply { writeText("keep-me") }
            val archive = File(root, "self.7z")
            createArchive(archive, original)
            val before = archive.readBytes()
            try {
                SevenZipArchiveEditor.rewrite(archive, null, addFiles = listOf(root))
                throw AssertionError("Expected self-inclusion rejection")
            } catch (expected: java.io.IOException) {
                assertTrue(expected.message.orEmpty().contains("不能把当前 7Z"))
            }
            assertTrue(before.contentEquals(archive.readBytes()))
        } finally { root.deleteRecursively() }
    }

    @Test fun cancellationDoesNotReplaceOriginalArchive() {
        val root = java.nio.file.Files.createTempDirectory("7z-edit-cancel-").toFile()
        try {
            val source = File(root, "keep.txt").apply { writeText("original") }
            val archive = File(root, "cancel.7z")
            createArchive(archive, source)
            val before = archive.readBytes()
            Thread.currentThread().interrupt()
            try {
                SevenZipArchiveEditor.rewrite(archive, null, removeNames = setOf("keep.txt"))
                throw AssertionError("Expected cancellation")
            } catch (_: InterruptedException) {
                // expected
            } finally { Thread.interrupted() }
            assertTrue(before.contentEquals(archive.readBytes()))
            assertEquals("original", readEntry(archive, "keep.txt"))
            assertTrue("取消后必须清理暂存目录和临时归档", root.listFiles().orEmpty().none {
                it.name.endsWith(".edit") || it.name.endsWith(".rewrite.7z")
            })
        } finally { root.deleteRecursively() }
    }

    private fun createArchive(archive: File, source: File) {
        SevenZOutputFile(archive).use { out ->
            out.setContentCompression(SevenZMethod.LZMA2)
            val files = if (source.isDirectory) source.walkTopDown().filter { it != source }.toList() else listOf(source)
            files.forEach { file ->
                val name = if (source.isDirectory) source.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/') else file.name
                val entry = out.createArchiveEntry(file, if (file.isDirectory) "$name/" else name)
                out.putArchiveEntry(entry)
                if (file.isFile) FileInputStream(file).use { input ->
                    val buffer = ByteArray(8192)
                    while (true) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                }
                out.closeArchiveEntry()
            }
            out.finish()
        }
    }

    private fun readEntry(archive: File, name: String): String = SevenZFile(archive).use { input ->
        var entry = input.nextEntry
        val buffer = ByteArray(4096)
        while (entry != null) {
            val bytes = if (entry.isDirectory) ByteArray(0) else buildList<Byte> {
                while (true) { val n = input.read(buffer); if (n < 0) break; repeat(n) { add(buffer[it]) } }
            }.toByteArray()
            if (entry.name.trimEnd('/') == name.trimEnd('/')) return@use bytes.toString(Charsets.UTF_8)
            entry = input.nextEntry
        }
        throw AssertionError("Missing 7Z entry: $name")
    }

    private fun hasEntry(archive: File, name: String): Boolean = runCatching {
        SevenZFile(archive).use { input ->
            var entry = input.nextEntry
            while (entry != null) { if (entry.name.trimEnd('/') == name.trimEnd('/')) return@use true; entry = input.nextEntry }
            false
        }
    }.getOrDefault(false)
}
