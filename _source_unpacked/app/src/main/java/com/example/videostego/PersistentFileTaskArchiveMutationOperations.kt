package com.example.videostego



import androidx.work.ListenableWorker.Result
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_7Z
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_RAR
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_TAR
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_TAR_BZIP2
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_TAR_GZIP
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_TAR_XZ
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_ZIP
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ADDED_ENTRIES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ADD_FILES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_BEST_EFFORT_RECOVERY
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_BYTES_COPIED
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_BYTES_READ
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_COMPRESSION_LEVEL
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_CRC_CHECKS
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ENCRYPTED
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ENTRY_COUNT
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_FAILED_ENTRIES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_FAILED_ENTRY_COUNT
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_FORMAT
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_KEPT_ENTRIES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_REMOVED_ENTRIES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_REMOVE_NAMES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_RENAMED_ENTRIES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_RENAME_DIRECTORY
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_RENAME_NEW
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_RENAME_OLD
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_RESULT
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_SECRET
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_SELECTED_NAMES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_SOURCES
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_SPLIT_SIZE
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_VOLUME_COUNT
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ZIP_CHARSET
import com.example.videostego.PersistentFileTaskWorker.Companion.OP_ARCHIVE_EDIT_ZIP

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CancellationException
import com.example.videostego.archive.RarIntegrityTester
import com.example.videostego.archive.SevenZipIntegrityTester
import com.example.videostego.archive.TarIntegrityTester
import com.example.videostego.archive.Zip4jArchiveReader
import com.example.videostego.archive.Zip4jArchiveCreator
import com.example.videostego.archive.TarArchiveExtractor
import com.example.videostego.archive.SevenZipArchiveExtractor
import com.example.videostego.archive.SevenZipArchiveCreator
import com.example.videostego.archive.Zip4jArchiveEditor
import com.example.videostego.archive.ZipArchiveEditor
import com.example.videostego.archive.SevenZipArchiveEditor
import com.example.videostego.archive.RarArchiveExtractor
import java.nio.file.Files



/** WorkManager adapter for ordinary file operations and legacy archive requests. New archive create/extract batches are dispatched to ArchiveTaskForegroundService. */

/** Archive operation handlers extracted from the WorkManager adapter. */
internal suspend fun PersistentFileTaskWorker.executeArchiveExtractZipTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val source = safeInput(sourcePath) ?: return@withContext taskFailure("ZIP 文件不存在或路径不安全")
                    if (!source.isFile) return@withContext taskFailure("ZIP 解压源必须是文件")
                    val destination = safeTarget(targetPath) ?: return@withContext taskFailure("ZIP 解压目标已存在或路径不安全")
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    val selected = inputData.getStringArray(KEY_SELECTED_NAMES)?.toSet()
                    try {
                        publishIndeterminateProgress("正在解压 ZIP")
                        val result = runWithCallbackProgress {
                            com.example.videostego.archive.ArchiveStorageBridge.extractToDirectory(
                                context = applicationContext,
                                source = StorageRef.Path(source),
                                stagingDirectory = (applicationContext.externalCacheDir ?: applicationContext.cacheDir),
                                destination = destination,
                                password = secret,
                                selectedNames = selected,
                                bestEffortZipRecovery = inputData.getBoolean(KEY_BEST_EFFORT_RECOVERY, false),
                                zipCharsetName = inputData.getString(KEY_ZIP_CHARSET) ?: "AUTO",
                                bufferSize = configuredArchiveBufferSize(applicationContext),
                                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                                onStageProgress = { done, total ->
                                    if (total != null && total > 0L) {
                                        val pct = ((done.coerceAtMost(total).toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct.coerceAtLeast(if (done > 0L) 1 else 0), "读取源文件 · ${formatSize(done)}", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "读取源文件 · ${formatSize(done)}", indeterminate = true)
                                    }
                                },
                                onProgress = { percent, bytes, name ->
                                    offerCallbackProgress(percent.coerceIn(0, 100), "正在解压：$name · ${formatSize(bytes)}", indeterminate = percent <= 0)
                                }
                            )
                        }
                        publishProgress(100L, 100L, "ZIP 解压完成")
                        Result.success(workDataOf(
                            KEY_RESULT to destination.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.bytesWritten,
                            KEY_FAILED_ENTRIES to result.failedEntries.take(80).toTypedArray(),
                            KEY_FAILED_ENTRY_COUNT to result.failedEntries.size
                        ))
                    } finally {
                        secret?.fill('\u0000')
                    }
                
    }

