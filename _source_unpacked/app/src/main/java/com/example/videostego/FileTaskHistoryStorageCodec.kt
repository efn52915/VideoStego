package com.example.videostego

import org.json.JSONArray
import org.json.JSONObject

/** JSON persistence codec with tolerant decoding for older task-history rows. */
internal object FileTaskHistoryStorageCodec {
    private const val MAX_RECORDS = 50
    private const val MAX_DETAIL_LENGTH = 240
    internal const val MAX_RESULT_URIS = 64
    internal const val MAX_RESULT_URI_LENGTH = 2048

    /** Null means the payload itself is malformed; an empty list means valid empty history. */
    fun decode(raw: String): List<FileTaskHistory.Record>? = try {
        val json = JSONArray(raw)
        val decoded = buildList {
            for (index in 0 until json.length()) {
                val item = json.optJSONObject(index) ?: continue
                val state = runCatching { FileTaskHistory.State.valueOf(item.optString("state")) }.getOrNull() ?: continue
                val id = item.optLong("id", 0L)
                if (id <= 0L) continue
                val uris = item.optJSONArray("resultUris")?.let { array ->
                    buildList {
                        for (i in 0 until minOf(array.length(), MAX_RESULT_URIS)) {
                            val uri = array.optString(i)
                            if (uri.isNotBlank() && uri.length <= MAX_RESULT_URI_LENGTH) add(uri)
                        }
                    }.distinct()
                } ?: emptyList()
                add(FileTaskHistory.Record(
                    id = id,
                    title = item.optString("title", "文件操作").take(120),
                    threadName = item.optString("threadName", "").take(160),
                    startedAt = item.optLong("startedAt").coerceAtLeast(0L),
                    finishedAt = item.optLong("finishedAt").coerceAtLeast(0L),
                    state = state,
                    progress = item.optLong("progress").coerceAtLeast(0L),
                    total = item.optLong("total").coerceAtLeast(0L),
                    detail = item.optString("detail", "").take(MAX_DETAIL_LENGTH),
                    // Empty session IDs are intentionally preserved for legacy orphan recovery.
                    sessionId = item.optString("sessionId", ""),
                    resultUris = uris
                ))
            }
        }
        val active = decoded.filter { it.state == FileTaskHistory.State.QUEUED || it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.PAUSED }
        val terminal = decoded.filterNot { it.state == FileTaskHistory.State.QUEUED || it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.PAUSED }
            .takeLast((MAX_RECORDS - active.size).coerceAtLeast(0))
        (terminal + active).sortedBy { it.id }
    } catch (_: Exception) { null }

    fun encode(records: List<FileTaskHistory.Record>): String {
        val active = records.filter { it.state == FileTaskHistory.State.QUEUED || it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.PAUSED }
        val capacity = (MAX_RECORDS - active.size).coerceAtLeast(0)
        val terminal = records.filterNot { it.state == FileTaskHistory.State.QUEUED || it.state == FileTaskHistory.State.RUNNING || it.state == FileTaskHistory.State.PAUSED }.takeLast(capacity)
        val json = JSONArray()
        (terminal + active).sortedBy { it.id }.forEach { record ->
            json.put(JSONObject().apply {
                put("id", record.id)
                put("title", record.title.take(120))
                put("threadName", record.threadName.take(160))
                put("startedAt", record.startedAt.coerceAtLeast(0L))
                put("finishedAt", record.finishedAt.coerceAtLeast(0L))
                put("state", record.state.name)
                put("progress", record.progress.coerceAtLeast(0L))
                put("total", record.total.coerceAtLeast(0L))
                put("detail", record.detail.take(MAX_DETAIL_LENGTH))
                put("sessionId", record.sessionId)
                put("resultUris", JSONArray().apply {
                    record.resultUris.asSequence().filter { it.isNotBlank() && it.length <= MAX_RESULT_URI_LENGTH }.distinct().take(MAX_RESULT_URIS).forEach(::put)
                })
            })
        }
        return json.toString()
    }
}
