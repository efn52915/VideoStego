package com.example.videostego.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Single-file transport envelope for the SGCM0003 multi-file archive.
 * The manifest and each payload remain independently authenticated; this envelope
 * only makes the package transportable by the existing carrier adapters.
 */
internal object ResumableAeadBundle {
    private val MAGIC = "SG3BND01".toByteArray(Charsets.US_ASCII)
    private val SALT_MAGIC = "SG3SALT1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val MAX_MANIFEST_BYTES = 64 * 1024 * 1024
    private const val MAX_ENTRIES = 100_000
    private const val MAX_BUNDLE_BYTES = 64L * 1024L * 1024L * 1024L + 256L * 1024L * 1024L
    // Bundle packaging is sequential; cap this operation at 4 MiB so concurrent carrier
    // jobs do not each reserve a device-profile-sized 8–16 MiB temporary buffer.
    private val COPY_BUFFER get() = minOf(
        DevicePerformanceProfile.resolveRuntimeBufferSize(DevicePerformanceProfile.BUFFER_16M),
        DevicePerformanceProfile.BUFFER_4M
    )

    data class Progress(val completedBytes: Long, val totalBytes: Long, val currentPath: String)

    fun isBundle(file: File): Boolean {
        if (!file.isFile || file.length() < MAGIC.size + SALT_BYTES + 8L) return false
        return try {
            FileInputStream(file).use { input ->
                val actual = ByteArray(MAGIC.size)
                var offset = 0
                while (offset < actual.size) {
                    val count = input.read(actual, offset, actual.size - offset)
                    if (count < 0) return false
                    offset += count
                }
                MessageDigest.isEqual(actual, MAGIC)
            }
        } catch (_: Exception) { false }
    }

