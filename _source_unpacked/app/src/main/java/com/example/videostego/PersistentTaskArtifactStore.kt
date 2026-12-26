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

/**
 * Durable checkpoint for a fully generated core artifact.
 *
 * This is deliberately a phase-boundary checkpoint, not byte-offset crypto resume:
 * an interrupted engine run is discarded and restarted, while a completed engine
 * output survives process death during SAF publication and can be safely reused.
 */
internal object PersistentTaskArtifactStore {
    private const val VERSION = "1"
    private const val DIRECTORY = "persistent_task_artifacts"
    private const val MAX_URI_LENGTH = 1024

    fun taskDirectory(noBackupRoot: File, taskId: String): File {
        requireValidId(taskId)
        val root = File(noBackupRoot, DIRECTORY)
        if (Files.isSymbolicLink(root.toPath())) throw IOException("任务断点根目录不能是符号链接")
        val canonicalRoot = root.canonicalFile
        val directory = File(root, taskId)
        if (Files.isSymbolicLink(directory.toPath()) || directory.canonicalFile.parentFile != canonicalRoot) {
            throw IOException("任务断点目录路径不安全")
        }
        return directory
    }

    fun buildingFile(noBackupRoot: File, taskId: String): File {
        val dir = taskDirectory(noBackupRoot, taskId)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建任务断点目录")
        val building = File(dir, "core-output.building")
        if (Files.isSymbolicLink(building.toPath())) throw IOException("核心处理暂存文件不能是符号链接")
        return building
    }

    fun completedFile(noBackupRoot: File, taskId: String): File {
        val directory = taskDirectory(noBackupRoot, taskId)
        val properties = readCheckpoint(noBackupRoot, taskId)
        return resolveArtifactFile(directory, properties) ?: File(directory, "core-output.bin")
    }

    /** Remove an uncommitted engine output, retaining only a verified checkpoint. */
    fun discardIncomplete(noBackupRoot: File, taskId: String) {
        val dir = taskDirectory(noBackupRoot, taskId)
        if (!dir.exists()) return
        val journal = File(dir, "checkpoint.properties")
        val properties = readCheckpoint(noBackupRoot, taskId)
        val referencedArtifact = resolveArtifactFile(dir, properties)
            ?.takeIf { it.isFile && it.length() > 0L }
        if (referencedArtifact == null) journal.delete()
        // Stream the task directory: checkpoint folders may accumulate failed outputs,
        // and listFiles() would allocate an additional array proportional to that count.
        if (dir.isDirectory && !Files.isSymbolicLink(dir.toPath())) {
            runCatching {
                Files.newDirectoryStream(dir.toPath()).use { entries ->
                    for (entry in entries) {
                        val file = entry.toFile()
                        if (file.isFile && (file.name == "core-output.bin" ||
                                file.name.startsWith("core-output-") && file.name.endsWith(".bin")) &&
                            file.canonicalFile != referencedArtifact?.canonicalFile) {
                            file.delete()
                        }
                    }
                }
            }
        }
        File(dir, "core-output.building").delete()
    }

    data class Artifact(val file: File, val sha256: String)

    fun findCompleted(
        noBackupRoot: File,
        taskId: String,
        inputSignature: String,
        digest: (File) -> String
    ): File? = findCompletedArtifact(noBackupRoot, taskId, inputSignature, digest)?.file

