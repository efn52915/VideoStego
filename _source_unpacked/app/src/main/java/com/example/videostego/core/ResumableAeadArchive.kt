package com.example.videostego.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Multi-file SGCM0003 coordinator.
 *
 * Each input is encrypted to its own resumable SGCM0003 payload. The encrypted
 * manifest is published only after every payload has completed and has been
 * re-hashed. A carrier adapter can then package this directory without keeping
 * ZIP/Deflater state alive across process death.
 */
internal object ResumableAeadArchive {
    private const val MANIFEST_NAME = "manifest.sg3m"
    private const val MAX_MANIFEST_BYTES = 64 * 1024 * 1024

    data class Input(val relativePath: String, val file: File)
    data class Progress(val completedBytes: Long, val totalBytes: Long, val currentPath: String)
    data class Package(val directory: File, val manifest: File, val payloads: List<File>, val archiveId: ByteArray)

    fun encrypt(
        inputs: List<Input>,
        outputDirectory: File,
        taskId: String,
        key: SecretKeySpec,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        syncBatchChunks: Int = 8
    ): Package {
        validateTaskId(taskId)
        validateKey(key)
        require(inputs.isNotEmpty()) { "至少需要一个待隐藏文件" }
        val ordered = inputs.sortedBy { it.relativePath }
        validateInputs(ordered)
        if (!outputDirectory.exists() && !outputDirectory.mkdirs()) throw IOException("无法创建 SGCM0003 工作目录")
        if (!outputDirectory.isDirectory) throw IOException("SGCM0003 工作路径不是目录")
        val root = outputDirectory.canonicalFile
        if (ordered.any { it.file.canonicalFile.toPath().startsWith(root.toPath()) }) {
            throw IOException("输入源文件不能位于 SGCM0003 输出工作目录内")
        }
        val manifestFile = File(root, MANIFEST_NAME)
        // Never leave an older manifest advertising a package while a new run is in progress.
        if (manifestFile.exists() && !manifestFile.delete()) throw IOException("无法清除旧版加密清单")

        val total = ordered.fold(0L) { sum, input -> saturatingAdd(sum, input.file.length()) }
        var completedBefore = 0L
        val entries = ArrayList<ResumableAeadManifest.Entry>(ordered.size)
        val payloadFiles = ArrayList<File>(ordered.size)
        val archiveId = deriveArchiveId(key, taskId)
        try {
            ordered.forEach { input ->
                checkCancelled(cancelled)
                onProgress(Progress(completedBefore, total, input.relativePath))
                checkCancelled(cancelled)
                val pathBytes = input.relativePath.toByteArray(Charsets.UTF_8)
                val pathDigest = MessageDigest.getInstance("SHA-256").digest(pathBytes)
                pathBytes.fill(0)
                val token = pathDigest.toHex()
                val payloadName = "${token}.sgcm3"
                val fileTaskId = "${taskId}_${token.take(24)}".take(128)
                val payload = File(root, payloadName)
                var lastReported = 0L
                var sourceDigest: ByteArray? = null
                try {
                    ResumableAeadFile.encrypt(
                        source = input.file,
                        destination = payload,
                        taskId = fileTaskId,
                        key = key,
                        cancelled = cancelled,
                        syncBatchChunks = syncBatchChunks,
                        onSourceDigest = { digest -> sourceDigest = digest },
                        onProgress = { p ->
                            val local = p.completedBytes.coerceIn(lastReported, input.file.length())
                            lastReported = local
                            onProgress(Progress(saturatingAdd(completedBefore, local), total, input.relativePath))
                        }
                    )
                    checkCancelled(cancelled)
                    val digest = sourceDigest ?: throw IOException("SGCM0003 加密引擎未返回输入摘要")
                    sourceDigest = null // ownership moves into the manifest entry
                    if (input.file.length() < 0L) throw IOException("源文件大小无效")
                    entries += ResumableAeadManifest.Entry(
                        relativePath = input.relativePath,
                        payloadName = payloadName,
                        size = input.file.length(),
                        modifiedMillis = input.file.lastModified().coerceAtLeast(0L),
                        sha256 = digest
                    )
                    payloadFiles += payload
                    completedBefore = saturatingAdd(completedBefore, input.file.length())
                    onProgress(Progress(completedBefore, total, input.relativePath))
                } finally {
                    sourceDigest?.fill(0)
                    pathDigest.fill(0)
                }
            }

            checkCancelled(cancelled)
            val encoded = ResumableAeadManifest.encode(entries, archiveId, key)
            if (encoded.size > MAX_MANIFEST_BYTES) throw IOException("SGCM0003 加密清单超过大小限制")
            val temporary = File(root, ".$MANIFEST_NAME.$taskId.tmp")
            try {
                FileOutputStream(temporary).use { out ->
                    out.write(encoded)
                    out.fd.sync()
                }
                checkCancelled(cancelled)
                atomicReplace(temporary, manifestFile)
            } finally {
                encoded.fill(0)
                temporary.delete()
                entries.forEach { it.sha256.fill(0) }
            }
            return Package(root, manifestFile, payloadFiles.toList(), archiveId.copyOf())
        } finally {
            archiveId.fill(0)
            entries.forEach { it.sha256.fill(0) }
        }
    }

