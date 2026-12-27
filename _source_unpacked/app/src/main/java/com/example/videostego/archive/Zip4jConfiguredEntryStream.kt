package com.example.videostego.archive

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.Zip4jConfig
import net.lingala.zip4j.model.ZipModel
import net.lingala.zip4j.util.UnzipUtil
import java.io.IOException

/**
 * Creates a Zip4j 2.11.5 entry stream with a caller-selected internal buffer.
 *
 * ZipFile.getInputStream(FileHeader) calls UnzipUtil.createZipInputStream(), which
 * constructs ZipInputStream with a hard-coded 4 KiB Zip4jConfig. ZipFile.setBufferSize()
 * does not reach this read path. This factory preserves Zip4j's own split-volume routing,
 * local-header positioning, decompression, encryption and EOF integrity checks, while
 * passing the runtime I/O buffer to the ZipInputStream and its cipher/decompressor layers.
 *
 * ZipFile does not expose its parsed ZipModel. The project pins the bundled Zip4j 2.11.5
 * jar and reads that one private field; proguard-rules.pro keeps it stable for minified builds.
 */
internal object Zip4jConfiguredEntryStream {
    private val zipModelField by lazy {
        ZipFile::class.java.getDeclaredField("zipModel").apply { isAccessible = true }
    }

    @Throws(IOException::class)
    fun open(
        reader: ZipFile,
        header: FileHeader,
        password: CharArray?,
        bufferSize: Int
    ): java.io.InputStream {
        // Use the same explicitly configured ZipInputStream for encrypted and
        // plaintext entries. ZipFile.getInputStream() hides a default 4 KiB config;
        // it also bypasses the caller's tuned buffer. The low-level path below uses
        // Zip4j's own split-volume routing, AES/ZipCrypto handlers and EOF checks.
        val model = zipModelField.get(reader) as? ZipModel
            ?: throw IOException("ZIP 索引尚未初始化，无法打开条目流")
        val splitInput = UnzipUtil.createSplitInputStream(model)
        try {
            splitInput.prepareExtractionForFileHeader(header)
            val config = Zip4jConfig(
                reader.charset,
                bufferSize.coerceAtLeast(512),
                reader.isUseUtf8CharsetForPasswords()
            )
            val input = ZipInputStream(splitInput, password, config)
            try {
                if (input.getNextEntry(header, false) == null) {
                    throw IOException("无法定位 ZIP 条目数据：${header.fileName}")
                }
                return input
            } catch (error: Throwable) {
                runCatching { input.close() }
                throw error
            }
        } catch (error: Throwable) {
            runCatching { splitInput.close() }
            throw error
        }
    }
}
