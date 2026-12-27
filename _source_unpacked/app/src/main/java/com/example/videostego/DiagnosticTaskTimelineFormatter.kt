package com.example.videostego

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Converts the separately retained task journal into the common diagnostics event format. */
internal object DiagnosticTaskTimelineFormatter {
    fun toDiagnosticEvents(snapshot: String): String {
        if (snapshot.isBlank()) return ""
        val output = StringBuilder()
        var currentTaskId = ""
        val timeFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        for (line in snapshot.lineSequence()) {
            if (line == "========== TASK JOURNAL ==========") continue
            if (line.startsWith("taskId=")) {
                currentTaskId = line.substringAfter('=', "").trim()
                continue
            }
            if (!line.startsWith("eventId=") || currentTaskId.isBlank()) continue
            // The journal writer uses a stable field order. A bounded split preserves any
            // delimiter characters inside the final detail field.
            val fields = line.split(" | ", limit = 9)
            if (fields.size < 8) continue
            fun value(index: Int): String = fields.getOrNull(index)?.substringAfter('=', "").orEmpty()
            val eventId = value(0).take(80)
            val timestamp = value(1).toLongOrNull() ?: continue
            val processSession = value(2).take(80)
            val level = value(3).ifBlank { "INFO" }
            val status = value(4).ifBlank { "RUNNING" }
            val operation = value(5).take(120)
            val phase = value(6).take(180)
            val event = value(7).take(240)
            val detail = value(8).take(5200)
            output.append("\n========== DIAGNOSTIC EVENT ==========\n")
            output.append("time=").append(timeFormatter.format(Date(timestamp))).append('\n')
            output.append("epochMillis=").append(timestamp).append('\n')
            output.append("eventId=journal-").append(eventId).append('\n')
            output.append("severity=").append(level).append('\n')
            output.append("category=任务\n")
            output.append("event=").append(event).append('\n')
            output.append("taskId=").append(currentTaskId).append('\n')
            output.append("operation=").append(operation).append('\n')
            output.append("taskPhase=").append(phase).append('\n')
            output.append("taskStatus=").append(status).append('\n')
            output.append("processSessionId=").append(processSession).append('\n')
            if (detail.isNotBlank()) output.append("detail=\n").append(detail.removePrefix("detail=")).append('\n')
            output.append("diagnosticSource=persistent_task_journal\n")
        }
        return output.toString()
    }
}