    /**
     * Decrypts all entries into a private sibling directory. The destination
     * directory appears only after every payload and manifest entry validates.
     */
    fun decrypt(
        packageDirectory: File,
        destinationDirectory: File,
        taskId: String,
        key: SecretKeySpec,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        preserveOnFailure: (Throwable) -> Boolean = { false },
        syncBatchChunks: Int = 8
    ): File {
        validateTaskId(taskId)
        validateKey(key)
        val root = packageDirectory.canonicalFile
        val manifestFile = File(root, MANIFEST_NAME)
        if (!manifestFile.isFile || manifestFile.length() !in 1..MAX_MANIFEST_BYTES.toLong()) {
            throw IOException("SGCM0003 加密清单不存在或长度无效")
        }
        val encoded = Files.readAllBytes(manifestFile.toPath())
        val entries = try {
            val archiveId = ResumableAeadManifest.archiveId(encoded)
            try { ResumableAeadManifest.decode(encoded, archiveId, key) }
            finally { archiveId.fill(0) }
        } finally { encoded.fill(0) }
        val parent = destinationDirectory.absoluteFile.parentFile ?: throw IOException("解压目标路径无效")
        if (!parent.exists() && !parent.mkdirs()) {
            entries.forEach { it.sha256.fill(0) }
            throw IOException("无法创建解压父目录")
        }
        val staging = File(parent, ".${destinationDirectory.name}.$taskId.sg3-extracting")
        if (destinationDirectory.exists()) {
            if (!destinationDirectory.isDirectory || Files.isSymbolicLink(destinationDirectory.toPath()) ||
                destinationDirectory.canonicalFile.parentFile != parent.canonicalFile) {
                entries.forEach { it.sha256.fill(0) }
                throw IOException("SGCM0003 已有解密目录无效")
            }
            // The destination may be left behind after a prior successful publish or a crash.
            // Names and lengths alone are not sufficient: same-length plaintext corruption
            // must not be mistaken for a completed, authenticated extraction.
            if (verifyDirectory(destinationDirectory, entries, cancelled, verifyContent = true)) {
                entries.forEach { it.sha256.fill(0) }
                return destinationDirectory
            }
            // A process may die after the completed directory is renamed into place
            // but before the extraction checkpoint store commits/moves its files.
            // Move it back into the task staging name and repair only missing/bad files.
            if (staging.exists() || !destinationDirectory.renameTo(staging)) {
                entries.forEach { it.sha256.fill(0) }
                throw IOException("无法恢复未完成的 SGCM0003 提取目录")
            }
        }
        if (staging.exists() && (!staging.isDirectory || staging.canonicalFile.parentFile != parent.canonicalFile)) {
            entries.forEach { it.sha256.fill(0) }
            throw IOException("SGCM0003 解密检查点目录无效")
        }
        if (!staging.exists()) {
            if (!staging.mkdirs()) {
                entries.forEach { it.sha256.fill(0) }
                throw IOException("无法创建私有解密目录")
            }
        }
        val total = entries.fold(0L) { sum, entry -> saturatingAdd(sum, entry.size) }
        var completed = 0L
        try {
            entries.forEach { entry ->
                checkCancelled(cancelled)
                val payload = File(root, entry.payloadName).canonicalFile
                if (payload.parentFile != root || !payload.isFile) throw IOException("SGCM0003 加密负载缺失或路径无效")
                val output = safeResolve(staging, entry.relativePath)
                val outputParent = output.parentFile ?: throw IOException("解密输出路径无效")
                if (!outputParent.exists() && !outputParent.mkdirs()) throw IOException("无法创建解密子目录")
                var alreadyValid = output.isFile && output.length() == entry.size
                if (alreadyValid) {
                    val existingDigest = digestFile(output, cancelled)
                    alreadyValid = MessageDigest.isEqual(existingDigest, entry.sha256)
                    existingDigest.fill(0)
                }
                if (!alreadyValid) {
                    if (output.exists() && (!output.isFile || Files.isSymbolicLink(output.toPath()) || !output.delete())) {
                        throw IOException("无法清理无效的 SGCM0003 暂存文件")
                    }
                    val pathToken = MessageDigest.getInstance("SHA-256")
                        .digest(entry.relativePath.toByteArray(Charsets.UTF_8)).toHex()
                    val fileTaskId = "${taskId}_${pathToken.take(24)}".take(128)
                    var streamedDigest: ByteArray? = null
                    try {
                        ResumableAeadFile.decryptResumable(
                            encryptedFile = payload,
                            destination = output,
                            taskId = fileTaskId,
                            key = key,
                            cancelled = cancelled,
                            onProgress = { p ->
                                val bounded = p.completedBytes.coerceIn(0L, entry.size)
                                onProgress(Progress(saturatingAdd(completed, bounded), total, entry.relativePath))
                            },
                            preserveOnFailure = preserveOnFailure,
                            syncBatchChunks = syncBatchChunks,
                            onPlaintextDigest = { digest -> streamedDigest = digest }
                        )
                        if (output.length() != entry.size) throw IOException("解密文件长度与清单不符")
                        val actual = streamedDigest ?: throw IOException("SGCM0003 解密引擎未返回明文摘要")
                        val valid = MessageDigest.isEqual(actual, entry.sha256)
                        if (!valid) throw IOException("解密文件摘要与清单不符")
                    } finally {
                        streamedDigest?.fill(0)
                    }
                }
                completed = saturatingAdd(completed, entry.size)
                onProgress(Progress(completed, total, entry.relativePath))
            }
            checkCancelled(cancelled)
            // Every staged file was already verified against its manifest digest by the
            // per-file decrypt or the alreadyValid check above; avoid a redundant full read.
            if (!verifyDirectory(staging, entries, cancelled, verifyContent = false)) throw IOException("SGCM0003 暂存目录与清单不一致")
            if (destinationDirectory.exists() || !staging.renameTo(destinationDirectory)) {
                throw IOException("无法原子提交解密目录")
            }
            return destinationDirectory
        } catch (e: CancellationException) {
            // Preserve the authenticated per-file decrypt journals and private staging tree.
            throw e
        } catch (e: Throwable) {
            if (!preserveOnFailure(e)) deleteTree(staging)
            throw e
        } finally {
            entries.forEach { it.sha256.fill(0) }
        }
    }

