package com.example.videostego.archive

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TarArchiveCatalogTest {
    @Test
    fun listsEntriesForPlainTarAndPreservesDirectoryMetadata() {
        val root = createTestTempDir("tar-catalog-list-")
        try {
            val archive = File(root, "catalog.tar")
            TarArchiveOutputStream(FileOutputStream(archive)).use { tar ->
                val directory = TarArchiveEntry("nested/").apply { setSize(0L) }
                tar.putArchiveEntry(directory)
                tar.closeArchiveEntry()
                val payload = "catalog payload".toByteArray()
                val file = TarArchiveEntry("nested/data.txt").apply { size = payload.size.toLong() }
                tar.putArchiveEntry(file)
                tar.write(payload)
                tar.closeArchiveEntry()
                tar.finish()
            }

            val entries = TarArchiveCatalog.list(archive, 64 * 1024)
            assertEquals(2, entries.size)
            assertEquals(Triple("nested/", true, 0L), entries[0])
            assertEquals(Triple("nested/data.txt", false, "catalog payload".toByteArray().size.toLong()), entries[1])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stopsCatalogScanWhenCancellationIsRequested() {
        val root = createTestTempDir("tar-catalog-cancel-")
        try {
            val archive = File(root, "cancel.tar")
            TarArchiveOutputStream(FileOutputStream(archive)).use { tar ->
                repeat(3) { index ->
                    val payload = ByteArray(128) { index.toByte() }
                    val entry = TarArchiveEntry("entry-$index.bin").apply { size = payload.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(payload)
                    tar.closeArchiveEntry()
                }
                tar.finish()
            }

            val cancelled = AtomicBoolean(false)
            val failure = runCatching {
                TarArchiveCatalog.list(archive, 64 * 1024) {
                    if (cancelled.getAndSet(true)) true else false
                }
            }.exceptionOrNull()
            // The callback is checked before the first entry; a true callback must abort
            // without returning a partial catalog.
            assertTrue(failure is InterruptedException)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun closesRawStreamWhenCodecConstructionFails() {
        val raw = CloseTrackingInputStream(ByteArrayInputStream("not a gzip stream".toByteArray()))
        val failure = runCatching {
            TarArchiveCatalog.openDecodedInput(raw, "broken.tar.gz", 16 * 1024)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue("raw input must close when GZIP header parsing fails", raw.closed)
    }

    @Test
    fun closesRawStreamWhenArchiveSuffixIsUnsupported() {
        val raw = CloseTrackingInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        val failure = runCatching {
            TarArchiveCatalog.openDecodedInput(raw, "archive.unknown", 16 * 1024)
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue("raw input must close for unsupported codec selection", raw.closed)
    }


    @Test
    fun listsAllSupportedCompressedTarVariants() {
        val root = createTestTempDir("tar-catalog-codecs-")
        try {
            val source = File(root, "source.txt").apply { writeText("codec catalog payload") }
            listOf("tar.gz", "tar.bz2", "tar.xz").forEach { format ->
                val archive = File(root, "catalog.$format")
                TarArchiveCreator.create(listOf(source), archive, format)
                val entries = TarArchiveCatalog.list(archive, 64 * 1024)
                assertTrue("catalog should contain the source for $format", entries.any {
                    it.first == source.name && !it.second && it.third == source.length()
                })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsCorruptGzipTrailerDuringCatalogScan() {
        val root = createTestTempDir("tar-catalog-gzip-trailer-")
        try {
            val source = File(root, "source.txt").apply { writeText("catalog gzip integrity") }
            val archive = File(root, "catalog.tar.gz")
            TarArchiveCreator.create(listOf(source), archive, "tar.gz")
            val encoded = archive.readBytes()
            val trailerStart = encoded.size - 8
            encoded[trailerStart] = (encoded[trailerStart].toInt() xor 0x01).toByte()
            archive.writeBytes(encoded)

            val failure = runCatching { TarArchiveCatalog.list(archive, 64 * 1024) }.exceptionOrNull()
            assertTrue("catalog scan must validate the GZIP footer", failure is IOException)
        } finally {
            root.deleteRecursively()
        }
    }

    private class CloseTrackingInputStream(delegate: ByteArrayInputStream) : FilterInputStream(delegate) {
        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }
}
