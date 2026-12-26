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
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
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
internal suspend fun PersistentFileTaskWorker.executeArchiveTestTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val source = safeInput(sourcePath) ?: return@withContext taskFailure("归档文件不存在或路径不安全")
                    if (!source.isFile) return@withContext taskFailure("完整性测试只支持归档文件")
                    val format = inputData.getString(KEY_FORMAT) ?: return@withContext taskFailure("缺少归档格式")
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    val resultText: String
                    val entryCount: Int
                    val bytesRead: Long
                    val crcChecks: Int
                    try {
                    when (format) {
                        FORMAT_ZIP -> {
                            val result = runWithCallbackProgress {
                                Zip4jArchiveReader.test(source, secret) { count, total, bytes, name ->
                                    if (isStopped) throw InterruptedException("ZIP 完整性测试已取消")
                                    if (total > 0) {
                                        val pct = ((count.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct, "ZIP 条目 $count / $total · ${formatSize(bytes)} · $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "ZIP 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                    }
                                }
                            }
                            entryCount = result.entryCount
                            bytesRead = result.bytesRead
                            crcChecks = -1
                            resultText = "所有条目均已完整读取，Zip4j 已完成 CRC/认证检查。"
                        }
                        FORMAT_RAR -> {
                            val result = runWithCallbackProgress {
                                RarIntegrityTester.test(source, secret ?: CharArray(0)) { count, total, bytes, name ->
                                    if (isStopped) throw InterruptedException("RAR 完整性测试已取消")
                                    if (total > 0) {
                                        val pct = ((count.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct, "RAR 条目 $count / $total · ${formatSize(bytes)} · $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "RAR 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                    }
                                }
                            }
                            entryCount = result.entryCount
                            bytesRead = result.bytesRead
                            crcChecks = -1
                            resultText = "所有 RAR 条目均已完整读取。"
                        }
                        FORMAT_7Z -> {
                            val result = runWithCallbackProgress {
                                SevenZipIntegrityTester.test(source, secret ?: CharArray(0)) { count, total, bytes, name ->
                                    if (isStopped) throw InterruptedException("7Z 完整性测试已取消")
                                    if (total > 0) {
                                        val pct = ((count.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                        offerCallbackProgress(pct, "7Z 条目 $count / $total · ${formatSize(bytes)} · $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "7Z 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                    }
                                }
                            }
                            entryCount = result.entryCount
                            bytesRead = result.bytesRead
                            crcChecks = result.crcChecks
                            resultText = "所有 7Z 条目均已完整读取。"
                        }
                        FORMAT_TAR -> {
                            val result = runWithCallbackProgress {
                                TarIntegrityTester.test(source, onProgress = { count, bytes, name ->
                                    if (isStopped) throw InterruptedException("TAR 完整性测试已取消")
                                    offerCallbackProgress(0, "TAR 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                })
                            }
                            entryCount = result.entryCount
                            bytesRead = result.bytesRead
                            crcChecks = -1
                            resultText = "所有 TAR 条目均已读取，外层压缩流已消费至末尾。"
                        }
                        else -> return@withContext taskFailure("不支持的归档完整性测试格式")
                    }
                    Result.success(workDataOf(
                        KEY_RESULT to resultText,
                        KEY_ENTRY_COUNT to entryCount,
                        KEY_BYTES_READ to bytesRead,
                        KEY_CRC_CHECKS to crcChecks
                    ))
                    } finally {
                        secret?.fill('\u0000')
                    }
                
    }

internal suspend fun PersistentFileTaskWorker.executeArchiveExtractTarTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val source = safeInput(sourcePath) ?: return@withContext taskFailure("TAR 文件不存在或路径不安全")
                    val destination = safeTarget(targetPath) ?: return@withContext taskFailure("TAR 解压目标已存在或路径不安全")
                    val selected = inputData.getStringArray(KEY_SELECTED_NAMES)?.toSet()
                    try {
                        publishIndeterminateProgress("正在解压 TAR")
                        val result = runWithCallbackProgress {
                            com.example.videostego.archive.ArchiveStorageBridge.extractToDirectory(
                                context = applicationContext,
                                source = StorageRef.Path(source),
                                stagingDirectory = (applicationContext.externalCacheDir ?: applicationContext.cacheDir),
                                destination = destination,
                                selectedNames = selected,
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
                                onProgress = { count, bytes, name ->
                                    offerCallbackProgress(0, "TAR 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                }
                            )
                        }
                        publishProgress(100L, 100L, "TAR 解压完成")
                        Result.success(workDataOf(
                            KEY_RESULT to destination.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.bytesWritten
                        ))
                    } catch (error: InterruptedException) {
                        throw error
                    }
                
    }


/** Compatibility path for persisted legacy extraction requests. */
internal suspend fun PersistentFileTaskWorker.executeArchiveExtractLegacyTask(
    operation: String, sourcePath: String?, targetPath: String?
): Result = withContext(Dispatchers.IO) {
    try {
        val outcome = ArchiveTaskExecutor.executeCancellable(
            context = applicationContext,
            input = inputData,
            isCancelled = { isStopped || Thread.currentThread().isInterrupted },
            onProgress = { percent, detail, completed, total ->
                offerCallbackProgress(
                    percent.coerceIn(0, 100), detail,
                    indeterminate = total <= 0L
                )
            }
        )
        Result.success(workDataOf(
            KEY_RESULT to outcome.outputPath,
            KEY_ENTRY_COUNT to outcome.entryCount,
            KEY_BYTES_READ to outcome.bytes,
            KEY_FAILED_ENTRIES to outcome.failedEntries.take(80).toTypedArray(),
            KEY_FAILED_ENTRY_COUNT to outcome.failedEntries.size
        ))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: InterruptedException) {
        throw error
    } catch (error: Throwable) {
        taskFailure(error.message ?: "归档解压失败")
    }
}