    private fun verifyDirectory(
        directory: File,
        entries: List<ResumableAeadManifest.Entry>,
        cancelled: () -> Boolean,
        verifyContent: Boolean
    ): Boolean {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return false
        val expected = entries.map { it.relativePath }.toSet()
        val actual = HashSet<String>()
        directory.walkTopDown().forEach { item ->
            checkCancelled(cancelled)
            if (Files.isSymbolicLink(item.toPath())) return false
            if (item.isFile) {
                val relative = item.relativeTo(directory).invariantSeparatorsPath
                if (!actual.add(relative)) return false
            }
        }
        if (actual != expected) return false
        entries.forEach { entry ->
            checkCancelled(cancelled)
            val file = safeResolve(directory, entry.relativePath)
            if (!file.isFile || file.length() != entry.size) return false
            if (verifyContent) {
                val actualDigest = digestFile(file, cancelled)
                val valid = try { MessageDigest.isEqual(actualDigest, entry.sha256) } finally { actualDigest.fill(0) }
                if (!valid) return false
            }
        }
        return true
    }

    private fun validateInputs(inputs: List<Input>) {
        val paths = HashSet<String>()
        inputs.forEach { input ->
            val path = input.relativePath
            if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || path.contains('\\') ||
                path.contains(':') || path.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                path.any { it.code < 0x20 }
            ) throw IOException("输入文件包含不安全相对路径")
            if (!paths.add(path)) throw IOException("输入文件包含重复路径")
            val segments = path.split('/')
            for (index in 1 until segments.size) {
                if (paths.contains(segments.take(index).joinToString("/"))) {
                    throw IOException("输入路径存在文件/目录前缀冲突")
                }
            }
            if (!input.file.isFile || !input.file.canRead()) throw IOException("输入文件不可读：$path")
        }
        paths.forEach { path ->
            if (paths.any { other -> other != path && other.startsWith(path + "/") }) {
                throw IOException("输入路径存在文件/目录前缀冲突")
            }
        }
    }

    private fun safeResolve(root: File, relativePath: String): File {
        val target = File(root, relativePath).canonicalFile
        if (target == root.canonicalFile || !target.path.startsWith(root.canonicalPath + File.separator)) {
            throw IOException("解密路径越界")
        }
        return target
    }

    private fun deriveArchiveId(key: SecretKeySpec, taskId: String): ByteArray {
        val raw = key.encoded
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(raw, "HmacSHA256"))
            val full = mac.doFinal(("SGCM0003-ARCHIVE-ID:" + taskId).toByteArray(Charsets.US_ASCII))
            try { full.copyOf(16) } finally { full.fill(0) }
        } finally { raw.fill(0) }
    }

    private fun digestFile(file: File, cancelled: () -> Boolean): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        file.inputStream().use { input ->
            while (true) {
                checkCancelled(cancelled)
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        buffer.fill(0)
        return digest.digest()
    }

    private fun atomicReplace(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (!source.renameTo(destination)) throw IOException("无法提交 SGCM0003 清单")
        }
    }

    private fun deleteTree(file: File) {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return
        // Never traverse a symlink while cleaning task-owned plaintext staging.
        if (Files.isSymbolicLink(file.toPath())) throw IOException("拒绝清理符号链接暂存项")
        if (file.isDirectory) {
            Files.newDirectoryStream(file.toPath()).use { stream ->
                for (path in stream) deleteTree(path.toFile())
            }
        }
        if (!file.delete() && file.exists()) throw IOException("无法清理私有解密暂存")
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("SGCM0003 多文件任务已取消")
    }

    private fun validateTaskId(taskId: String) {
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,96}"))) { "任务编号无效" }
    }

    private fun validateKey(key: SecretKeySpec) {
        require(key.algorithm.equals("AES", true) && key.encoded.size in setOf(16, 24, 32)) { "AES 密钥无效" }
    }

    private fun saturatingAdd(a: Long, b: Long): Long = if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
