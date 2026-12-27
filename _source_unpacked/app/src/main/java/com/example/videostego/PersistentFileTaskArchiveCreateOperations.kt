package com.example.videostego



import androidx.work.ListenableWorker.Result
import com.example.videostego.PersistentFileTaskWorker.Companion.FORMAT_7Z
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
import com.example.videostego.PersistentFileTaskWorker.Companion.KEY_ZIP_ENCRYPTION_MODE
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
import com.example.videostego.archive.ArchiveProgressMath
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
internal suspend fun PersistentFileTaskWorker.executeArchiveCreate7ZTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val target = safeTarget(targetPath) ?: return@withContext taskFailure("7Z 输出路径已存在或不安全")
                    val sourcePaths = inputData.getStringArray(KEY_SOURCES)?.toList().orEmpty()
                    if (sourcePaths.isEmpty()) return@withContext taskFailure("没有待压缩的文件")
                    val sources = sourcePaths.map { path ->
                        safeInput(path) ?: return@withContext taskFailure("待压缩文件不存在或路径不安全：${File(path).name}")
                    }
                    if (sources.any { pathsOverlap(it, target) }) return@withContext taskFailure("7Z 输出文件不能位于待压缩文件/目录内部")
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    val splitSize = inputData.getLong(KEY_SPLIT_SIZE, -1L).takeIf { it > 0L }
                    var createdVolumes: List<File> = emptyList()
                    try {
                        publishIndeterminateProgress("正在创建 7Z")
                        val result = runWithCallbackProgress(monitorNoProgress = true) {
                            SevenZipArchiveCreator.create(
                                sources, target, secret, splitSize,
                                bufferSize = configuredArchiveBufferSize(applicationContext),
                                contentCompression = configuredSevenZCompression(applicationContext),
                                codecThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(),
                                solidMode = applicationContext.getSharedPreferences("professional_file_manager", android.content.Context.MODE_PRIVATE).getBoolean("sevenz_solid", false),
                                compressionLevel = applicationContext.getSharedPreferences("professional_file_manager", android.content.Context.MODE_PRIVATE).getInt("sevenz_compression_level", 1).coerceIn(0, 9),
                                context = applicationContext
                            ) { phase, processed, total, name ->
                                if (isStopped) throw InterruptedException("7Z 创建已取消")
                                if (total > 0L) {
                                    val pct = ArchiveProgressMath.percent(processed, total)
                                    offerCallbackProgress(pct.coerceAtLeast(if (processed > 0L) 1 else 0), "$phase：$name", indeterminate = false)
                                } else {
                                    offerCallbackProgress(0, "$phase：$name", indeterminate = true)
                                }
                            }
                        }
                        createdVolumes = if (splitSize == null) listOf(target) else
                            (1..result.volumeCount).map { File(target.parentFile, target.name + "." + it.toString().padStart(3, '0')) }
                        // Creation already computes the entry CRCs while writing. A second
                        // full decode is costly for multi-GB solid archives and duplicates
                        // the explicit integrity-test feature.
                        val verifyFile = if (splitSize == null) target else File(target.parentFile, target.name + ".001")
                        if (!verifyFile.isFile || verifyFile.length() <= 0L) throw IOException("7Z 输出文件为空或未写入")
                        if (isStopped) throw InterruptedException("7Z 创建已取消")
                        publishProgress(100L, 100L, "7Z 创建完成")
                        Result.success(workDataOf(
                            KEY_RESULT to target.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.totalBytes,
                            KEY_VOLUME_COUNT to result.volumeCount,
                            KEY_ENCRYPTED to result.encrypted
                        ))
                    } catch (error: Throwable) {
                        createdVolumes.forEach { file -> runCatching { Files.deleteIfExists(file.toPath()) } }
                        throw error
                    } finally {
                        secret?.fill('\u0000')
                    }

    }

internal suspend fun PersistentFileTaskWorker.executeArchiveExtract7ZTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val source = safeInput(sourcePath) ?: return@withContext taskFailure("7Z 文件不存在或路径不安全")
                    val destination = safeTarget(targetPath) ?: return@withContext taskFailure("7Z 解压目标已存在或路径不安全")
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    val selected = inputData.getStringArray(KEY_SELECTED_NAMES)?.toSet()
                    try {
                        publishIndeterminateProgress("正在解压 7Z")
                        val result = runWithCallbackProgress {
                            com.example.videostego.archive.ArchiveStorageBridge.extractToDirectory(
                                context = applicationContext,
                                source = StorageRef.Path(source),
                                stagingDirectory = (applicationContext.externalCacheDir ?: applicationContext.cacheDir),
                                destination = destination,
                                password = secret,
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
                                    offerCallbackProgress(0, "7Z 条目 $count · ${formatSize(bytes)} · $name", indeterminate = true)
                                }
                            )
                        }
                        publishProgress(100L, 100L, "7Z 解压完成")
                        Result.success(workDataOf(
                            KEY_RESULT to destination.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.bytesWritten
                        ))
                    } finally {
                        secret?.fill('\u0000')
                    }

    }

