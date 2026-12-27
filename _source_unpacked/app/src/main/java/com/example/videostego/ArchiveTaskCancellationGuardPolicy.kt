package com.example.videostego

/** Pure bounded-set rules for durable archive cancellation tombstones. */
internal object ArchiveTaskCancellationGuardPolicy {
    fun retainLive(blockedIds: Set<String>, liveTaskIds: Set<String>): Set<String> =
        blockedIds.intersect(liveTaskIds)

    fun canAdd(blockedIds: Set<String>, taskId: String, maxEntries: Int): Boolean =
        taskId in blockedIds || (maxEntries > 0 && blockedIds.size < maxEntries)
}
