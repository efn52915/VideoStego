package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileManagerFileTypeIndexArchiveTest {
    @Test
    fun recognizesSupportedArchiveNamesWithoutOpeningFiles() {
        listOf(
            "backup.ZIP", "media.7z", "media.RAR", "backup.tar", "backup.tar.gz",
            "backup.tgz", "backup.tar.bz2", "backup.tbz", "backup.tbz2",
            "backup.tar.xz", "backup.txz", "media.7z.001", "media.7z.1234"
        ).forEach { name -> assertTrue("Expected archive: $name", FileManagerFileTypeIndex.isArchiveName(name)) }

        listOf("notes.txt", "media.7z.01", "media.7z.part1", "archive.zip.tmp", "7z")
            .forEach { name -> assertFalse("Unexpected archive: $name", FileManagerFileTypeIndex.isArchiveName(name)) }
    }

    @Test
    fun tarAndNumberedVolumePredicatesStayConsistent() {
        assertTrue(FileManagerFileTypeIndex.isTarArchiveName("PACK.TAR.GZ"))
        assertFalse(FileManagerFileTypeIndex.isTarArchiveName("PACK.TAR.GZ.tmp"))
        assertTrue(FileManagerFileTypeIndex.isNumberedSevenZipVolumeName("PACK.7Z.001"))
        assertFalse(FileManagerFileTypeIndex.isNumberedSevenZipVolumeName("PACK.7Z.01"))
    }

    @Test
    fun detectsAnyNumericVolumeSiblingForOutputCollisionChecks() {
        val parent = Files.createTempDirectory("fm-7z-volume").toFile()
        try {
            val archive = File(parent, "bundle.7z")
            assertFalse(FileManagerFileTypeIndex.hasNumberedSevenZipVolumeFiles(archive))
            File(parent, "bundle.7z.1").writeText("part")
            assertTrue(FileManagerFileTypeIndex.hasNumberedSevenZipVolumeFiles(archive))
            File(parent, "bundle.7z.notes").writeText("not a volume")
            assertTrue(FileManagerFileTypeIndex.hasNumberedSevenZipVolumeFiles(archive))
            File(parent, "other.7z.001").writeText("other archive")
            assertTrue(FileManagerFileTypeIndex.hasNumberedSevenZipVolumeFiles(archive))
        } finally {
            parent.deleteRecursively()
        }
    }
}