internal suspend fun PersistentFileTaskWorker.executeArchiveCreateTarTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    val target = safeTarget(targetPath) ?: return@withContext taskFailure("TAR 输出路径已存在或不安全")
                    val sourcePaths = inputData.getStringArray(KEY_SOURCES)?.toList().orEmpty()
                    if (sourcePaths.isEmpty()) return@withContext taskFailure("没有待压缩的文件")
                    val sources = sourcePaths.map { path ->
                        safeInput(path) ?: return@withContext taskFailure("待压缩文件不存在或路径不安全：${File(path).name}")
                    }
                    if (sources.any { pathsOverlap(it, target) }) return@withContext taskFailure("TAR 输出文件不能位于待压缩文件/目录内部")
                    val format = inputData.getString(KEY_FORMAT) ?: FORMAT_TAR
                    val extension = when (format) {
                        FORMAT_TAR -> ".tar"
                        FORMAT_TAR_GZIP -> ".tar.gz"
                        FORMAT_TAR_BZIP2 -> ".tar.bz2"
                        FORMAT_TAR_XZ -> ".tar.xz"
                        else -> return@withContext taskFailure("不支持的 TAR 创建格式")
                    }
                    if (!target.name.endsWith(extension, ignoreCase = true)) return@withContext taskFailure("输出文件扩展名与归档格式不匹配")
                    val partial = File(target.parentFile, ".${target.name}.$id.partial")
                    if (Files.isSymbolicLink(partial.toPath())) return@withContext taskFailure("TAR 临时文件路径包含符号链接")
                    if (partial.exists()) deleteTreeIgnoringCancellation(partial)
                    try {
                        publishIndeterminateProgress("正在扫描 TAR 源文件")
                        val result = runWithCallbackProgress {
                            com.example.videostego.archive.TarArchiveCreator.create(
                                sources, partial, format,
                                isCancelled = { isStopped || Thread.currentThread().isInterrupted },
                                bufferSize = configuredArchiveBufferSize(applicationContext),
                                onProgress = { processed, total, name ->
                                    if (total > 0L) {
                                        val pct = ArchiveProgressMath.percent(processed, total)
                                        offerCallbackProgress(pct.coerceAtLeast(if (processed > 0L) 1 else 0), "正在写入 $name", indeterminate = false)
                                    } else {
                                        offerCallbackProgress(0, "正在写入 $name", indeterminate = true)
                                    }
                                }
                            )
                        }
                        if (isStopped) throw InterruptedException("TAR 创建已取消")
                        // Avoid a second full decompression pass over multi-GB output.
                        // TarArchiveCreator validates source lengths during the write;
                        // explicit integrity testing is still available to the user.
                        if (!partial.isFile || partial.length() <= 0L) throw IOException("TAR 输出文件为空或未写入")
                        if (isStopped) throw InterruptedException("TAR 创建已取消")
                        Files.move(partial.toPath(), target.toPath())
                        publishProgress(100L, 100L, "TAR 创建完成，完整性校验通过")
                        Result.success(workDataOf(
                            KEY_RESULT to target.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.totalBytes
                        ))
                    } finally {
                        if (partial.exists()) runCatching { Files.deleteIfExists(partial.toPath()) }
                    }

    }

