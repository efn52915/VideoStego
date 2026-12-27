package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class FileManagerFilePresentationPolicyTest {
    @Test fun sizeFormattingKeepsBinaryUnitsAndLocaleStable() {
        assertEquals("0 B", FileManagerFilePresentationPolicy.formatSize(0, Locale.US))
        assertEquals("1023 B", FileManagerFilePresentationPolicy.formatSize(1023, Locale.US))
        assertEquals("1.0 KB", FileManagerFilePresentationPolicy.formatSize(1024, Locale.US))
        assertEquals("1.0 MB", FileManagerFilePresentationPolicy.formatSize(1024L * 1024, Locale.US))
        assertEquals("-1 B", FileManagerFilePresentationPolicy.formatSize(-1, Locale.US))
    }

    @Test fun classificationPreservesSpecificityAndDirectoryPriority() {
        assertEquals("文件夹", FileManagerFilePresentationPolicy.fileKind("mp4", true, true))
        assertEquals("图片", FileManagerFilePresentationPolicy.fileKind("JPG", false, true))
        assertEquals("视频", FileManagerFilePresentationPolicy.fileKind("MP4", false, false))
        assertEquals("音频", FileManagerFilePresentationPolicy.fileKind("mp3", false, false))
        assertEquals("压缩包", FileManagerFilePresentationPolicy.fileKind("zip", false, true))
        assertEquals("安装包", FileManagerFilePresentationPolicy.fileKind("apk", false, false))
        assertEquals("PDF 文档", FileManagerFilePresentationPolicy.fileKind("pdf", false, false))
        assertEquals("文本/代码", FileManagerFilePresentationPolicy.fileKind("kt", false, false))
        assertEquals("未知文件", FileManagerFilePresentationPolicy.fileKind("", false, false))
    }

    @Test fun imageAndVideoExtensionsAreCaseInsensitive() {
        assertTrue(FileManagerFilePresentationPolicy.isImage("PHOTO.HEIC"))
        assertTrue(FileManagerFilePresentationPolicy.isVideo("CLIP.MKV"))
    }
}
