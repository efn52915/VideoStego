package com.example.videostego

import java.util.UUID

/** Pure policy for rebuilding the visible batch from durable WorkManager records. */
internal object PersistentFileTaskReconnectPolicy {
    enum class State { RUNNING, ENQUEUED, BLOCKED, SUCCEEDED, FAILED, CANCELLED, OTHER }

    data class Candidate(
        val id: UUID,
        val state: State,
        val operation: String,
        val sourcePath: String?
    )

    data class ReconnectBatch(
        val ids: List<UUID>,
        /** Kept positionally aligned with [ids], including tasks with missing source metadata. */
        val sourcePaths: List<String?>,
        val operationLabel: String
    ) {
        init {
            require(ids.size == sourcePaths.size) { "任务 ID 与来源路径数量不一致" }
        }
    }

    fun build(candidates: List<Candidate>): ReconnectBatch? {
        val active = candidates.filter {
            it.state == State.RUNNING || it.state == State.ENQUEUED || it.state == State.BLOCKED
        }
        if (active.isEmpty()) return null

        val distinctOperations = active.map { it.operation }.distinct()
        val label = if (distinctOperations.size != 1) "文件任务" else when (distinctOperations.single()) {
            PersistentFileTaskWorker.OP_COPY -> "复制"
            PersistentFileTaskWorker.OP_MOVE -> "移动"
            PersistentFileTaskWorker.OP_DELETE -> "删除"
            PersistentFileTaskWorker.OP_DELETE_EMPTY_DIR -> "清理空文件夹"
            PersistentFileTaskWorker.OP_RENAME, PersistentFileTaskWorker.OP_RENAME_BATCH -> "重命名"
            PersistentFileTaskWorker.OP_SIZE -> "计算大小"
            PersistentFileTaskWorker.OP_SHA256 -> "校验文件"
            else -> "文件操作"
        }
        return ReconnectBatch(
            ids = active.map { it.id },
            sourcePaths = active.map { it.sourcePath?.takeIf(String::isNotBlank) },
            operationLabel = label
        )
    }
}
