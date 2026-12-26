package com.example.videostego

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Validates a thumbnail source against the directory-scan snapshot with one metadata read.
 * File.isFile(), length(), and lastModified() each perform a separate filesystem lookup.
 */
internal object FileSnapshotValidator {
    fun matchesRegularFile(file: File, expectedLength: Long, expectedModified: Long): Boolean = try {
        val attributes = Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        attributes.isRegularFile && !attributes.isSymbolicLink &&
            attributes.size().coerceAtLeast(0L) == expectedLength &&
            attributes.lastModifiedTime().toMillis() == expectedModified
    } catch (_: Exception) {
        false
    }
}
