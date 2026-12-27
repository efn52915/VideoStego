package com.example.videostego

import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Safety gate for storage-analyzer cleanup: it can unlink an empty directory only. */
internal object EmptyDirectoryDeletionPolicy {
    @Throws(IOException::class)
    fun deleteIfEmpty(directory: Path) {
        val absolute = directory.toAbsolutePath().normalize()
        val parent = absolute.parent ?: throw IOException("不能清理文件系统根目录")
        if (Files.isSymbolicLink(parent) || parent.toFile().canonicalFile.toPath() != parent) {
            throw IOException("父目录路径不安全")
        }
        if (Files.isSymbolicLink(absolute) || !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("目标已不是安全的普通文件夹")
        }
        val before = Files.readAttributes(absolute, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val empty = Files.newDirectoryStream(absolute).use { children -> !children.iterator().hasNext() }
        if (!empty) throw DirectoryNotEmptyException(absolute.toString())
        val current = Files.readAttributes(absolute, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!current.isDirectory || current.isSymbolicLink ||
            (before.fileKey() != null && current.fileKey() != before.fileKey())) {
            throw IOException("文件夹在清理前发生变化")
        }
        // Files.delete is deliberately non-recursive and atomic with the emptiness check.
        // If another process creates a child between the stream check and this call,
        // DirectoryNotEmptyException is raised and no child is removed.
        Files.delete(absolute)
    }
}
