package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.enums.AesVersion
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.LinkedHashMap
import java.nio.charset.Charset

/** Reads normal, AES-encrypted and standard split ZIP archives through Zip4j. */
internal object Zip4jArchiveReader {
    data class Entry(val name: String, val directory: Boolean, val size: Long, val encrypted: Boolean)
    data class Result(val entryCount: Int, val bytesRead: Long)
    data class RecoveryResult(val entryCount: Int, val bytesRead: Long, val failedEntries: List<String>)

    private data class ArchiveIdentity(
        val canonicalPath: String,
        val length: Long,
        val modifiedMillis: Long,
        val fileKey: String?
    )

    private data class IndexCacheKey(val identity: ArchiveIdentity, val charsetRequest: String)
    private data class CachedIndex(val entries: List<Entry>, val estimatedBytes: Int)

    private val indexCacheLock = Any()
    private val indexCache = LinkedHashMap<IndexCacheKey, CachedIndex>(16, 0.75f, true)
    private val charsetCache = LinkedHashMap<ArchiveIdentity, String>(16, 0.75f, true)
    private var cachedIndexBytes = 0
    private const val MAX_CACHED_INDEXES = 8
    private const val MAX_CACHED_INDEX_BYTES = 4 * 1024 * 1024
    private const val MAX_CACHEABLE_INDEX_ENTRIES = 20_000