    /** Returns the digest already computed for checkpoint verification, avoiding a second scan. */
    fun findCompletedArtifact(
        noBackupRoot: File,
        taskId: String,
        inputSignature: String,
        digest: (File) -> String
    ): Artifact? {
        if (inputSignature.isBlank() || inputSignature.length > 512) return null
        val dir = taskDirectory(noBackupRoot, taskId)
        val journal = File(dir, "checkpoint.properties")
        if (!journal.isFile || Files.isSymbolicLink(journal.toPath()) || journal.length() !in 1..64_000L) return null
        return try {
            val properties = Properties().apply { FileInputStream(journal).use { load(it) } }
            val artifact = resolveArtifactFile(dir, properties) ?: return null
            if (!artifact.isFile || artifact.length() <= 0L ||
                properties.getProperty("version") != VERSION ||
                properties.getProperty("taskId") != taskId ||
                properties.getProperty("inputSignature") != inputSignature ||
                properties.getProperty("length") != artifact.length().toString()) {
                null
            } else {
                val actualDigest = digest(artifact)
                if (properties.getProperty("sha256") != actualDigest) null
                else Artifact(artifact, actualDigest)
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            // Do not turn a user cancellation during a large-file hash into a cache miss.
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** Compatibility wrapper for callers that only need the committed file. */
    fun commit(
        noBackupRoot: File,
        taskId: String,
        building: File,
        inputSignature: String,
        digest: (File) -> String
    ): File = commitWithDigest(noBackupRoot, taskId, building, inputSignature, digest).file

    /** Commit only after the engine has returned successfully and input checks passed. */
    fun commitWithDigest(
        noBackupRoot: File,
        taskId: String,
        building: File,
        inputSignature: String,
        digest: (File) -> String
    ): Artifact {
        if (inputSignature.isBlank() || inputSignature.length > 512) throw IOException("核心处理输入签名无效")
        val dir = taskDirectory(noBackupRoot, taskId)
        if (building.canonicalFile.parentFile != dir.canonicalFile ||
            building.name != "core-output.building" || Files.isSymbolicLink(building.toPath()) ||
            !building.isFile || building.length() <= 0L) {
            throw IOException("核心处理断点文件无效")
        }
        FileOutputStream(building, true).use { it.fd.sync() }
        val outputDigest = digest(building)
        val journal = File(dir, "checkpoint.properties")
        val artifactName = "core-output-${UUID.randomUUID()}.bin"
        val artifact = File(dir, artifactName)
        val journalTemp = File(dir, ".checkpoint-${UUID.randomUUID()}.tmp")
        try {
            if (artifact.exists() || Files.isSymbolicLink(artifact.toPath()) || Files.isSymbolicLink(journalTemp.toPath())) {
                throw IOException("核心处理断点目标路径不安全")
            }
            try {
                Files.move(building.toPath(), artifact.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                if (!building.renameTo(artifact)) throw IOException("核心处理结果提交失败")
            }
            FileOutputStream(artifact, true).use { it.fd.sync() }
            val properties = Properties().apply {
                setProperty("version", VERSION)
                setProperty("taskId", taskId)
                setProperty("inputSignature", inputSignature)
                setProperty("fileName", artifactName)
                setProperty("length", artifact.length().toString())
                setProperty("sha256", outputDigest)
            }
            FileOutputStream(journalTemp).use { output ->
                properties.store(output, "VideoStego task artifact checkpoint")
                output.fd.sync()
            }
            if (journalTemp.length() !in 1..64_000L) throw IOException("核心处理断点清单过大")
            try {
                Files.move(journalTemp.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(journalTemp.toPath(), journal.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // The new checkpoint is now authoritative. Only now remove the previous
            // artifact and any unreferenced legacy/failed-commit outputs.
            if (dir.isDirectory && !Files.isSymbolicLink(dir.toPath())) {
                Files.newDirectoryStream(dir.toPath()).use { entries ->
                    for (entry in entries) {
                        val file = entry.toFile()
                        if (file.isFile && (file.name == "core-output.bin" ||
                                file.name.startsWith("core-output-") && file.name.endsWith(".bin")) &&
                            file.canonicalFile != artifact.canonicalFile) {
                            runCatching { file.delete() }
                        }
                    }
                }
            }
            return Artifact(artifact, outputDigest)
        } finally {
            journalTemp.delete()
        }
    }


    /** SAF publication receipt for the single embedded carrier output. */
    fun publishedUri(noBackupRoot: File, taskId: String): String? =
        readCheckpoint(noBackupRoot, taskId)?.getProperty("publishedUri")?.takeIf { it.isNotBlank() }

    /** Exact SAF documents created by this task before publication completed. */
    fun pendingUris(noBackupRoot: File, taskId: String): List<String> {
        val properties = readCheckpoint(noBackupRoot, taskId) ?: return emptyList()
        val count = properties.getProperty("pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
        val values = (0 until count).mapNotNull {
            properties.getProperty("pendingUri.$it")?.takeIf { value -> value.isNotBlank() && value.length <= MAX_URI_LENGTH }
        }
        return (values + listOfNotNull(
            properties.getProperty("pendingUri")?.takeIf { it.isNotBlank() && it.length <= MAX_URI_LENGTH }
        )).distinct()
    }

    fun markPendingUri(noBackupRoot: File, taskId: String, uri: String) {
        require(uri.isNotBlank() && uri.length <= MAX_URI_LENGTH)
        updateCheckpoint(noBackupRoot, taskId) { properties ->
            val count = properties.getProperty("pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
            val existing = (0 until count).mapNotNull { properties.getProperty("pendingUri.$it") }
            if (uri !in existing) {
                if (existing.size >= 32) throw IOException("隐藏输出创建的 SAF 暂存文档过多")
                properties.setProperty("pendingUri.${existing.size}", uri)
                properties.setProperty("pendingUri.count", (existing.size + 1).toString())
            }
            properties.setProperty("pendingUri", uri)
        }
    }

    fun markPublishedUri(noBackupRoot: File, taskId: String, uri: String) {
        require(uri.isNotBlank() && uri.length <= MAX_URI_LENGTH)
        updateCheckpoint(noBackupRoot, taskId) { it.setProperty("publishedUri", uri) }
    }

    fun clearPendingUris(noBackupRoot: File, taskId: String) = updateCheckpoint(noBackupRoot, taskId) { properties ->
        val count = properties.getProperty("pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
        repeat(count) { properties.remove("pendingUri.$it") }
        properties.remove("pendingUri.count")
        properties.remove("pendingUri")
    }

    fun clearPublishedUri(noBackupRoot: File, taskId: String) =
        updateCheckpoint(noBackupRoot, taskId) { it.remove("publishedUri") }

    fun clearPublication(noBackupRoot: File, taskId: String) = updateCheckpoint(noBackupRoot, taskId) { properties ->
        val count = properties.getProperty("pendingUri.count")?.toIntOrNull()?.coerceIn(0, 32) ?: 0
        repeat(count) { properties.remove("pendingUri.$it") }
        properties.remove("pendingUri.count")
        properties.remove("pendingUri")
        properties.remove("publishedUri")
    }

    private fun readCheckpoint(root: File, taskId: String): Properties? {
        val directory = taskDirectory(root, taskId).canonicalFile
        val file = File(directory, "checkpoint.properties")
        if (file.parentFile?.canonicalFile != directory || Files.isSymbolicLink(file.toPath()) ||
            !file.isFile || file.length() !in 1..64_000L) return null
        return runCatching {
            Properties().apply { FileInputStream(file).use { load(it) } }
        }.getOrNull()?.takeIf {
            it.getProperty("version") == VERSION && it.getProperty("taskId") == taskId
        }
    }

    private fun resolveArtifactFile(directory: File, properties: Properties?): File? {
        properties ?: return null
        val name = properties.getProperty("fileName")?.takeIf { it.isNotBlank() } ?: "core-output.bin"
        if (name != "core-output.bin" && !name.matches(Regex("core-output-[0-9a-fA-F-]{36}\\.bin"))) return null
        val canonicalDirectory = directory.canonicalFile
        val artifact = File(canonicalDirectory, name)
        if (artifact.parentFile?.canonicalFile != canonicalDirectory || Files.isSymbolicLink(artifact.toPath())) return null
        return artifact
    }

    private fun updateCheckpoint(root: File, taskId: String, update: (Properties) -> Unit) {
        val directory = taskDirectory(root, taskId).canonicalFile
        val checkpoint = File(directory, "checkpoint.properties")
        if (checkpoint.parentFile?.canonicalFile != directory || Files.isSymbolicLink(checkpoint.toPath()) ||
            !checkpoint.isFile || checkpoint.length() !in 1..64_000L) throw IOException("隐藏结果断点清单不存在或路径不安全")
        val properties = Properties().apply { FileInputStream(checkpoint).use { load(it) } }
        if (properties.getProperty("version") != VERSION || properties.getProperty("taskId") != taskId) {
            throw IOException("隐藏结果断点清单版本或任务编号无效")
        }
        update(properties)
        val temp = File(directory, ".checkpoint-${UUID.randomUUID()}.tmp")
        try {
            if (Files.isSymbolicLink(temp.toPath())) throw IOException("隐藏输出发布暂存路径不安全")
            FileOutputStream(temp).use { out -> properties.store(out, "VideoStego task artifact checkpoint"); out.fd.sync() }
            if (temp.length() !in 1..64_000L) throw IOException("隐藏输出发布记录过大")
            try { Files.move(temp.toPath(), checkpoint.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), checkpoint.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }

    fun clear(noBackupRoot: File, taskId: String): Boolean {
        val dir = taskDirectory(noBackupRoot, taskId)
        return !dir.exists() || dir.deleteRecursively()
    }

    private fun requireValidId(taskId: String) {
        if (runCatching { UUID.fromString(taskId).toString() == taskId }.getOrDefault(false).not()) {
            throw IllegalArgumentException("任务编号无效")
        }
    }
}
