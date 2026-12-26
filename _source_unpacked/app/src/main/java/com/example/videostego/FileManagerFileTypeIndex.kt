package com.example.videostego

/** Shared immutable extension indexes; keep row binding allocation-free. */
internal object FileManagerFileTypeIndex {
    val IMAGE_FILE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff")
    val VIDEO_FILE_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "ts", "mts", "wmv", "flv", "mpg", "mpeg")
    val AUDIO_FILE_EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac", "opus", "wma", "aiff")
    val FILE_KIND_AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "ogg")
    val FILE_KIND_TEXT_EXTENSIONS = setOf("txt", "md", "log", "json", "xml", "kt", "java")
    val FILE_ICON_AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "m4a", "ogg", "aac")
    val FILE_ICON_TEXT_EXTENSIONS = setOf("txt", "md", "log", "json", "xml", "kt", "java", "html", "css", "js")
    val SAF_PREVIEW_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp",
        "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v"
    )
    val EXTRACTED_MEDIA_INDEX_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif",
        "mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp",
        "mp3", "m4a", "aac", "wav", "flac", "ogg"
    )
    val ZIP_PREVIEW_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    val ENCODED_FILE_NAME_PATTERN = Regex("%[0-9A-Fa-f]{2}")
    val ZIP_PREVIEW_TEXT_EXTENSIONS = setOf(
        "txt", "md", "srt", "ass", "ssa", "vtt", "json", "xml", "html", "htm",
        "css", "js", "kt", "java", "log", "csv", "ini", "yml", "yaml", "properties", "nfo", "cfg", "conf"
    )

    /** Filename-only archive classification; safe for list binding (no file I/O). */
    fun isTarArchiveName(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
        return lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") ||
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz") || lower.endsWith(".tbz2") ||
            lower.endsWith(".tar.xz") || lower.endsWith(".txz")
    }

    /** Only numbered 7Z volumes with at least three digits are recognized as entry points. */
    fun isNumberedSevenZipVolumeName(name: String): Boolean =
        NUMBERED_SEVEN_ZIP_VOLUME.matches(name)

    /** Conventional archive-name detection; content signatures are checked when opening. */
    fun isArchiveName(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
        if (isNumberedSevenZipVolumeName(lower) || isTarArchiveName(lower)) return true
        return when (lower.substringAfterLast('.', "")) {
            "zip", "7z", "rar", "gz", "bz2", "xz" -> true
            else -> false
        }
    }

    fun isGzipArchiveName(name: String): Boolean =
        name.lowercase(java.util.Locale.ROOT).endsWith(".gz")

    fun isBzip2ArchiveName(name: String): Boolean =
        name.lowercase(java.util.Locale.ROOT).endsWith(".bz2")

    fun isXzArchiveName(name: String): Boolean =
        name.lowercase(java.util.Locale.ROOT).endsWith(".xz")

    /** Detect any numeric split-volume sibling for a proposed 7Z archive output. */
    fun hasNumberedSevenZipVolumeFiles(baseArchive: java.io.File): Boolean {
        val parent = baseArchive.absoluteFile.parentFile ?: return false
        val prefix = baseArchive.name + "."
        return try {
            java.nio.file.Files.newDirectoryStream(parent.toPath()).use { entries ->
                entries.any { entry ->
                    val name = entry.fileName.toString()
                    name.startsWith(prefix) && name.substring(prefix.length).let { suffix ->
                        suffix.isNotEmpty() && suffix.all { it in '0'..'9' }
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private val NUMBERED_SEVEN_ZIP_VOLUME = Regex("""^.+\.7z\.\d{3,}$""", RegexOption.IGNORE_CASE)
}
