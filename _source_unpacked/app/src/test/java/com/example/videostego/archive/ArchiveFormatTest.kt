package com.example.videostego.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArchiveFormatTest {
    @Test fun recognizesCompoundTarExtensionsBeforeShortSuffixes() {
        assertEquals(ArchiveFormat.TAR_GZIP, ArchiveFormat.fromFile(File("backup.tar.gz")))
        assertEquals(ArchiveFormat.TAR_BZIP2, ArchiveFormat.fromFile(File("backup.tar.bz2")))
        assertEquals(ArchiveFormat.TAR_XZ, ArchiveFormat.fromFile(File("backup.tar.xz")))
    }

    @Test fun recognizesFinalVolumeOfStandardSplitZip() {
        val volume = File.createTempFile("split-final-", ".zip")
        try {
            volume.writeBytes(byteArrayOf(0x50, 0x4b, 0x01, 0x02, 0x00, 0x00))
            assertEquals(ArchiveFormat.ZIP, ArchiveRegistry.detect(volume))
        } finally {
            volume.delete()
        }
    }

    @Test fun recognizesFirstVolumeOfStandardSevenZipSet() {
        val volume = File.createTempFile("split-7z-", ".7z.001")
        try {
            volume.writeBytes(byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c))
            assertEquals(ArchiveFormat.SEVEN_ZIP, ArchiveRegistry.detect(volume))
        } finally {
            volume.delete()
        }
    }

    @Test fun reportsOnlyWiredArchiveBrowserCapabilities() {
        assertTrue(ArchiveFormat.ZIP.capabilities.browse)
        assertTrue(ArchiveFormat.ZIP.capabilities.updateEntries)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.browse)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.testIntegrity)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.encryptedRead)
        assertTrue(ArchiveFormat.ZIP.capabilities.encryptedWrite)
        assertTrue(ArchiveFormat.ZIP.capabilities.encryptedRead)
        assertTrue(ArchiveFormat.ZIP.capabilities.multiVolumeRead)
        assertTrue(ArchiveFormat.ZIP.capabilities.updateEntries)
        assertTrue(ArchiveFormat.ZIP.capabilities.multiVolumeWrite)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.encryptedWrite)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.multiVolumeRead)
        assertTrue(ArchiveFormat.SEVEN_ZIP.capabilities.multiVolumeWrite)
        assertTrue(ArchiveFormat.RAR.capabilities.browse)
        assertTrue(!ArchiveFormat.RAR.capabilities.create)
        assertTrue(!ArchiveFormat.RAR.capabilities.encryptedWrite)
        assertTrue(!ArchiveFormat.RAR.capabilities.multiVolumeWrite)
        assertTrue(ArchiveFormat.RAR.capabilities.testIntegrity)
        assertTrue(ArchiveFormat.TAR.capabilities.browse)
        assertTrue(ArchiveFormat.TAR.capabilities.create)
        assertTrue(ArchiveFormat.TAR.capabilities.testIntegrity)
        assertTrue(ArchiveFormat.TAR_GZIP.capabilities.browse)
        assertTrue(ArchiveFormat.TAR_GZIP.capabilities.create)
        assertTrue(ArchiveFormat.TAR_GZIP.capabilities.testIntegrity)
        assertTrue(ArchiveFormat.TAR_BZIP2.capabilities.browse)
        assertTrue(ArchiveFormat.TAR_BZIP2.capabilities.create)
        assertTrue(ArchiveFormat.TAR_BZIP2.capabilities.testIntegrity)
        assertTrue(ArchiveFormat.TAR_XZ.capabilities.browse)
        assertTrue(ArchiveFormat.TAR_XZ.capabilities.create)
        assertTrue(ArchiveFormat.TAR_XZ.capabilities.testIntegrity)
    }
}
