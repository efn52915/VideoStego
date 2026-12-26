package com.example.videostego

import androidx.work.ListenableWorker
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Small read-only operations kept separate from the WorkManager lifecycle adapter. */
internal suspend fun PersistentFileTaskWorker.executeSha256Task(sourcePath: String?): ListenableWorker.Result =
    withContext(Dispatchers.IO) {
        val source = safeInput(sourcePath) ?: return@withContext taskFailure("文件任务路径无效或不可访问")
        if (!source.isFile) return@withContext taskFailure("SHA-256 仅支持普通文件")

        val digest = sha256(source) { bytes ->
            if (bytes == source.length() || bytes % PersistentFileTaskWorker.PROGRESS_INTERVAL_BYTES < 1024L * 1024L) {
                publishProgress(bytes, source.length(), "正在计算 SHA-256")
            }
        }
        ListenableWorker.Result.success(workDataOf(PersistentFileTaskWorker.KEY_RESULT to digest))
    }

internal suspend fun PersistentFileTaskWorker.executeSizeTask(sourcePath: String?): ListenableWorker.Result =
    withContext(Dispatchers.IO) {
        val source = safeInput(sourcePath) ?: return@withContext taskFailure("统计大小的源路径无效或不可访问")
        publishIndeterminateProgress("正在统计：${source.name}")
        val size = when {
            source.isDirectory -> measureBytes(source) { nodes, bytes, name ->
                publishIndeterminateProgress("正在统计：已扫描 $nodes 项 · ${formatSize(bytes)} · $name")
            }
            source.isFile -> {
                val length = source.length().coerceAtLeast(0L)
                publishProgress(100L, 100L, "已统计：${source.name} · ${formatSize(length)}")
                length
            }
            else -> return@withContext taskFailure("不支持统计的文件类型")
        }
        publishProgress(100L, 100L, "统计完成：${formatSize(size)}")
        ListenableWorker.Result.success(
            workDataOf(
                PersistentFileTaskWorker.KEY_RESULT to size.toString(),
                PersistentFileTaskWorker.KEY_SIZE to size
            )
        )
    }
