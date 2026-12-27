package com.example.videostego

import java.io.File
import java.util.Locale

/** Shared extension-based classification used by normal and recursive file searches. */
internal object FileTypeFilter {
    const val ALL = "全部类型"
    const val FOLDERS = "文件夹"

    private val images = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff")
    private val videos = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "ts", "mts", "wmv", "flv", "mpg", "mpeg")
    private val audio = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac", "opus", "wma", "aiff", "mid", "midi")
    private val archives = setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz", "bz2", "tbz", "tbz2", "xz", "txz", "zst", "lz4", "cab", "iso", "arj", "lzh")
    private val documents = setOf("pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf", "odt", "ods", "odp", "csv", "json", "xml", "epub")
    private val installers = setOf("apk", "apks", "xapk")
    // Horizontal chips follow the reference order (folder, APK, archive, audio, documents, images, video).
    val categories = listOf(FOLDERS, "APK", "压缩文件", "音频", "文档", "图片", "视频")

    fun normalize(category: String?): String = when (category) {
        "压缩包" -> "压缩文件"
        "安装包" -> "APK"
        else -> category?.takeIf { it == ALL || it in categories } ?: ALL
    }

    fun matches(file: File, category: String, directory: Boolean = file.isDirectory): Boolean {
        if (category == FOLDERS) return directory
        if (directory || category == ALL) return true
        val name = file.name.lowercase(Locale.ROOT)
        val ext = name.substringAfterLast('.', "")
        val isArchive = ext in archives || name.endsWith(".7z.001") || name.endsWith(".tar.gz") ||
            name.endsWith(".tar.bz2") || name.endsWith(".tar.xz")
        return when (category) {
            "图片" -> ext in images
            "视频" -> ext in videos
            "音频" -> ext in audio
            "压缩包", "压缩文件" -> isArchive
            "安装包", "APK" -> ext in installers
            "文档" -> ext in documents
            "其他" -> ext !in images && ext !in videos && ext !in audio && !isArchive && ext !in documents && ext !in installers
            else -> true
        }
    }
}
