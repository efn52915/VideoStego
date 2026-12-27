package com.example.videostego

import android.content.Context

/** Collect durable task IDs that must not be rewritten as orphaned during startup recovery. */
internal object TaskHistoryProtection {
    fun protectedIds(context: Context, includeTerminalReceipts: Boolean = true): Set<Long> {
        val app = context.applicationContext
        val historyRows = runCatching { FileTaskHistory(app).records() }.getOrElse { emptyList() }
        val queueItems = runCatching { ArchiveDirectQueueStore.all(app) }.getOrElse { emptyList() }
        val historyCounts = historyRows.groupingBy { it.id }.eachCount()
        val queueHistoryCounts = queueItems.groupingBy { it.historyId }.eachCount()
        return linkedSetOf<Long>().apply {
            runCatching { ForegroundTaskRegistry.active(app)?.historyId ?: 0L }
                .getOrNull()?.takeIf { it > 0L }?.let { add(it) }
            queueItems.asSequence()
                .filter { item ->
                    item.status == "queued" || item.status == "running" ||
                        ArchiveSourceManifestStore.exists(
                            app, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                        ) || (queueHistoryCounts[item.historyId] ?: 0) > 1 ||
                        (historyCounts[item.historyId] ?: 0) > 1 || run {
                            val matches = historyRows.filter { it.id == item.historyId }
                            ArchiveQueueHistoryReconcilePolicy.needsTerminalHistoryCommit(
                                item.status, matches.size, matches.singleOrNull()?.state
                            )
                        }
                }
                .map { it.historyId }
                .filter { it > 0L }
                .forEach { add(it) }
            if (includeTerminalReceipts) {
                runCatching { PersistentTaskTerminalReceiptStore.pendingReceipts(app) }
                    .getOrElse { emptyList() }
                    .asSequence()
                    .map { it.historyId }
                    .filter { it > 0L }
                    .forEach { add(it) }
            }
        }
    }
}
