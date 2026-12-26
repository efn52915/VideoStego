package com.example.videostego

import android.net.Uri
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/**
 * A seekable view for legacy carrier/archive engines that require java.io.File or
 * RandomAccessFile. Path-backed inputs are used in place after canonical/symlink checks;
 * SAF documents are copied to an app-private temporary file with bounded memory.
 * The temporary file is owned by this handle and removed on close.
 */
class SeekableStorageFile internal constructor(
    val file: File,
    private val deleteOnClose: Boolean
) : Closeable {
    override fun close() {
        if (deleteOnClose && file.exists() && !file.delete()) {
            throw IOException("无法清理随机访问暂存文件：${file.name}")
        }
    }
}

/** Materializes only the storage boundary; it never loads the complete payload into memory. */
fun UnifiedStorage.materializeSeekable(
    ref: StorageRef,
    stagingDirectory: File,
    isCancelled: () -> Boolean = { false },
    onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> }
): SeekableStorageFile {
    when (ref) {
        is StorageRef.Path -> {
            val canonical = ref.file.canonicalFile
            if (!canonical.isFile || !canonical.canRead()) throw IOException("随机访问源文件不可读")
            if (runCatching { Files.isSymbolicLink(ref.file.toPath()) }.getOrDefault(true)) {
                throw IOException("不允许通过符号链接访问随机访问源文件")
            }
            return SeekableStorageFile(canonical, false)
        }
        is StorageRef.Document -> {
            if (ref.uri.scheme != "content" || ref.treeUri.scheme != "content") throw IOException("SAF 文档 URI 无效")
            if (!stagingDirectory.exists() && !stagingDirectory.mkdirs()) throw IOException("无法创建随机访问暂存目录")
            // Preserve the provider's final extension: archive format detection and
            // multi-volume dispatch use the filename suffix after the SAF bytes are staged.
            val sourceName = (displayName(ref.uri) ?: "saf_input.bin")
                .replace(Regex("[\\/:*?\"<>|]"), "_")
                .take(160).ifBlank { "saf_input.bin" }
            val temp = File(stagingDirectory, ".seekable_${UUID.randomUUID()}_$sourceName")
            try {
                val input = openInput(ref) ?: throw IOException("无法读取 SAF 随机访问源文件")
                val expected = querySize(ref.uri)
                input.use { source ->
                    FileOutputStream(temp).use { raw ->
                        StorageStreamTransfer.copy(source, raw, expected, isCancelled, onProgress, calculateSha256 = false)
                        raw.fd.sync()
                    }
                }
                if (!temp.isFile || (expected != null && temp.length() != expected)) {
                    throw IOException("SAF 随机访问暂存文件长度校验失败")
                }
                return SeekableStorageFile(temp, true)
            } catch (error: Exception) {
                temp.delete()
                throw error
            }
        }
    }
}

