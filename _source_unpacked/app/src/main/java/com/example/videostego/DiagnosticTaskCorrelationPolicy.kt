package com.example.videostego

/** Pure, deterministic rules for the one-to-one task UUID/history ID relationship. */
internal object DiagnosticTaskCorrelationPolicy {
    data class Link(val taskId: String, val historyId: Long, val linkedAt: Long = 0L)
    data class Conflict(val taskId: String, val historyId: Long)
    enum class LinkDecision { INSERTED, ALREADY_LINKED, CONFLICT }
    data class Lookup<T>(val value: T? = null, val conflict: Boolean = false)

    fun decideLink(links: List<Link>, taskId: String, historyId: Long): LinkDecision {
        val taskMappings = links.asSequence().filter { it.taskId == taskId }
            .map { it.historyId }.distinct().toList()
        val historyMappings = links.asSequence().filter { it.historyId == historyId }
            .map { it.taskId }.distinct().toList()
        if (taskMappings.any { it != historyId } || historyMappings.any { it != taskId }) {
            return LinkDecision.CONFLICT
        }
        return if (taskMappings.isNotEmpty() && historyMappings.isNotEmpty())
            LinkDecision.ALREADY_LINKED else LinkDecision.INSERTED
    }

    fun resolveTaskId(links: List<Link>, historyId: Long, conflicts: List<Conflict> = emptyList()): Lookup<String> {
        if (conflicts.any { conflict ->
            conflict.historyId == historyId || links.any { it.historyId == historyId && it.taskId == conflict.taskId }
        }) return Lookup(conflict = true)
        val taskIds = links.asSequence().filter { it.historyId == historyId }
            .map { it.taskId }.distinct().toList()
        if (taskIds.size != 1) return Lookup(conflict = taskIds.size > 1)
        val taskId = taskIds.single()
        val taskHistoryIds = links.asSequence().filter { it.taskId == taskId }
            .map { it.historyId }.distinct().toList()
        return if (taskHistoryIds.size == 1 && taskHistoryIds.single() == historyId)
            Lookup(value = taskId) else Lookup(conflict = true)
    }

    fun resolveHistoryId(links: List<Link>, taskId: String, conflicts: List<Conflict> = emptyList()): Lookup<Long> {
        if (conflicts.any { conflict ->
            conflict.taskId == taskId || links.any { it.taskId == taskId && it.historyId == conflict.historyId }
        }) return Lookup(conflict = true)
        val historyIds = links.asSequence().filter { it.taskId == taskId }
            .map { it.historyId }.distinct().toList()
        if (historyIds.size != 1) return Lookup(conflict = historyIds.size > 1)
        val historyId = historyIds.single()
        val historyTasks = links.asSequence().filter { it.historyId == historyId }
            .map { it.taskId }.distinct().toList()
        return if (historyTasks.size == 1 && historyTasks.single() == taskId)
            Lookup(value = historyId) else Lookup(conflict = true)
    }
}
