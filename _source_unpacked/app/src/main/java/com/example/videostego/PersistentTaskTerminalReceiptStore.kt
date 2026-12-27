package com.example.videostego

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

/** Durable intent record bridging output publication and task-history terminal commit. */
internal object PersistentTaskTerminalReceiptStore {
    data class Receipt(
        val taskId: String,
        val historyId: Long,
        val state: FileTaskHistory.State,
        val detail: String,
        val resultUris: List<String>
    )

    private const val ROOT = "persistent_task_terminal_receipts"
    private const val VERSION = "1"

    private fun directory(context: Context): File {
        val parent = context.applicationContext.noBackupFilesDir.canonicalFile
        val dir = File(context.applicationContext.noBackupFilesDir, ROOT)
        if (Files.isSymbolicLink(dir.toPath()) || dir.canonicalFile.parentFile != parent) {
            throw IOException("任务终态回执目录不安全")
        }
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建任务终态回执目录")
        if (!dir.isDirectory) throw IOException("任务终态回执路径不是目录")
        return dir
    }

    fun save(context: Context, receipt: Receipt) {
        requireValidId(receipt.taskId)
        require(receipt.historyId > 0L)
        require(receipt.state == FileTaskHistory.State.FINISHED || receipt.state == FileTaskHistory.State.CANCELLED)
        require(receipt.resultUris.size <= 16 && receipt.resultUris.all { it.isNotBlank() && it.length <= 4096 })
        val dir = directory(context)
        val target = File(dir, "${receipt.taskId}.properties")
        if (Files.isSymbolicLink(target.toPath())) throw IOException("任务终态回执目标路径不安全")
        val existing = if (target.exists()) load(context, receipt.taskId)
            ?: throw IOException("已有终态回执无法解析，拒绝覆盖") else null
        if (existing != null && (existing.historyId != receipt.historyId || existing.state != receipt.state)) {
            throw IOException("任务终态回执已存在冲突结果，拒绝覆盖")
        }
        val persisted = if (existing == null) receipt else receipt.copy(
            detail = existing.detail.ifBlank { receipt.detail },
            resultUris = (existing.resultUris.asSequence() + receipt.resultUris.asSequence())
                .filter { it.isNotBlank() && it.length <= 4096 }
                .distinct().take(16).toList()
        )
        val temp = File(dir, ".${receipt.taskId}.${UUID.randomUUID()}.tmp")
        val props = Properties().apply {
            setProperty("version", VERSION)
            setProperty("taskId", persisted.taskId)
            setProperty("historyId", persisted.historyId.toString())
            setProperty("state", persisted.state.name)
            setProperty("detail", persisted.detail.take(4000))
            setProperty("resultUris", JSONArray(persisted.resultUris).toString())
        }
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("任务终态回执暂存路径不安全")
            FileOutputStream(temp).use { output -> props.store(output, "Task terminal commit receipt"); output.fd.sync() }
            if (temp.length() !in 1..64_000L) throw IOException("任务终态回执大小无效")
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }

    fun load(context: Context, taskId: String): Receipt? {
        if (runCatching { requireValidId(taskId) }.isFailure) return null
        val root = runCatching { directory(context).canonicalFile }.getOrNull() ?: return null
        val file = File(root, "$taskId.properties")
        if (file.parentFile?.canonicalFile != root || Files.isSymbolicLink(file.toPath()) ||
            !file.isFile || file.length() !in 1..64_000L) return null
        return runCatching {
            val p = Properties().apply { FileInputStream(file).use { load(it) } }
            if (p.getProperty("version") != VERSION || p.getProperty("taskId") != taskId) return null
            val historyId = p.getProperty("historyId")?.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val state = p.getProperty("state")?.let { FileTaskHistory.State.valueOf(it) } ?: return null
            if (state != FileTaskHistory.State.FINISHED && state != FileTaskHistory.State.CANCELLED) return null
            val json = JSONArray(p.getProperty("resultUris") ?: "[]")
            if (json.length() > 16) return null
            val uris = (0 until json.length()).map { json.optString(it) }.filter { it.isNotBlank() && it.length <= 4096 }
            Receipt(taskId, historyId, state, p.getProperty("detail").orEmpty().take(4000), uris)
        }.getOrNull()
    }

    /** The receipt is durable before history is changed; it is removed only after history confirms the same terminal state. */
    fun commit(context: Context, receipt: Receipt): Boolean {
        return try {
            save(context, receipt)
            val history = FileTaskHistory(context)
            val matching = history.records().filter { it.id == receipt.historyId }
            val committed = when (TerminalReceiptReconcilePolicy.decide(
                matching.size, matching.singleOrNull()?.state, receipt.state
            )) {
                TerminalReceiptReconcilePolicy.Action.MATCHED -> history.confirmTerminalFromReceipt(
                    receipt.historyId, receipt.state, receipt.detail, receipt.resultUris
                )
                TerminalReceiptReconcilePolicy.Action.FINISH_ACTIVE_HISTORY -> history.finishExternal(
                    receipt.historyId, receipt.state, receipt.detail, receipt.resultUris, durable = true
                )
                TerminalReceiptReconcilePolicy.Action.RESTORE_MISSING_HISTORY -> history.restoreTerminalFromReceipt(
                    receipt.historyId, receipt.state, receipt.detail, receipt.resultUris
                )
                TerminalReceiptReconcilePolicy.Action.CONFLICT_DUPLICATE_HISTORY_ID,
                TerminalReceiptReconcilePolicy.Action.CONFLICT_TERMINAL_STATE -> false
            }
            // Keep the receipt until task-owned artifact cleanup is also confirmed.
            // A process death after history commit must still leave a recovery anchor.
            committed
        } catch (_: Exception) { false }
    }