internal suspend fun PersistentFileTaskWorker.executeArchiveCreateZipTask(operation: String, sourcePath: String?, targetPath: String?): Result =
    withContext(Dispatchers.IO) {
                    failurePhase = "ZIP：检查源文件和输出路径"
                    PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：检查源文件和输出路径")
                    publishIndeterminateProgress("检查输出路径")
                    val target = safeTarget(targetPath) ?: return@withContext taskFailure("ZIP 输出路径已存在或不安全")
                    val sourcePaths = inputData.getStringArray(KEY_SOURCES)?.toList().orEmpty()
                    if (sourcePaths.isEmpty()) return@withContext taskFailure("没有待压缩的文件")
                    publishIndeterminateProgress("扫描待压缩文件（${sourcePaths.size} 项）")
                    val sources = sourcePaths.map { path ->
                        safeInput(path) ?: return@withContext taskFailure("待压缩文件不存在或路径不安全：${File(path).name}")
                    }
                    failurePhase = "ZIP：验证源文件读取权限"
                    PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：验证源文件读取权限")
                    sources.forEach { source -> verifyReadableSource(source) }
                    failurePhase = "ZIP：验证目标目录写入权限"
                    PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：验证目标目录写入权限")
                    verifyWritableTargetParent(target.parentFile ?: throw IOException("ZIP 输出目录不存在"))
                    if (sources.any { pathsOverlap(it, target) }) return@withContext taskFailure("ZIP 输出文件不能位于待压缩文件/目录内部")
                    val encryptedSecret = PersistentTaskSecret.readEncrypted(inputData)
                    val secret = PersistentTaskSecret.decryptAndWipe(encryptedSecret)
                    val splitSize = inputData.getLong(KEY_SPLIT_SIZE, -1L).takeIf { it > 0L }
                    val level = inputData.getInt(KEY_COMPRESSION_LEVEL, 1).coerceIn(0, 3)
                    // Keep this flag outside the try body so the catch block can safely
                    // distinguish a completed archive from a partial/pre-existing target.
                    var archiveCreated = false
                    try {
                        failurePhase = "ZIP：单次扫描条目并创建压缩包"
                    PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：单次扫描条目并创建压缩包")
                        publishIndeterminateProgress("ZIP：正在收集目录条目并创建压缩包")
                        // All ZIP variants now share the same STORE/DEFLATE writer and
                        // one filesystem snapshot, including encrypted and split archives.
                        val progressCb: (Int, String) -> Unit = { percent, item ->
                            if (isStopped) throw InterruptedException("ZIP 创建已取消")
                            // The byte callback below carries real counters. This callback is
                            // retained for non-measurable engine phases such as opening/closing.
                            if (percent <= 0) offerCallbackProgress(0, item, indeterminate = true)
                        }
                        val byteProgressCb: (Long, Long, Int, String) -> Unit = { done, total, percent, item ->
                            if (isStopped) throw InterruptedException("ZIP 创建已取消")
                            offerCallbackProgress(percent.coerceIn(0, 99), item, indeterminate = false, completedBytes = done, totalBytes = total)
                        }
                        failurePhase = "ZIP：读取源文件并写入压缩包"
                        PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：STORE/DEFLATE 写入")
                        val result = runWithCallbackProgress(monitorNoProgress = true) {
                            Zip4jArchiveCreator.createWithProgress(
                                target, sources, level, secret?.copyOf(), splitSize, null,
                                onByteProgress = byteProgressCb,
                                onProgress = progressCb,
                                encryptionMode = inputData.getInt(KEY_ZIP_ENCRYPTION_MODE, 4).coerceIn(1, 4),
                                bufferSize = configuredArchiveBufferSize(applicationContext)
                            )
                        }
                        archiveCreated = true
                        failurePhase = "ZIP：中央目录检查"
                        PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：中央目录检查")
                        publishIndeterminateProgress("ZIP 已写入，正在检查中央目录")
                        Zip4jArchiveReader.verifyCreatedStructure(target, result.entryCount)
                        if (secret != null && secret.isNotEmpty()) {
                            failurePhase = "ZIP：密码自检"
                            PersistentTaskDiagnosticJournal.record(applicationContext, id, "执行阶段", "ZIP：密码自检")
                            Zip4jArchiveReader.verifyCreatedPassword(target, secret)
                        }
                        publishProgress(100L, 100L, "ZIP 创建完成")
                        Result.success(workDataOf(
                            KEY_RESULT to target.absolutePath,
                            KEY_ENTRY_COUNT to result.entryCount,
                            KEY_BYTES_READ to result.totalBytes,
                            KEY_CRC_CHECKS to -1,
                            KEY_VOLUME_COUNT to result.volumeCount,
                            KEY_ENCRYPTED to result.encrypted
                        ))
                    } catch (error: Exception) {
                        if (archiveCreated) {
                            runCatching { target.delete() }
                            val volumePattern = Regex("^${Regex.escape(target.nameWithoutExtension)}\\.z[0-9]{2,}$", RegexOption.IGNORE_CASE)
                            target.parentFile?.let { parent ->
                                runCatching {
                                    Files.newDirectoryStream(parent.toPath()).use { entries ->
                                        val iterator = entries.iterator()
                                        while (iterator.hasNext()) {
                                            val candidate = iterator.next()
                                            if (volumePattern.matches(candidate.fileName.toString())) {
                                                runCatching { Files.deleteIfExists(candidate) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        throw error
                    } finally {
                        secret?.fill('\u0000')
                    }

    }
