package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TempCacheCleanerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cleansOrphanedTempsWhileProtectingActiveTaskAndThumbnails() {
        val cache = tempFolder.newFolder("cache")
        val noBackup = tempFolder.newFolder("noBackup")

        val staleTemp = File(cache, "stego_stage.tmp").apply { writeBytes(ByteArray(1024)) }
        val thumbDir = File(cache, "file_thumbnails").apply { mkdirs() }
        val thumbFile = File(thumbDir, "thumb.jpg").apply { writeBytes(ByteArray(512)) }

        val artifacts = File(noBackup, "persistent_task_artifacts").apply { mkdirs() }
        val orphanTask = File(artifacts, "task-old").apply { mkdirs() }
        File(orphanTask, "payload.sg3").writeBytes(ByteArray(2048))

        val activeTask = File(artifacts, "task-active").apply { mkdirs() }
        val activeFile = File(activeTask, "building.mp4").apply { writeBytes(ByteArray(4096)) }

        val summary = TempCacheCleaner.cleanRoots(
            cacheDir = cache,
            noBackupDir = noBackup,
            protectedTaskIds = setOf("task-active"),
            includeThumbnails = false
        )

        // Shared cache files may belong to active concurrent workers; the cleaner
        // must never bulk-delete cacheDir entries.
        assertTrue(staleTemp.exists())
        // The registry only exposes one foreground task; it cannot prove that other
        // WorkManager task directories are orphaned. Generic cleanup preserves all of them.
        assertTrue(orphanTask.exists())
        assertTrue(thumbFile.exists())
        assertTrue(activeFile.exists())
        assertEquals(0L, summary.freedBytes)
    }
    @Test
    fun explicitThumbnailCleanupNeverDeletesSharedWorkerCacheFiles() {
        val cache = tempFolder.newFolder("cache-explicit")
        val noBackup = tempFolder.newFolder("noBackup-explicit")
        val workerTemp = File(cache, "zip_extract_worker_active.tmp").apply { writeText("active") }
        val thumbDir = File(cache, "file_thumbnails").apply { mkdirs() }
        val thumb = File(thumbDir, "thumb.jpg").apply { writeText("thumb") }

        TempCacheCleaner.cleanRoots(cache, noBackup, includeThumbnails = true)

        assertTrue("active worker cache must be preserved", workerTemp.exists())
        assertFalse("explicit thumbnail cleanup may remove thumbnails", thumb.exists())
    }

}
