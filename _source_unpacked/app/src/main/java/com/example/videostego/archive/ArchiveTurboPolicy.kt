package com.example.videostego.archive

import java.io.File
import java.util.Locale

/** Shared buffer/media classification policy for the FileManager archive pipeline.
 * Media classification informs buffer sizing only; it never overrides the user's codec choice.
 */
internal object ArchiveTurboPolicy {
    private val videoExtensions = setOf(
        "mp4", "m4v", "mkv", "mov", "avi", "webm", "3gp", "ts", "mts",
        "m2ts", "wmv", "flv", "mpg", "mpeg", "vob", "ogv", "mxf"
    )
    private val precompressedExtensions = videoExtensions + setOf(
        // WAV is intentionally excluded: common PCM WAV is uncompressed audio.
        "mp3", "aac", "m4a", "flac", "ogg", "opus",
        "jpg", "jpeg", "png", "gif", "webp", "heic", "avif",
        "zip", "7z", "rar", "gz", "bz2", "xz", "zst", "lz4",
        "tgz", "tbz2", "txz", "apk", "apks", "xapk", "jar", "war",
        "pdf", "docx", "xlsx", "pptx", "epub", "iso"
    )

    const val VIDEO_IO_BUFFER_BYTES: Int = 8 * 1024 * 1024
    const val GENERAL_IO_BUFFER_BYTES: Int = 4 * 1024 * 1024
    const val MIN_IO_BUFFER_BYTES: Int = 256 * 1024
    const val MAX_READ_AHEAD_BUFFER_BYTES: Int = 4 * 1024 * 1024
    const val MIN_ENTRY_OUTPUT_BUFFER_BYTES: Int = 8 * 1024
    const val MAX_ENTRY_OUTPUT_BUFFER_BYTES: Int = 256 * 1024
    const val READ_AHEAD_MIN_ENTRY_BYTES: Long = 16L * 1024L * 1024L

    fun isVideo(file: File): Boolean = file.extension.lowercase(Locale.ROOT) in videoExtensions

    fun isAlreadyCompressed(file: File): Boolean =
        file.extension.lowercase(Locale.ROOT) in precompressedExtensions

    /**
     * ZIP per-entry strategy. Level 0 is the explicit STORE mode; level 2 is the
     * explicit maximum-compression mode. In standard/fastest modes, already-compressed
     * media and containers are stored verbatim instead of spending CPU to make them
     * larger (or barely smaller). Ordinary documents still use the selected DEFLATE level.
     */
    fun shouldStoreZipEntry(file: File, compressionLevel: Int): Boolean {
        val level = compressionLevel.coerceIn(0, 3)
        return level == 0 || (level != 2 && isAlreadyCompressed(file))
    }

    /** Backward-compatible primitive used by older call sites and tests. */
    fun shouldStore(compressionEnabled: Boolean): Boolean = !compressionEnabled

    /** Larger sequential buffers reduce read/write call overhead without unbounded heap growth. */
    fun recommendedBufferBytes(files: Iterable<File>, requested: Int, safeMaximum: Int): Int {
        val maximum = safeMaximum.coerceAtLeast(MIN_IO_BUFFER_BYTES)
        var hasVideo = false
        var largestVideo = 0L
        // Avoid allocating an intermediate filtered list for very large source snapshots.
        for (file in files) {
            if (!isVideo(file)) continue
            hasVideo = true
            largestVideo = maxOf(largestVideo, runCatching { file.length() }.getOrDefault(0L))
        }
        // Large sequential media benefits from a larger transfer block. Small clips
        // and mixed folders avoid reserving an 8 MiB array without a throughput need.
        val preferred = when {
            largestVideo >= 256L * 1024L * 1024L -> VIDEO_IO_BUFFER_BYTES
            hasVideo -> 2 * 1024 * 1024
            else -> GENERAL_IO_BUFFER_BYTES
        }
        return maxOf(requested, preferred).coerceIn(MIN_IO_BUFFER_BYTES, maximum)
    }

    /** Large archive streams use a larger transfer block; small archives retain a modest footprint. */
    fun recommendedTransferBufferBytes(archive: File, requested: Int, safeMaximum: Int): Int {
        val preferred = when {
            archive.isFile && archive.length() >= 256L * 1024L * 1024L -> VIDEO_IO_BUFFER_BYTES
            archive.isFile && archive.length() >= 32L * 1024L * 1024L -> 2 * 1024 * 1024
            else -> GENERAL_IO_BUFFER_BYTES
        }
        // A tiny compressed archive can expand substantially, but a 256 KiB transfer
        // block is sufficient to stream it without reserving multi-MiB buffers per task.
        // Large archives retain the existing profile and the caller's heap ceiling.
        val smallArchiveCap = if (archive.isFile && archive.length() < 1024L * 1024L)
            1024 * 1024 else Int.MAX_VALUE
        val maximum = minOf(safeMaximum.coerceAtLeast(MIN_IO_BUFFER_BYTES), smallArchiveCap)
        return maxOf(requested, preferred).coerceIn(MIN_IO_BUFFER_BYTES, maximum)
    }

    /**
     * Read-ahead uses three buffers (producer, queued data and consumer). Cap each one
     * independently so a fast profile cannot multiply an 8–16 MiB transfer block into
     * an excessive per-task heap reservation.
     */
    fun recommendedReadAheadBufferBytes(requested: Int, safeMaximum: Int = requested): Int {
        val maximum = minOf(
            safeMaximum.coerceAtLeast(MIN_IO_BUFFER_BYTES),
            MAX_READ_AHEAD_BUFFER_BYTES
        )
        return requested.coerceIn(MIN_IO_BUFFER_BYTES, maximum)
    }

    /**
     * Output buffers are allocated once per extracted file. Keep them small for tiny
     * entries to avoid allocating multi-megabyte arrays thousands of times; large writes
     * are passed straight through by BufferedOutputStream when the chunk exceeds its buffer.
     */
    fun recommendedEntryOutputBufferBytes(transferBufferBytes: Int, expectedEntryBytes: Long): Int {
        val transferCap = (transferBufferBytes.coerceAtLeast(MIN_IO_BUFFER_BYTES) / 8)
            .coerceIn(MIN_ENTRY_OUTPUT_BUFFER_BYTES, MAX_ENTRY_OUTPUT_BUFFER_BYTES)
        val entryCap = when {
            expectedEntryBytes >= 0L && expectedEntryBytes < 64L * 1024L -> MIN_ENTRY_OUTPUT_BUFFER_BYTES
            expectedEntryBytes >= 0L && expectedEntryBytes < 1024L * 1024L -> 64 * 1024
            else -> MAX_ENTRY_OUTPUT_BUFFER_BYTES
        }
        return minOf(transferCap, entryCap).coerceAtLeast(MIN_ENTRY_OUTPUT_BUFFER_BYTES)
    }
}
