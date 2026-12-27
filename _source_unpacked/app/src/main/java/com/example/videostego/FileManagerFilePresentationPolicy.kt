package com.example.videostego

import java.util.Locale

/** Pure file-label and size rules shared by file-manager presentation surfaces. */
internal object FileManagerFilePresentationPolicy {
    private fun normalizedExtension(value: String): String {
        val name = value.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        return (if (dot >= 0 && dot < name.lastIndex) name.substring(dot + 1) else name)
            .lowercase(Locale.ROOT)
    }

    fun isImage(extension: String): Boolean =
        normalizedExtension(extension) in FileManagerFileTypeIndex.IMAGE_FILE_EXTENSIONS

    fun isVideo(extension: String): Boolean =
        normalizedExtension(extension) in FileManagerFileTypeIndex.VIDEO_FILE_EXTENSIONS

    fun fileKind(extension: String, isDirectory: Boolean, isArchive: Boolean): String {
        val ext = extension.lowercase(Locale.ROOT)
        return when {
            isDirectory -> "文件夹"
            isImage(ext) -> "图片"
            isVideo(ext) -> "视频"
            ext in FileManagerFileTypeIndex.FILE_KIND_AUDIO_EXTENSIONS -> "音频"
            isArchive -> "压缩包"
            ext == "apk" -> "安装包"
            ext == "pdf" -> "PDF 文档"
            ext in FileManagerFileTypeIndex.FILE_KIND_TEXT_EXTENSIONS -> "文本/代码"
            else -> ext.uppercase(Locale.ROOT).ifBlank { "未知文件" }
        }
    }

    fun formatSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB", "PB")
        var value = bytes.toDouble() / 1024
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return String.format(locale, "%.1f %s", value, units[index])
    }
}
