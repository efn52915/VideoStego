package com.example.videostego

import android.content.Context
import android.util.Base64
import androidx.work.Data
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * WorkInfo deliberately exposes output/progress data, not the original input Data.
 * Keep an app-private copy keyed by WorkRequest UUID so queue history and retry can
 * recover the exact original task arguments after process restarts. Do not FIFO-evict
 * records: a queued/running task may be older than hundreds of newer requests.
 * Password bytes are already encrypted by PersistentTaskSecret before reaching here.
 */
internal object PersistentTaskMetadataStore {
    private const val PREFS = "persistent_task_metadata_v1"
    private const val INDEX = "ids"
    private val lock = Any()

    fun put(context: Context, id: UUID, data: Data) = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = JSONObject()
        data.keyValueMap.forEach { (key, value) ->
            when (value) {
                is String -> json.put(key, JSONObject().put("t", "s").put("v", value))
                is Boolean -> json.put(key, JSONObject().put("t", "b").put("v", value))
                is Int -> json.put(key, JSONObject().put("t", "i").put("v", value))
                is Long -> json.put(key, JSONObject().put("t", "l").put("v", value))
                is Float -> json.put(key, JSONObject().put("t", "f").put("v", value.toDouble()))
                is Double -> json.put(key, JSONObject().put("t", "d").put("v", value))
                is ByteArray -> json.put(key, JSONObject().put("t", "bytes").put("v", Base64.encodeToString(value, Base64.NO_WRAP)))
                is Array<*> -> {
                    val values = JSONArray()
                    value.forEach { values.put(it?.toString()) }
                    json.put(key, JSONObject().put("t", "strings").put("v", values))
                }
                else -> Unit
            }
        }
        val ids = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrDefault(JSONArray())
        val updated = ArrayList<String>(ids.length() + 1)
        for (i in 0 until ids.length()) {
            val old = ids.optString(i)
            if (old.isNotBlank() && old != id.toString()) updated.add(old)
        }
        updated.add(id.toString())
        // Record, timestamp, and index are committed by one SharedPreferences editor.
        // A process death cannot leave a durable record that the index cannot discover.
        // The index remains uncapped to protect old queued tasks from FIFO eviction.
        check(
            prefs.edit()
                .putString(id.toString(), json.toString())
                .putLong("created_at_${id}", System.currentTimeMillis())
                .putString(INDEX, JSONArray(updated).toString())
                .commit()
        ) { "无法持久化任务输入元数据" }
    }


    /** Snapshot metadata IDs and registration times; WorkManager queries happen elsewhere on IO. */
    fun records(context: Context): List<Pair<UUID, Long?>> = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrDefault(JSONArray())
        val discovered = LinkedHashSet<UUID>()
        for (i in 0 until ids.length()) {
            runCatching { UUID.fromString(ids.optString(i)) }.getOrNull()?.let(discovered::add)
        }
        // Recover legacy/orphan UUID keys that may predate the atomic index update.
        val allValues = prefs.all
        allValues.forEach { (key, value) ->
            runCatching { UUID.fromString(key) }.getOrNull()?.let { id ->
                if (value is String) discovered.add(id)
            }
        }
        discovered.map { id -> id to prefs.getLong("created_at_${id}", 0L).takeIf { it > 0L } }
    }

    fun remove(context: Context, id: UUID): Boolean = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrDefault(JSONArray())
        val retained = JSONArray()
        for (i in 0 until ids.length()) {
            val value = ids.optString(i)
            if (value.isNotBlank() && value != id.toString()) retained.put(value)
        }
        prefs.edit().remove(id.toString()).remove("created_at_${id}")
            .putString(INDEX, retained.toString()).commit()
    }

    fun get(context: Context, id: UUID): Data = synchronized(lock) {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(id.toString(), null) ?: return@synchronized Data.EMPTY
        try {
            val json = JSONObject(raw)
            val builder = Data.Builder()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = json.optJSONObject(key)
                    ?: throw IOException("任务元数据字段格式损坏：$key")
                when (entry.optString("t")) {
                    "s" -> builder.putString(key, entry.getString("v"))
                    "b" -> builder.putBoolean(key, entry.getBoolean("v"))
                    "i" -> builder.putInt(key, entry.getInt("v"))
                    "l" -> builder.putLong(key, entry.getLong("v"))
                    "f" -> builder.putFloat(key, entry.getDouble("v").toFloat())
                    "d" -> builder.putDouble(key, entry.getDouble("v"))
                    "bytes" -> builder.putByteArray(key, Base64.decode(entry.getString("v"), Base64.NO_WRAP))
                    "strings" -> {
                        val array = entry.getJSONArray("v")
                        val values = arrayOfNulls<String>(array.length())
                        for (i in 0 until array.length()) {
                            values[i] = if (array.isNull(i)) null else array.getString(i)
                        }
                        builder.putStringArray(key, values)
                    }
                    else -> throw IOException("任务元数据字段类型无法识别：$key")
                }
            }
            builder.build()
        } catch (error: Exception) {
            throw IOException("任务输入元数据损坏，已保留原始记录：${id}", error)
        }
    }
}

