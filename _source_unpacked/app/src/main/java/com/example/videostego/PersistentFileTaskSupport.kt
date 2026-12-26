package com.example.videostego

import android.content.Context
import java.io.File
import java.util.UUID

/** Small durable journal for failures that occur before WorkManager can persist outputData. */
internal object PersistentTaskDiagnosticJournal {
    private const val PREFS = "persistent_task_diagnostic_journal"
    private const val INDEX = "journal_ids"
    private const val MAX_CHARS = 7000
    // Diagnostics are supplementary; unlike task input metadata they are safe to age out.
    // Keep a bounded cross-task history so repeated failures cannot grow SharedPreferences forever.
    private const val MAX_TASK_JOURNALS = 300
    private val lock = Any()

    fun record(context: Context, id: UUID, event: String, detail: String = "") {
        // The diagnostics master switch must cover the durable task journal as well as the
        // central text log. Crash records remain separately preserved by DiagnosticCenter.
        if (!DiagnosticCenter.isAutoCaptureEnabled(context)) return
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // Sanitize before durable persistence, not only when the final bundle is exported.
            // Task journals are also shown directly in task details and can outlive the UI session.
            val safeDetail = DiagnosticLogSanitizer.sanitize(detail).take(5200)
            val safeEvent = DiagnosticLogSanitizer.sanitize(event).replace('\n', ' ').replace('\r', ' ').take(160)
            // Some recovery and queue milestones are the first place both identifiers
            // coexist. Capture that durable association even if the caller did not
            // explicitly register it through ForegroundTaskRegistry.
            Regex("(?:^|[\\s;])historyId=(\\d+)")
                .find(safeDetail)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { historyId ->
                    if (historyId > 0L) runCatching {
                        DiagnosticTaskCorrelationStore.link(context, id.toString(), historyId)
                    }
                }
            val classification = DiagnosticTaskEventPolicy.classify(safeEvent)
            synchronized(lock) {
                val key = id.toString()
                val old = prefs.getString(key, "").orEmpty()
                val timestamp = System.currentTimeMillis()
                val eventId = UUID.randomUUID().toString()
                val severity = classification.severity
                val status = classification.status
                val operation = Regex("(?:^|\\n)operation=([^\\r\\n]+)").find(safeDetail)?.groupValues?.get(1).orEmpty()
                val stage = Regex("(?:^|\\n)stage=([^\\r\\n]+)").find(safeDetail)?.groupValues?.get(1).orEmpty()
                val flatDetail = safeDetail.replace('\n', ' ').replace('\r', ' ')
                val processSessionId = DiagnosticCenter.processSessionId()
                val line = "eventId=$eventId | timeEpochMillis=$timestamp | processSessionId=$processSessionId | severity=$severity | status=$status | operation=$operation | phase=$stage | event=$safeEvent" +
                    if (flatDetail.isBlank()) "" else " | detail=$flatDetail"
                val ids = runCatching { org.json.JSONArray(prefs.getString(INDEX, "[]")) }
                    .getOrDefault(org.json.JSONArray())
                val ordered = ArrayList<String>(ids.length() + 1)
                for (i in 0 until ids.length()) {
                    val existing = ids.optString(i)
                    if (existing.isNotBlank() && existing != key) ordered.add(existing)
                }
                ordered.add(key)
                // Trim only whole event lines. String.takeLast() could cut the first
                // surviving record in half and make later parsing ambiguous.
                val oldRecords = if (old.contains("eventId=")) {
                    Regex("(?m)(?=^eventId=)").split(old).filter { it.isNotBlank() }
                } else {
                    // Legacy records may contain multi-line detail; keep them as a single
                    // compatibility block instead of treating each detail line as an event.
                    listOf(old).filter { it.isNotBlank() }
                }
                val retained = (oldRecords + line).toMutableList()
                var retainedChars = retained.sumOf { it.length + 1 }
                while (retained.size > 1 && retainedChars > MAX_CHARS) {
                    retainedChars -= retained.removeAt(0).length + 1
                }
                val editor = prefs.edit().putString(key, retained.joinToString("\n", postfix = "\n"))
                while (ordered.size > MAX_TASK_JOURNALS) {
                    val expired = ordered.removeAt(0)
                    editor.remove(expired)
                }
                editor.putString(INDEX, org.json.JSONArray(ordered).toString()).apply()
            }
            if (classification.shouldMirrorToCentralLog) {
                DiagnosticCenter.record(
                    context, "任务", safeEvent, "taskId=$id\n$safeDetail",
                    severity = classification.severity
                )
            }
        }
    }

    fun read(context: Context, id: UUID): String = runCatching {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(id.toString(), "").orEmpty()
        }
    }.getOrDefault("")

    fun clearAll(context: Context): Boolean = runCatching {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }.getOrDefault(false)

    /** Consistent, bounded snapshot of all retained task journals for a full diagnostic export. */
    fun snapshotAll(context: Context): String = runCatching {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val ids = org.json.JSONArray(prefs.getString(INDEX, "[]"))
            buildString {
                for (index in 0 until ids.length()) {
                    val id = ids.optString(index).trim()
                    if (!id.matches(Regex("[0-9a-fA-F-]{36}"))) continue
                    val timeline = prefs.getString(id, "").orEmpty()
                    if (timeline.isBlank()) continue
                    appendLine("========== TASK JOURNAL ==========")
                    appendLine("taskId=$id")
                    append(DiagnosticLogSanitizer.sanitize(timeline))
                    if (!endsWith("\n")) appendLine()
                }
            }
        }
    }.getOrDefault("")
}

/** A single filesystem operation appended to the durable serial queue. */
data class PersistentFileTaskSpec(
    val operation: String,
    val source: File,
    val target: File? = null,
    val overwriteTarget: Boolean = false,
    val format: String? = null,
    val secret: CharArray? = null,
    val sources: List<File> = listOf(source),
    val compressionLevel: Int = 1,
    val splitSizeBytes: Long? = null,
    val encryptedSecret: ByteArray? = null,
    val selectedNames: List<String>? = null,
    val removeNames: List<String> = emptyList(),
    val renameOldName: String? = null,
    val renameNewName: String? = null,
    val renameDirectory: Boolean = false,
    val addFiles: List<File> = emptyList(),
    val bestEffortRecovery: Boolean = false,
    val zipCharsetName: String = "AUTO",
    val zipEncryptionMode: Int = 4,
    val publishToParent: File? = null
) {
    override fun toString(): String = "PersistentFileTaskSpec(operation=$operation, source=$source, target=$target, overwriteTarget=$overwriteTarget, format=$format, sources=${sources.size}, secret=${if (secret == null && encryptedSecret == null) "null" else "[REDACTED]"})"
}

