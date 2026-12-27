package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.Zip4jConfig
import net.lingala.zip4j.model.ZipModel
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32

/** Rebuilds single-volume ZIP archives through Zip4j, preserving optional AES-256 encryption. */
internal object Zip4jArchiveEditor {
    private data class AddStamp(
        val file: File,
        val canonicalPath: String,
        val entryName: String,
        val length: Long,
        val modified: Long,
        val directory: Boolean
    )

    @Throws(IOException::class, InterruptedException::class)
    fun rewrite(
        archive: File,
        password: CharArray?,
        removeNames: Set<String> = emptySet(),
        rename: ZipArchiveEditor.Rename? = null,
        addFiles: List<File> = emptyList(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }
    ): ZipArchiveEditor.Result = try {
        // Recovery must finish before reading the source archive, not merely before publishing.
        ArchiveEditRecovery.awaitStartupRecovery()
        ArchiveEditLock.withArchiveLock(archive) {
            rewriteInternal(archive, password, removeNames, rename, addFiles, onProgress)
        }
    } finally {
        password?.fill('\u0000')
    }

    private fun rewriteInternal(
        archive: File,
        password: CharArray?,
        removeNames: Set<String>,
        rename: ZipArchiveEditor.Rename?,
        addFiles: List<File>,
        onProgress: (Int, Int, String) -> Unit
    ): ZipArchiveEditor.Result {
        if (!archive.isFile || !archive.canRead() || !archive.canWrite()) throw IOException("ZIP 文件不可读写")
        if (Files.isSymbolicLink(archive.toPath())) throw IOException("不允许编辑符号链接 ZIP")
        if (runCatching { Zip4jArchiveReader.isSplitArchive(archive) }.getOrDefault(false)) {
            throw IOException("标准分卷 ZIP 暂不支持内部编辑")
        }
        if (removeNames.isEmpty() && rename == null && addFiles.isEmpty()) throw IOException("没有指定 ZIP 条目修改操作")
        if (removeNames.isNotEmpty() && rename != null) throw IOException("删除和重命名请分开执行")
        if (addFiles.isNotEmpty() && (removeNames.isNotEmpty() || rename != null)) throw IOException("添加文件请单独执行")

        val normalizedRemovals = ZipSelectionPolicy.normalizeSelectedNames(removeNames.toList())
        val renameOld = rename?.oldName?.replace('\\', '/')?.trimEnd('/')
        val renameNew = rename?.newName?.replace('\\', '/')?.trimEnd('/')
        if (rename != null) ZipSelectionPolicy.safeRelativePath(renameNew.orEmpty(), rename.directory)

        val sourceSnapshot = ArchiveEditLock.snapshot(archive)
        val parent = archive.absoluteFile.parentFile ?: throw IOException("ZIP 所在目录无效")
        val temp = File(parent, ".${archive.name}.${UUID.randomUUID()}.rewrite.zip")
        val pathGuard = ZipSelectionPolicy.EntryPathGuard()
        val additions = ArrayList<AddStamp>()
        val visitedDirectories = HashSet<String>()
        var addedBytes = 0L
        var removedCount = 0
        var renamedCount = 0
        var copiedBytes = 0L
        var keptCount = 0
        var addedCount = 0
        val buffer = ByteArray(1024 * 1024)
        // ZIP streams can produce one callback per MiB; throttle UI/notification dispatches.
        val progress = ArchiveEditProgress(onProgress)
        val expectedManifest = ArrayList<ZipEditIntegrity.EntryDigest>()

        val inputZip = if (password == null) ZipFile(archive) else ZipFile(archive, password)
        try {
            if (!inputZip.isValidZipFile) throw IOException("ZIP 文件无效")
            val headers = inputZip.fileHeaders
            val archiveComment = inputZip.comment
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 修改")
            if (password == null && headers.any { it.isEncrypted }) throw IOException("此 ZIP 需要密码才能修改")
            val retained = ArrayList<Pair<net.lingala.zip4j.model.FileHeader, String>>()
            headers.forEach { header ->
                val originalName = header.fileName.replace('\\', '/')
                if (normalizedRemovals.isNotEmpty() && ZipSelectionPolicy.isSelected(originalName, header.isDirectory, normalizedRemovals)) {
                    removedCount++
                    return@forEach
                }
                var outputName = originalName
                if (rename != null) {
                    val matches = if (rename.directory) {
                        originalName.trimEnd('/') == renameOld || originalName.startsWith("$renameOld/")
                    } else originalName.trimEnd('/') == renameOld
                    if (matches) {
                        val suffix = if (rename.directory) originalName.removePrefix(renameOld!!) else ""
                        outputName = renameNew!! + suffix
                        if (header.isDirectory && !outputName.endsWith('/')) outputName += "/"
                        renamedCount++
                    }
                }
                val safeName = ZipSelectionPolicy.safeRelativePath(outputName, header.isDirectory)
                pathGuard.reserve(safeName, header.isDirectory)
                if (!header.isDirectory) ArchiveSafetyPolicy.validateDeclaredSize(header.uncompressedSize, "ZIP 修改条目")
                retained.add(header to if (header.isDirectory && !safeName.endsWith('/')) "$safeName/" else safeName)
            }
            if (normalizedRemovals.isNotEmpty() && removedCount == 0) throw IOException("没有找到要删除的条目")
            if (rename != null && renamedCount == 0) throw IOException("没有找到要重命名的条目：${rename.oldName}")

            fun collect(source: File, entryName: String, depth: Int) {
                checkCancelled()
                if (depth > 128) throw IOException("待添加目录层级过深：${source.path}")
                if (Files.isSymbolicLink(source.toPath())) throw IOException("不允许添加符号链接：${source.name}")
                if (!source.exists() || !source.canRead()) throw IOException("待添加项目不可读取：${source.name}")
                if (source.canonicalFile == archive.canonicalFile) throw IOException("不能把 ZIP 压缩包自身添加到压缩包")
                if (source.isDirectory) {
                    val safeName = ZipSelectionPolicy.safeRelativePath(entryName, true)
                    val canonical = source.canonicalPath
                    if (!visitedDirectories.add(canonical)) return
                    pathGuard.reserve(safeName, true)
                    additions.add(AddStamp(source, canonical, safeName, 0L, source.lastModified(), true))
                    ArchiveSafetyPolicy.validateEntryCount(retained.size + additions.size, "ZIP 添加")
                    java.nio.file.Files.newDirectoryStream(source.toPath()).use { children ->
                        for (childPath in children) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 添加已取消")
                            val child = childPath.toFile()
                            collect(child, "$safeName/${child.name}", depth + 1)
                        }
                    }
                } else if (source.isFile) {
                    val safeName = ZipSelectionPolicy.safeRelativePath(entryName, false)
                    pathGuard.reserve(safeName, false)
                    val length = source.length()
                    ArchiveSafetyPolicy.validateDeclaredSize(length, "待添加文件")
                    if (Long.MAX_VALUE - addedBytes < length) throw IOException("待添加数据总量溢出")
                    addedBytes += length
                    if (addedBytes > ArchiveSafetyPolicy.MAX_TOTAL_BYTES) throw IOException("待添加数据总量超过安全上限")
                    additions.add(AddStamp(source, source.canonicalPath, safeName, length, source.lastModified(), false))
                    ArchiveSafetyPolicy.validateEntryCount(retained.size + additions.size, "ZIP 添加")
                } else throw IOException("不支持添加的文件类型：${source.path}")
            }
            addFiles.forEach { collect(it, it.name, 0) }
            val totalEntries = retained.size + additions.size
            ArchiveSafetyPolicy.validateEntryCount(totalEntries, "ZIP 修改后")
            if (totalEntries == 0) throw IOException("不能将 ZIP 修改为空归档")

            val outputConfig = Zip4jConfig(StandardCharsets.UTF_8, buffer.size, true)
            ZipOutputStream(FileOutputStream(temp), password, outputConfig, ZipModel()).use { output ->
                if (!archiveComment.isNullOrEmpty()) output.setComment(archiveComment)
                retained.forEachIndexed { index, pair ->
                    checkCancelled()
                    val header = pair.first
                    val entryName = pair.second
                    val directory = header.isDirectory
                    val parameters = ZipParameters().apply {
                        fileNameInZip = entryName
                        compressionMethod = if (directory) CompressionMethod.STORE else CompressionMethod.DEFLATE
                        compressionLevel = if (directory) CompressionLevel.NO_COMPRESSION else CompressionLevel.NORMAL
                        setLastModifiedFileTime(header.lastModifiedTime)
                        header.fileComment?.takeIf { it.isNotEmpty() }?.let { setFileComment(it) }
                        setEncryptFiles(!directory && password != null)
                        if (!directory && password != null) {
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        }
                        if (directory) setEntrySize(0L)
                        setWriteExtendedLocalFileHeader(true)
                        setOverrideExistingFilesInZip(false)
                    }
                    output.putNextEntry(parameters)
                    if (!directory) {
                        var entryBytes = 0L
                        val crc = CRC32()
                        Zip4jConfiguredEntryStream.open(inputZip, header, password, buffer.size).use { input ->
                            while (true) {
                                checkCancelled()
                                val count = input.read(buffer)
                                if (count < 0) break
                                ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, copiedBytes, count)
                                entryBytes += count.toLong()
                                copiedBytes += count.toLong()
                                crc.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                val local = if (header.uncompressedSize <= 0L) 100L else ArchiveProgressMath.percent(entryBytes, header.uncompressedSize, 100).toLong()
                                progress.emit(((index * 100L + local) / totalEntries.coerceAtLeast(1)).toInt(), totalEntries, header.fileName)
                            }
                        }
                        if (header.uncompressedSize >= 0L && entryBytes != header.uncompressedSize) throw IOException("ZIP 条目长度不匹配：${header.fileName}")
                        if (Zip4jArchiveReader.shouldValidateCrc(header) && header.crc >= 0L && crc.value != header.crc) throw IOException("ZIP CRC 校验失败：${header.fileName}")
                        expectedManifest.add(ZipEditIntegrity.EntryDigest(entryName, false, entryBytes, crc.value))
                    } else {
                        expectedManifest.add(ZipEditIntegrity.EntryDigest(entryName, true, 0L, 0L))
                    }
                    output.closeEntry()
                    keptCount++
                    progress.emit((keptCount * 100) / totalEntries, totalEntries, header.fileName)
                }

                additions.forEachIndexed { index, stamp ->
                    checkCancelled()
                    if (Files.isSymbolicLink(stamp.file.toPath()) || stamp.file.canonicalPath != stamp.canonicalPath) {
                        throw IOException("待添加路径在操作过程中变成符号链接或发生重定向：${stamp.file.name}")
                    }
                    if (stamp.directory && (!stamp.file.isDirectory || stamp.file.lastModified() != stamp.modified)) {
                        throw IOException("待添加目录在操作过程中发生变化：${stamp.file.name}")
                    }
                    val directory = stamp.directory
                    val parameters = ZipParameters().apply {
                        fileNameInZip = if (directory) "${stamp.entryName}/" else stamp.entryName
                        compressionMethod = if (directory) CompressionMethod.STORE else CompressionMethod.DEFLATE
                        compressionLevel = if (directory) CompressionLevel.NO_COMPRESSION else CompressionLevel.NORMAL
                        setLastModifiedFileTime(stamp.modified)
                        setEncryptFiles(!directory && password != null)
                        if (!directory && password != null) {
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        }
                        if (directory) setEntrySize(0L)
                        setWriteExtendedLocalFileHeader(true)
                        setOverrideExistingFilesInZip(false)
                    }
                    output.putNextEntry(parameters)
                    if (!directory) {
                        var entryBytes = 0L
                        val crc = CRC32()
                        Files.newInputStream(stamp.file.toPath(), LinkOption.NOFOLLOW_LINKS).buffered(buffer.size).use { input ->
                            while (true) {
                                checkCancelled()
                                val count = input.read(buffer)
                                if (count < 0) break
                                ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, copiedBytes, count)
                                entryBytes += count.toLong()
                                copiedBytes += count.toLong()
                                crc.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                val local = if (stamp.length <= 0L) 100L else ArchiveProgressMath.percent(entryBytes, stamp.length, 100).toLong()
                                progress.emit(((retained.size + index) * 100L + local).div(totalEntries.coerceAtLeast(1)).toInt(), totalEntries, stamp.file.name)
                            }
                        }
                        if (entryBytes != stamp.length || stamp.file.length() != stamp.length || stamp.file.lastModified() != stamp.modified) {
                            throw IOException("待添加文件在操作过程中发生变化：${stamp.file.name}")
                        }
                        expectedManifest.add(ZipEditIntegrity.EntryDigest(stamp.entryName, false, entryBytes, crc.value))
                    } else {
                        expectedManifest.add(ZipEditIntegrity.EntryDigest(stamp.entryName, true, 0L, 0L))
                    }
                    output.closeEntry()
                    keptCount++
                    addedCount++
                    progress.emit((keptCount * 100) / totalEntries, totalEntries, "添加：${stamp.file.name}")
                }
            }
            additions.filter { it.directory }.forEach { stamp ->
                if (Files.isSymbolicLink(stamp.file.toPath()) || stamp.file.canonicalPath != stamp.canonicalPath ||
                    !stamp.file.isDirectory || stamp.file.lastModified() != stamp.modified) {
                    throw IOException("待添加目录在操作过程中发生变化：${stamp.file.name}")
                }
            }
            checkCancelled()
            inputZip.close()
            if (!sourceSnapshot.stillMatches(archive)) {
                throw IOException("ZIP 文件在修改过程中被替换或发生变化，请重试")
            }
            verifyRebuiltArchive(temp, password, expectedManifest, buffer)
            checkCancelled()
            ArchiveEditPublisher.publish(temp, archive, sourceSnapshot)
            Zip4jArchiveReader.invalidateIndex(archive)
            return ZipArchiveEditor.Result(keptCount, removedCount, renamedCount, copiedBytes, addedCount)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(temp.toPath()) }
            throw e
        } finally {
            runCatching { inputZip.close() }
            if (temp.exists()) temp.delete()
        }
    }

    /** Fully decodes the rebuilt archive and compares every output entry with the write-time manifest. */
    private fun verifyRebuiltArchive(
        archive: File,
        password: CharArray?,
        expected: List<ZipEditIntegrity.EntryDigest>,
        buffer: ByteArray
    ) {
        checkCancelled()
        val verificationPassword = password?.copyOf()
        val verificationZip = if (verificationPassword == null) ZipFile(archive) else ZipFile(archive, verificationPassword)
        try {
            if (!verificationZip.isValidZipFile) throw IOException("ZIP 重建校验失败：输出文件无效")
            val headers = verificationZip.fileHeaders
            ArchiveSafetyPolicy.validateEntryCount(headers.size, "ZIP 重建校验")
            val actual = ArrayList<ZipEditIntegrity.EntryDigest>(headers.size)
            var verifiedTotalBytes = 0L
            headers.forEach { header ->
                checkCancelled()
                val name = header.fileName.replace('\\', '/')
                if (header.isDirectory) {
                    actual.add(ZipEditIntegrity.EntryDigest(name, true, 0L, 0L))
                } else {
                    var bytes = 0L
                    val crc = CRC32()
                    Zip4jConfiguredEntryStream.open(verificationZip, header, verificationPassword, buffer.size).use { input ->
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            ArchiveSafetyPolicy.validateIncomingBytes(bytes, verifiedTotalBytes, count)
                            bytes += count.toLong()
                            verifiedTotalBytes += count.toLong()
                            crc.update(buffer, 0, count)
                        }
                    }
                    if (header.uncompressedSize >= 0L && bytes != header.uncompressedSize) {
                        throw IOException("ZIP 重建校验长度不匹配：$name")
                    }
                    actual.add(ZipEditIntegrity.EntryDigest(name, false, bytes, crc.value))
                }
            }
            ZipEditIntegrity.verify(expected, actual)
        } finally {
            runCatching { verificationZip.close() }
            verificationPassword?.fill('\u0000')
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 修改已取消")
    }
}
