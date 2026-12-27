package com.example.videostego.archive

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.IOException

class SevenZipMultiVolumeTest {
    @Test
    fun splitEncryptedSevenZipCanBeReadAsOneSeekableStream() {
        val root = java.nio.file.Files.createTempDirectory("7z-multivolume-test-").toFile()
        try {
            val payload = ByteArray(220 * 1024) { index -> ((index * 37 + 11) and 0xff).toByte() }
            val source = File(root, "payload.bin").apply { writeBytes(payload) }
            val archiveFile = File(root, "full.7z")
            val password = "split-7z-password".toCharArray()
            SevenZOutputFile(archiveFile, password).use { writer ->
                writer.setContentCompression(SevenZMethod.COPY)
                val entry = writer.createArchiveEntry(source, "payload.bin")
                writer.putArchiveEntry(entry)
                FileInputStream(source).use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        writer.write(buffer, 0, count)
                    }
                }
                writer.closeArchiveEntry()
                writer.finish()
            }

            val split = SevenZipVolumeSplitter.split(archiveFile, File(root, "split.7z"), 64L * 1024L)
            assertTrue(split.volumeCount > 1)
            assertEquals(ArchiveFormat.SEVEN_ZIP, ArchiveRegistry.detect(split.files.first()))
            val channel = SevenZipMultiVolumeChannel.open(split.files.first())
            val reader = try {
                SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setPassword("split-7z-password".toCharArray())
                    .setMaxMemoryLimitKb(128 * 1024)
                    .get()
            } catch (e: Exception) {
                channel.close()
                throw e
            }
            reader.use { archive ->
                val entry = archive.nextEntry
                assertEquals("payload.bin", entry.name)
                val actual = ByteArray(payload.size)
                var offset = 0
                while (offset < actual.size) {
                    val count = archive.read(actual, offset, actual.size - offset)
                    if (count < 0) break
                    offset += count
                }
                assertEquals(payload.size, offset)
                assertArrayEquals(payload, actual)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingMiddleVolumeIsRejected() {
        val root = java.nio.file.Files.createTempDirectory("7z-volume-gap-test-").toFile()
        try {
            val source = File(root, "raw.7z").apply { writeBytes(ByteArray(180 * 1024) { it.toByte() }) }
            val split = SevenZipVolumeSplitter.split(source, File(root, "broken.7z"), 64L * 1024L)
            assertTrue(split.volumeCount >= 3)
            split.files[1].delete()
            var rejected = false
            try { SevenZipMultiVolumeChannel.open(split.files.first()) }
            catch (_: IOException) { rejected = true }
            assertTrue(rejected)
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun sourceMutationDuringSplitDoesNotPublishAnyVolume() {
        val root = java.nio.file.Files.createTempDirectory("7z-volume-source-change-").toFile()
        try {
            val source = File(root, "source.7z").apply { writeBytes(ByteArray(3 * 1024 * 1024) { (it * 13).toByte() }) }
            val outputBase = File(root, "changed.7z")
            var changed = false
            var rejected = false
            try {
                SevenZipVolumeSplitter.split(source, outputBase, 64L * 1024L) { _, _, _ ->
                    if (!changed) {
                        changed = true
                        source.appendBytes(byteArrayOf(0x5a))
                    }
                }
            } catch (_: IOException) {
                rejected = true
            }
            assertTrue("source mutation should be rejected", rejected)
            assertTrue("no first volume may be published", !File(root, "changed.7z.001").exists())
            assertTrue("no later volume may be published", root.listFiles().orEmpty().none { it.name.startsWith("changed.7z.") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun symbolicLinkSourceIsRejected() {
        val root = java.nio.file.Files.createTempDirectory("7z-volume-symlink-").toFile()
        try {
            val actual = File(root, "actual.7z").apply { writeBytes(ByteArray(128 * 1024) { it.toByte() }) }
            val link = File(root, "linked.7z")
            try {
                java.nio.file.Files.createSymbolicLink(link.toPath(), actual.toPath())
            } catch (_: UnsupportedOperationException) {
                return
            } catch (_: SecurityException) {
                return
            }
            var rejected = false
            try { SevenZipVolumeSplitter.split(link, File(root, "output.7z"), 64L * 1024L) }
            catch (_: IOException) { rejected = true }
            assertTrue("symbolic-link source should be rejected", rejected)
            assertTrue(!File(root, "output.7z.001").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun multiVolumeChannelSupportsCrossBoundaryAndRandomPositionReads() {
        val root = java.nio.file.Files.createTempDirectory("7z-volume-random-access-").toFile()
        try {
            val payload = ByteArray(310 * 1024 + 37) { ((it * 29 + it / 71) and 0xff).toByte() }
            val source = File(root, "stream.7z").apply { writeBytes(payload) }
            val split = SevenZipVolumeSplitter.split(source, File(root, "seek.7z"), 64L * 1024L)
            val channel = SevenZipMultiVolumeChannel.open(split.files.first())
            try {
                assertEquals(payload.size.toLong(), channel.size())
                val probes = listOf(0, 64 * 1024 - 7, 64 * 1024, 128 * 1024 + 3, payload.size - 19)
                probes.forEach { start ->
                    channel.position(start.toLong())
                    val expectedCount = minOf(37, payload.size - start)
                    val buffer = java.nio.ByteBuffer.allocate(expectedCount)
                    var read = 0
                    while (buffer.hasRemaining()) {
                        val count = channel.read(buffer)
                        if (count < 0) break
                        read += count
                    }
                    assertEquals(expectedCount, read)
                    assertArrayEquals(payload.copyOfRange(start, start + expectedCount), buffer.array())
                }
                channel.position(payload.size.toLong())
                assertEquals(-1, channel.read(java.nio.ByteBuffer.allocate(1)))
            } finally {
                channel.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

}
