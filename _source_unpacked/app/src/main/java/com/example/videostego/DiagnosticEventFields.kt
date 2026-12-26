package com.example.videostego

/** A single diagnostic event parsed once when a log snapshot is loaded. */
internal data class DiagnosticEventRecord(
    val raw: String,
    val epochMillis: Long,
    val severity: String,
    val category: String,
    val taskStatus: String,
    val taskId: String,
    val operation: String,
    val faultSignature: String,
    val event: String,
    val time: String,
    val faultClass: String
)

internal data class DiagnosticEventSummary(
    val errors: Int,
    val warnings: Int,
    val crashes: Int,
    val duplicateFaults: Int,
    val taskEvents: Int,
    val distinctTasks: Int
)

/** Allocation-light parsing helpers for the diagnostics event text format. */
internal object DiagnosticEventFields {
    private const val EVENT_MARKER = "========== DIAGNOSTIC EVENT =========="
    private val indexedFields = setOf(
        "epochMillis", "severity", "category", "taskStatus", "taskId",
        "operation", "faultSignature", "event", "time", "faultClass"
    )

    fun value(entry: String, name: String): String {
        val prefix = "$name="
        for (line in entry.lineSequence()) {
            if (line.startsWith(prefix)) return line.substring(prefix.length).trim()
        }
        return ""
    }

    fun epochMillis(entry: String): Long = value(entry, "epochMillis").toLongOrNull() ?: 0L

    fun isHexSignature(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * Parse independent log sources before applying the display budget. Truncating a
     * concatenated text snapshot can cut through an event marker/body and silently
     * discard an otherwise valid record. This keeps event boundaries intact.
     */
    fun parseMergedRecentEvents(sources: Iterable<String>, maxChars: Int = 600_000): List<DiagnosticEventRecord> {
        val merged = ArrayList<DiagnosticEventRecord>()
        for (source in sources) {
            if (source.isNotEmpty()) merged.addAll(parseEvents(source))
        }
        if (merged.isEmpty()) return emptyList()
        merged.sortBy { it.epochMillis }
        val budget = maxChars.coerceAtLeast(0)
        if (budget == 0) return emptyList()

        val recent = ArrayList<DiagnosticEventRecord>()
        var usedChars = 0L
        for (index in merged.indices.reversed()) {
            val record = merged[index]
            val recordSize = record.raw.length.toLong()
            if (recent.isNotEmpty() && usedChars + recordSize > budget.toLong()) break
            recent.add(record)
            usedChars += recordSize
            if (usedChars >= budget.toLong()) break
        }
        recent.reverse()
        return recent
    }

    /** Parse and chronologically order the snapshot off the UI thread. */
    fun parseEvents(text: String): List<DiagnosticEventRecord> {
        if (text.isEmpty()) return emptyList()
        val records = ArrayList<DiagnosticEventRecord>()
        var cursor = 0
        while (true) {
            val markerStart = text.indexOf(EVENT_MARKER, cursor)
            if (markerStart < 0) break
            val bodyStart = markerStart + EVENT_MARKER.length
            val nextMarker = text.indexOf(EVENT_MARKER, bodyStart)
            val end = if (nextMarker >= 0) nextMarker else text.length
            val raw = text.substring(bodyStart, end).trim()
            if (raw.isNotEmpty()) records.add(parseEvent(raw))
            if (nextMarker < 0) break
            cursor = nextMarker
        }
        records.sortBy { it.epochMillis }
        return records
    }

    private fun parseEvent(raw: String): DiagnosticEventRecord {
        val fields = HashMap<String, String>(12)
        for (line in raw.lineSequence()) {
            val separator = line.indexOf('=')
            if (separator <= 0) continue
            val name = line.substring(0, separator)
            if (name in indexedFields && !fields.containsKey(name)) {
                fields[name] = line.substring(separator + 1).trim()
            }
        }
        return DiagnosticEventRecord(
            raw = raw,
            epochMillis = fields["epochMillis"]?.toLongOrNull() ?: 0L,
            severity = fields["severity"].orEmpty(),
            category = fields["category"].orEmpty(),
            taskStatus = fields["taskStatus"].orEmpty(),
            taskId = fields["taskId"].orEmpty(),
            operation = fields["operation"].orEmpty(),
            faultSignature = fields["faultSignature"].orEmpty(),
            event = fields["event"].orEmpty(),
            time = fields["time"].orEmpty(),
            faultClass = fields["faultClass"].orEmpty()
        )
    }

    fun summarize(entries: List<DiagnosticEventRecord>): DiagnosticEventSummary {
        var errors = 0
        var warnings = 0
        var crashes = 0
        var taskEvents = 0
        val signatures = HashSet<String>()
        val taskIds = HashSet<String>()
        for (entry in entries) {
            when (entry.severity) {
                "ERROR" -> errors++
                "WARN" -> warnings++
            }
            if (entry.category == "崩溃") crashes++
            if (entry.taskId.isNotBlank()) {
                taskEvents++
                taskIds.add(entry.taskId)
            }
            if (isHexSignature(entry.faultSignature)) signatures.add(entry.faultSignature)
        }
        val signatureCount = entries.count { isHexSignature(it.faultSignature) }
        return DiagnosticEventSummary(
            errors, warnings, crashes,
            (signatureCount - signatures.size).coerceAtLeast(0),
            taskEvents, taskIds.size
        )
    }

    /** Count one top-level field without constructing event objects for a secondary log. */
    fun countField(text: String, name: String, expected: String): Int {
        if (text.isEmpty()) return 0
        var count = 0
        var cursor = 0
        while (true) {
            val markerStart = text.indexOf(EVENT_MARKER, cursor)
            if (markerStart < 0) break
            val bodyStart = markerStart + EVENT_MARKER.length
            val nextMarker = text.indexOf(EVENT_MARKER, bodyStart)
            val end = if (nextMarker >= 0) nextMarker else text.length
            val body = text.substring(bodyStart, end)
            if (value(body, name) == expected) count++
            if (nextMarker < 0) break
            cursor = nextMarker
        }
        return count
    }

    fun distinctTaskIdCount(entries: Iterable<String>): Int {
        val ids = HashSet<String>()
        for (entry in entries) {
            val id = value(entry, "taskId")
            if (id.isNotBlank()) ids.add(id)
        }
        return ids.size
    }
}
