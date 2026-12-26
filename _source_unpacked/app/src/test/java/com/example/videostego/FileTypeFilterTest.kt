package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileTypeFilterTest {
    @Test fun matchesCommonExtensionsWithoutCaseSensitivity() {
        assertTrue(FileTypeFilter.matches(File("PHOTO.HEIC"), "图片"))
        assertTrue(FileTypeFilter.matches(File("clip.MP4"), "视频"))
        assertTrue(FileTypeFilter.matches(File("track.opus"), "音频"))
        assertTrue(FileTypeFilter.matches(File("backup.tar.bz2"), "压缩包"))
        assertTrue(FileTypeFilter.matches(File("backup.7z.001"), "压缩包"))
        assertFalse(FileTypeFilter.matches(File("backup.7z.001"), "其他"))
        assertTrue(FileTypeFilter.matches(File("installer.XAPK"), "安装包"))
        assertTrue(FileTypeFilter.matches(File("manual.PDF"), "文档"))
    }

    @Test fun invalidSavedCategoryFallsBackToAllTypes() {
        assertTrue(FileTypeFilter.normalize("未知分类") == FileTypeFilter.ALL)
        assertTrue(FileTypeFilter.normalize("视频") == "视频")
    }

    @Test fun keepsCategoriesSeparate() {
        assertFalse(FileTypeFilter.matches(File("movie.mp4"), "图片"))
        assertFalse(FileTypeFilter.matches(File("notes.pdf"), "压缩包"))
        assertFalse(FileTypeFilter.matches(File("archive.7z"), "文档"))
    }

    @Test fun folderOnlyModeExcludesFilesAndOtherModesKeepFoldersNavigable() {
        val directory = File("folder")
        val file = File("folder.txt")
        assertTrue(FileTypeFilter.matches(directory, FileTypeFilter.FOLDERS, directory = true))
        assertFalse(FileTypeFilter.matches(file, FileTypeFilter.FOLDERS, directory = false))
        assertTrue(FileTypeFilter.matches(directory, "图片", directory = true))
    }
}
