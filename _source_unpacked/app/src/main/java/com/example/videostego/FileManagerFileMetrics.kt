package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Bounded, cancellable file metrics used by the properties workflow. */
internal object FileManagerFileMetrics {
    fun calculateMd5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(128 * 1024)
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("MD5 计算已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest().toLowerHex()
        } finally {
            buffer.fill(0)
        }
    }

    fun calculateSha256(
        file: File,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val before = readHashSnapshot(file)
        val expectedLength = before.size
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("SHA-256 计算已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        digest.update(buffer, 0, count)
                        total = Math.addExact(total, count.toLong())
                        onProgress(total, expectedLength)
                    }
                }
            }
            if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("SHA-256 计算已取消")
            val after = readHashSnapshot(file)
            if (total != expectedLength || !before.matches(after)) {
                throw java.io.IOException("文件在 SHA-256 计算期间发生变化，请重新计算")
            }
            return digest.digest().toLowerHex()
        } finally {
            buffer.fill(0)
        }
    }


    private data class HashFileSnapshot(
        val size: Long,
        val modifiedTime: java.nio.file.attribute.FileTime,
        val creationTime: java.nio.file.attribute.FileTime,
        val fileKey: Any?
    ) {
        fun matches(other: HashFileSnapshot): Boolean =
            size == other.size && modifiedTime == other.modifiedTime &&
                creationTime == other.creationTime &&
                (fileKey == null || other.fileKey == null || fileKey == other.fileKey)
    }

    private fun readHashSnapshot(file: File): HashFileSnapshot {
        val attributes = java.nio.file.Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
        if (!attributes.isRegularFile || attributes.isSymbolicLink) {
            throw java.io.IOException("只能对普通文件计算 SHA-256")
        }
        return HashFileSnapshot(
            size = attributes.size().coerceAtLeast(0L),
            // Keep FileTime intact: converting to milliseconds can hide rapid same-ms edits.
            modifiedTime = attributes.lastModifiedTime(),
            creationTime = attributes.creationTime(),
            fileKey = attributes.fileKey()
        )
    }

    fun measureSizeSaturated(current: Long, addition: Long): Long =
        if (addition <= 0L) current else if (Long.MAX_VALUE - current < addition) Long.MAX_VALUE else current + addition

    fun measureDirectoryBytes(
        directory: File,
        deadlineNanos: Long = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6),
        maxNodes: Int = 250_000,
        onYield: () -> Unit = {}
    ): Long {
        var total = 0L
        val stack = java.util.ArrayDeque<File>()
        stack.addLast(directory)
        var visited = 0
        var discovered = 1
        while (stack.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("目录统计已取消")
            if (System.nanoTime() >= deadlineNanos) throw java.io.IOException("目录统计超时，已停止扫描")
            val item = stack.removeLast()
            if (++visited > maxNodes) throw java.io.IOException("目录项目过多，已停止统计")
            val attributes = try {
                java.nio.file.Files.readAttributes(
                    item.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            } catch (error: Exception) {
                throw java.io.IOException("无法读取目录项目：${item.name}", error)
            }
            if (attributes.isSymbolicLink) continue
            if (attributes.isDirectory) {
                try {
                    java.nio.file.Files.newDirectoryStream(item.toPath()).use { children ->
                        for (child in children) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("目录统计已取消")
                            if (System.nanoTime() >= deadlineNanos) throw java.io.IOException("目录统计超时，已停止扫描")
                            if (++discovered > maxNodes) throw java.io.IOException("目录项目过多，已停止统计")
                            stack.addLast(child.toFile())
                        }
                    }
                } catch (cancelled: InterruptedException) {
                    // Cancellation must remain distinguishable from an I/O failure.
                    Thread.currentThread().interrupt()
                    throw cancelled
                } catch (error: java.io.IOException) {
                    throw error
                } catch (error: Exception) {
                    throw java.io.IOException("无法遍历文件夹：${item.name}", error)
                }
            } else if (attributes.isRegularFile) {
                total = measureSizeSaturated(total, attributes.size().coerceAtLeast(0L))
            }
            if ((visited and 127) == 0) onYield()
        }
        return total
    }

    data class PartialDirectoryMeasure(
        val bytes: Long,
        val visitedEntries: Int,
        val complete: Boolean,
        val reason: String? = null
    )

    /** Bounded streaming directory measurement that returns useful partial totals on limits/I/O errors. */
    fun measureDirectoryBytesPartial(
        directory: File,
        deadlineNanos: Long = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6),
        maxNodes: Int = 250_000,
        onProgress: (visited: Int, bytes: Long) -> Unit = { _, _ -> }
    ): PartialDirectoryMeasure {
        val stack = java.util.ArrayDeque<File>()
        stack.addLast(directory)
        var total = 0L
        var visited = 0
        var discovered = 1
        var reason: String? = null
        while (stack.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("目录统计已取消")
            if (System.nanoTime() >= deadlineNanos) { reason = "达到时间上限"; break }
            if (visited >= maxNodes) { reason = "达到项目数量上限"; break }
            val item = stack.removeLast()
            visited++
            val attributes = try {
                java.nio.file.Files.readAttributes(
                    item.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            } catch (error: Exception) {
                reason = "部分路径无法读取：${item.name}"
                if ((visited and 127) == 0) onProgress(visited, total)
                continue
            }
            if (attributes.isSymbolicLink) continue
            if (attributes.isDirectory) {
                try {
                    java.nio.file.Files.newDirectoryStream(item.toPath()).use { children ->
                        for (child in children) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("目录统计已取消")
                            if (System.nanoTime() >= deadlineNanos) { reason = "达到时间上限"; break }
                            if (discovered >= maxNodes) { reason = "达到项目数量上限"; break }
                            stack.addLast(child.toFile())
                            discovered++
                        }
                    }
                } catch (cancelled: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw cancelled
                } catch (error: Exception) {
                    reason = "目录无法完整遍历：${item.name}"
                }
            } else if (attributes.isRegularFile) {
                total = measureSizeSaturated(total, attributes.size().coerceAtLeast(0L))
            }
            if ((visited and 127) == 0) onProgress(visited, total)
            if (reason == "达到时间上限" || (reason == "达到项目数量上限" && stack.isEmpty())) break
        }
        onProgress(visited, total)
        return PartialDirectoryMeasure(total, visited, stack.isEmpty() && reason == null, reason)
    }

    /** Returns an exact size or fails explicitly when the bounded scan cannot finish. */
    fun measureSize(file: File, maxNodes: Int = 100_000): Long {
        require(maxNodes > 0) { "maxNodes must be positive" }
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) return 0L
        return measureDirectoryBytes(
            directory = file,
            deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6),
            maxNodes = maxNodes
        )
    }

    private fun ByteArray.toLowerHex(): String {
        val digits = "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            output[index * 2] = digits[value ushr 4]
            output[index * 2 + 1] = digits[value and 0x0f]
        }
        return String(output)
    }
}
