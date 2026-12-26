package com.example.videostego

import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.util.Locale
import com.example.videostego.ui.fm.ZArchiverTheme
import com.example.videostego.ui.fm.AppFolderMetadataResolver

/** Creates and caches category icons independently from Activity lifecycle/UI construction. */
internal fun FileManagerActivity.createFileTypeIcon(
    file: File,
    isDirectory: Boolean = metadataFor(file).isDirectory,
    archiveHint: Boolean? = null
): Bitmap {
    val ext = file.extension.lowercase(Locale.ROOT)
    val folderTint = if (fmPaletteIsInitialized()) fmPalette.folderColor else 0xFF6487C8.toInt()
    val iconStyle = ZArchiverTheme.iconStyleIdx(this)
    val category = when {
        isDirectory -> "folder:$folderTint:$iconStyle"
        (archiveHint ?: FileManagerArchiveActions.isArchive(file)) -> "archive"
        isImage(file) -> "image"
        isVideo(file) -> "video"
        ext in FileManagerFileTypeIndex.FILE_ICON_AUDIO_EXTENSIONS -> "audio"
        ext == "pdf" -> "pdf"
        ext == "apk" -> "apk"
        ext in FileManagerFileTypeIndex.FILE_ICON_TEXT_EXTENSIONS -> "text"
        else -> "other:${ext.take(4)}"
    }
    fileIconCache.get(category)?.let { return it }
    val (label, tint, glyph) = when {
        category.startsWith("folder:") -> Triple("文件夹", folderTint, "")
        category == "archive" -> Triple("压缩包", 0xFFD88735.toInt(), "ZIP")
        category == "image" -> Triple("图片", 0xFF159A8A.toInt(), "IMG")
        category == "video" -> Triple("视频", 0xFF3979D6.toInt(), "▶")
        category == "audio" -> Triple("音频", 0xFFCA4C91.toInt(), "♫")
        category == "pdf" -> Triple("PDF", 0xFFD94A4A.toInt(), "PDF")
        category == "apk" -> Triple("安装包", 0xFF399B65.toInt(), "APK")
        category == "text" -> Triple("文本文档", 0xFF328B86.toInt(), "TXT")
        else -> Triple(labelForExtension(ext), 0xFF718096.toInt(), ext.uppercase(Locale.ROOT).take(4).ifBlank { "FILE" })
    }
    val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    if (category.startsWith("folder:")) {
        paint.color = folderTint
        val folder = android.graphics.Path().apply {
            moveTo(10f, 34f); lineTo(48f, 34f); lineTo(59f, 47f)
            lineTo(118f, 47f); lineTo(118f, 105f); lineTo(10f, 105f); close()
        }
        canvas.drawPath(folder, paint)
        paint.color = com.example.videostego.ui.fm.AppFolderMetadataResolver.lightenColor(folderTint, 0.28f)
        canvas.drawRoundRect(10f, 42f, 118f, 58f, 8f, 8f, paint)
    } else {
        paint.color = tint
        canvas.drawRoundRect(13f, 8f, 115f, 120f, 18f, 18f, paint)
        paint.color = 0x33FFFFFF
        canvas.drawRoundRect(20f, 15f, 108f, 43f, 12f, 12f, paint)
        paint.color = Color.WHITE
        paint.textAlign = android.graphics.Paint.Align.CENTER
        paint.typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
        paint.textSize = if (glyph.length > 3) 21f else 30f
        canvas.drawText(glyph, 64f, 83f, paint)
        paint.textSize = 11f
        canvas.drawText(label, 64f, 103f, paint)
    }
    fileIconCache.put(category, bitmap)
    return bitmap
}

private fun labelForExtension(ext: String): String = when (ext) {
    "doc", "docx", "odt" -> "Word 文档"
    "xls", "xlsx", "csv" -> "表格文件"
    "ppt", "pptx" -> "演示文稿"
    "html", "htm" -> "网页文件"
    "json", "xml" -> "数据文件"
    else -> if (ext.isBlank()) "未知文件" else ".${ext.uppercase(Locale.ROOT)} 文件"
}