    fun encrypt(
        inputs: List<ResumableAeadArchive.Input>,
        destination: File,
        workDirectory: File,
        taskId: String,
        password: CharArray,
        tag: String,
        iterations: Int,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        onPackagingProgress: (completedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File {
        try {
            checkCancelled(cancelled)
            if (inputs.isEmpty()) throw IOException("至少需要一个隐藏文件")
            if (!workDirectory.exists() && !workDirectory.mkdirs()) throw IOException("无法创建 SGCM0003 持久化工作目录")
            if (!workDirectory.isDirectory) throw IOException("SGCM0003 工作路径无效")
            validateTag(tag)
            val salt = loadOrCreateSalt(File(workDirectory, "bundle.salt"))
            try {
                val key = StegoCrypto.deriveBundleKey(password, tag, salt, iterations)
                try {
                    val archive = ResumableAeadArchive.encrypt(
                        inputs = inputs,
                        outputDirectory = File(workDirectory, "archive"),
                        taskId = taskId,
                        key = key,
                        cancelled = cancelled,
                        syncBatchChunks = 8,
                        onProgress = { onProgress(Progress(it.completedBytes, it.totalBytes, it.currentPath)) }
                    )
                    checkCancelled(cancelled)
                    val parent = destination.absoluteFile.parentFile ?: throw IOException("SGCM0003 输出目录无效")
                    if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建 SGCM0003 输出目录")
                    val temporary = File(parent, ".${destination.name}.${UUID.randomUUID()}.sg3tmp")
                    try {
                        FileOutputStream(temporary).use { raw ->
                            DataOutputStream(raw).use { out ->
                                out.write(MAGIC)
                                out.write(salt)
                                val manifestBytes = archive.manifest.length()
                                if (manifestBytes !in 1..MAX_MANIFEST_BYTES.toLong()) throw IOException("SGCM0003 清单大小无效")
                                out.writeInt(manifestBytes.toInt())
                                FileInputStream(archive.manifest).use { input -> copy(input, out, manifestBytes, cancelled) }
                                out.writeInt(archive.payloads.size)
                                val packageTotal = archive.payloads.fold(0L) { acc, file ->
                                    if (Long.MAX_VALUE - acc < file.length()) Long.MAX_VALUE else acc + file.length()
                                }.coerceAtLeast(1L)
                                var packageDone = 0L
                                onPackagingProgress(0L, packageTotal)
                                archive.payloads.forEach { payload ->
                                    checkCancelled(cancelled)
                                    val name = payload.name.toByteArray(Charsets.US_ASCII)
                                    if (name.isEmpty() || name.size > 128) throw IOException("SGCM0003 负载名称无效")
                                    out.writeInt(name.size)
                                    out.write(name)
                                    val payloadLength = payload.length()
                                    out.writeLong(payloadLength)
                                    FileInputStream(payload).use { input ->
                                        val buffer = ByteArray(COPY_BUFFER)
                                        try {
                                            var remaining = payloadLength
                                            while (remaining > 0L) {
                                                checkCancelled(cancelled)
                                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                                if (count < 0) throw EOFException("SGCM0003 加密负载意外结束")
                                                if (count == 0) continue
                                                out.write(buffer, 0, count)
                                                remaining -= count
                                                packageDone += count
                                                onPackagingProgress(packageDone, packageTotal)
                                            }
                                        } finally { buffer.fill(0) }
                                    }
                                }
                                out.flush()
                                raw.fd.sync()
                            }
                        }
                        checkCancelled(cancelled)
                        atomicReplace(temporary, destination)
                    } finally { temporary.delete() }
                    // The single-file bundle is now the durable carrier payload. The per-entry
                    // encrypted files are no longer needed for carrier embedding or recovery;
                    // keeping both sets alive needlessly doubles multi-GB peak storage.
                    if (archive.directory.exists()) archive.directory.deleteRecursively()
                    return destination
                } finally { key.encoded.fill(0) }
            } finally { salt.fill(0) }
        } finally { password.fill('\u0000') }
    }

    fun decrypt(
        bundle: File,
        destinationDirectory: File,
        workDirectory: File,
        taskId: String,
        password: CharArray,
        tag: String,
        iterations: Int,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        preserveOnFailure: (Throwable) -> Boolean = { false },
        packageCopyFaultInjector: ((String) -> Unit)? = null
    ): File {
        if (!taskId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw IOException("SGCM0003 任务编号无效")
        if (!isBundle(bundle)) throw IOException("SGCM0003 负载标记无效")
        if (bundle.length() !in (MAGIC.size + SALT_BYTES + 8).toLong()..MAX_BUNDLE_BYTES) throw IOException("SGCM0003 负载大小无效")
        if (!workDirectory.exists() && !workDirectory.mkdirs()) throw IOException("无法创建 SGCM0003 提取工作目录")
        val workRoot = workDirectory.canonicalFile
        if (!workRoot.isDirectory || Files.isSymbolicLink(workRoot.toPath())) throw IOException("SGCM0003 提取工作目录无效")
        val packageDirectory = File(workRoot, "package_$taskId")
        if (packageDirectory.canonicalFile.parentFile != workRoot || Files.isSymbolicLink(packageDirectory.toPath())) {
            throw IOException("SGCM0003 包暂存目录越界或为符号链接")
        }
        var preservePackage = false
        try {
            validateTag(tag)
            val bundleDigest = sha256File(bundle, cancelled)
            val digestHex = bundleDigest.toHex()
            try {
                val salt = readBundleSalt(bundle)
                try {
                    val key = StegoCrypto.deriveBundleKey(password, tag, salt, iterations)
                    try {
                        if (!isStagedPackageReady(bundle, packageDirectory, digestHex, cancelled)) {
                            stageBundlePackage(bundle, packageDirectory, salt, key, bundleDigest, digestHex, cancelled, packageCopyFaultInjector)
                        }
                        checkCancelled(cancelled)
                        return ResumableAeadArchive.decrypt(
                            packageDirectory = packageDirectory,
                            destinationDirectory = destinationDirectory,
                            taskId = taskId,
                            key = key,
                            cancelled = cancelled,
                            onProgress = { progress ->
                                onProgress(Progress(progress.completedBytes, progress.totalBytes, progress.currentPath))
                            },
                            preserveOnFailure = preserveOnFailure,
                            syncBatchChunks = 8
                        )
                    } finally { key.encoded.fill(0) }
                } finally { salt.fill(0) }
            } finally { bundleDigest.fill(0) }
        } catch (e: EOFException) {
            val wrapped = IOException("SGCM0003 负载包意外结束", e)
            preservePackage = preserveOnFailure(wrapped)
            throw wrapped
        } catch (e: Throwable) {
            preservePackage = e is CancellationException || preserveOnFailure(e)
            throw e
        } finally {
            password.fill('\u0000')
            if (!preservePackage && packageDirectory.exists()) packageDirectory.deleteRecursively()
        }
    }

    private fun readBundleSalt(bundle: File): ByteArray {
        DataInputStream(FileInputStream(bundle)).use { input ->
            val magic = ByteArray(MAGIC.size).also(input::readFully)
            if (!MessageDigest.isEqual(magic, MAGIC)) throw IOException("SGCM0003 负载版本不支持")
            return ByteArray(SALT_BYTES).also(input::readFully)
        }
    }

    private fun stageBundlePackage(
        bundle: File,
        packageDirectory: File,
        expectedSalt: ByteArray,
        key: javax.crypto.spec.SecretKeySpec,
        initialBundleDigest: ByteArray,
        bundleDigestHex: String,
        cancelled: () -> Boolean,
        faultInjector: ((String) -> Unit)?
    ) {
        if (!packageDirectory.exists() && !packageDirectory.mkdirs()) throw IOException("无法创建 SGCM0003 包暂存目录")
        if (!packageDirectory.isDirectory || Files.isSymbolicLink(packageDirectory.toPath())) throw IOException("SGCM0003 包暂存目录无效")
        File(packageDirectory, ".complete").delete()
        File(packageDirectory, ".complete.tmp").delete()
        FileInputStream(bundle).use { raw ->
            DataInputStream(raw).use { input ->
                val magic = ByteArray(MAGIC.size).also(input::readFully)
                if (!MessageDigest.isEqual(magic, MAGIC)) throw IOException("SGCM0003 负载版本不支持")
                val bundleSalt = ByteArray(SALT_BYTES).also(input::readFully)
                try {
                    if (!MessageDigest.isEqual(bundleSalt, expectedSalt)) throw IOException("SGCM0003 密钥盐在读取期间发生变化")
                } finally { bundleSalt.fill(0) }
                val manifestLength = input.readInt()
                if (manifestLength !in 1..MAX_MANIFEST_BYTES) throw IOException("SGCM0003 清单长度无效")
                val manifest = File(packageDirectory, "manifest.sg3m")
                val manifestPart = File(packageDirectory, ".manifest.sg3m.part")
                try {
                    FileOutputStream(manifestPart).use { output ->
                        copy(input, output, manifestLength.toLong(), cancelled)
                        output.fd.sync()
                    }
                    atomicReplace(manifestPart, manifest)
                } finally { manifestPart.delete() }

                val entries = decodeManifest(manifest, key)
                try {
                    val count = input.readInt()
                    if (count != entries.size || count !in 1..MAX_ENTRIES) throw IOException("SGCM0003 负载数量与清单不一致")
                    val expectedNames = entries.mapTo(HashSet<String>(entries.size)) { it.payloadName }
                    // Check expected payload and per-payload journal names by pattern instead
                    // of materializing a second allow-list with four strings per entry.
                    java.nio.file.Files.newDirectoryStream(packageDirectory.toPath()).use { stream ->
                        for (path in stream) {
                            val child = path.toFile()
                            if (!ResumableAeadBundleStagingPolicy.isAllowedStagingName(child.name, expectedNames) &&
                                !child.deleteRecursively()) {
                                throw IOException("无法清理无效的 SGCM0003 暂存文件")
                            }
                        }
                    }
                    val seen = HashSet<String>(count)
                    repeat(count) {
                        checkCancelled(cancelled)
                        val nameLength = input.readInt()
                        if (nameLength !in 1..128) throw IOException("SGCM0003 负载名称长度无效")
                        val nameBytes = ByteArray(nameLength).also(input::readFully)
                        val name = try { String(nameBytes, Charsets.US_ASCII) } finally { nameBytes.fill(0) }
                        if (name !in expectedNames || !seen.add(name) || !name.matches(Regex("[A-Za-z0-9_-]{1,128}\\.sgcm3"))) {
                            throw IOException("SGCM0003 负载名称与清单不匹配")
                        }
                        val length = input.readLong()
                        if (length !in 1..bundle.length()) throw IOException("SGCM0003 负载长度无效")
                        val payload = File(packageDirectory, name)
                        if (payload.canonicalFile.parentFile != packageDirectory.canonicalFile || Files.isSymbolicLink(payload.toPath())) {
                            throw IOException("SGCM0003 负载路径越界")
                        }
                        val payloadOffset = raw.channel.position()
                        if (payloadOffset < 0L || length > bundle.length() - payloadOffset) throw IOException("SGCM0003 负载区间无效")
                        copyPayloadResumable(bundle, payloadOffset, packageDirectory, name, length, initialBundleDigest, cancelled, faultInjector)
                        raw.channel.position(payloadOffset + length)
                    }
                    if (seen != expectedNames || input.read() != -1) throw IOException("SGCM0003 包尾部或负载集合无效")
                } finally { entries.forEach { it.sha256.fill(0) } }
            }
        }
        // Do not hash the complete multi-GB bundle a second time here. Every copied
        // payload range has already been compared against its staged bytes, the manifest
        // is authenticated before use, and each encrypted entry is authenticated again
        // by AES-GCM during decryption. The initial bundle digest remains the durable
        // source identity in copy journals, so resumed copies cannot silently switch input.
        writePackageReadyMarker(packageDirectory, bundleDigestHex)
    }

    private fun copyPayloadResumable(
        bundle: File,
        sourceOffset: Long,
        directory: File,
        name: String,
        length: Long,
        bundleDigest: ByteArray,
        cancelled: () -> Boolean,
        faultInjector: ((String) -> Unit)?
    ) {
        val payload = File(directory, name)
        val part = File(directory, ".$name.part")
        val journal = File(directory, ".$name.resume")
        val sourceDigest = bundleDigest.copyOf()
        try {
            removeUnsafeStagingNode(part)
            removeUnsafeStagingNode(journal)
            if (payload.isFile && payload.length() == length) {
                val stagedDigest = digestRange(payload, 0L, length, cancelled)
                val sourceRangeDigest = digestRange(bundle, sourceOffset, length, cancelled)
                val matches = try { MessageDigest.isEqual(stagedDigest, sourceRangeDigest) }
                finally { stagedDigest.fill(0); sourceRangeDigest.fill(0) }
                if (matches) {
                    part.delete()
                    journal.delete()
                    return
                }
            }
            payload.delete()
            var committed = 0L
            var digest = MessageDigest.getInstance("SHA-256")
            val saved = readCopyJournal(journal, sourceDigest, length)
            if (saved != null) {
                if (part.isFile && part.length() >= saved.first && saved.first in 0L..length) {
                    val partPrefix = digestRange(part, 0L, saved.first, cancelled)
                    val sourcePrefix = digestRange(bundle, sourceOffset, saved.first, cancelled)
                    if (MessageDigest.isEqual(partPrefix, saved.second) && MessageDigest.isEqual(sourcePrefix, saved.second)) {
                        committed = saved.first
                        RandomAccessFile(part, "r").use { input ->
                            val buffer = ByteArray(COPY_BUFFER)
                            try {
                                var remaining = committed
                                while (remaining > 0L) {
                                    checkCancelled(cancelled)
                                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                    if (count < 0) throw EOFException("SGCM0003 暂存前缀意外结束")
                                    digest.update(buffer, 0, count)
                                    remaining -= count
                                }
                            } finally { buffer.fill(0) }
                        }
                    }
                    partPrefixClear(partPrefix = partPrefix, sourcePrefix = sourcePrefix, savedDigest = saved.second)
                } else saved.second.fill(0)
            }
            if (committed == 0L) {
                RandomAccessFile(part, "rw").use { it.setLength(0L); it.fd.sync() }
                journal.delete()
            } else {
                RandomAccessFile(part, "rw").use { it.setLength(committed); it.fd.sync() }
            }
            RandomAccessFile(bundle, "r").use { input ->
                RandomAccessFile(part, "rw").use { output ->
                    input.seek(sourceOffset + committed)
                    output.seek(committed)
                    val buffer = ByteArray(COPY_BUFFER)
                    var copied = committed
                    var lastCheckpoint = committed
                    try {
                        while (copied < length) {
                            checkCancelled(cancelled)
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), length - copied).toInt())
                            if (count < 0) throw EOFException("SGCM0003 负载意外结束")
                            if (count == 0) continue
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            copied += count
                            if (copied - lastCheckpoint >= COPY_CHECKPOINT_BYTES || copied == length) {
                                output.fd.sync()
                                val prefixDigest = (digest.clone() as MessageDigest).digest()
                                try { writeCopyJournal(journal, sourceDigest, length, copied, prefixDigest) }
                                finally { prefixDigest.fill(0) }
                                lastCheckpoint = copied
                                faultInjector?.invoke("payload_checkpoint")
                            }
                        }
                        output.fd.sync()
                    } finally { buffer.fill(0) }
                }
            }
            if (part.length() != length) throw IOException("SGCM0003 负载暂存长度不一致")
            // The streaming digest already covers the complete source payload: a resumed
            // prefix was fed into it above, and every newly copied byte is added in the
            // copy loop. Re-reading the source range here caused an additional full pass
            // over potentially multi-gigabyte carrier files. Only the staged output needs
            // a read-back pass; compare it with the digest accumulated during the copy.
            val stagedDigest = digestRange(part, 0L, length, cancelled)
            val copiedSourceDigest = digest.digest()
            try {
                if (!MessageDigest.isEqual(stagedDigest, copiedSourceDigest)) {
                    throw IOException("SGCM0003 负载暂存校验失败")
                }
            } finally {
                stagedDigest.fill(0)
                copiedSourceDigest.fill(0)
            }
            atomicReplace(part, payload)
            journal.delete()
        } finally { sourceDigest.fill(0) }
    }

