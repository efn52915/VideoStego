package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileManagerFileMetricsTest {
    @Test fun md5UsesExpectedLowercaseHex() {
        val file = File.createTempFile("metrics-md5", ".txt")
        try {
            file.writeText("abc")
            assertEquals("900150983cd24fb0d6963f7d28e17f72", FileManagerFileMetrics.calculateMd5(file))
        } finally { file.delete() }
    }


    @Test fun sha256RejectsFileThatChangesDuringHashing() {
        val file = File.createTempFile("metrics-sha-change", ".bin")
        try {
            file.writeBytes(ByteArray(32 * 1024) { 7 })
            var changed = false
            val error = assertThrows(java.io.IOException::class.java) {
                FileManagerFileMetrics.calculateSha256(file) { _, _ ->
                    // Appending once during progress simulates another process modifying the source.
                    if (!changed) { changed = true; file.appendBytes(byteArrayOf(9)) }
                }
            }
            assertEquals("文件在 SHA-256 计算期间发生变化，请重新计算", error.message)
        } finally { file.delete() }
    }

    @Test fun sha256RejectsSubMillisecondTimestampChangeWhenFilesystemSupportsIt() {
        val file = File.createTempFile("metrics-sha-subms", ".bin")
        try {
            file.writeBytes(ByteArray(32 * 1024) { 3 })
            val original = Files.getLastModifiedTime(file.toPath())
            val target = java.nio.file.attribute.FileTime.from(
                original.toInstant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusNanos(123_456)
            )
            if (target.toMillis() != original.toMillis()) return
            Files.setLastModifiedTime(file.toPath(), target)
            val observedTarget = Files.getLastModifiedTime(file.toPath())
            Files.setLastModifiedTime(file.toPath(), original)
            // Some filesystems round timestamps to milliseconds; skip this precision-only
            // assertion when the backing filesystem cannot preserve sub-ms timestamps.
            if (observedTarget == original) return
            var changed = false
            val error = assertThrows(java.io.IOException::class.java) {
                FileManagerFileMetrics.calculateSha256(file) { _, _ ->
                    if (!changed) {
                        changed = true
                        Files.setLastModifiedTime(file.toPath(), observedTarget)
                    }
                }
            }
            assertEquals("文件在 SHA-256 计算期间发生变化，请重新计算", error.message)
        } finally { file.delete() }
    }

    @Test fun sha256ReportsExactProgressAndExpectedDigestForStableFile() {
        val file = File.createTempFile("metrics-sha-stable", ".bin")
        try {
            val content = "stable-content".toByteArray()
            file.writeBytes(content)
            var lastRead = 0L
            var reportedTotal = -1L
            val actual = FileManagerFileMetrics.calculateSha256(file) { read, total ->
                lastRead = read
                reportedTotal = total
            }
            val expected = java.security.MessageDigest.getInstance("SHA-256")
                .digest(content).joinToString("") { "%02x".format(it) }
            assertEquals(expected, actual)
            assertEquals(content.size.toLong(), lastRead)
            assertEquals(content.size.toLong(), reportedTotal)
        } finally { file.delete() }
    }

    @Test fun directorySizeIsExactAndIncludesNestedFiles() {
        val root = Files.createTempDirectory("metrics-tree").toFile()
        try {
            File(root, "a.txt").writeBytes(ByteArray(3))
            val nested = File(root, "nested").apply { mkdir() }
            File(nested, "b.bin").writeBytes(ByteArray(7))
            assertEquals(10L, FileManagerFileMetrics.measureSize(root))
        } finally { root.deleteRecursively() }
    }

    @Test fun directorySizeFailsInsteadOfReturningPartialResultAtNodeLimit() {
        val root = Files.createTempDirectory("metrics-limit").toFile()
        try {
            File(root, "a").writeText("a")
            File(root, "b").writeText("b")
            assertThrows(java.io.IOException::class.java) {
                FileManagerFileMetrics.measureSize(root, maxNodes = 1)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun partialDirectoryMeasurementReturnsKnownBytesWhenNodeLimitIsReached() {
        val root = Files.createTempDirectory("metrics-partial").toFile()
        try {
            File(root, "a").writeBytes(ByteArray(3))
            File(root, "b").writeBytes(ByteArray(5))
            val result = FileManagerFileMetrics.measureDirectoryBytesPartial(root, maxNodes = 2)
            assertFalse(result.complete)
            assertEquals("达到项目数量上限", result.reason)
            assertTrue(result.visitedEntries in 1..2)
            assertTrue(result.bytes in 1L..8L)
        } finally { root.deleteRecursively() }
    }

    @Test fun directoryScanPropagatesCancellationInsteadOfWrappingItAsIoFailure() {
        val root = Files.createTempDirectory("metrics-cancel").toFile()
        try {
            repeat(300) { File(root, "item-$it").writeText("x") }
            val error = assertThrows(InterruptedException::class.java) {
                FileManagerFileMetrics.measureDirectoryBytes(
                    directory = root,
                    deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10),
                    maxNodes = 1_000,
                    onYield = { Thread.currentThread().interrupt() }
                )
            }
            assertEquals("目录统计已取消", error.message)
        } finally {
            Thread.interrupted() // Clear the test thread interrupt flag.
            root.deleteRecursively()
        }
    }

    @Test fun saturatedAdditionDoesNotOverflow() {
        assertEquals(Long.MAX_VALUE, FileManagerFileMetrics.measureSizeSaturated(Long.MAX_VALUE - 2, 10))
        assertEquals(8L, FileManagerFileMetrics.measureSizeSaturated(5, 3))
    }
}
