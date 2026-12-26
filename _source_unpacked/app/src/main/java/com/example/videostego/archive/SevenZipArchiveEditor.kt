package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.ui.fm.FileManagerStableSort
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/** Safely rebuilds a single-volume 7Z archive for entry removal/rename. */
internal object SevenZipArchiveEditor {
    data class Result(val keptEntries: Int, val removedEntries: Int, val renamedEntries: Int, val addedEntries: Int, val bytesCopied: Long)
    data class Rename(val oldName: String, val newName: String, val directory: Boolean)

    @Throws(IOException::class, InterruptedException::class)
    fun rewrite(
        archive: File,
        password: CharArray?,
        removeNames: Set<String> = emptySet(),
        rename: Rename? = null,
        addFiles: List<File> = emptyList(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }
    ): Result = try {
        // Recovery must finish before reading the source archive, not merely before publishing.
        ArchiveEditRecovery.awaitStartupRecovery()
        ArchiveEditLock.withArchiveLock(archive) {
            rewriteLocked(archive, password, removeNames, rename, addFiles, onProgress)
        }
    } finally {
        password?.fill('\u0000')
    }

    private fun rewriteLocked(
        archive: File,
        password: CharArray?,
        removeNames: Set<String>,
        rename: Rename?,
        addFiles: List<File>,
        onProgress: (Int, Int, String) -> Unit
    ): Result {
        try {
            if (!archive.isFile || !archive.canRead() || !archive.canWrite() || Files.isSymbolicLink(archive.toPath()))
                throw IOException("7Z 文件不可读写，或它是符号链接")
            if (archive.name.endsWith(".7z.001", true)) throw IOException("标准分卷 7Z 暂不支持内部编辑")
            if (removeNames.isEmpty() && rename == null && addFiles.isEmpty()) throw IOException("没有指定 7Z 条目修改操作")
            if (removeNames.isNotEmpty() && rename != null) throw IOException("删除和重命名请分开执行")
            if (addFiles.isNotEmpty() && (removeNames.isNotEmpty() || rename != null)) throw IOException("添加文件请单独执行")
            val removals = ZipSelectionPolicy.normalizeSelectedNames(removeNames.toList())
            val oldName = rename?.oldName?.replace('\\', '/')?.trimEnd('/')
            val newName = rename?.newName?.replace('\\', '/')?.trimEnd('/')
            if (rename != null) ZipSelectionPolicy.safeRelativePath(newName.orEmpty(), rename.directory)

            val sourceSnapshot = ArchiveEditLock.snapshot(archive)
            val parent = archive.absoluteFile.parentFile ?: throw IOException("7Z 所在目录无效")
            val stage = File(parent, ".${archive.name}.${UUID.randomUUID()}.edit")
            val outputTemp = File(parent, ".${archive.name}.${UUID.randomUUID()}.rewrite.7z")
            // Estimate peak temporary space before creating the staging tree. The current
            // rewrite strategy intentionally preserves entry metadata by staging expanded
            // files, so reserve room for both the stage and the rebuilt archive.
            val expandedArchiveBytes = estimateExpandedArchiveBytes(archive, password, removals)
            val addedSourceBytes = estimateAddedSourceBytes(addFiles, archive, stage, outputTemp)
            val expandedTotal = safeAdd(expandedArchiveBytes, addedSourceBytes, "7Z 编辑数据总量")
            ArchiveSafetyPolicy.validateDeclaredSize(expandedTotal, "7Z 编辑展开总量")
            val requiredSpace = SevenZipEditSpacePlanner.requiredBytes(expandedTotal)
            val usableSpace = Files.getFileStore(parent.toPath()).usableSpace
            SevenZipEditSpacePlanner.ensureAvailable(requiredSpace, usableSpace)
            if (!stage.mkdir()) throw IOException("无法创建 7Z 编辑暂存目录")
            var kept = 0
            var removed = 0
            var renamed = 0
            var bytes = 0L
            var addedEntryCount = 0
            val guard = ZipSelectionPolicy.EntryPathGuard()
            var operationFailure: Throwable? = null
            try {
                val reader = if (password == null || password.isEmpty()) SevenZFile(archive) else SevenZFile(archive, password)
                reader.use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    var entry = input.nextEntry
                    var index = 0
                    while (entry != null) {
                        checkCancelled()
                        ArchiveSafetyPolicy.validateEntryCount(++index, "7Z 编辑")
                        val original = entry.name.replace('\\', '/')
                        val directory = entry.isDirectory
                        if (!directory) ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 编辑条目")
                        if (ZipSelectionPolicy.isSelected(original, directory, removals)) {
                            removed++
                            while (input.read(buffer) >= 0) checkCancelled()
                            entry = input.nextEntry
                            continue
                        }
                        var outputName = original
                        if (rename != null) {
                            val match = if (rename.directory) original.trimEnd('/') == oldName || original.startsWith("$oldName/") else original == oldName
                            if (match) {
                                outputName = if (rename.directory) newName + original.removePrefix(oldName!!) else newName!!
                                renamed++
                            }
                        }
                        val safe = ZipSelectionPolicy.safeRelativePath(outputName, directory)
                        guard.reserve(safe, directory)
                        val target = File(stage, safe)
                        val canonicalStage = stage.canonicalFile.toPath()
                        val canonicalTarget = target.canonicalFile.toPath()
                        if (!canonicalTarget.startsWith(canonicalStage)) throw IOException("7Z 条目路径越界：$safe")
                        if (directory) {
                            if (!target.exists() && !target.mkdirs()) throw IOException("无法创建目录：$safe")
                        } else {
                            target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目录：${it.path}") }
                            FileOutputStreamCompat.writeFrom(input, target, buffer) { n ->
                                ArchiveSafetyPolicy.validateIncomingBytes(target.length(), bytes, n)
                                bytes += n.toLong()
                            }
                        }
                        kept++
                        onProgress(index, -1, original)
                        entry = input.nextEntry
                    }
                }
                if (rename != null && renamed == 0) throw IOException("没有找到要重命名的 7Z 条目")
                if (removeNames.isNotEmpty() && removed == 0) throw IOException("没有找到要删除的 7Z 条目")
                if (addFiles.isNotEmpty()) {
                    val visited = HashSet<String>()
                    var addedBytes = 0L
                    var addedEntries = 0
                    fun addSource(source: File, entryName: String, depth: Int) {
                        checkCancelled()
                        if (depth > 128) throw IOException("待添加目录层级过深")
                        if (Files.isSymbolicLink(source.toPath())) throw IOException("不允许添加符号链接：${source.name}")
                        if (!source.exists() || !source.canRead()) throw IOException("待添加项目不可读取：${source.path}")
                        val sourcePath = source.canonicalFile.toPath()
                        val archivePath = archive.canonicalFile.toPath()
                        val stagePathForSource = stage.canonicalFile.toPath()
                        val outputPathForSource = outputTemp.canonicalFile.toPath()
                        if (sourcePath == archivePath || sourcePath == outputPathForSource || sourcePath == stagePathForSource ||
                            (source.isDirectory && (archivePath.startsWith(sourcePath) || stagePathForSource.startsWith(sourcePath) || outputPathForSource.startsWith(sourcePath)))) {
                            throw IOException("不能把当前 7Z 压缩包所在目录或暂存目录添加到自身")
                        }
                        val safeName = ZipSelectionPolicy.safeRelativePath(entryName, source.isDirectory)
                        guard.reserve(safeName, source.isDirectory)
                        addedEntries++
                        ArchiveSafetyPolicy.validateEntryCount(kept + addedEntries, "7Z 添加")
                        val target = File(stage, safeName)
                        val stagePath = stage.canonicalFile.toPath()
                        if (!target.canonicalFile.toPath().startsWith(stagePath)) throw IOException("待添加路径越界：$safeName")
                        if (source.isDirectory) {
                            if (!visited.add(source.canonicalPath)) throw IOException("检测到重复目录或循环引用：${source.path}")
                            if (!target.exists() && !target.mkdirs()) throw IOException("无法创建待添加目录：$safeName")
                            java.nio.file.Files.newDirectoryStream(source.toPath()).use { children ->
                                for (childPath in children) {
                                    if (Thread.currentThread().isInterrupted) throw InterruptedException("7Z 添加已取消")
                                    val child = childPath.toFile()
                                    addSource(child, "$safeName/${child.name}", depth + 1)
                                }
                            }
                        } else if (source.isFile) {
                            val declared = source.length()
                            ArchiveSafetyPolicy.validateDeclaredSize(declared, "待添加 7Z 文件")
                            if (Long.MAX_VALUE - addedBytes < declared) throw IOException("待添加数据总量溢出")
                            addedBytes += declared
                            if (addedBytes > ArchiveSafetyPolicy.MAX_TOTAL_BYTES) throw IOException("待添加数据总量超过安全上限")
                            target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("无法创建目标目录") }
                            val beforeModified = source.lastModified()
                            val beforeLength = source.length()
                            FileInputStream(source).use { input -> java.io.FileOutputStream(target).use { output ->
                                val buffer = ByteArray(1024 * 1024)
                                var copied = 0L
                                while (true) {
                                    checkCancelled()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    ArchiveSafetyPolicy.validateIncomingBytes(copied, bytes, n)
                                    output.write(buffer, 0, n)
                                    copied += n.toLong()
                                }
                                if (copied != beforeLength || source.length() != beforeLength || source.lastModified() != beforeModified) {
                                    throw IOException("待添加文件在读取期间发生变化：${source.name}")
                                }
                            } }
                            bytes += declared
                        } else throw IOException("不支持的待添加项目：${source.path}")
                    }
                    addFiles.forEach { addSource(it, it.name, 0) }
                    addedEntryCount = addedEntries
                }
                if (!sourceSnapshot.stillMatches(archive)) throw IOException("7Z 文件在编辑期间被替换或发生变化")
                checkCancelled()
                // Count first, then stream the walk directly into the writer. Materializing
                // every staged File in a second List duplicated up to 100k references while
                // the integrity manifest already retained one record per entry.
                var totalEntries = 0
                stage.walkTopDown().forEach { if (it != stage) totalEntries++ }
                ArchiveSafetyPolicy.validateEntryCount(totalEntries, "7Z 编辑暂存目录")
                if (totalEntries == 0) throw IOException("不能将 7Z 修改为空归档")
                val expectedManifest = ArrayList<SevenZipEditIntegrity.EntryDigest>(totalEntries)
                val writer = if (password == null || password.isEmpty()) SevenZOutputFile(outputTemp) else SevenZOutputFile(outputTemp, password)
                writer.use { out ->
                    out.setContentCompression(SevenZMethod.LZMA2)
                    var completedEntries = 0
                    stage.walkTopDown().forEach { file ->
                        if (file == stage) return@forEach
                        checkCancelled()
                        if (Files.isSymbolicLink(file.toPath())) throw IOException("暂存目录中检测到符号链接")
                        val relative = stage.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                        val entryName = if (file.isDirectory) "$relative/" else relative
                        val entry = out.createArchiveEntry(file, entryName)
                        out.putArchiveEntry(entry)
                        val crc = java.util.zip.CRC32()
                        var entryBytes = 0L
                        if (file.isFile) FileInputStream(file).use { stream ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                checkCancelled()
                                val n = stream.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                crc.update(buffer, 0, n)
                                entryBytes += n.toLong()
                            }
                        }
                        if (file.isFile && entryBytes != file.length()) throw IOException("7Z 暂存文件在写入期间发生变化：$relative")
                        expectedManifest.add(SevenZipEditIntegrity.EntryDigest(entryName, file.isDirectory, entryBytes, crc.value))
                        out.closeArchiveEntry()
                        completedEntries++
                        onProgress(completedEntries, totalEntries, relative)
                    }
                    out.finish()
                }
                checkCancelled()
                verifyRebuiltArchive(outputTemp, password, expectedManifest)
                checkCancelled()
                if (!sourceSnapshot.stillMatches(archive)) throw IOException("7Z 文件在发布前被替换或发生变化")
                ArchiveEditPublisher.publish(outputTemp, archive, sourceSnapshot)
                return Result(kept, removed, renamed, addedEntryCount, bytes)
            } catch (failure: Throwable) {
                operationFailure = failure
                throw failure
            } finally {
                val cleanupFailure = cleanupTemporaryFiles(stage, outputTemp)
                if (cleanupFailure != null) {
                    val primary = operationFailure
                    if (primary != null) primary.addSuppressed(cleanupFailure) else throw cleanupFailure
                }
            }
        } finally {
            password?.fill('\u0000')
        }
    }


    /** Fully decodes the rebuilt archive and compares every entry's byte count and CRC before publish. */
    private fun verifyRebuiltArchive(
        rebuilt: File,
        password: CharArray?,
        expected: List<SevenZipEditIntegrity.EntryDigest>
    ) {
        val actual = ArrayList<SevenZipEditIntegrity.EntryDigest>()
        val reader = if (password == null || password.isEmpty()) SevenZFile(rebuilt) else SevenZFile(rebuilt, password)
        reader.use { input ->
            val buffer = ByteArray(1024 * 1024)
            var entry = input.nextEntry
            while (entry != null) {
                checkCancelled()
                ArchiveSafetyPolicy.validateEntryCount(actual.size + 1, "7Z 发布前完整性校验")
                val crc = java.util.zip.CRC32()
                var count = 0L
                if (!entry.isDirectory) {
                    while (true) {
                        checkCancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (Long.MAX_VALUE - count < n.toLong()) throw IOException("7Z 校验条目长度溢出：${entry.name}")
                        count += n.toLong()
                        crc.update(buffer, 0, n)
                    }
                    if (entry.size >= 0L && count != entry.size) throw IOException("7Z 发布前校验长度不匹配：${entry.name}")
                    if (entry.hasCrc && crc.value != entry.crcValue) throw IOException("7Z 发布前 CRC 校验失败：${entry.name}")
                }
                actual.add(SevenZipEditIntegrity.EntryDigest(entry.name, entry.isDirectory, count, crc.value))
                entry = input.nextEntry
            }
        }
        SevenZipEditIntegrity.verify(expected, actual)
    }

    private fun estimateExpandedArchiveBytes(
        archive: File, password: CharArray?, removals: Set<String>
    ): Long {
        val reader = if (password == null || password.isEmpty()) SevenZFile(archive) else SevenZFile(archive, password)
        reader.use { input ->
            var total = 0L
            var count = 0
            for (entry in input.entries) {
                checkCancelled()
                ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 空间预检")
                val entryName = entry.name.replace('\\', '/')
                if (!ZipSelectionPolicy.isSelected(entryName, entry.isDirectory, removals) && !entry.isDirectory) {
                    ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 空间预检条目")
                    total = safeAdd(total, entry.size, "7Z 原归档展开总量")
                    ArchiveSafetyPolicy.validateDeclaredSize(total, "7Z 原归档展开总量")
                }
            }
            return total
        }
    }

    private fun estimateAddedSourceBytes(
        sources: List<File>, archive: File, stage: File, outputTemp: File
    ): Long {
        var total = 0L
        val visitedDirectories = HashSet<String>()
        val archivePath = archive.canonicalFile.toPath()
        val stagePath = stage.canonicalFile.toPath()
        val outputPath = outputTemp.canonicalFile.toPath()

        fun visit(source: File, depth: Int) {
            checkCancelled()
            if (depth > 128) throw IOException("待添加目录层级过深")
            if (Files.isSymbolicLink(source.toPath())) throw IOException("不允许添加符号链接：${source.name}")
            if (!source.exists() || !source.canRead()) throw IOException("待添加项目不可读取：${source.path}")
            val sourcePath = source.canonicalFile.toPath()
            if (sourcePath == archivePath || sourcePath == stagePath || sourcePath == outputPath ||
                (source.isDirectory && (archivePath.startsWith(sourcePath) || stagePath.startsWith(sourcePath) || outputPath.startsWith(sourcePath)))) {
                throw IOException("不能把当前 7Z 压缩包所在目录或暂存目录添加到自身")
            }
            if (source.isDirectory) {
                if (!visitedDirectories.add(source.canonicalPath)) throw IOException("检测到重复目录或循环引用：${source.path}")
                java.nio.file.Files.newDirectoryStream(source.toPath()).use { children ->
                    for (childPath in children) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("7Z 添加已取消")
                        visit(childPath.toFile(), depth + 1)
                    }
                }
            } else if (source.isFile) {
                val length = source.length()
                ArchiveSafetyPolicy.validateDeclaredSize(length, "待添加 7Z 文件")
                total = safeAdd(total, length, "待添加数据总量")
                ArchiveSafetyPolicy.validateDeclaredSize(total, "待添加数据总量")
            } else {
                throw IOException("不支持的待添加项目：${source.path}")
            }
        }
        sources.forEach { visit(it, 0) }
        return total
    }

    private fun cleanupTemporaryFiles(stage: File, outputTemp: File): IOException? {
        var failure: IOException? = null
        try {
            if (stage.exists() && !stage.deleteRecursively()) {
                failure = IOException("7Z 编辑暂存目录清理失败：${stage.path}")
            }
        } catch (error: Exception) {
            failure = IOException("7Z 编辑暂存目录清理失败：${stage.path}", error)
        }
        try {
            if (outputTemp.exists() && !outputTemp.delete()) {
                val next = IOException("7Z 编辑临时归档清理失败：${outputTemp.path}")
                if (failure == null) failure = next else failure.addSuppressed(next)
            }
        } catch (error: Exception) {
            val next = IOException("7Z 编辑临时归档清理失败：${outputTemp.path}", error)
            if (failure == null) failure = next else failure.addSuppressed(next)
        }
        return failure
    }

    private fun safeAdd(left: Long, right: Long, label: String): Long {
        if (left < 0L || right < 0L || Long.MAX_VALUE - left < right) throw IOException("${label}溢出")
        return left + right
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("7Z 内部编辑已取消")
    }

    private object FileOutputStreamCompat {
        fun writeFrom(input: SevenZFile, target: File, buffer: ByteArray, onBytes: (Int) -> Unit) {
            java.io.FileOutputStream(target).use { output ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("7Z 内部编辑已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    onBytes(count)
                }
            }
        }
    }
}
