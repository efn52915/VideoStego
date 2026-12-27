package com.example.videostego.core

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipEntry

/**
 * 极速无压缩（STORED）ZIP 写入器：
 * - 完全绕过 Android `java.util.zip.ZipOutputStream` + `Deflater.NO_COMPRESSION` 的慢速 zlib 路径；
 * - 使用 `FileChannel.position()` 获取真实文件偏移（绝不会漂移导致 bad signature）；
 * - 写入结束后原地回填 Local Header 中的 CRC32 与精确大小，不使用容易引起兼容性差异的 Data Descriptor；
 * - <4GB 使用最通用的标准 ZIP32 头（version 20），>=4GB 自动升级为标准 ZIP64（version 45）。
 */
internal class DirectZipWriter(
    file: File,
    bufferSize: Int = 4 * 1024 * 1024
) : Closeable {
    private val rawOut = FileOutputStream(file)
    private val channel = rawOut.channel
    private val out = BufferedOutputStream(rawOut, bufferSize.coerceIn(64 * 1024, 8 * 1024 * 1024))
    private val records = ArrayList<EntryRecord>()
    private var finished = false

    private data class EntryRecord(
        val nameBytes: ByteArray,
        val crc: Long,
        val size: Long,
        val localHeaderOffset: Long,
        val dosTime: Int,
        val dosDate: Int,
        val isZip64: Boolean
    )

    private fun currentPos(): Long {
        out.flush()
        return channel.position()
    }

    private fun le16(v: Int): ByteArray = byteArrayOf(
        (v and 0xff).toByte(),
        ((v ushr 8) and 0xff).toByte()
    )

    private fun le32(v: Long): ByteArray = byteArrayOf(
        (v and 0xffL).toByte(),
        ((v ushr 8) and 0xffL).toByte(),
        ((v ushr 16) and 0xffL).toByte(),
        ((v ushr 24) and 0xffL).toByte()
    )

    private fun le64(v: Long): ByteArray = ByteBuffer.allocate(8)
        .order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()

    fun copyEntriesFrom(
        source: ZipFile,
        excludeName: String? = null,
        isCancelled: () -> Boolean,
        onEntryValidated: (ZipEntry) -> Unit = {},
        onEntryCopied: (copied: Int, total: Int, bytesCopied: Long, totalBytes: Long) -> Unit = { _, _, _, _ -> }
    ) {
        // Stream directly from the central-directory enumerator. Keeping a ZipEntry list
        // and then a filtered copy doubled per-entry references for large APKs and delayed
        // the first byte written. DirectZipWriter already retains only the output records
        // required for the final central directory, so a second in-memory entry list is
        // unnecessary.
        val total = source.size().coerceAtLeast(1)
        val buf = ByteArray(256 * 1024)
        var copied = 0
        var bytesCopied = 0L
        val enumeration = source.entries()
        try {
            while (enumeration.hasMoreElements()) {
                if (isCancelled()) throw java.util.concurrent.CancellationException("任务已取消")
                val entry = enumeration.nextElement()
                onEntryValidated(entry)
                if (entry.name == excludeName) continue

                if (entry.isDirectory) {
                    addStoredEntry(entry.name) { /* empty dir */ }
                } else {
                    addStoredEntry(entry.name) { entryOut ->
                        val sourceCrc = CRC32()
                        source.getInputStream(entry).use { input ->
                            while (true) {
                                if (isCancelled()) throw java.util.concurrent.CancellationException("任务已取消")
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    sourceCrc.update(buf, 0, n)
                                    entryOut.write(buf, 0, n)
                                    bytesCopied += n.toLong()
                                }
                            }
                        }
                        if (entry.crc >= 0L && sourceCrc.value != entry.crc) {
                            throw IOException("原 ZIP 条目 CRC 校验失败：${entry.name}")
                        }
                    }
                }
                copied++
                // totalBytes=0 means unknown; callers should use the entry fraction for
                // this stage rather than forcing a second full directory scan for a sum.
                onEntryCopied(copied, total, bytesCopied, 0L)
            }
        } finally {
            buf.fill(0)
        }
    }

    /**
     * 添加纯 STORED 条目：先写入带 20 字节 ZIP64 预留 extra 的 Local Header，
     * 流式写完后通过 FileChannel 原地回填真实 CRC32 与大小。
     */
    fun addStoredEntry(name: String, writer: (OutputStream) -> Unit) {
        if (finished) throw IOException("ZIP 已完成写入")
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val localOffset = currentPos()
        val crc = CRC32()
        var entrySize = 0L

        // Local file header (30 bytes + name + 20 bytes extra slot), flags = 0x0800 (UTF-8, NO data descriptor)
        val extraOffset = localOffset + 30L + nameBytes.size
        out.write(le32(0x04034b50L))
        out.write(le16(45))          // version needed (may be patched back to 20 if <4GB)
        out.write(le16(0x0800))      // UTF-8 only, no bit 3 data descriptor
        out.write(le16(0))           // method = STORED
        out.write(le16(0))           // mod time
        out.write(le16(0x5421))      // mod date (2022-01-01)
        out.write(le32(0))           // crc32 (back-patched)
        out.write(le32(0))           // compressed size (back-patched)
        out.write(le32(0))           // uncompressed size (back-patched)
        out.write(le16(nameBytes.size))
        out.write(le16(20))          // reserved 20-byte extra field (ZIP64 or padding 0x0000)
        out.write(nameBytes)
        // Default: neutral 20-byte padding extra field (header id=0xfefe, len=16) so ZIP32 readers stay happy
        out.write(le16(0xfefe))
        out.write(le16(16))
        out.write(ByteArray(16))

        val entryOut = object : OutputStream() {
            override fun write(b: Int) {
                crc.update(b)
                out.write(b)
                entrySize++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                crc.update(b, off, len)
                out.write(b, off, len)
                entrySize += len.toLong()
            }
            override fun flush() {
                out.flush()
            }
            override fun close() {
                out.flush()
            }
        }
        writer(entryOut)
        val endPos = currentPos()
        val crcValue = crc.value
        val needEntryZip64 = entrySize >= 0xffffffffL || localOffset >= 0xffffffffL

        // Back-patch Local Header via FileChannel seek+write (non-positional).
        // Positional pwrite() is unreliable on Android FUSE-mounted external
        // storage: it can silently write at the current file offset instead of
        // the requested position, causing one entry's back-patch to overwrite
        // the next entry's Local Header signature (invalid LOC header).
        // Using position()+write() avoids pwrite() and works on all filesystems.
        if (!needEntryZip64) {
            val patch = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(crcValue.toInt())
                .putInt(entrySize.toInt())
                .putInt(entrySize.toInt())
                .apply { flip() }
            channel.position(localOffset + 14L)
            channel.write(patch)
            val verPatch = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(20.toShort())
                .apply { flip() }
            channel.position(localOffset + 4L)
            channel.write(verPatch)
        } else {
            val patch = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(crcValue.toInt())
                .putInt(0xffffffffL.toInt())
                .putInt(0xffffffffL.toInt())
                .apply { flip() }
            channel.position(localOffset + 14L)
            channel.write(patch)
            val extraPatch = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0x0001.toShort())
                .putShort(16.toShort())
                .putLong(entrySize)
                .putLong(entrySize)
                .apply { flip() }
            channel.position(extraOffset)
            channel.write(extraPatch)
        }
        // Restore channel position to exact end of entry data
        channel.position(endPos)

        records += EntryRecord(nameBytes, crcValue, entrySize, localOffset, 0, 0x5421, needEntryZip64)
    }

    fun finish() {
        if (finished) return
        finished = true
        val cdOffset = currentPos()
        var needZip64 = cdOffset >= 0xffffffffL || records.size >= 0xffff

        for (rec in records) {
            val extra = if (rec.isZip64) {
                needZip64 = true
                ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putShort(0x0001.toShort())
                    putShort(24.toShort())
                    putLong(rec.size)
                    putLong(rec.size)
                    putLong(rec.localHeaderOffset)
                }.array()
            } else ByteArray(0)

            val ver = if (rec.isZip64) 45 else 20
            out.write(le32(0x02014b50L))
            out.write(le16(ver))
            out.write(le16(ver))
            out.write(le16(0x0800))      // UTF-8 only
            out.write(le16(0))           // STORED
            out.write(le16(rec.dosTime))
            out.write(le16(rec.dosDate))
            out.write(le32(rec.crc))
            out.write(le32(if (rec.isZip64) 0xffffffffL else rec.size))
            out.write(le32(if (rec.isZip64) 0xffffffffL else rec.size))
            out.write(le16(rec.nameBytes.size))
            out.write(le16(extra.size))
            out.write(le16(0))           // comment len
            out.write(le16(0))           // disk start
            out.write(le16(0))           // internal attrs
            out.write(le32(0))           // external attrs
            out.write(le32(if (rec.isZip64) 0xffffffffL else rec.localHeaderOffset))
            out.write(rec.nameBytes)
            if (extra.isNotEmpty()) out.write(extra)
        }

        val cdEnd = currentPos()
        val cdSize = cdEnd - cdOffset
        if (cdSize >= 0xffffffffL) needZip64 = true

        if (needZip64) {
            val zip64EocdOffset = cdEnd
            out.write(le32(0x06064b50L))
            out.write(le64(44L))
            out.write(le16(45))
            out.write(le16(45))
            out.write(le32(0))
            out.write(le32(0))
            out.write(le64(records.size.toLong()))
            out.write(le64(records.size.toLong()))
            out.write(le64(cdSize))
            out.write(le64(cdOffset))

            out.write(le32(0x07064b50L))
            out.write(le32(0))
            out.write(le64(zip64EocdOffset))
            out.write(le32(1))
        }

        out.write(le32(0x06054b50L))
        out.write(le16(0))
        out.write(le16(0))
        out.write(le16(if (records.size >= 0xffff) 0xffff else records.size))
        out.write(le16(if (records.size >= 0xffff) 0xffff else records.size))
        out.write(le32(if (cdSize >= 0xffffffffL) 0xffffffffL else cdSize))
        out.write(le32(if (cdOffset >= 0xffffffffL) 0xffffffffL else cdOffset))
        out.write(le16(0))
        out.flush()
    }

    override fun close() {
        try {
            if (!finished) finish()
        } finally {
            runCatching { out.close() }
        }
    }
}