    /** Reconcile a receipt left behind by process death between receipt and history commits. */
    fun reconcile(context: Context, taskId: String): Receipt? {
        val receipt = load(context, taskId) ?: return null
        val history = FileTaskHistory(context)
        val matching = history.records().filter { it.id == receipt.historyId }
        // A duplicated history ID or a conflicting terminal outcome is ambiguous. Keep
        // the durable receipt and artifacts for explicit diagnosis/manual repair; never overwrite it.
        val current = matching.singleOrNull()
        val action = TerminalReceiptReconcilePolicy.decide(matching.size, current?.state, receipt.state)
        val committed = when (action) {
            TerminalReceiptReconcilePolicy.Action.MATCHED -> history.confirmTerminalFromReceipt(
                receipt.historyId, receipt.state, receipt.detail, receipt.resultUris
            )
            TerminalReceiptReconcilePolicy.Action.RESTORE_MISSING_HISTORY -> history.restoreTerminalFromReceipt(
                receipt.historyId, receipt.state, receipt.detail, receipt.resultUris
            )
            TerminalReceiptReconcilePolicy.Action.FINISH_ACTIVE_HISTORY ->
                history.finishExternal(receipt.historyId, receipt.state, receipt.detail, receipt.resultUris, durable = true)
            TerminalReceiptReconcilePolicy.Action.CONFLICT_DUPLICATE_HISTORY_ID,
            TerminalReceiptReconcilePolicy.Action.CONFLICT_TERMINAL_STATE -> false
        }
        // Do not clear here: the caller clears the receipt only after terminal cleanup.
        return if (committed) receipt else null
    }

    /** Return every valid receipt, including exhausted and identity-conflicted receipts, for history protection. */
    fun pendingReceipts(context: Context): List<Receipt> {
        val dir = runCatching { directory(context) }.getOrNull() ?: return emptyList()
        val root = dir.canonicalFile
        val taskIds = ArrayList<String>()
        // Enumerate receipt names incrementally instead of allocating a File[] for the
        // whole directory. A failed scan must not masquerade as an empty receipt store:
        // callers use these receipts to protect terminal task history from pruning.
        try {
            Files.newDirectoryStream(dir.toPath()).use { entries ->
                for (path in entries) {
                    val name = path.fileName?.toString() ?: continue
                    if (!name.endsWith(".properties") || name.startsWith(".")) continue
                    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
                    val file = path.toFile()
                    if (file.parentFile?.canonicalFile != root) continue
                    val taskId = name.removeSuffix(".properties")
                    if (runCatching { requireValidId(taskId) }.isSuccess) taskIds += taskId
                }
            }
        } catch (error: Exception) {
            throw IOException("无法安全枚举任务终态回执目录", error)
        }
        return taskIds.sorted().mapNotNull { taskId -> load(context, taskId) }
    }

    /**
     * Return only receipts whose history relationship is unambiguous and whose retry
     * budget remains available. Conflicts are deliberately held for diagnosis rather
     * than scheduling a Worker that can only burn retries and stop again.
     */
    fun pendingTaskIds(context: Context): List<String> {
        val app = context.applicationContext
        val receipts = pendingReceipts(app)
        val history = FileTaskHistory(app).records()
        return receipts.asSequence()
            .filterNot { PersistentRecoveryRetryStateStore.isExhausted(app, it.taskId) }
            .filter { receipt ->
                val matches = history.filter { it.id == receipt.historyId }
                TerminalReceiptReconcilePolicy.canSchedule(
                    matchingHistoryCount = matches.size,
                    historyState = matches.singleOrNull()?.state,
                    receiptState = receipt.state
                )
            }
            .map { it.taskId }
            .distinct()
            .toList()
    }

    fun hasHistoryIdConflict(context: Context, historyId: Long): Boolean =
        historyId > 0L && pendingReceipts(context).count { it.historyId == historyId } > 1

    fun clear(context: Context, taskId: String): Boolean {
        if (runCatching { requireValidId(taskId) }.isFailure) return false
        val root = runCatching { directory(context).canonicalFile }.getOrNull() ?: return false
        val file = File(root, "$taskId.properties")
        if (Files.isSymbolicLink(file.toPath())) return file.delete() && !file.exists()
        if (file.parentFile?.canonicalFile != root) return false
        return !file.exists() || (file.delete() && !file.exists())
    }

    private fun requireValidId(taskId: String) {
        val parsed = UUID.fromString(taskId)
        require(parsed.toString().equals(taskId, ignoreCase = true)) { "无效任务编号" }
    }
}
