package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** Durable, task-scoped checkpoint for fully extracted files before SAF publication. */
internal object PersistentTaskExtractionStore {
    data class Item(val file: File, val displayName: String, val length: Long, val sha256: String)
    private const val VERSION = "1"
    private const val ROOT = "persistent_task_extractions"

    private fun dir(root: File, taskId: String): File {
        requireValidId(taskId)
        val base = File(root, ROOT)
        if (Files.isSymbolicLink(base.toPath())) throw IOException("提取断点根目录不安全")
        val canonicalBase = base.canonicalFile
        val directory = File(base, taskId)
        if (Files.isSymbolicLink(directory.toPath()) || directory.canonicalFile.parentFile != canonicalBase) {
            throw IOException("提取断点目录路径不安全")
        }
        return directory
    }

    /**
     * Prepares the task workspace. When an input signature is supplied, a matching
     * incomplete workspace is retained so SGCM0003 per-block decrypt journals survive
     * a process restart. A different source signature invalidates the old workspace.
     * The legacy no-signature overload keeps its previous clean-start behavior.
     */
    fun prepareWorkingDirectory(root: File, taskId: String, inputSignature: String? = null): File {
        val directory = dir(root, taskId)
        if (inputSignature == null) {
            if (directory.exists() && !directory.deleteRecursively()) throw IOException("无法清理无效的提取断点")
        } else {
            if (inputSignature.isBlank() || inputSignature.length > 512) throw IOException("提取输入签名无效")
            val marker = File(directory, "work.signature")
            if (Files.isSymbolicLink(marker.toPath()) || marker.isFile && marker.length() > 512L) {
                throw IOException("提取输入签名文件不安全")
            }
            val previous = marker.takeIf { it.isFile }?.readText(Charsets.UTF_8)
            if (directory.exists() && previous != inputSignature) {
                // A task ID should normally bind to one immutable request, but keep
                // publication ownership even if its input signature is unexpectedly
                // replaced. Payload work is invalidated; SAF receipts are not.
                migratePublicationMetadata(root, taskId)
                Files.newDirectoryStream(directory.toPath()).use { children ->
                    for (path in children) {
                        val child = path.toFile()
                        if (child.name == "publication.properties") continue
                        if (Files.isSymbolicLink(path)) throw IOException("提取断点包含不安全符号链接")
                        val deleted = if (child.isDirectory) child.deleteRecursively() else child.delete()
                        if (!deleted && child.exists()) throw IOException("无法清理来源已变化的提取断点")
                    }
                }
            }
            if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建提取断点目录")
            if (!marker.isFile || marker.readText(Charsets.UTF_8) != inputSignature) {
                val temp = File(directory, ".work.signature.${UUID.randomUUID()}.tmp")
                try {
                    if (Files.isSymbolicLink(temp.toPath())) throw IOException("提取输入签名暂存路径不安全")
                    FileOutputStream(temp).use { output ->
                        output.write(inputSignature.toByteArray(Charsets.UTF_8))
                        output.fd.sync()
                    }
                    try { Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                    catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally { temp.delete() }
            }
            // Publication ownership is kept separately from extracted-file integrity.
            // If an item checkpoint is corrupt, rebuilding it must not erase SAF receipts:
            // a final document may already have been published before process death.
            migratePublicationMetadata(root, taskId)
            // A stale/corrupt final manifest must not block reconstruction, but the
            // task-owned .work directory, publication receipts, and authenticated
            // SGCM0003 journals remain available for recovery.
            File(directory, "manifest.properties").delete()
            Files.newDirectoryStream(directory.toPath()).use { children ->
                for (path in children) {
                    val child = path.toFile()
                    if (!Files.isSymbolicLink(path) && child.isFile && child.name.startsWith("item-")) {
                        if (!child.delete() && child.exists()) throw IOException("无法清理失效的提取项目断点")
                    }
                }
            }
        }
        val work = File(directory, ".work")
        if (Files.isSymbolicLink(work.toPath())) throw IOException("提取工作目录不能是符号链接")
        if (work.exists() && !work.isDirectory) throw IOException("提取工作路径无效")
        if (!work.exists() && !work.mkdirs()) throw IOException("无法创建持久化提取工作目录")
        return work
    }

    fun load(root: File, taskId: String, inputSignature: String,
             digest: (File) -> String): List<Item>? {
        val directory = dir(root, taskId).canonicalFile
        val p = readManifest(root, taskId) ?: return null
        return try {
            val count = p.getProperty("count")?.toIntOrNull() ?: return null
            if (p.getProperty("version") != VERSION || p.getProperty("taskId") != taskId ||
                p.getProperty("inputSignature") != inputSignature || count !in 1..10000) return null
            val result = ArrayList<Item>(count)
            repeat(count) { index ->
                val file = File(directory, "item-${index.toString().padStart(5, '0')}.bin")
                if (file.parentFile?.canonicalFile != directory || Files.isSymbolicLink(file.toPath())) return null
                val length = p.getProperty("item.$index.length")?.toLongOrNull() ?: return null
                val sha = p.getProperty("item.$index.sha256") ?: return null
                val name = p.getProperty("item.$index.name") ?: return null
                if (!file.isFile || file.length() != length || digest(file) != sha) return null
                result += Item(file, name, length, sha)
            }
            result
        } catch (cancelled: java.util.concurrent.CancellationException) {
            // Cancellation is a control signal, not evidence of a corrupt checkpoint.
            // Propagating it prevents the caller from deleting a valid large extraction.
            throw cancelled
        } catch (_: Exception) { null }
    }

    /** Moves complete extracted files into the stable task workspace, syncs them, and atomically commits the manifest. */
    fun commit(root: File, taskId: String, inputSignature: String, source: List<Pair<File, String>>,
               isCancelled: () -> Boolean, digest: (File) -> String): List<Item> {
        if (source.isEmpty() || source.size > 10000) throw IOException("提取文件清单无效")
        val directory = dir(root, taskId)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建提取断点目录")
        val entries = ArrayList<Item>(source.size)
        source.forEachIndexed { index, (input, name) ->
            if (isCancelled()) throw java.util.concurrent.CancellationException("提取结果暂存已取消")
            if (!input.isFile || name.isBlank()) throw IOException("提取结果文件无效：$name")
            val canonicalInput = input.canonicalFile
            val workRoot = File(directory, ".work").canonicalFile
            if (canonicalInput.parentFile == null || !canonicalInput.toPath().startsWith(workRoot.toPath())) {
                throw IOException("提取结果不属于当前任务工作目录：$name")
            }
            FileOutputStream(canonicalInput, true).use { it.fd.sync() }
            if (name.isBlank() || name.length > 1024) throw IOException("提取输出名称无效")
            val target = File(directory, "item-${index.toString().padStart(5, '0')}.bin")
            if (Files.isSymbolicLink(target.toPath())) throw IOException("提取断点目标路径不安全")
            try { Files.move(
                canonicalInput.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            ) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(canonicalInput.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            FileOutputStream(target, true).use { it.fd.sync() }
            entries += Item(target, name, target.length(), digest(target))
        }
        val p = Properties().apply {
            setProperty("version", VERSION); setProperty("taskId", taskId)
            setProperty("inputSignature", inputSignature); setProperty("count", entries.size.toString())
            entries.forEachIndexed { index, item ->
                setProperty("item.$index.name", item.displayName)
                setProperty("item.$index.length", item.length.toString())
                setProperty("item.$index.sha256", item.sha256)
            }
        }
        val temp = File(directory, ".manifest-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out -> p.store(out, "VideoStego extraction checkpoint"); out.fd.sync() }
            val manifest = File(directory, "manifest.properties")
            try { Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
        return entries
    }


    fun outputName(root: File, taskId: String, index: Int): String? =
        readPublication(root, taskId)?.getProperty("item.$index.outputName")
            ?: readManifest(root, taskId)?.getProperty("item.$index.outputName")

    fun publishedUri(root: File, taskId: String, index: Int): String? =
        (readPublication(root, taskId)?.getProperty("item.$index.publishedUri")
            ?: readManifest(root, taskId)?.getProperty("item.$index.publishedUri"))?.takeIf { it.isNotBlank() }

    /** SAF receipts live in a sidecar so corrupt/rebuilt payload manifests cannot orphan outputs. */
    fun pendingUris(root: File, taskId: String, index: Int): List<String> {
        val publication = readPublication(root, taskId)
        val legacyManifest = readManifest(root, taskId)
        val count = publication?.getProperty("item.$index.pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32)
            ?: legacyManifest?.getProperty("item.$index.pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
        val values = (0 until count).mapNotNull { slot ->
            (publication?.getProperty("item.$index.pendingUri.$slot")
                ?: legacyManifest?.getProperty("item.$index.pendingUri.$slot"))?.takeIf { it.isNotBlank() }
        }
        val legacy = (publication?.getProperty("item.$index.pendingUri")
            ?: legacyManifest?.getProperty("item.$index.pendingUri"))?.takeIf { it.isNotBlank() }
        return (values + listOfNotNull(legacy)).distinct()
    }

    fun pendingUrisForTask(root: File, taskId: String): Map<Int, List<String>> {
        val publication = readPublication(root, taskId)
        val manifest = readManifest(root, taskId)
        val count = maxOf(
            publication?.getProperty("count")?.toIntOrNull() ?: 0,
            manifest?.getProperty("count")?.toIntOrNull() ?: 0
        ).coerceIn(0, 10000)
        return (0 until count).mapNotNull { index ->
            val values = pendingUris(root, taskId, index)
            if (values.isEmpty()) null else index to values
        }.toMap()
    }

    fun pendingUri(root: File, taskId: String, index: Int): String? = pendingUris(root, taskId, index).lastOrNull()

    fun markPendingUri(root: File, taskId: String, index: Int, uri: String) {
        require(uri.isNotBlank())
        updatePublication(root, taskId) { properties ->
            val prefix = "item.$index.pendingUri."
            val count = properties.getProperty("item.$index.pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
            val existing = (0 until count).mapNotNull { properties.getProperty(prefix + it) }
            if (uri !in existing) {
                if (existing.size >= 32) throw IOException("单个提取文件创建的 SAF 暂存文档过多")
                properties.setProperty(prefix + existing.size, uri)
                properties.setProperty("item.$index.pendingUri.count", (existing.size + 1).toString())
            }
            properties.setProperty("item.$index.pendingUri", uri)
            properties.setProperty("count", maxOf(properties.getProperty("count")?.toIntOrNull() ?: 0, index + 1).toString())
        }
    }

    fun clearPendingUri(root: File, taskId: String, index: Int) {
        updatePublication(root, taskId) { properties ->
            val prefix = "item.$index.pendingUri."
            val count = properties.getProperty(prefix + "count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
            repeat(count) { properties.remove(prefix + it) }
            properties.remove(prefix + "count")
            properties.remove("item.$index.pendingUri")
        }
    }

    fun clearPublished(root: File, taskId: String, index: Int) =
        updatePublication(root, taskId) { it.remove("item.$index.publishedUri") }

    fun setOutputName(root: File, taskId: String, index: Int, name: String) {
        require(name.isNotBlank())
        updatePublication(root, taskId) {
            it.setProperty("item.$index.outputName", name)
            it.setProperty("count", maxOf(it.getProperty("count")?.toIntOrNull() ?: 0, index + 1).toString())
        }
    }

    fun markPublished(root: File, taskId: String, index: Int, uri: String, name: String) {
        require(uri.isNotBlank() && name.isNotBlank())
        updatePublication(root, taskId) {
            it.setProperty("item.$index.outputName", name)
            it.setProperty("item.$index.publishedUri", uri)
            it.setProperty("count", maxOf(it.getProperty("count")?.toIntOrNull() ?: 0, index + 1).toString())
        }
    }

    private fun publicationFile(root: File, taskId: String): File = File(dir(root, taskId), "publication.properties")

    private fun readPublication(root: File, taskId: String): Properties? {
        val directory = dir(root, taskId).canonicalFile
        val file = File(directory, "publication.properties")
        if (file.parentFile?.canonicalFile != directory || Files.isSymbolicLink(file.toPath()) ||
            !file.isFile || file.length() !in 1..16_000_000L) return null
        return runCatching { Properties().apply { FileInputStream(file).use { load(it) } } }.getOrNull()
    }

    /** One-time migration for tasks created before publication.properties existed. */
    private fun migratePublicationMetadata(root: File, taskId: String) {
        val target = publicationFile(root, taskId)
        if (target.isFile) return
        val legacy = readManifest(root, taskId) ?: return
        val migrated = Properties()
        val count = legacy.getProperty("count")?.toIntOrNull()?.coerceIn(0, 10000) ?: 0
        migrated.setProperty("count", count.toString())
        for (index in 0 until count) {
            val prefix = "item.$index."
            listOf("outputName", "publishedUri", "pendingUri", "pendingUri.count").forEach { suffix ->
                legacy.getProperty(prefix + suffix)?.let { migrated.setProperty(prefix + suffix, it) }
            }
            val pendingCount = legacy.getProperty(prefix + "pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
            repeat(pendingCount) { slot ->
                legacy.getProperty(prefix + "pendingUri.$slot")?.let { migrated.setProperty(prefix + "pendingUri.$slot", it) }
            }
        }
        if (migrated.size > 1) writePropertiesAtomically(target, migrated, "VideoStego extraction publication receipts")
    }

    private fun updatePublication(root: File, taskId: String, update: (Properties) -> Unit) {
        val directory = dir(root, taskId)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建提取发布记录目录")
        migratePublicationMetadata(root, taskId)
        val target = publicationFile(root, taskId)
        val properties = readPublication(root, taskId) ?: Properties()
        update(properties)
        writePropertiesAtomically(target, properties, "VideoStego extraction publication receipts")
    }

    private fun writePropertiesAtomically(target: File, properties: Properties, comment: String) {
        if (Files.isSymbolicLink(target.toPath())) throw IOException("提取发布记录路径不安全")
        val temp = File(target.parentFile, ".${target.name}-${UUID.randomUUID()}.tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("提取发布记录暂存路径不安全")
            FileOutputStream(temp).use { out -> properties.store(out, comment); out.fd.sync() }
            if (temp.length() !in 1..16_000_000L) throw IOException("提取发布记录大小无效")
            try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }

    private fun readManifest(root: File, taskId: String): Properties? {
        val directory = dir(root, taskId).canonicalFile
        val file = File(directory, "manifest.properties")
        if (file.parentFile?.canonicalFile != directory || Files.isSymbolicLink(file.toPath()) ||
            !file.isFile || file.length() !in 1..16_000_000L) return null
        return runCatching { Properties().apply { FileInputStream(file).use { load(it) } } }.getOrNull()
    }

    private fun updateManifest(root: File, taskId: String, update: (Properties) -> Unit) {
        val directory = dir(root, taskId).canonicalFile
        val manifest = File(directory, "manifest.properties")
        if (manifest.parentFile?.canonicalFile != directory || Files.isSymbolicLink(manifest.toPath()) ||
            !manifest.isFile || manifest.length() !in 1..16_000_000L) throw IOException("提取断点清单不存在或路径不安全")
        val properties = Properties().apply { FileInputStream(manifest).use { load(it) } }
        update(properties)
        val temp = File(directory, ".manifest-${UUID.randomUUID()}.tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("提取断点暂存路径不安全")
            FileOutputStream(temp).use { out -> properties.store(out, "VideoStego extraction checkpoint"); out.fd.sync() }
            if (temp.length() !in 1..16_000_000L) throw IOException("提取断点清单大小无效")
            try { Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }

    fun clear(root: File, taskId: String): Boolean {
        val directory = dir(root, taskId)
        if (Files.isSymbolicLink(directory.toPath())) return false
        return !directory.exists() || directory.deleteRecursively()
    }

    private fun requireValidId(taskId: String) {
        if (runCatching { UUID.fromString(taskId).toString() == taskId }.getOrDefault(false).not())
            throw IllegalArgumentException("任务编号无效")
    }
}
