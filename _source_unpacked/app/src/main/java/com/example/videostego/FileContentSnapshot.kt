package com.example.videostego

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Stable filesystem identity used to reject sampled hashes of files changing mid-read. */
internal data class FileContentSnapshot(
    val size: Long,
    val modified: FileTime,
    val created: FileTime,
    val fileKey: Any?
) {
    fun matches(other: FileContentSnapshot): Boolean =
        size == other.size && modified == other.modified && created == other.created &&
            (fileKey == null || other.fileKey == null || fileKey == other.fileKey)

    companion object {
        @Throws(IOException::class)
        fun capture(file: File): FileContentSnapshot {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) throw IOException("文件不可读取：${file.name}")
            return FileContentSnapshot(attrs.size(), attrs.lastModifiedTime(), attrs.creationTime(), attrs.fileKey())
        }
    }
}
