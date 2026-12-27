package com.example.videostego

import java.io.File
import java.util.Locale

/** Bounded media metadata helpers shared by file rows and preview surfaces. */
internal fun FileManagerActivity.readVideoDurationLabel(file: File): String? {
    val retriever = android.media.MediaMetadataRetriever()
    return try {
        retriever.setDataSource(file.absolutePath)
        val milliseconds = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: return null
        val seconds = (milliseconds / 1000L).coerceAtLeast(0L)
        val hours = seconds / 3600L
        if (hours > 0) "%d:%02d:%02d".format(Locale.ROOT, hours, (seconds % 3600L) / 60L, seconds % 60L)
        else "%02d:%02d".format(Locale.ROOT, seconds / 60L, seconds % 60L)
    } catch (_: Exception) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}
