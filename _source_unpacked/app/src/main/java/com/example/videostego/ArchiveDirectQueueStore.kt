package com.example.videostego

import android.content.Context
import android.util.Base64
import androidx.work.Data
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Durable, validated queue journal for archive jobs executed by the foreground Service or recovery Worker. */
internal object ArchiveDirectQueueStore {
    // Queue consumers materialize and sort the records for deterministic recovery.
    // Bound that snapshot so a damaged/unbounded private directory cannot exhaust RAM.
    private const val MAX_QUEUE_RECORDS = 10_000
    private val allowedStatuses = setOf("queued", "running", "finished", "failed", "cancelled", "interrupted")

    data class Item(
        val id: String, val historyId: Long, val createdAt: Long, val status: String, val input: Data,
        val entryCount: Int = 0, val bytes: Long = 0L, val error: String = "",
        val failedEntries: List<String> = emptyList()
    )

    private fun directory(context: Context): File {
        val root = File(context.noBackupFilesDir, "archive_direct_queue")
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile.parentFile != context.noBackupFilesDir.canonicalFile) {
            throw IOException("归档任务队列目录不安全")
        }
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建归档任务队列目录")
        if (!root.isDirectory) throw IOException("归档任务队列路径不是目录")
        return root
    }

    private fun recordFile(context: Context, id: String): File {
        if (!isValidTaskId(id)) throw IOException("无效归档任务编号")
        val root = directory(context).canonicalFile
        val file = File(root, "$id.json")
        if (file.parentFile?.canonicalFile != root || Files.isSymbolicLink(file.toPath())) {
            throw IOException("归档任务记录路径不安全")
        }
        return file
    }

    @Synchronized
    fun enqueue(context: Context, id: UUID, historyId: Long, input: Data) {
        require(historyId > 0L) { "无效任务历史编号" }
        val existing = all(context)
        // Keep cancellation tombstones aligned with durable queue rows. A stale marker
        // must not consume the bounded guard capacity forever after its row is pruned.
        if (!ArchiveTaskCancellationGuard.retainOnlyLiveTasks(context, existing.map { it.id })) {
            throw IOException("无法安全校验归档取消保护记录，已拒绝新任务入队")
        }
        if (existing.any { it.historyId == historyId }) throw IOException("任务历史编号已关联归档队列")
        if (countRecordFiles(context) >= MAX_QUEUE_RECORDS) throw IOException("归档任务队列已达到安全容量上限，请先清理已完成任务")
        val json = JSONObject()
            .put("id", id.toString())
            .put("historyId", historyId)
            .put("createdAt", nextCreatedAt(context))
            .put("status", "queued")
            .put("payload", encodeData(input))
        val target = recordFile(context, id.toString())
        if (target.exists()) throw IOException("归档任务编号已存在")
        val temp = File(target.parentFile, ".$id.tmp")
        writeTempDurably(temp, json.toString())
        publish(temp, target)
        prune(context)
    }

    @Synchronized
    private fun prune(context: Context) {
        // Pruning is maintenance after the durable enqueue commit. If enumeration
        // fails, keep all records and do not report the already-committed enqueue as failed.
        val records = runCatching { all(context) }.getOrNull() ?: return
        val terminal = records.filter { it.status in setOf("finished", "failed", "cancelled", "interrupted") }
        // Failed/interrupted jobs retain their source manifest for explicit retry.
        // Never prune their queue row while that retry input still exists.
        val safelyPrunable = terminal.filterNot { item ->
            ArchiveSourceManifestStore.exists(
                context, item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
            )
        }.sortedByDescending { it.createdAt }
        safelyPrunable.drop(200).forEach { item ->
            val removed = File(directory(context), "${item.id}.json").delete()
            if (removed) runCatching { ArchiveTaskCancellationGuard.clear(context, item.id) }
        }
    }


    private fun countRecordFiles(context: Context): Int {
        var count = 0
        val root = directory(context)
        Files.newDirectoryStream(root.toPath()).use { stream ->
            for (path in stream) {
                val file = path.toFile()
                if (file.name.endsWith(".json") && file.isFile && !Files.isSymbolicLink(path)) {
                    count++
                    if (count >= MAX_QUEUE_RECORDS) return count
                }
            }
        }
        return count
    }

    @Synchronized
    fun all(context: Context): List<Item> {
        val root = directory(context)
        val items = ArrayList<Item>()
        var recordCount = 0
        // The queue is intentionally read incrementally: a damaged or unusually large
        // directory must not first allocate a second File[] for every child. Count every
        // JSON record, including malformed ones, so corrupt files cannot bypass the cap.
        Files.newDirectoryStream(root.toPath()).use { stream ->
            for (path in stream) {
                val file = path.toFile()
                if (!file.name.endsWith(".json") || !file.isFile || Files.isSymbolicLink(path)) continue
                recordCount++
                if (recordCount > MAX_QUEUE_RECORDS) {
                    throw IOException("归档任务队列记录超过安全容量上限，已停止加载以保护内存")
                }
                val item = try {
                    read(file)
                } catch (error: Exception) {
                    // Do not silently hide a damaged durable task. Preserve the source
                    // record for diagnosis and make the failure visible in diagnostics.
                    runCatching {
                        DiagnosticCenter.record(
                            context.applicationContext, "归档队列", "队列记录读取失败，原始记录已保留",
                            "record=${file.name}; bytes=${file.length()}; error=${error.javaClass.simpleName}: ${error.message}",
                            error, "ERROR"
                        )
                    }
                    null
                }
                item?.let(items::add)
            }
        }
        return items.sortedBy { it.createdAt }
    }

    @Synchronized
    fun findByHistoryId(context: Context, historyId: Long): Item? =
        if (historyId <= 0L) null else all(context).filter { it.historyId == historyId }.singleOrNull()

    @Synchronized
    fun findByTaskId(context: Context, id: String): Item? = all(context).firstOrNull { it.id == id }

    @Synchronized
    fun saveResult(
        context: Context, id: String, status: String, entryCount: Int = 0, bytes: Long = 0L,
        error: String = "", failedEntries: List<String> = emptyList()
    ): Boolean {
        require(isValidTaskId(id)) { "无效归档任务编号" }
        require(status in allowedStatuses) { "无效归档任务状态" }
        require(entryCount >= 0 && bytes >= 0L) { "无效归档结果计数" }
        val file = recordFile(context, id)
        if (!file.isFile || file.length() !in 1..1_000_000L) return false
        val json = JSONObject(file.readText(Charsets.UTF_8))
        if (json.getString("id") != id || json.getLong("historyId") <= 0L) return false
        json.put("status", status)
            .put("entryCount", entryCount)
            .put("bytes", bytes)
            .put("error", error.take(1200))
            .put("failedEntries", org.json.JSONArray(failedEntries.take(80)))
        val temp = File(file.parentFile, ".$id.tmp")
        writeTempDurably(temp, json.toString())
        publish(temp, file)
        return true
    }

    /** Atomically claim a queued item so the Service and recovery Worker cannot execute it twice. */
    @Synchronized
    fun claimQueued(context: Context, id: String): Boolean {
        if (!isValidTaskId(id)) return false
        val file = recordFile(context, id)
        if (!file.isFile || file.length() !in 1..1_000_000L) return false
        val json = JSONObject(file.readText(Charsets.UTF_8))
        if (json.optString("id") != id || json.optLong("historyId", 0L) <= 0L ||
            json.optString("status") != "queued") return false
        val temp = File(file.parentFile, ".$id.tmp")
        writeTempDurably(temp, json.put("status", "running").toString())
        publish(temp, file)
        return true
    }


    @Synchronized
    fun remove(context: Context, id: String): Boolean {
        if (!isValidTaskId(id)) return false
        val root = directory(context).canonicalFile
        val file = File(root, "$id.json")
        if (Files.isSymbolicLink(file.toPath())) {
            val removedLink = file.delete() && !file.exists()
            if (removedLink) runCatching { ArchiveTaskCancellationGuard.clear(context, id) }
            return removedLink
        }
        if (file.parentFile?.canonicalFile != root) return false
        val removed = !file.exists() || (file.delete() && !file.exists())
        if (removed) runCatching { ArchiveTaskCancellationGuard.clear(context, id) }
        return removed
    }

    private fun writeTempDurably(file: File, content: String) {
        try {
            if (Files.isSymbolicLink(file.toPath())) throw IOException("归档队列暂存路径不安全")
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (bytes.size !in 1..1_000_000) throw IOException("归档队列记录大小无效")
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (error: Exception) {
            file.delete()
            throw IOException("无法持久化归档任务记录：${error.message}", error)
        }
    }

    private fun publish(temp: File, target: File) {
        try {
            if (Files.isSymbolicLink(temp.toPath()) || Files.isSymbolicLink(target.toPath())) {
                throw IOException("归档队列发布路径不安全")
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Exception) {
            temp.delete()
            throw IOException("无法安全更新归档任务记录：${error.message}", error)
        }
    }

    private fun nextCreatedAt(context: Context): Long {
        val prefs = context.getSharedPreferences("archive_direct_queue_order", Context.MODE_PRIVATE)
        val next = maxOf(System.currentTimeMillis() * 1_000L, prefs.getLong("last_created_at", 0L) + 1L)
        if (!prefs.edit().putLong("last_created_at", next).commit()) throw IOException("无法保存归档队列顺序")
        return next
    }

    private fun encodeData(data: Data): JSONObject {
        val values = JSONObject()
        data.keyValueMap.forEach { (key, value) ->
            if (value == null) return@forEach
            val encoded = when (value) {
                is String -> JSONObject().put("t", "s").put("v", value)
                is Boolean -> JSONObject().put("t", "b").put("v", value)
                is Int -> JSONObject().put("t", "i").put("v", value)
                is Long -> JSONObject().put("t", "l").put("v", value)
                is ByteArray -> JSONObject().put("t", "bytes").put("v", Base64.encodeToString(value, Base64.NO_WRAP))
                is Array<*> -> JSONObject().put("t", "strings").put("v", org.json.JSONArray(value.map { it?.toString() }))
                else -> throw IOException("归档任务参数包含不支持的数据类型：$key")
            }
            values.put(key, encoded)
        }
        return values
    }

    private fun decodeData(values: JSONObject): Data {
        val builder = Data.Builder()
        val keys = values.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = values.getJSONObject(key)
            when (item.getString("t")) {
                "s" -> builder.putString(key, item.getString("v"))
                "b" -> builder.putBoolean(key, item.getBoolean("v"))
                "i" -> builder.putInt(key, item.getInt("v"))
                "l" -> builder.putLong(key, item.getLong("v"))
                "bytes" -> builder.putByteArray(key, Base64.decode(item.getString("v"), Base64.DEFAULT))
                "strings" -> {
                    val array = item.getJSONArray("v")
                    builder.putStringArray(key, Array(array.length()) { index ->
                        if (array.isNull(index)) null else array.getString(index)
                    })
                }
                else -> throw IOException("归档任务参数类型无法识别：$key")
            }
        }
        return builder.build()
    }

    private fun read(file: File): Item {
        if (Files.isSymbolicLink(file.toPath()) || file.parentFile?.canonicalFile != file.canonicalFile.parentFile ||
            file.length() !in 1..1_000_000L) throw IOException("归档队列记录大小或路径无效")
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val id = json.getString("id")
        if (!isValidTaskId(id) || file.name != "$id.json") throw IOException("归档任务编号无效")
        val historyId = json.getLong("historyId").takeIf { it > 0L } ?: throw IOException("任务历史编号无效")
        val createdAt = json.getLong("createdAt").takeIf { it > 0L } ?: throw IOException("任务创建时间无效")
        val status = json.getString("status").takeIf { it in allowedStatuses }
            ?: throw IOException("归档任务状态无效")
        val data = decodeData(json.getJSONObject("payload"))
        val failed = json.optJSONArray("failedEntries")?.let { array ->
            (0 until minOf(array.length(), 80)).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }?.take(1000)
            }
        }.orEmpty()
        return Item(
            id, historyId, createdAt, status, data,
            json.optInt("entryCount", 0).coerceAtLeast(0), json.optLong("bytes", 0L).coerceAtLeast(0L),
            json.optString("error", "").take(1200), failed
        )
    }

    private fun isValidTaskId(id: String): Boolean = runCatching {
        UUID.fromString(id).toString().equals(id, ignoreCase = true)
    }.getOrDefault(false)
}
