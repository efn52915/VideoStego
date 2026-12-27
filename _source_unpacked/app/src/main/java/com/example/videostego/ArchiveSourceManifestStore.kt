package com.example.videostego

import android.content.Context
import androidx.work.Data
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Stores large archive source lists outside WorkManager Data / persisted queue payloads. */
internal object ArchiveSourceManifestStore {
    private const val DIRECTORY = "archive_source_manifests"

    private fun directory(context: Context): File {
        val dir = File(context.applicationContext.noBackupFilesDir, DIRECTORY)
        if (Files.isSymbolicLink(dir.toPath())) throw IOException("归档源清单目录不安全")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建归档源清单目录")
        if (!dir.isDirectory) throw IOException("归档源清单路径不是目录")
        return dir
    }

    fun write(context: Context, sources: List<File>): String {
        if (sources.isEmpty()) throw IOException("没有待压缩的文件")
        if (sources.size > 100_000) throw IOException("待归档项目数量过多")
        val id = UUID.randomUUID().toString()
        val dir = directory(context)
        val target = File(dir, "$id.json")
        val temp = File(dir, ".$id.tmp")
        if (target.exists() || Files.isSymbolicLink(target.toPath()) || Files.isSymbolicLink(temp.toPath())) {
            throw IOException("归档源清单目标路径已存在或不安全")
        }
        val json = JSONArray()
        sources.forEach { source ->
            if (!source.isAbsolute) throw IOException("归档源路径必须是绝对路径")
            json.put(source.absolutePath)
        }
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        if (payload.size > 16_000_000) throw IOException("归档源清单过大")
        try {
            FileOutputStream(temp).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath())
            }
            // Never prune a manifest referenced by any queue record. Failed/interrupted
            // jobs intentionally retain their source list for an explicit retry.
            // If the queue cannot be read, skip pruning rather than destroy task inputs.
            val referencedManifestPaths = runCatching {
                ArchiveDirectQueueStore.all(context.applicationContext)
                    .mapNotNull { item ->
                        item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
                            ?.let { raw -> runCatching { File(raw).canonicalPath }.getOrNull() }
                    }
                    .toSet() + target.canonicalPath
            }.getOrNull()
            if (referencedManifestPaths != null) {
                val manifests = runCatching {
                    ArrayList<File>().also { collected ->
                        Files.newDirectoryStream(dir.toPath()).use { stream ->
                            for (path in stream) {
                                val file = path.toFile()
                                if (file.isFile && file.extension == "json" && !Files.isSymbolicLink(path)) {
                                    collected += file
                                }
                            }
                        }
                    }
                }.getOrNull() ?: return target.absolutePath
                manifests.sortByDescending { it.lastModified() }
                val keepUnreferenced = (200 - referencedManifestPaths.size).coerceAtLeast(0)
                var retainedUnreferenced = 0
                manifests.forEach { manifest ->
                    val path = runCatching { manifest.canonicalPath }.getOrNull()
                    if (path in referencedManifestPaths) return@forEach
                    if (retainedUnreferenced < keepUnreferenced) retainedUnreferenced++
                    else runCatching { manifest.delete() }
                }
            }
            return target.absolutePath
        } catch (error: Exception) {
            temp.delete()
            throw IOException("保存归档源清单失败：${error.message}", error)
        }
    }

    /** Copy retry inputs so the original failed task keeps an independent retryable manifest. */
    fun copyForRetry(context: Context, input: Data): Data {
        val originalPath = input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)
            ?: return input
        val copiedPath = write(context, read(context, originalPath).map { File(it) })
        return try {
            Data.Builder().putAll(input)
                .putString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST, copiedPath)
                .build()
        } catch (error: Throwable) {
            delete(context, copiedPath)
            throw error
        }
    }

    /** Delete a manifest only after no remaining queue record references it. */
    fun deleteIfUnreferenced(context: Context, path: String?): Boolean {
        if (path.isNullOrBlank()) return true
        val target = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        val referenced = runCatching {
            ArchiveDirectQueueStore.all(context.applicationContext).any { item ->
                item.input.getString(PersistentFileTaskWorker.KEY_SOURCES_MANIFEST)?.let { raw ->
                    runCatching { File(raw).canonicalPath }.getOrNull() == target
                } == true
            }
        }.getOrElse { true }
        if (referenced) return false
        delete(context, path)
        return !exists(context, path)
    }

    fun exists(context: Context, path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return runCatching {
            val root = directory(context.applicationContext).canonicalFile
            val requested = File(path).absoluteFile
            if (requested.parentFile?.canonicalFile != root) return@runCatching false
            if (Files.isSymbolicLink(requested.toPath())) return@runCatching true
            val file = requested.canonicalFile
            file.parentFile == root && file.isFile
        }.getOrElse { true }
    }

    fun read(context: Context, path: String?): List<String> {
        if (path.isNullOrBlank()) return emptyList()
        if (!File(path).isAbsolute) throw IOException("归档源清单路径必须是绝对路径")
        val root = directory(context).canonicalFile
        val requested = File(path).absoluteFile
        if (requested.parentFile?.canonicalFile != root || Files.isSymbolicLink(requested.toPath())) {
            throw IOException("归档源清单路径不安全")
        }
        val file = requested.canonicalFile
        if (file.parentFile != root || !file.isFile) throw IOException("归档源清单不存在或路径无效")
        if (file.length() !in 2..16_000_000L) throw IOException("归档源清单大小无效")
        val json = JSONArray(file.readText(Charsets.UTF_8))
        if (json.length() == 0 || json.length() > 100_000) throw IOException("归档源清单项目数量无效")
        return List(json.length()) { index -> json.getString(index) }
    }

    fun delete(context: Context, path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val file = File(path).absoluteFile
            val root = directory(context).canonicalFile
            if (file.parentFile?.canonicalFile == root && !Files.isSymbolicLink(file.toPath())) file.delete()
        }
    }
}
