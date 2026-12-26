package com.example.videostego

import android.media.MediaMetadataRetriever
import java.io.File
import java.util.Locale

/** Reads video container metadata off the UI thread for the properties workflow. */
internal object FileManagerVideoMetadataReader {
    fun read(file: File, formatSize: (Long) -> String): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(0L)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
            val details = ArrayList<String>(6)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.let { details += "媒体类型：$it" }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)?.let {
                if (it.equals("yes", true)) details += "音频：有"
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)?.let {
                if (it.equals("yes", true)) details += "视频：有"
            }
            if (durationMs != null) {
                val seconds = durationMs / 1000L
                details += "时长：%02d:%02d:%02d".format(Locale.ROOT, seconds / 3600L, (seconds % 3600L) / 60L, seconds % 60L)
            }
            if (width != null && height != null && width > 0 && height > 0) {
                val displaySize = if (rotation == 90 || rotation == 270) "${height} × ${width}" else "${width} × ${height}"
                details += "分辨率：$displaySize"
            }
            if (bitrate != null && bitrate > 0L) {
                val bitrateMbps = String.format(Locale.ROOT, "%.2f", bitrate / 1_000_000.0)
                details += "码率：$bitrateMbps Mbps（$bitrate bit/s）"
            }
            if (rotation != null && rotation != 0) details += "旋转：${rotation}°"
            details.takeIf { it.isNotEmpty() }?.joinToString("\n")
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
