package com.example.videostego

/** Limits for regenerable file-manager thumbnail files on disk. */
internal object ThumbnailDiskCachePolicy {
    const val MAX_BYTES = 128L * 1024L * 1024L
    const val TRIM_TARGET_BYTES = 112L * 1024L * 1024L
    const val STALE_TEMP_AGE_MS = 24L * 60L * 60L * 1000L

    fun isStaleTemporaryFile(name: String, lastModified: Long, now: Long): Boolean =
        name.endsWith(".tmp") && lastModified > 0L && now >= lastModified &&
            now - lastModified >= STALE_TEMP_AGE_MS
}
