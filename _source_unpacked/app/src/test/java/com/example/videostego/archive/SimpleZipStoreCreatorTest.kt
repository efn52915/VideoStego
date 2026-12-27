package com.example.videostego.archive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class SimpleZipStoreCreatorTest {
    @Test
    fun streamsSourceOnceIntoReadableNoCompressionZipAndReportsProgress() {
        val root = java.nio.file.Files.createTempDirectory("simple-zip-stream-").toFile()
        try {
            val payload = ByteArray(2 * 1024 * 1024 + 123) { i -> ((i * 37 + 11) and 0xff).toByte() }
            val source = File(root, "payload.bin").apply { writeBytes(payload) }
            val output = File(root, "streamed.zip")
            val progress = mutableListOf<Int>()
            val byteProgress = mutableListOf<Pair<Long, Long>>()

            val result = SimpleZipStoreCreator.createWithProgress(
                output = output,
                sources = listOf(source),
                estimatedTotalBytes = payload.size.toLong(),
                onByteProgress = { done, total, _, _ -> byteProgress += done to total },
                onProgress = { percent, _ -> progress += percent }
            )

            assertTrue(output.isFile && output.length() > 0L)
            assertEquals(1, result.entryCount)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertTrue("progress must advance while writing", progress.any { it in 1..99 })
            assertTrue("byte callback must report actual input bytes", byteProgress.any { it.first in 1 until it.second })
            assertEquals(payload.size.toLong(), byteProgress.last().first)
            assertEquals(payload.size.toLong(), byteProgress.last().second)
            ZipFile(output).use { zip ->
                val entry = zip.getEntry("payload.bin")
                assertTrue(entry != null)
                assertEquals(ZipEntry.DEFLATED, entry!!.method)
                zip.getInputStream(entry).use { input -> assertArrayEquals(payload, input.readBytes()) }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
