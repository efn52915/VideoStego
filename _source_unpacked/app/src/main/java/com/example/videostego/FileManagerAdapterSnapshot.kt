package com.example.videostego

import java.io.File

/**
 * Owns the immutable file snapshot displayed by FileManagerActivity's RecyclerView.
 * Keeping the list and its committed directory identity together prevents the adapter
 * from accidentally pairing rows from one directory with metadata from another.
 */
internal class FileManagerAdapterSnapshot {
    @Volatile
    var items: List<File> = emptyList()
        private set

    @Volatile
    var directoryPath: String? = null
        private set

    /** Caller must publish an immutable list and invoke this on the UI commit path. */
    fun replace(next: List<File>, committedPath: String?) {
        items = next
        if (committedPath != null) directoryPath = committedPath
    }

    companion object {
        /** Stable path identity; independent of row position and File.hashCode(). */
        fun stableId(path: String): Long {
            var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
            for (ch in path) {
                hash = hash xor ch.code.toLong()
                hash *= 1099511628211L
            }
            // RecyclerView.NO_ID is -1; reserve it for RecyclerView's sentinel.
            return if (hash == -1L) Long.MIN_VALUE else hash
        }
    }
}
