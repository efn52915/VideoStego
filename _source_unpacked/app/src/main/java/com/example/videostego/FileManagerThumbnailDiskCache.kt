package com.example.videostego

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/** Bounded, regenerable on-disk thumbnail cache; never owns user media files. */
private fun FileManagerActivity.thumbnailDiskFile(key: String): File {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8))
    val name = digest.joinToString("") { "%02x".format(Locale.ROOT, it) } + ".jpg"
    digest.fill(0)
    return File(File(cacheDir, "file_thumbnails"), name)
}

/** Read a previously generated thumbnail using a bounded decode size. */
internal fun FileManagerActivity.loadDiskThumbnail(key: String): Bitmap? {
    val file = thumbnailDiskFile(key)
    val bitmap = FileThumbnailDecoder.cached(file, 360, 360) ?: run {
        // A decodable-size but malformed cache file must also be removed; saveDiskThumbnail
        // intentionally never overwrites a non-empty target, so leaving it would permanently
        // block regeneration and keep showing the generic file icon on every revisit.
        if (file.exists()) file.delete()
        return null
    }
    // Disk-cache hits are frequent while scrolling. Updating lastModified on every
    // hit turns a read into a metadata write and creates avoidable flash I/O. Keep
    // recency useful for LRU trimming, but touch each entry at most once per 6 hours.
    val now = System.currentTimeMillis()
    val lastTouched = file.lastModified()
    if (lastTouched > 0L && now - lastTouched >= THUMBNAIL_DISK_CACHE_TOUCH_INTERVAL_MS) {
        file.setLastModified(now)
    }
    return bitmap
}

/** Persist disposable thumbnails atomically; cap the shared disk cache at 128 MiB. */
internal fun FileManagerActivity.saveDiskThumbnail(key: String, bitmap: Bitmap) {
    val directory = File(cacheDir, "file_thumbnails")
    if (!directory.exists() && !directory.mkdirs()) return
    val target = thumbnailDiskFile(key)
    if (target.isFile && target.length() > 0L) return
    val temporary = try {
        File.createTempFile("${target.nameWithoutExtension}.", ".tmp", directory)
    } catch (_: Exception) {
        return
    }
    try {
        FileOutputStream(temporary).use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 86, output)) throw IOException("缩略图缓存编码失败")
            // This is a regenerable cache, not user data: closing the stream flushes
            // userspace buffers. Avoid fsync(), which can stall both thumbnail workers
            // on slow flash storage without improving source-file durability.
            output.flush()
        }
        try {
            java.nio.file.Files.move(
                temporary.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(
                temporary.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }
        // Cache maintenance is intentionally amortized. Enumerating the cache and
        // reading every thumbnail's length/mtime after every dozen writes caused
        // repeated filesystem metadata I/O on the same workers that decode visible
        // rows. A 64-write interval keeps the cache bounded while avoiding frequent
        // full-directory walks during a fast scroll through media-heavy folders.
        if (thumbnailDiskWritesSinceTrim.incrementAndGet() >= 64) {
            synchronized(thumbnailDiskTrimLock) {
                // Recheck under the narrow trim lock; thumbnail encoding and file
                // output remain concurrent for the two worker threads.
                if (thumbnailDiskWritesSinceTrim.get() >= 64) {
                    thumbnailDiskWritesSinceTrim.addAndGet(-64)
                    val now = System.currentTimeMillis()
                    val files = ArrayList<File>()
                    // Stream cache entries rather than allocating a directory-sized
                    // File[]; only JPEGs needed for LRU trimming remain in memory.
                    try {
                        java.nio.file.Files.newDirectoryStream(directory.toPath()).use { entries ->
                            for (entry in entries) {
                                val file = entry.toFile()
                                if (!file.isFile) continue
                                if (ThumbnailDiskCachePolicy.isStaleTemporaryFile(file.name, file.lastModified(), now)) {
                                    runCatching { java.nio.file.Files.deleteIfExists(entry) }
                                } else if (file.name.endsWith(".jpg", ignoreCase = true)) {
                                    files.add(file)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Skip this maintenance pass if enumeration fails. Cache
                        // publication has already succeeded and will be retried later.
                        return@synchronized
                    }
                    var total = 0L
                    files.forEach { length ->
                        val size = length.length().coerceAtLeast(0L)
                        total = if (Long.MAX_VALUE - total < size) Long.MAX_VALUE else total + size
                    }
                    if (total > ThumbnailDiskCachePolicy.MAX_BYTES) {
                        files.sortBy { it.lastModified() }
                        files.forEach { old ->
                            if (total <= ThumbnailDiskCachePolicy.TRIM_TARGET_BYTES) return@forEach
                            val size = old.length()
                            if (old.delete()) total -= size
                        }
                    }
                }
            }
        }
    } catch (_: Exception) {
        temporary.delete()
    }
}