internal suspend fun PersistentFileTaskWorker.executeArchiveEditTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val archive = safeInput(sourcePath) ?: return@withContext taskFailure("待编辑压缩包不存在或路径不安全")
                    if (!archive.isFile) return@withContext taskFailure("内部编辑只支持压缩包文件")
                    val addPaths = inputData.getStringArray(KEY_ADD_FILES)?.toList().orEmpty()
                    val addFiles = addPaths.map { path ->
                        safeInput(path) ?: return@withContext taskFailure("待添加文件不存在或路径不安全：${File(path).name}")
                    }
                    val removeNames = inputData.getStringArray(KEY_REMOVE_NAMES)?.toSet().orEmpty()
                    val oldName = inputData.getString(KEY_RENAME_OLD)
                    val newName = inputData.getString(KEY_RENAME_NEW)
                    val renameDirectory = inputData.getBoolean(KEY_RENAME_DIRECTORY, false)
                    if (removeNames.isEmpty() && oldName == null && addFiles.isEmpty()) return@withContext taskFailure("没有指定压缩包内部编辑操作")
                    if (removeNames.isNotEmpty() && oldName != null || addFiles.isNotEmpty() && (removeNames.isNotEmpty() || oldName != null)) {
                        return@withContext taskFailure("删除、重命名和添加操作必须分开执行")
                    }
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    try {
                        var keptEntries = 0
                        var removedEntries = 0
                        var renamedEntries = 0
                        var addedEntries = 0
                        var bytesCopied = 0L
                        if (operation == OP_ARCHIVE_EDIT_ZIP) {
                            val rename = if (oldName != null && newName != null) ZipArchiveEditor.Rename(oldName, newName, renameDirectory) else null
                            val result = runWithCallbackProgress {
                                Zip4jArchiveEditor.rewrite(archive, secret, removeNames, rename, addFiles) { current, total, name ->
                                    if (isStopped) throw InterruptedException("ZIP 内部编辑已取消")
                                    if (total > 0) {
                                        val pct = ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct, "ZIP 条目 $current / $total · $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "ZIP 条目 $current · $name", indeterminate = true)
                                    }
                                }
                            }
                            keptEntries = result.keptEntries
                            removedEntries = result.removedEntries
                            renamedEntries = result.renamedEntries
                            addedEntries = result.addedEntries
                            bytesCopied = result.bytesCopied
                        } else {
                            val rename = if (oldName != null && newName != null) SevenZipArchiveEditor.Rename(oldName, newName, renameDirectory) else null
                            val result = runWithCallbackProgress {
                                SevenZipArchiveEditor.rewrite(archive, secret, removeNames, rename, addFiles) { current, total, name ->
                                    if (isStopped) throw InterruptedException("7Z 内部编辑已取消")
                                    if (total > 0) {
                                        val pct = ((current.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct, "7Z 条目 $current / $total · $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "7Z 条目 $current · $name", indeterminate = true)
                                    }
                                }
                            }
                            keptEntries = result.keptEntries
                            removedEntries = result.removedEntries
                            renamedEntries = result.renamedEntries
                            addedEntries = result.addedEntries
                            bytesCopied = result.bytesCopied
                        }
                        Result.success(workDataOf(
                            KEY_RESULT to "edited",
                            KEY_KEPT_ENTRIES to keptEntries,
                            KEY_REMOVED_ENTRIES to removedEntries,
                            KEY_RENAMED_ENTRIES to renamedEntries,
                            KEY_ADDED_ENTRIES to addedEntries,
                            KEY_BYTES_COPIED to bytesCopied
                        ))
                    } finally {
                        secret?.fill('\u0000')
                    }
                
    }