    private const val COPY_CHECKPOINT_BYTES = 8L * 1024L * 1024L
    private val COPY_JOURNAL_MAGIC = "SG3CPY01".toByteArray(Charsets.US_ASCII)

    private fun readCopyJournal(file: File, bundleDigest: ByteArray, length: Long): Pair<Long, ByteArray>? {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        return try {
            DataInputStream(FileInputStream(file)).use { input ->
                val magic = ByteArray(COPY_JOURNAL_MAGIC.size).also(input::readFully)
                val digest = ByteArray(32).also(input::readFully)
                val recordedLength = input.readLong()
                val committed = input.readLong()
                val prefix = ByteArray(32).also(input::readFully)
                if (input.read() != -1 || !MessageDigest.isEqual(magic, COPY_JOURNAL_MAGIC) ||
                    !MessageDigest.isEqual(digest, bundleDigest) || recordedLength != length || committed !in 0L..length) {
                    prefix.fill(0); null
                } else committed to prefix
            }
        } catch (_: Exception) { null }
    }

    private fun writeCopyJournal(file: File, bundleDigest: ByteArray, length: Long, committed: Long, prefixDigest: ByteArray) {
        val temporary = File(file.parentFile, ".${file.name}.tmp")
        removeUnsafeStagingNode(temporary)
        try {
            FileOutputStream(temporary).use { raw ->
                DataOutputStream(raw).use { output ->
                    output.write(COPY_JOURNAL_MAGIC)
                    output.write(bundleDigest)
                    output.writeLong(length)
                    output.writeLong(committed)
                    output.write(prefixDigest)
                    output.flush()
                    raw.fd.sync()
                }
            }
            atomicReplace(temporary, file)
        } finally { temporary.delete() }
    }