    fun list(file: File, charsetName: String = ZipFilenameCharsetPolicy.AUTO): List<Entry> {
        if (!file.isFile || !file.canRead()) throw IOException("ZIP 文件不可读取")
        val normalizedRequest = ZipFilenameCharsetPolicy.normalize(charsetName)
        val identity = archiveIdentity(file)
        val cacheKey = identity?.let { IndexCacheKey(it, normalizedRequest) }
        if (cacheKey != null) {
            synchronized(indexCacheLock) { indexCache[cacheKey]?.let { return it.entries } }
        }

        val resolved = resolveCharsetName(file, null, normalizedRequest)
        val zip = ZipFile(file).apply { setCharset(Charset.forName(resolved)) }
        try {
            if (!isValidArchive(zip)) throw IOException("ZIP 文件无效或缺少必要分卷")
            val headers = zip.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 压缩包")
            // Validate size limits and build the browser model in one central-directory pass.
            // The prior implementation traversed the complete header list once for its size
            // budget and again to materialize the returned entries.
            val entries = ArrayList<Entry>(headers.size)
            var declaredTotal = 0L
            var weight = 0L
            for (header in headers) {
                if (!header.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(header.uncompressedSize, "ZIP 条目")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredTotal, header.uncompressedSize, "ZIP 压缩包")
                    if (header.uncompressedSize >= 0L) declaredTotal += header.uncompressedSize
                }
                entries += Entry(header.fileName, header.isDirectory, header.uncompressedSize, header.isEncrypted)
                weight += 64L + header.fileName.length.toLong() * 2L
            }
            val snapshot = java.util.Collections.unmodifiableList(entries)
            // Cache only modest indexes. A 100k-entry archive remains browsable, but it
            // must not pin a second large copy of its central-directory names in the heap.
            val after = archiveIdentity(file)
            if (cacheKey != null && identity == after && entries.size <= MAX_CACHEABLE_INDEX_ENTRIES &&
                weight <= MAX_CACHED_INDEX_BYTES.toLong()) {
                putIndexCache(cacheKey, CachedIndex(snapshot, weight.toInt()))
            }
            return snapshot
        } finally {
            runCatching { zip.close() }
        }
    }

    private fun archiveIdentity(file: File): ArchiveIdentity? = try {
        val canonical = file.canonicalFile
        val attrs = Files.readAttributes(canonical.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile) null else ArchiveIdentity(
            canonical.path, attrs.size(), attrs.lastModifiedTime().toMillis(), attrs.fileKey()?.toString()
        )
    } catch (_: Exception) {
        null
    }

    private fun putIndexCache(key: IndexCacheKey, value: CachedIndex) {
        synchronized(indexCacheLock) {
            indexCache.remove(key)?.let { cachedIndexBytes -= it.estimatedBytes }
            if (value.estimatedBytes > MAX_CACHED_INDEX_BYTES) return
            indexCache[key] = value
            cachedIndexBytes += value.estimatedBytes
            while (indexCache.size > MAX_CACHED_INDEXES || cachedIndexBytes > MAX_CACHED_INDEX_BYTES) {
                val eldest = indexCache.entries.iterator()
                if (!eldest.hasNext()) break
                val removed = eldest.next().value
                eldest.remove()
                cachedIndexBytes -= removed.estimatedBytes
            }
        }
    }

    /** Call after in-place archive replacement; identity checks also invalidate ordinary edits. */
    internal fun invalidateIndex(file: File) {
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return
        synchronized(indexCacheLock) {
            val indexes = indexCache.entries.iterator()
            while (indexes.hasNext()) {
                val item = indexes.next()
                if (item.key.identity.canonicalPath == path) {
                    cachedIndexBytes -= item.value.estimatedBytes
                    indexes.remove()
                }
            }
            val charsets = charsetCache.keys.iterator()
            while (charsets.hasNext()) if (charsets.next().canonicalPath == path) charsets.remove()
        }
    }

    fun readPreview(file: File, entryName: String, password: CharArray? = null, charsetName: String = ZipFilenameCharsetPolicy.AUTO, maxBytes: Int = 2 * 1024 * 1024): ByteArray {
        if (maxBytes < 0) throw IOException("预览大小限制无效")
        val resolved = resolveCharsetName(file, null, charsetName)
        val ownedPassword = password?.copyOf()
        var zip: ZipFile? = null
        val buffer = ByteArray(32 * 1024)
        try {
            val reader = (if (ownedPassword == null) ZipFile(file) else ZipFile(file, ownedPassword))
                .apply { setCharset(Charset.forName(resolved)) }.also { zip = it }
            if (!isValidArchive(reader)) throw IOException("ZIP 文件无效或缺少必要分卷")
            val header = reader.fileHeaders.firstOrNull { it.fileName == entryName } ?: throw IOException("找不到压缩包条目")
            if (header.isDirectory) throw IOException("文件夹不能预览")
            if (header.uncompressedSize > maxBytes.toLong()) throw IOException("文件过大（超过 ${maxBytes / 1024} KB），请先解压后查看")
            val output = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
            Zip4jConfiguredEntryStream.open(reader, header, ownedPassword, 64 * 1024).use { input ->
                while (true) {
                    val n = readProgressing(input, buffer)
                    if (n < 0) break
                    if (output.size().toLong() + n.toLong() > maxBytes.toLong()) throw IOException("预览内容超过大小限制")
                    output.write(buffer, 0, n)
                }
            }
            return output.toByteArray()
        } finally {
            runCatching { zip?.close() }
            buffer.fill(0)
            ownedPassword?.fill('\u0000')
            password?.fill('\u0000')
        }
    }

    /**
     * Fast post-create validation: parse the central directory and validate declared
     * entry metadata without decompressing the entire archive a second time. The writer
     * already computed CRC/authentication data while streaming source bytes. Full payload
     * verification remains available through [test] as an explicit user operation.
     */
    fun verifyCreatedStructure(file: File, expectedEntryCount: Int): List<Entry> {
        if (expectedEntryCount < 0) throw IOException("ZIP 预期条目数量无效")
        val entries = list(file)
        if (entries.size != expectedEntryCount) {
            throw IOException("ZIP 中央目录条目数量不匹配：${entries.size} / $expectedEntryCount")
        }
        if (expectedEntryCount > 0 && entries.isEmpty()) {
            throw IOException("ZIP 中央目录为空")
        }
        return entries
    }

    fun hasEncryptedEntries(file: File): Boolean = list(file).any { it.encrypted }

    /** Fast post-create password self-check: AES/ZipCrypto initialization validates the
     * password verifier before any large payload is read. This catches a task-secret
     * transport or writer regression without rescanning a multi-GB archive.
     */
    @Throws(IOException::class)
    fun verifyCreatedPassword(file: File, password: CharArray) {
        if (password.isEmpty()) throw IOException("ZIP 密码为空，不能验证加密结果")
        val ownedPassword = password.copyOf()
        var zip: ZipFile? = null
        try {
            val reader = ZipFile(file, ownedPassword)
                .apply { setCharset(Charset.forName("UTF-8")) }
                .also { zip = it }
            if (!reader.isValidZipFile) throw IOException("ZIP 创建后密码自检失败：文件结构无效")
            val encrypted = reader.fileHeaders.firstOrNull { !it.isDirectory && it.isEncrypted }
                ?: throw IOException("ZIP 创建后密码自检失败：没有发现已加密文件条目")
            Zip4jConfiguredEntryStream.open(reader, encrypted, ownedPassword, 64 * 1024).use { input -> input.read() }
        } catch (error: Exception) {
            if (error is IOException && error.message?.contains("密码自检") == true) throw error
            throw IOException("ZIP 创建后密码自检失败：请检查加密设置和任务密码传递", error)
        } finally {
            runCatching { zip?.close() }
            ownedPassword.fill('\u0000')
        }
    }

    fun isSplitArchive(file: File): Boolean {
        val zip = ZipFile(file)
        return try { zip.isSplitArchive } finally { runCatching { zip.close() } }
    }

    @Throws(IOException::class, InterruptedException::class)
    fun extract(
        archive: File,
        destination: File,
        password: CharArray?,
        selectedNames: Set<String>? = null,
        charsetName: String = ZipFilenameCharsetPolicy.AUTO,
        bufferSize: Int = 8 * 1024 * 1024,
        onProgress: (Int, String, Long) -> Unit = { _, _, _ -> }
    ): Result {
        if (!archive.isFile || !archive.canRead()) throw IOException("ZIP 文件不可读取")
        if (destination.exists()) throw IOException("目标目录已存在：${destination.name}")
        val parent = destination.absoluteFile.parentFile ?: throw IOException("解压目标目录无效")
        if (!parent.isDirectory || !parent.canWrite()) throw IOException("解压目标目录不可写")
        val staging = File(parent, ".${destination.name}.extracting-${UUID.randomUUID()}")
        if (!staging.mkdir()) throw IOException("无法创建 ZIP 临时解压目录")
        val rootCanonical = staging.canonicalFile.toPath()
        val rootPath = rootCanonical.toString() + File.separator
        val createdDirectories = HashSet<String>().apply { add(rootCanonical.toString()) }
        fun ensureDirectory(directory: File) {
            val canonical = directory.canonicalFile.toPath()
            if (canonical != rootCanonical && !canonical.startsWith(rootCanonical)) {
                throw SecurityException("ZIP 目录路径越界：${directory.path}")
            }
            if (canonical.toString() in createdDirectories) return
            val missing = ArrayList<File>()
            var cursor = canonical
            while (cursor != rootCanonical && cursor.toString() !in createdDirectories) {
                val current = cursor.toFile()
                if (current.exists()) {
                    if (!current.isDirectory) throw IOException("文件与目录路径冲突：${current.name}")
                    createdDirectories.add(cursor.toString())
                    break
                }
                missing.add(current)
                cursor = cursor.parent ?: throw SecurityException("ZIP 目录路径越界：${directory.path}")
            }
            missing.asReversed().forEach { current ->
                if (!current.mkdir() && !current.isDirectory) {
                    throw IOException("无法创建目录：${current.path}")
                }
                createdDirectories.add(current.canonicalPath)
            }
        }
        val guard = ZipSelectionPolicy.EntryPathGuard()
        var expanded = 0L
        var extracted = 0
        val selected = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }
        val transferBufferSize = ArchiveTurboPolicy.recommendedTransferBufferBytes(
            archive, bufferSize,
            com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
        )
        var synchronousBuffer: ByteArray? = null
        var zip: ZipFile? = null
        var readerPassword: CharArray? = null
        try {
            // Charset probing only reads central-directory names; it must never reuse the
            // caller's secret. Keep a private password copy for the actual entry streams.
            val resolved = resolveCharsetName(archive, null, charsetName)
            val actualPassword = password?.copyOf()
            readerPassword = actualPassword
            val reader = (if (actualPassword == null) ZipFile(archive) else ZipFile(archive, actualPassword))
                .apply { setCharset(Charset.forName(resolved)) }.also { zip = it }
            if (!isValidArchive(reader)) throw IOException("ZIP 文件无效或缺少必要分卷")
            val headers = reader.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 压缩包")
            // Base progress on the actual selection. Counting skipped entries made selective
            // extraction appear to jump or finish early, especially when selected entries were
            // near the end of a large archive.
            val workHeaders = if (selected == null) headers else headers.filter {
                ZipSelectionPolicy.isSelected(it.fileName, it.isDirectory, selected)
            }
            if (workHeaders.isEmpty() && headers.isNotEmpty()) throw IOException("没有找到可提取的 ZIP 条目")
            // Avoid a boxed size list proportional to the number of entries.
            var declaredBytes = 0L
            var totalKnown = true
            for (header in workHeaders) {
                if (!header.isDirectory) {
                    val size = header.uncompressedSize
                    if (size < 0L) totalKnown = false
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredBytes, size, "ZIP 压缩包")
                    if (size >= 0L) declaredBytes += size
                }
            }
            val totalBytes = if (totalKnown) declaredBytes.toDouble() else -1.0
            var lastOverallPercent = 0
            var lastEntryReportAt = 0L
            var lastDispatchedPercent = -1
            workHeaders.forEachIndexed { index, header ->
                checkCancelled()
                val safeName = ZipSelectionPolicy.safeRelativePath(header.fileName, header.isDirectory)
                guard.reserve(safeName, header.isDirectory)
                val output = File(staging, safeName).canonicalFile
                if (!output.path.startsWith(rootPath)) throw SecurityException("ZIP 包含越界路径：${header.fileName}")
                if (header.isDirectory) {
                    ensureDirectory(output)
                } else {
                    ArchiveSafetyPolicy.validateDeclaredSize(header.uncompressedSize, "ZIP 条目")
                    output.parentFile?.let(::ensureDirectory)
                    var entryBytes = 0L
                    // Zip4j's ZipInputStream already computes CRC32 for every returned
                    // chunk and validates it when EOF is reached. AES-2 additionally
                    // verifies its authentication code there. Do not hash every byte a
                    // second time in this extraction layer.
                    val outputBufferSize = ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(transferBufferSize, header.uncompressedSize)
                    BufferedOutputStream(output.outputStream(), outputBufferSize).use { out ->
                        fun consumeChunk(bytes: ByteArray, count: Int) {
                            checkCancelled()
                            ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, expanded, count)
                            entryBytes += count.toLong()
                            expanded += count.toLong()
                            out.write(bytes, 0, count)
                            // Permille avoids multi-GB entries sitting at 0% for tens of MB.
                            val percent = if (totalBytes > 0.0) {
                                ((expanded.toDouble() / totalBytes) * 100.0).toInt().coerceIn(0, 99)
                            } else {
                                // Unknown total: retain the entry-based fallback.
                                val local = progressPermille(entryBytes, header.uncompressedSize)
                                (((index.toLong() * 1000L + local) /
                                    workHeaders.size.coerceAtLeast(1)) / 10L).toInt().coerceIn(0, 99)
                            }.coerceAtLeast(lastOverallPercent)
                            val now = System.nanoTime()
                            if (lastDispatchedPercent < 0 || now - lastEntryReportAt >= 100_000_000L) {
                                lastDispatchedPercent = percent
                                lastOverallPercent = percent
                                lastEntryReportAt = now
                                onProgress(percent, header.fileName, expanded)
                            }
                        }
                        if (header.uncompressedSize >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                            ArchiveReadPipeline.copy(
                                Zip4jConfiguredEntryStream.open(reader, header, actualPassword, transferBufferSize),
                                ArchiveTurboPolicy.recommendedReadAheadBufferBytes(transferBufferSize, transferBufferSize),
                                ::checkCancelled, ::consumeChunk
                            )
                        } else {
                            val readBuffer = synchronousBuffer
                                ?: ByteArray(transferBufferSize).also { synchronousBuffer = it }
                            Zip4jConfiguredEntryStream.open(reader, header, actualPassword, transferBufferSize).use { input ->
                                while (true) {
                                    checkCancelled()
                                    val count = readProgressing(input, readBuffer)
                                    if (count < 0) break
                                    consumeChunk(readBuffer, count)
                                }
                            }
                        }
                    }
                    if (header.uncompressedSize >= 0L && entryBytes != header.uncompressedSize) {
                        throw IOException("ZIP 条目长度不匹配：${header.fileName}")
                    }
                }
                extracted++
                val entryCompletedPercent = if (totalBytes > 0.0) {
                    ((expanded.toDouble() / totalBytes) * 100.0).toInt().coerceIn(lastOverallPercent, 99)
                } else {
                    ((index + 1L) * 100L / workHeaders.size.coerceAtLeast(1)).toInt().coerceIn(lastOverallPercent, 99)
                }
                lastOverallPercent = entryCompletedPercent
                // Avoid dispatching a UI/task update for every tiny file in large archives.
                val entryNow = System.nanoTime()
                if (entryNow - lastEntryReportAt >= 150_000_000L || index == workHeaders.lastIndex) {
                    lastEntryReportAt = entryNow
                    lastDispatchedPercent = entryCompletedPercent
                    onProgress(entryCompletedPercent, header.fileName, expanded)
                }
            }
            if (extracted == 0 && headers.isNotEmpty()) throw IOException("没有找到可提取的 ZIP 条目")
            checkCancelled()
            if (destination.exists()) throw IOException("目标目录已存在：${destination.name}")
            Files.move(staging.toPath(), destination.toPath())
            onProgress(100, workHeaders.lastOrNull()?.fileName ?: archive.name, expanded)
            return Result(extracted, expanded)
        } catch (e: Exception) {
            runCatching { staging.deleteRecursively() }
            if (e is InterruptedIOException) throw InterruptedException(e.message ?: "ZIP 解压已取消")
            throw e
        } finally {
            runCatching { zip?.close() }
            // Zip4j may retain the supplied char[] for lazy AES stream initialization.
            // Wipe both owned buffers only after the ZipFile has been closed.
            synchronousBuffer?.fill(0)
            readerPassword?.fill('\u0000')
            password?.fill('\u0000')
            if (staging.exists()) runCatching { staging.deleteRecursively() }
        }
    }

    /** Best-effort recovery for ZIPs whose central directory is readable but some entry streams are damaged.
     * Each file is extracted independently; failed entries are reported and never published as partial files.
     */
    @Throws(IOException::class, InterruptedException::class)
    fun extractBestEffort(
        archive: File, destination: File, password: CharArray?, charsetName: String = ZipFilenameCharsetPolicy.AUTO,
        bufferSize: Int = 8 * 1024 * 1024,
        onProgress: (Int, String, Long) -> Unit = { _, _, _ -> }
    ): RecoveryResult {
        if (!archive.isFile || !archive.canRead()) throw IOException("ZIP 文件不可读取")
        if (destination.exists()) throw IOException("目标目录已存在：${destination.name}")
        val parent = destination.absoluteFile.parentFile ?: throw IOException("解压目标目录无效")
        if (!parent.isDirectory || !parent.canWrite()) throw IOException("解压目标目录不可写")
        val stage = File(parent, ".${destination.name}.recovering-${UUID.randomUUID()}")
        if (!stage.mkdir()) throw IOException("无法创建恢复暂存目录")
        val failed = mutableListOf<String>()
        var recovered = 0
        var bytes = 0L
        var synchronousBuffer: ByteArray? = null
        val ownedPassword = password?.copyOf()
        var reader: ZipFile? = null
        try {
            val resolved = resolveCharsetName(archive, null, charsetName)
            val openedReader = (if (ownedPassword == null) ZipFile(archive) else ZipFile(archive, ownedPassword))
                .apply { setCharset(Charset.forName(resolved)) }.also { reader = it }
            try {
                if (!isValidArchive(openedReader)) throw IOException("ZIP 中央目录损坏或文件无效，无法定位条目")
                val headers = openedReader.fileHeaders
                ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 压缩包")
                val files = headers.filterNot { it.isDirectory }
                if (files.isEmpty()) throw IOException("ZIP 中没有可恢复的文件条目")
                val guard = ZipSelectionPolicy.EntryPathGuard()
                val transferBufferSize = ArchiveTurboPolicy.recommendedTransferBufferBytes(
                    archive, bufferSize,
                    com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
                )
                files.forEachIndexed { index, header ->
                    checkCancelled()
                    val safeName = try { ZipSelectionPolicy.safeRelativePath(header.fileName, false).also { guard.reserve(it, false) } }
                        catch (e: Exception) { failed += "${header.fileName}（路径不安全）"; return@forEachIndexed }
                    val output = File(stage, safeName).canonicalFile
                    if (!ZipSelectionPolicy.isContainedInRoot(output, stage)) { failed += "${header.fileName}（路径越界）"; return@forEachIndexed }
                    try {
                        ArchiveSafetyPolicy.validateDeclaredSize(header.uncompressedSize, "ZIP 条目")
                        output.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目录") }
                        var entryBytes = 0L
                        // Zip4j validates CRC/AES authentication internally when its entry
                        // stream reaches EOF; avoid a second full pass over the same bytes.
                        val outputBufferSize = ArchiveTurboPolicy.recommendedEntryOutputBufferBytes(transferBufferSize, header.uncompressedSize)
                        BufferedOutputStream(output.outputStream(), outputBufferSize).use { out ->
                            fun writeChunk(data: ByteArray, length: Int) {
                                checkCancelled()
                                ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, bytes, length)
                                entryBytes += length.toLong()
                                out.write(data, 0, length)
                            }
                            if (header.uncompressedSize >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                                ArchiveReadPipeline.copy(
                                    Zip4jConfiguredEntryStream.open(openedReader, header, ownedPassword, transferBufferSize),
                                    ArchiveTurboPolicy.recommendedReadAheadBufferBytes(transferBufferSize, transferBufferSize),
                                    ::checkCancelled,
                                    ::writeChunk
                                )
                            } else {
                                val readBuffer = synchronousBuffer
                                    ?: ByteArray(transferBufferSize).also { synchronousBuffer = it }
                                Zip4jConfiguredEntryStream.open(openedReader, header, ownedPassword, transferBufferSize).use { input ->
                                    while (true) {
                                        checkCancelled()
                                        val n = readProgressing(input, readBuffer)
                                        if (n < 0) break
                                        writeChunk(readBuffer, n)
                                    }
                                }
                            }
                        }
                        if (header.uncompressedSize >= 0L && entryBytes != header.uncompressedSize) throw IOException("长度不匹配")
                        bytes += entryBytes; recovered++
                    } catch (e: InterruptedException) {
                        runCatching { output.delete() }
                        throw e
                    } catch (e: java.util.concurrent.CancellationException) {
                        runCatching { output.delete() }
                        throw e
                    } catch (e: InterruptedIOException) {
                        runCatching { output.delete() }
                        throw e
                    } catch (e: Exception) {
                        runCatching { output.delete() }
                        failed += "${header.fileName}（${(e.message ?: "读取失败").take(80)}）"
                    }
                    onProgress((((index + 1L) * 100L / files.size).toInt()).coerceIn(1, 100), header.fileName, bytes)
                }
                if (recovered == 0) throw IOException("没有恢复出完整文件；失败条目：${failed.take(5).joinToString("、")}")
                checkCancelled()
                if (destination.exists()) throw IOException("解压目标已存在：${destination.name}")
                Files.move(stage.toPath(), destination.toPath())
                return RecoveryResult(recovered, bytes, failed)
            } finally { runCatching { openedReader.close() } }
        } catch (e: Exception) {
            runCatching { stage.deleteRecursively() }
            if (e is InterruptedIOException) throw InterruptedException(e.message ?: "ZIP 恢复已取消")
            throw e
        } finally {
            synchronousBuffer?.fill(0)
            runCatching { reader?.close() }
            ownedPassword?.fill('\u0000')
            password?.fill('\u0000')
            if (stage.exists()) runCatching { stage.deleteRecursively() }
        }
    }

    @Throws(IOException::class, InterruptedException::class)
    fun test(
        archive: File,
        password: CharArray?,
        onProgress: (Int, Int, Long, String) -> Unit = { _, _, _, _ -> }
    ): Result {
        if (!archive.isFile || !archive.canRead()) throw IOException("ZIP 文件不可读取")
        var zip: ZipFile? = null
        var bytesRead = 0L
        var count = 0
        var buffer: ByteArray? = null
        try {
            val reader = (if (password == null) ZipFile(archive) else ZipFile(archive, password)).also { zip = it }
            if (!isValidArchive(reader)) throw IOException("ZIP 文件无效或缺少必要分卷")
            val headers = reader.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 压缩包")
            // Reject impossible/oversized declared budgets before spending CPU on decryption.
            var declaredTotal = 0L
            headers.forEach { header ->
                if (!header.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(header.uncompressedSize, "ZIP 条目")
                    ArchiveSafetyPolicy.validateDeclaredTotalSize(declaredTotal, header.uncompressedSize, "ZIP 压缩包")
                    if (header.uncompressedSize >= 0L) declaredTotal += header.uncompressedSize
                }
            }
            val readBuffer = ByteArray(ArchiveTurboPolicy.recommendedTransferBufferBytes(
                archive, IO_BUFFER_SIZE, com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(8 * 1024 * 1024)
            )).also { buffer = it }
            headers.forEach { header ->
                checkCancelled()
                count++
                if (!header.isDirectory) {
                    var entryBytes = 0L
                    var lastProgressBytes = bytesRead
                    // Zip4j's stream computes and verifies CRC itself at EOF (and
                    // validates AES authentication); a second CRC32 here only burns CPU.
                    fun consume(data: ByteArray, length: Int) {
                        checkCancelled()
                        ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, bytesRead, length)
                        entryBytes += length.toLong()
                        bytesRead += length.toLong()
                        if (bytesRead - lastProgressBytes >= 4L * 1024L * 1024L) {
                            onProgress(count, headers.size, bytesRead, header.fileName)
                            lastProgressBytes = bytesRead
                        }
                    }
                    if (header.uncompressedSize >= ArchiveTurboPolicy.READ_AHEAD_MIN_ENTRY_BYTES) {
                        // For large members, overlap Zip4j stream decoding with output writes.
                        // Draining through EOF completes native CRC and WinZip AES MAC validation.
                        ArchiveReadPipeline.copy(
                            Zip4jConfiguredEntryStream.open(reader, header, password, readBuffer.size),
                            ArchiveTurboPolicy.recommendedReadAheadBufferBytes(readBuffer.size, readBuffer.size),
                            ::checkCancelled, ::consume
                        )
                    } else {
                        Zip4jConfiguredEntryStream.open(reader, header, password, readBuffer.size).use { input ->
                            while (true) {
                                checkCancelled()
                                val n = readProgressing(input, readBuffer)
                                if (n < 0) break
                                consume(readBuffer, n)
                            }
                        }
                    }
                    if (header.uncompressedSize >= 0L && entryBytes != header.uncompressedSize) {
                        throw IOException("ZIP 条目长度不匹配：${header.fileName}")
                    }
                }
                onProgress(count, headers.size, bytesRead, header.fileName)
            }
            return Result(count, bytesRead)
        } catch (e: InterruptedIOException) {
            throw InterruptedException(e.message ?: "ZIP 完整性测试已取消")
        } finally {
            runCatching { zip?.close() }
            buffer?.fill(0)
            password?.fill('\u0000')
        }
    }

    // Some stream wrappers can return zero for a non-empty bulk read. Avoid
    // spinning indefinitely while still respecting EOF and cancellation.
    private fun readProgressing(input: java.io.InputStream, buffer: ByteArray): Int {
        val count = input.read(buffer)
        if (count != 0) return count
        checkCancelled()
        val one = input.read()
        if (one < 0) return -1
        buffer[0] = one.toByte()
        return 1
    }

    internal fun progressPermille(bytesRead: Long, declaredSize: Long): Long {
        if (bytesRead < 0L) return 0L
        if (declaredSize <= 0L) return 1000L
        if (bytesRead == 0L) return 0L
        return ((bytesRead.toDouble() / declaredSize.toDouble()) * 1000.0)
            .toLong().coerceIn(0L, 1000L)
    }

    /** AES-2 stores a zero CRC and authenticates data with its 10-byte MAC instead. */
    internal fun shouldValidateCrc(header: FileHeader): Boolean =
        !header.isEncrypted || header.aesExtraDataRecord?.aesVersion != AesVersion.TWO

    /** Select one filename charset for the whole archive so browsing and extraction agree. */
    @Suppress("UNUSED_PARAMETER")
    fun resolveCharsetName(archive: File, password: CharArray?, requested: String?): String {
        val normalized = ZipFilenameCharsetPolicy.normalize(requested)
        if (normalized != ZipFilenameCharsetPolicy.AUTO) {
            return try { Charset.forName(normalized).name() } catch (_: Exception) { "UTF-8" }
        }
        val identity = archiveIdentity(archive)
        if (identity != null) synchronized(indexCacheLock) { charsetCache[identity]?.let { return it } }
        var bestName = "UTF-8"
        var bestScore = Int.MIN_VALUE
        // Filename decoding is determined from central-directory metadata. Do not pass
        // a task password into repeated probes: encrypted payloads are not read here, and
        // Zip4j can retain the provided array for later lazy decryption.
        for (candidate in ZipFilenameCharsetPolicy.candidates) {
            var probe: ZipFile? = null
            try {
                val zip = ZipFile(archive)
                    .apply { setCharset(Charset.forName(candidate)) }.also { probe = it }
                if (isValidArchive(zip)) {
                    val headers = zip.fileHeaders
                    // ASCII names decode identically in every supported candidate. Avoid
                    // reparsing the entire central directory for each remaining charset.
                    if (candidate == "UTF-8" && headers.all { header ->
                            header.fileName.all { it.code < 128 }
                        }) {
                        bestName = candidate
                        break
                    }
                    val score = ZipFilenameCharsetPolicy.score(headers.asSequence().map { it.fileName }.asIterable())
                    if (score > bestScore) { bestScore = score; bestName = candidate }
                }
            } catch (_: Exception) {
                // Try the remaining decoders when a candidate cannot parse this archive.
            } finally { runCatching { probe?.close() } }
        }
        if (identity != null && identity == archiveIdentity(archive)) {
            synchronized(indexCacheLock) {
                charsetCache[identity] = bestName
                while (charsetCache.size > MAX_CACHED_INDEXES * 4) {
                    val iterator = charsetCache.entries.iterator()
                    if (!iterator.hasNext()) break
                    iterator.next()
                    iterator.remove()
                }
            }
        }
        return bestName
    }

    private const val IO_BUFFER_SIZE = 512 * 1024

    /** Zip4j reports isValidZipFile=false for some valid split archives; split detection
     * also parses the central directory and is the authoritative second acceptance path. */
    private fun isValidArchive(zip: ZipFile): Boolean =
        runCatching { zip.isValidZipFile || zip.isSplitArchive }.getOrDefault(false)

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 操作已取消")
    }
}
