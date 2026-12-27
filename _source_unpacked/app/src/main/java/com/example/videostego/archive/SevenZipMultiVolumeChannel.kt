package com.example.videostego.archive

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Presents a standard .7z.001/.002/... set as one logical seekable 7z byte stream. */
internal class SevenZipMultiVolumeChannel private constructor(private val files: List<File>) : SeekableByteChannel {
    private val channels = ArrayList<FileChannel>(files.size)
    private val starts = LongArray(files.size)
    private val lengths = LongArray(files.size)
    private val totalLength: Long
    private var cursor = 0L
    private var open = true

    init {
        var total = 0L
        try {
            files.forEachIndexed { index, file ->
                val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                channels.add(channel)
                starts[index] = total
                val length = channel.size()
                if (Long.MAX_VALUE - total < length) throw IOException("7Z 分卷总大小溢出")
                lengths[index] = length
                total += length
            }
            totalLength = total
        } catch (e: Exception) {
            channels.forEach { runCatching { it.close() } }
            throw e
        }
    }

    override fun read(dst: ByteBuffer): Int {
        ensureOpen()
        if (!dst.hasRemaining()) return 0
        if (cursor >= totalLength) return -1
        var totalRead = 0
        while (dst.hasRemaining() && cursor < totalLength) {
            val index = findVolume(cursor)
            if (index < 0) break
            val localPosition = cursor - starts[index]
            val volumeRemaining = lengths[index] - localPosition
            if (volumeRemaining <= 0L) {
                cursor = starts[index] + lengths[index]
                continue
            }
            val originalLimit = dst.limit()
            val allowed = minOf(dst.remaining().toLong(), volumeRemaining).toInt()
            if (allowed < dst.remaining()) dst.limit(dst.position() + allowed)
            // Positional read avoids mutating the shared FileChannel cursor for each
            // decoder request; SevenZFile may seek repeatedly across solid-block reads.
            val count = try { channels[index].read(dst, localPosition) } finally { dst.limit(originalLimit) }
            if (count < 0) throw IOException("7Z 分卷在读取过程中被截断：${files[index].name}")
            // A zero return is a no-progress read, not EOF. Returning 0 lets the caller
            // retry instead of making a valid multi-volume archive look truncated.
            if (count == 0) break
            cursor += count.toLong()
            totalRead += count
        }
        return totalRead
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

    override fun position(): Long {
        ensureOpen()
        return cursor
    }

    override fun position(newPosition: Long): SeekableByteChannel {
        ensureOpen()
        if (newPosition < 0L || newPosition > totalLength) throw IllegalArgumentException("7Z 分卷读取位置越界")
        cursor = newPosition
        return this
    }

    override fun size(): Long {
        ensureOpen()
        return totalLength
    }

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun isOpen(): Boolean = open

    override fun close() {
        if (!open) return
        open = false
        channels.forEach { runCatching { it.close() } }
    }

    private fun findVolume(position: Long): Int {
        var low = 0
        var high = starts.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            val end = starts[middle] + lengths[middle]
            when {
                position < starts[middle] -> high = middle - 1
                position >= end -> low = middle + 1
                else -> return middle
            }
        }
        return -1
    }

    private fun ensureOpen() {
        if (!open) throw ClosedChannelException()
    }

    companion object {
        private val VOLUME_PATTERN = Regex("^(.*\\.7z)\\.(\\d{3,})$", RegexOption.IGNORE_CASE)

        @Throws(IOException::class)
        fun open(firstVolume: File): SevenZipMultiVolumeChannel {
            if (Files.isSymbolicLink(firstVolume.toPath()) || !firstVolume.isFile || !firstVolume.canRead()) {
                throw IOException("7Z 第一卷不可读取")
            }
            val match = VOLUME_PATTERN.matchEntire(firstVolume.name)
                ?: throw IOException("7Z 分卷文件名无效，请选择 .7z.001 第一卷")
            val prefix = match.groupValues[1]
            val suffix = match.groupValues[2]
            val width = suffix.length
            if (suffix.toIntOrNull() != 1) throw IOException("请打开 7Z 第一卷（.001），不要直接打开后续分卷")
            val siblingPattern = Regex("^${Regex.escape(prefix)}\\.(\\d{3,})$", RegexOption.IGNORE_CASE)
            val parent = firstVolume.parentFile ?: throw IOException("7Z 分卷目录无效")
            var maxIndex = 1
            try {
                Files.newDirectoryStream(parent.toPath()).use { entries ->
                    val iterator = entries.iterator()
                    while (iterator.hasNext()) {
                        val name = iterator.next().fileName.toString()
                        val index = siblingPattern.matchEntire(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        if (index != null && index > maxIndex) maxIndex = index
                    }
                }
            } catch (error: Exception) {
                throw IOException("无法枚举 7Z 分卷目录", error)
            }
            if (maxIndex > MAX_VOLUMES) throw IOException("7Z 分卷数量超过安全上限")
            val volumes = ArrayList<File>(maxIndex)
            for (index in 1..maxIndex) {
                val suffixNumber = index.toString().padStart(width, '0')
                val volume = File(firstVolume.parentFile, "$prefix.$suffixNumber")
                if (Files.isSymbolicLink(volume.toPath()) || !volume.isFile || !volume.canRead()) {
                    throw IOException("7Z 分卷缺失或不可读取：${volume.name}")
                }
                if (volume.length() <= 0L) throw IOException("7Z 分卷为空：${volume.name}")
                volumes.add(volume)
            }
            return SevenZipMultiVolumeChannel(volumes)
        }

        private const val MAX_VOLUMES = 10000
    }
}
