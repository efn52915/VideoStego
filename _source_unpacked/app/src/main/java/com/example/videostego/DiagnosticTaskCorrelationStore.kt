package com.example.videostego

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Durable, bounded, conflict-aware one-to-one bridge between task UUID and task-center ID. */
internal object DiagnosticTaskCorrelationStore {
    private const val PREFS = "diagnostic_task_correlation"
    private const val KEY_LINKS = "links_v1"
    private const val KEY_CONFLICTS = "conflicts_v1"
    private const val MAX_LINKS = 300
    private const val MAX_CONFLICTS = 300
    private val lock = Any()

    data class Link(val taskId: String, val historyId: Long, val linkedAt: Long)
    data class Conflict(val taskId: String, val historyId: Long, val recordedAt: Long)
    data class Resolution<T>(val value: T? = null, val conflict: Boolean = false)

    fun link(context: Context, taskId: String, historyId: Long): Boolean {
        val normalizedTaskId = normalizeTaskId(taskId) ?: return false
        if (historyId <= 0L) return false
        return runCatching {
            synchronized(lock) {
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val current = readLinks(prefs.getString(KEY_LINKS, "[]"))
                when (DiagnosticTaskCorrelationPolicy.decideLink(
                    current.map { DiagnosticTaskCorrelationPolicy.Link(it.taskId, it.historyId, it.linkedAt) },
                    normalizedTaskId, historyId
                )) {
                    DiagnosticTaskCorrelationPolicy.LinkDecision.CONFLICT -> {
                        val conflicts = readConflicts(prefs.getString(KEY_CONFLICTS, "[]")).toMutableList()
                        if (conflicts.none { it.taskId == normalizedTaskId && it.historyId == historyId }) {
                            conflicts.add(Conflict(normalizedTaskId, historyId, System.currentTimeMillis()))
                            val encoded = JSONArray().apply {
                                conflicts.takeLast(MAX_CONFLICTS).forEach { item -> put(JSONObject().apply {
                                    put("taskId", item.taskId); put("historyId", item.historyId); put("recordedAt", item.recordedAt)
                                }) }
                            }
                            prefs.edit().putString(KEY_CONFLICTS, encoded.toString()).commit()
                        } else false
                    }
                    DiagnosticTaskCorrelationPolicy.LinkDecision.ALREADY_LINKED -> true
                    DiagnosticTaskCorrelationPolicy.LinkDecision.INSERTED -> {
                        val retained = (current + Link(normalizedTaskId, historyId, System.currentTimeMillis()))
                            .takeLast(MAX_LINKS)
                        val json = JSONArray().apply {
                            retained.forEach { item -> put(JSONObject().apply {
                                put("taskId", item.taskId); put("historyId", item.historyId); put("linkedAt", item.linkedAt)
                            }) }
                        }
                        prefs.edit().putString(KEY_LINKS, json.toString()).commit()
                    }
                }
            }
        }.getOrDefault(false)
    }

    fun lookupTaskId(context: Context, historyId: Long): Resolution<String> {
        if (historyId <= 0L) return Resolution()
        return runCatching {
            synchronized(lock) {
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val links = readLinks(prefs.getString(KEY_LINKS, "[]"))
                val result = DiagnosticTaskCorrelationPolicy.resolveTaskId(
                    links.map { DiagnosticTaskCorrelationPolicy.Link(it.taskId, it.historyId, it.linkedAt) },
                    historyId,
                    readConflicts(prefs.getString(KEY_CONFLICTS, "[]")).map {
                        DiagnosticTaskCorrelationPolicy.Conflict(it.taskId, it.historyId)
                    }
                )
                Resolution(result.value, result.conflict)
            }
        }.getOrDefault(Resolution())
    }

    fun lookupHistoryId(context: Context, taskId: String): Resolution<Long> {
        val normalized = normalizeTaskId(taskId) ?: return Resolution()
        return runCatching {
            synchronized(lock) {
                val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val links = readLinks(prefs.getString(KEY_LINKS, "[]"))
                val result = DiagnosticTaskCorrelationPolicy.resolveHistoryId(
                    links.map { DiagnosticTaskCorrelationPolicy.Link(it.taskId, it.historyId, it.linkedAt) },
                    normalized,
                    readConflicts(prefs.getString(KEY_CONFLICTS, "[]")).map {
                        DiagnosticTaskCorrelationPolicy.Conflict(it.taskId, it.historyId)
                    }
                )
                Resolution(result.value, result.conflict)
            }
        }.getOrDefault(Resolution())
    }

    fun resolveTaskId(context: Context, historyId: Long): String? = lookupTaskId(context, historyId).let { result ->
        result.value.takeUnless { result.conflict }
    }

    fun resolveHistoryId(context: Context, taskId: String): Long? = lookupHistoryId(context, taskId).let { result ->
        result.value.takeUnless { result.conflict }
    }

    internal fun normalizeTaskId(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > 80 || !trimmed.matches(Regex("[A-Za-z0-9-]+"))) return null
        return trimmed.lowercase(Locale.ROOT)
    }

    private fun readConflicts(raw: String?): List<Conflict> {
        val array = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val taskId = normalizeTaskId(item.optString("taskId")) ?: continue
                val historyId = item.optLong("historyId", 0L)
                if (historyId <= 0L) continue
                add(Conflict(taskId, historyId, item.optLong("recordedAt", 0L)))
            }
        }.takeLast(MAX_CONFLICTS)
    }

    private fun readLinks(raw: String?): List<Link> {
        val array = runCatching { JSONArray(raw ?: "[]") }.getOrNull() ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val taskId = normalizeTaskId(item.optString("taskId")) ?: continue
                val historyId = item.optLong("historyId", 0L)
                if (historyId <= 0L) continue
                add(Link(taskId, historyId, item.optLong("linkedAt", 0L)))
            }
        }.takeLast(MAX_LINKS)
    }
}
