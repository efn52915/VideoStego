package com.example.videostego

/** Fail-closed rules shared by local directory snapshots used by file operations. */
internal object StorageListingPolicy {
    fun includeNode(isDirectory: Boolean, isRegularFile: Boolean, isSymbolicLink: Boolean): Boolean =
        !isSymbolicLink && (isDirectory || isRegularFile)

    fun isConcurrentRemoval(error: Throwable): Boolean = error is java.nio.file.NoSuchFileException
}
