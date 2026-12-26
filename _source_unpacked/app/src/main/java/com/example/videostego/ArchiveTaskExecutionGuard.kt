package com.example.videostego

import java.util.concurrent.ConcurrentHashMap

/** In-process lease preventing the foreground Service and recovery Worker from racing one queue item. */
internal object ArchiveTaskExecutionGuard {
    private val activeIds = ConcurrentHashMap.newKeySet<String>()

    fun tryAcquire(taskId: String): Boolean = taskId.isNotBlank() && activeIds.add(taskId)
    fun isActive(taskId: String): Boolean = taskId in activeIds
    fun release(taskId: String) { activeIds.remove(taskId) }
}
