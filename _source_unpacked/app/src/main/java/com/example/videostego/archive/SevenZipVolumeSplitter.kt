package com.example.videostego.archive

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Splits a completed 7z byte stream into standard .7z.001/.002/... volumes. */
internal object SevenZipVolumeSplitter {
    data class Result(val volumeCount: Int, val totalBytes: Long, val files: List<File>)

    @Throws(IOException::class, InterruptedException::class)
    fun split(
        sourceArchive: File,
        outputBase: File,
        splitSizeBytes: Long,
        onProgress: (Long, Long, Int) -> Unit = { _, _, _ -> }
    ): Result {
        if (Files.isSymbolicLink(sourceArchive.toPath()) || !sourceArchive.isFile || !sourceArchive.canRead()) {
            throw IOException("临时 7Z 文件不可读取，或它是符号链接")
        }
        if (splitSizeBytes < MIN_SPLIT_BYTES) throw IOException("7Z 分卷大小不能小于 64 KiB")
        val sourcePath = sourceArchive.toPath()
        val sourceAttributes = Files.readAttributes(sourcePath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val sourceCanonical = sourceArchive.canonicalFile
        val parent = outputBase.absoluteFile.parentFile ?: throw IOException("7Z 分卷输出目录无效")
        if (!parent.isDirectory || !parent.canWrite()) throw IOException("7Z 分卷输出目录不可写")
        if (outputBase.exists()) throw IOException("同名 7Z 文件已存在")
        if (outputBase.name.isBlank() || outputBase.name == "." || outputBase.name == ".." ||
            outputBase.name.contains('/') || outputBase.name.contains('\\')) throw IOException("7Z 分卷文件名无效")
        val canonicalParent = parent.canonicalFile
        val totalBytes = sourceArchive.length()
        if (totalBytes <= 0L) throw IOException("临时 7Z 文件为空")
        val maxVolumes = ((totalBytes - 1L) / splitSizeBytes + 1L)
        if (maxVolumes > MAX_VOLUMES) throw IOException("7Z 分卷数量超过安全上限")
        val targets = (1..maxVolumes.toInt()).map { index ->
            File(canonicalParent, outputBase.name + "." + index.toString().padStart(3, '0'))
        }
        if (targets.any { it.exists() || Files.isSymbolicLink(it.toPath()) }) throw IOException("目标位置已存在同名 7Z 分卷，原文件未修改")
        if (targets.any { it.canonicalFile == sourceCanonical }) throw IOException("不能将源 7Z 文件同时作为分卷输出")

        val staging = File(parent, ".7z-volume-stage-${UUID.randomUUID()}")
        if (!staging.mkdir()) throw IOException("无法创建 7Z 分卷临时目录")
        val published = ArrayList<File>()
        val staged = ArrayList<File>()
        var currentOutput: FileOutputStream? = null
        try {
            var volumeIndex = 0
            var volumeBytes = 0L
            var copied = 0L
            val buffer = ByteArray(1024 * 1024)
            Files.newInputStream(sourceArchive.toPath()).buffered(buffer.size).use { input ->
                while (true) {
                    checkCancelled()
                    val newVolume = currentOutput == null || volumeBytes == splitSizeBytes
                    val allowed = if (newVolume) minOf(buffer.size.toLong(), splitSizeBytes).toInt()
                    else minOf(buffer.size.toLong(), splitSizeBytes - volumeBytes).toInt()
                    val count = input.read(buffer, 0, allowed)
                    if (count < 0) break
                    if (newVolume) {
                        currentOutput?.let { stream ->
                            stream.fd.sync()
                            stream.close()
                        }
                        currentOutput = null
                        volumeIndex++
                        if (volumeIndex > MAX_VOLUMES) throw IOException("7Z 分卷数量超过安全上限")
                        val part = File(staging, outputBase.name + "." + volumeIndex.toString().padStart(3, '0'))
                        currentOutput = FileOutputStream(part)
                        staged.add(part)
                        volumeBytes = 0L
                    }
                    currentOutput!!.write(buffer, 0, count)
                    volumeBytes += count.toLong()
                    copied += count.toLong()
                    onProgress(copied, totalBytes, volumeIndex)
                }
            }
            currentOutput?.let { stream ->
                stream.fd.sync()
                stream.close()
            }
            currentOutput = null
            if (copied != totalBytes || staged.isEmpty()) throw IOException("7Z 临时文件在分卷过程中发生变化")
            val finalAttributes = Files.readAttributes(sourcePath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (Files.isSymbolicLink(sourcePath) || sourceArchive.canonicalFile != sourceCanonical ||
                finalAttributes.size() != sourceAttributes.size() ||
                finalAttributes.lastModifiedTime() != sourceAttributes.lastModifiedTime() ||
                finalAttributes.fileKey() != sourceAttributes.fileKey()) {
                throw IOException("源 7Z 文件在分卷期间发生变化，已取消发布")
            }
            val stagedBytes = staged.sumOf { it.length() }
            if (stagedBytes != totalBytes || staged.any { !it.isFile || it.length() <= 0L }) {
                throw IOException("7Z 分卷暂存数据不完整")
            }
            checkCancelled()
            try {
                // Publish .002 and later volumes first; .001 appears only when the set is complete.
                staged.zip(targets).asReversed().forEach { (from, to) ->
                    Files.move(from.toPath(), to.toPath())
                    published.add(to)
                }
            } catch (e: Exception) {
                published.forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
                throw e
            }
            return Result(targets.size, copied, targets)
        } finally {
            runCatching { currentOutput?.close() }
            staging.deleteRecursively()
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("7Z 分卷已取消")
    }

    private const val MIN_SPLIT_BYTES = 64L * 1024L
    private const val MAX_VOLUMES = 10000L
}
