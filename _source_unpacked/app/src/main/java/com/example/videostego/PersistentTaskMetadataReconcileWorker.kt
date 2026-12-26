package com.example.videostego

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Coordinates persistent task inputs with WorkManager's durable state. It never infers
 * a missing WorkInfo from a failed query, and it only reclaims artifacts whose owner UUID
 * and original input record prove the exact path. Unknown/legacy timestamps are retained.
 */
internal class PersistentTaskMetadataReconcileWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val records = PersistentTaskMetadataStore.records(applicationContext)
        var removed = 0
        var retained = 0
        var artifactsCleaned = 0
        val cutoff = System.currentTimeMillis() - RETENTION_MILLIS
        val workManager = WorkManager.getInstance(applicationContext)

        for ((id, createdAt) in records) {
            if (isStopped) return@withContext Result.retry()

            // A failed/timeout WorkManager query is UNKNOWN, not NOT_FOUND. Treating
            // exceptions as null could erase live retry inputs after the retention window.
            val query = try {
                QueryResult.Known(workManager.getWorkInfoById(id).get(WORK_INFO_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withContext Result.retry()
            } catch (_: Exception) {
                QueryResult.Unknown
            }
            if (query === QueryResult.Unknown) {
                retained++
                continue
            }

            val info = (query as QueryResult.Known).info
            val data = try {
                PersistentTaskMetadataStore.get(applicationContext, id)
            } catch (error: IOException) {
                // Corrupt input is not equivalent to an empty task. Retain its metadata
                // and every task-owned artifact for diagnosis instead of guessing ownership.
                retained++
                DiagnosticCenter.record(
                    applicationContext, "任务恢复", "任务输入元数据损坏，跳过自动清理",
                    "taskId=$id; error=${error.message ?: error.javaClass.simpleName}", error, "ERROR"
                )
                continue
            }
            val operation = data.getString(PersistentFileTaskWorker.KEY_OPERATION)
            // Every registered task must carry an operation. Corrupt or incomplete legacy
            // records cannot prove artifact ownership, so retain them for diagnosis.
            if (operation.isNullOrBlank()) {
                retained++
                continue
            }
            val isTerminal = info?.state?.isFinished == true
            val isPrunedAndExpired = info == null && createdAt != null && createdAt < cutoff

            // A detached delete tree is already past the irreversible boundary. If its
            // owner task is terminal (or pruned and expired), finish deleting that exact
            // UUID-scoped trash path. Never restore a partially deleted tree.
            if ((isTerminal || isPrunedAndExpired) && operation == PersistentFileTaskWorker.OP_DELETE) {
                val sourcePath = data.getString(PersistentFileTaskWorker.KEY_SOURCE)
                if (sourcePath.isNullOrBlank()) {
                    retained++
                    continue
                }
                val cleaned = try {
                    cleanupDeleteTrash(id, sourcePath)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!cleaned) {
                    retained++
                    continue
                }
                artifactsCleaned++
            }

            // Batch-rename manifests are retained while task history/retry is visible.
            // After WorkManager has pruned the request and the retention period elapsed,
            // remove only manifests whose filesystem state is unambiguous and has no
            // remaining .tmp staging files. Cycles and mixed states remain recoverable.
            if (isPrunedAndExpired && operation == PersistentFileTaskWorker.OP_RENAME_BATCH) {
                val manifestPath = data.getString(PersistentFileTaskWorker.KEY_SOURCE)
                if (!PersistentBatchRenameStore.cleanupSettledOrphan(applicationContext, manifestPath)) {
                    retained++
                    continue
                }
                artifactsCleaned++
            }

            if (isPrunedAndExpired) {
                if (PersistentTaskMetadataStore.remove(applicationContext, id)) removed++ else retained++
            } else {
                retained++
            }
        }

        Result.success(workDataOf(
            "removed_metadata" to removed,
            "retained_metadata" to retained,
            "cleaned_task_artifacts" to artifactsCleaned
        ))
    }

    private suspend fun cleanupDeleteTrash(id: UUID, rawSourcePath: String): Boolean {
        if (rawSourcePath.isBlank() || !File(rawSourcePath).isAbsolute) return false
        val source = File(rawSourcePath).absoluteFile
        val parent = source.parentFile ?: return false
        if (!parent.exists()) return true
        if (!parent.isDirectory || Files.isSymbolicLink(parent.toPath())) return false
        val canonicalParent = parent.canonicalFile
        if (canonicalParent.path != parent.absoluteFile.path) return false

        val trash = File(parent, ".fm-$id.deleting")
        if (!trash.exists() && !Files.isSymbolicLink(trash.toPath())) return true
        if (trash.parentFile?.canonicalFile != canonicalParent ||
            Files.isSymbolicLink(parent.toPath())) return false

        // The orphan cleaner can outlive WorkManager's normal execution window when a
        // large detached directory must be removed, so promote it to a dataSync FGS.
        setForeground(createForegroundInfo())
        if (Files.isSymbolicLink(trash.toPath())) {
            return trash.delete() || (!trash.exists() && !Files.isSymbolicLink(trash.toPath()))
        }
        Files.walkFileTree(trash.toPath(), object : SimpleFileVisitor<java.nio.file.Path>() {
            private fun checkActive() {
                if (isStopped) throw IOException("任务清理已停止，后续启动将继续处理")
            }

            override fun preVisitDirectory(dir: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                if (Files.isSymbolicLink(dir)) {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: java.nio.file.Path, exc: IOException): FileVisitResult {
                throw exc
            }

            override fun postVisitDirectory(dir: java.nio.file.Path, exc: IOException?): FileVisitResult {
                checkActive()
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        return !trash.exists() && !Files.isSymbolicLink(trash.toPath())
    }

    private fun createForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            applicationContext.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "文件事务恢复", NotificationManager.IMPORTANCE_LOW)
                )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_filemanager)
            .setContentTitle("正在恢复文件删除事务")
            .setContentText("正在安全清理已移入暂存区的文件")
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private sealed interface QueryResult {
        data class Known(val info: androidx.work.WorkInfo?) : QueryResult
        object Unknown : QueryResult
    }

    companion object {
        private const val UNIQUE_NAME = "persistent-task-metadata-reconcile-periodic"
        private const val RETENTION_MILLIS = 7L * 24L * 60L * 60L * 1000L
        private const val WORK_INFO_QUERY_TIMEOUT_SECONDS = 5L
        private const val CHANNEL_ID = "persistent_task_recovery"
        private const val NOTIFICATION_ID = 73108

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<PersistentTaskMetadataReconcileWorker>(1, TimeUnit.DAYS)
                .setInitialDelay(30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }
    }
}