    private fun removeUnsafeStagingNode(file: File) {
        if (Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) throw IOException("无法移除 SGCM0003 暂存符号链接")
        } else if (file.exists() && !file.isFile) {
            if (!file.deleteRecursively()) throw IOException("无法移除无效的 SGCM0003 暂存节点")
        }
    }

    private fun digestRange(file: File, offset: Long, length: Long, cancelled: () -> Boolean): ByteArray {
        if (offset < 0L || length < 0L || offset > file.length() || length > file.length() - offset) throw IOException("SGCM0003 校验区间无效")
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(COPY_BUFFER)
        try {
            RandomAccessFile(file, "r").use { input ->
                input.seek(offset)
                var remaining = length
                while (remaining > 0L) {
                    checkCancelled(cancelled)
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw EOFException("SGCM0003 校验数据意外结束")
                    digest.update(buffer, 0, count)
                    remaining -= count
                }
            }
            return digest.digest()
        } finally { buffer.fill(0) }
    }

    private fun partPrefixClear(partPrefix: ByteArray, sourcePrefix: ByteArray, savedDigest: ByteArray) {
        partPrefix.fill(0)
        sourcePrefix.fill(0)
        // savedDigest is owned by the caller's parsed journal state; it is cleared here after comparison.
        savedDigest.fill(0)
    }

    private fun decodeManifest(manifest: File, key: javax.crypto.spec.SecretKeySpec): List<ResumableAeadManifest.Entry> {
        // Revalidate the staged file immediately before allocation; the package may have
        // been modified after the initial bundle-length check or by external storage tools.
        if (!manifest.isFile || manifest.length() !in 1..(MAX_MANIFEST_BYTES.toLong() + 128L)) {
            throw IOException("SGCM0003 清单文件长度无效")
        }
        val encoded = Files.readAllBytes(manifest.toPath())
        try {
            val archiveId = ResumableAeadManifest.archiveId(encoded)
            try { return ResumableAeadManifest.decode(encoded, archiveId, key) }
            finally { archiveId.fill(0) }
        } finally { encoded.fill(0) }
    }

    private fun sha256File(file: File, cancelled: () -> Boolean): ByteArray {
        // 大文件跳过全盘预读哈希：SGCM0003 每个 1MiB 块自带 AES-GCM 认证标签，
        // 此处仅对文件长度与首/中/尾各 2MiB 采样摘要用于检查点身份识别，显著降低提取启动耗时。
        val digest = MessageDigest.getInstance("SHA-256")
        val len = file.length().coerceAtLeast(0L)
        digest.update(ByteBuffer.allocate(8).putLong(len).array())
        val sampleSize = 2 * 1024 * 1024
        val buffer = ByteArray(minOf(sampleSize.toLong(), maxOf(len, 1L)).toInt())
        try {
            RandomAccessFile(file, "r").use { raf ->
                val offsets = if (len <= sampleSize) {
                    longArrayOf(0L)
                } else {
                    val mid = ((len / 2L) - (sampleSize / 2L)).coerceAtLeast(0L)
                    val tail = (len - sampleSize).coerceAtLeast(0L)
                    longArrayOf(0L, mid, tail)
                }
                for (offset in offsets) {
                    checkCancelled(cancelled)
                    raf.seek(offset)
                    val toRead = minOf(buffer.size.toLong(), len - offset).toInt()
                    var readTotal = 0
                    while (readTotal < toRead) {
                        val n = raf.read(buffer, readTotal, toRead - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (readTotal > 0) digest.update(buffer, 0, readTotal)
                }
            }
            return digest.digest()
        } finally { buffer.fill(0) }
    }

    private fun isStagedPackageReady(
        bundle: File,
        directory: File,
        expectedDigest: String,
        cancelled: () -> Boolean
    ): Boolean {
        if (!directory.isDirectory || Files.isSymbolicLink(directory.toPath())) return false
        val marker = File(directory, ".complete")
        if (!marker.isFile || Files.isSymbolicLink(marker.toPath()) ||
            runCatching { marker.readText(Charsets.US_ASCII).trim() }.getOrNull() != expectedDigest) return false
        return try {
            var expectedFiles: HashSet<String>? = null
            RandomAccessFile(bundle, "r").use { input ->
                val magic = ByteArray(MAGIC.size).also(input::readFully)
                if (!MessageDigest.isEqual(magic, MAGIC)) return false
                input.seek(input.filePointer + SALT_BYTES)
                val manifestLength = input.readInt()
                if (manifestLength !in 1..MAX_MANIFEST_BYTES) return false
                val manifest = File(directory, "manifest.sg3m")
                if (!manifest.isFile || Files.isSymbolicLink(manifest.toPath()) || manifest.length() != manifestLength.toLong()) return false
                input.seek(input.filePointer + manifestLength.toLong())
                val count = input.readInt()
                if (count !in 1..MAX_ENTRIES) return false
                val names = HashSet<String>(count + 2).apply {
                    add("manifest.sg3m")
                    add(".complete")
                }
                expectedFiles = names
                repeat(count) {
                    checkCancelled(cancelled)
                    val nameLength = input.readInt()
                    if (nameLength !in 1..128) return false
                    val nameBytes = ByteArray(nameLength).also(input::readFully)
                    val name = try { String(nameBytes, Charsets.US_ASCII) } finally { nameBytes.fill(0) }
                    if (!name.matches(Regex("[A-Za-z0-9_-]{1,128}\\.sgcm3")) || !names.add(name)) return false
                    val length = input.readLong()
                    if (length !in 1..bundle.length()) return false
                    val payload = File(directory, name)
                    if (!payload.isFile || Files.isSymbolicLink(payload.toPath()) || payload.length() != length || payload.canonicalFile.parentFile != directory.canonicalFile) return false
                    val next = input.filePointer + length
                    if (next < input.filePointer || next > input.length()) return false
                    input.seek(next)
                }
                if (input.filePointer != input.length()) return false
            }
            val expected = expectedFiles ?: return false
            val actualFiles = HashSet<String>(expected.size)
            java.nio.file.Files.newDirectoryStream(directory.toPath()).use { stream ->
                for (path in stream) {
                    if (!actualFiles.add(path.fileName.toString())) return false
                    if (actualFiles.size > expected.size) return false
                }
            }
            actualFiles == expected
        } catch (_: CancellationException) {
            throw CancellationException("SGCM0003 包暂存校验已取消")
        } catch (_: Exception) { false }
    }

    private fun writePackageReadyMarker(directory: File, digest: String) {
        val marker = File(directory, ".complete")
        val temporary = File(directory, ".complete.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(digest.toByteArray(Charsets.US_ASCII))
                output.fd.sync()
            }
            atomicReplace(temporary, marker)
        } finally { temporary.delete() }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun loadOrCreateSalt(file: File): ByteArray {
        if (file.isFile && file.length() == (SALT_MAGIC.size + SALT_BYTES).toLong()) {
            DataInputStream(FileInputStream(file)).use { input ->
                val magic = ByteArray(SALT_MAGIC.size).also(input::readFully)
                if (MessageDigest.isEqual(magic, SALT_MAGIC)) return ByteArray(SALT_BYTES).also(input::readFully)
            }
        }
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        val temp = File(file.parentFile, ".${file.name}.tmp")
        try {
            FileOutputStream(temp).use { raw ->
                DataOutputStream(raw).use { out ->
                    out.write(SALT_MAGIC)
                    out.write(salt)
                    out.flush()
                    raw.fd.sync()
                }
            }
            atomicReplace(temp, file)
        } finally { temp.delete() }
        return salt
    }

    private fun copy(input: java.io.InputStream, output: java.io.OutputStream, length: Long, cancelled: () -> Boolean) {
        if (length < 0L) throw IOException("SGCM0003 复制长度无效")
        val buffer = ByteArray(COPY_BUFFER)
        var copied = 0L
        try {
            while (copied < length) {
                checkCancelled(cancelled)
                val wanted = minOf(buffer.size.toLong(), length - copied).toInt()
                val count = input.read(buffer, 0, wanted)
                if (count < 0) throw EOFException("SGCM0003 负载不完整")
                if (count == 0) continue
                output.write(buffer, 0, count)
                copied += count
            }
        } finally { buffer.fill(0) }
    }

    private fun atomicReplace(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun validateTag(tag: String) {
        if (tag.toByteArray(Charsets.UTF_8).size != 6) throw IOException("暗号必须是6字节")
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("SGCM0003 包任务已取消")
    }
}
