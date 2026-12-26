package com.example.videostego

import androidx.work.ListenableWorker

/**
 * Dispatch boundary for durable ordinary file operations.
 *
 * PersistentFileTaskWorker remains the WorkManager lifecycle adapter (foreground
 * promotion, cancellation, retries and durable progress). This executor owns only
 * the operation routing and delegates to the existing transactional implementations
 * so their staging, rollback and recovery semantics remain unchanged.
 */
internal object FileOperationExecutor {
    fun supports(operation: String): Boolean = when (operation) {
        PersistentFileTaskWorker.OP_COPY,
        PersistentFileTaskWorker.OP_MOVE,
        PersistentFileTaskWorker.OP_DELETE,
        PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR,
        PersistentFileTaskWorker.OP_RENAME,
        PersistentFileTaskWorker.OP_RENAME_BATCH -> true
        else -> false
    }

    suspend fun execute(
        worker: PersistentFileTaskWorker,
        operation: String,
        sourcePath: String?,
        targetPath: String?
    ): ListenableWorker.Result {
        require(supports(operation)) { "不支持的普通文件操作：$operation" }
        return when (operation) {
            PersistentFileTaskWorker.OP_COPY -> worker.executeCopyFileTask(sourcePath, targetPath)
            PersistentFileTaskWorker.OP_MOVE -> worker.executeMoveFileTask(sourcePath, targetPath)
            PersistentFileTaskWorker.OP_DELETE -> worker.executeDeleteFileTask(sourcePath)
            PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR -> worker.executeDeleteEmptyDirectoryTask(sourcePath)
            PersistentFileTaskWorker.OP_RENAME -> worker.executeRenameFileTask(sourcePath, targetPath)
            PersistentFileTaskWorker.OP_RENAME_BATCH -> worker.executeBatchRenameTask(sourcePath)
            else -> error("普通文件操作分派状态不一致：$operation")
        }
    }
}
