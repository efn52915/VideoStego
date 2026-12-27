package com.example.videostego

import android.content.Context
import java.io.File

/**
 * 统一的临时文件与孤立任务缓存清理器：
 * 在任务正常结束、取消及应用启动时清理残留的暂存输入、分块产物与 .tmp/.part 文件，
 * 并严格保护当前正在运行或等待恢复的活跃任务目录。
 */
internal object TempCacheCleaner {
    data class CleanupSummary(val deletedFiles: Int, val freedBytes: Long)

    fun cleanStaleOrphaned(
        context: Context,
        protectedTaskIds: Set<String> = emptySet(),
        includeThumbnails: Boolean = false
    ): CleanupSummary {
        val activeIds = HashSet(protectedTaskIds)
        runCatching {
            ForegroundTaskRegistry.active(context)?.taskId?.takeIf { it.isNotBlank() }?.let(activeIds::add)
        }
        return cleanRoots(
            cacheDir = context.cacheDir,
            noBackupDir = context.noBackupFilesDir,
            protectedTaskIds = activeIds,
            includeThumbnails = includeThumbnails
        )
    }

    internal fun cleanRoots(
        cacheDir: File?,
        noBackupDir: File?,
        protectedTaskIds: Set<String> = emptySet(),
        includeThumbnails: Boolean = false
    ): CleanupSummary {
        var deleted = 0
        var freed = 0L

        // cacheDir is shared by concurrent Workers and foreground operations. Never
        // recursively clear it here: task-owned *.pending / extraction staging files
        // may be actively written. Only the dedicated thumbnail cache is eligible for
        // optional user-requested cleanup; ordinary stale temp files use their own
        // allow-listed age-based cleanup (AtomicFileCommit).
        if (includeThumbnails && cacheDir != null) {
            val thumbnails = File(cacheDir, "file_thumbnails")
            if (thumbnails.isDirectory) {
                val (c, b) = deleteRecursivelyCounting(thumbnails)
                deleted += c
                freed += b
            }
        }

        // noBackupFilesDir contains WorkManager-owned task inputs, extraction checkpoints,
        // and recovery artifacts. ForegroundTaskRegistry exposes only one foreground task,
        // not every enqueued/running/recoverable WorkManager task. Therefore this generic
        // cleaner cannot safely infer that an unregistered directory is orphaned. Preserve
        // all persistent task containers here; task-specific owners must clean their own data.


        return CleanupSummary(deleted, freed)
    }

    fun measureTempBytes(context: Context): Long {
        var total = 0L
        fun sum(file: File?) {
            if (file == null) return
            val attrs = try {
                java.nio.file.Files.readAttributes(
                    file.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            } catch (_: Exception) { return }
            if (attrs.isSymbolicLink) return
            if (attrs.isRegularFile) {
                total += attrs.size().coerceAtLeast(0L)
            } else if (attrs.isDirectory) {
                try {
                    java.nio.file.Files.newDirectoryStream(file.toPath()).use { children ->
                        for (child in children) sum(child.toFile())
                    }
                } catch (_: Exception) { }
            }
        }
        sum(context.cacheDir)
        context.noBackupFilesDir?.let { nb ->
            sum(File(nb, "persistent_task_artifacts"))
            sum(File(nb, "persistent_task_inputs"))
            sum(File(nb, "persistent_task_extractions"))
        }
        return total
    }

    private fun deleteRecursivelyCounting(target: File): Pair<Int, Long> {
        val path = target.toPath()
        val attributes = try {
            java.nio.file.Files.readAttributes(
                path,
                java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
        } catch (_: java.nio.file.NoSuchFileException) {
            return 0 to 0L
        } catch (_: Exception) {
            return 0 to 0L
        }
        var count = 0
        var bytes = 0L
        // A symlink is deleted as a link; never recurse into its destination.
        if (attributes.isDirectory && !attributes.isSymbolicLink) {
            try {
                java.nio.file.Files.newDirectoryStream(path).use { children ->
                    for (child in children) {
                        val (c, b) = deleteRecursivelyCounting(child.toFile())
                        count += c
                        bytes += b
                    }
                }
            } catch (_: Exception) {
                return count to bytes
            }
        }
        val len = if (attributes.isRegularFile) attributes.size().coerceAtLeast(0L) else 0L
        if (try { java.nio.file.Files.deleteIfExists(path) } catch (_: Exception) { false }) {
            count += 1
            bytes += len
        }
        return count to bytes
    }
}
