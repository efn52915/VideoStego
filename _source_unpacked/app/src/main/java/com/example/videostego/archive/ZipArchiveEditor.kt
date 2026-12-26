package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Rebuilds ZIP archives for safe entry removal/rename without extracting to shared storage. */
internal object ZipArchiveEditor {
    data class Result(
        val keptEntries: Int,
        val removedEntries: Int,
        val renamedEntries: Int,
        val bytesCopied: Long,
        val addedEntries: Int = 0
    )
    data class Rename(val oldName: String, val newName: String, val directory: Boolean)

    @Throws(IOException::class, InterruptedException::class)
    fun rewrite(
        archive: File,
        removeNames: Set<String> = emptySet(),
        rename: Rename? = null,
        addFiles: List<File> = emptyList(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> }
    ): Result {
        if (!archive.isFile || !archive.canRead() || !archive.canWrite()) throw IOException("ZIP 文件不可读写")
        if (removeNames.isEmpty() && rename == null && addFiles.isEmpty()) throw IOException("没有指定 ZIP 条目修改操作")
        if (removeNames.isNotEmpty() && rename != null) throw IOException("删除和重命名请分开执行")
        if (addFiles.isNotEmpty() && (removeNames.isNotEmpty() || rename != null)) throw IOException("添加文件请单独执行")
        val normalizedRemovals = removeNames.map { it.replace('\\', '/').trimEnd('/') }.filter { it.isNotBlank() }.toSet()
        val renameOld = rename?.oldName?.replace('\\', '/')?.trimEnd('/')
        val renameNew = rename?.newName?.replace('\\', '/')?.trimEnd('/')
        if (rename != null) {
            if (renameOld.isNullOrBlank()) throw IOException("原条目名称无效")
            ZipSelectionPolicy.safeRelativePath(renameNew.orEmpty(), rename.directory)
        }

        val sourceLength = archive.length()
        val sourceModified = archive.lastModified()
        val temp = File(archive.parentFile, ".${archive.name}.${UUID.randomUUID()}.rewrite")
        var kept = 0
        var removed = 0
        var renamed = 0
        var added = 0
        var copied = 0L
        val pathGuard = ZipSelectionPolicy.EntryPathGuard()
        try {
            ZipFile(archive).use { input ->
                ZipOutputStream(FileOutputStream(temp)).use { output ->
                    input.comment?.let { output.setComment(it) }
                    val entries = input.entries()
                    val total = input.size()
                    val buffer = ByteArray(1024 * 1024)
                    var index = 0
                    while (entries.hasMoreElements()) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 修改已取消")
                        val entry = entries.nextElement()
                        ArchiveSafetyPolicy.validateEntryCount(++index, "ZIP 修改")
                        val normalizedName = entry.name.replace('\\', '/')
                        if (ZipSelectionPolicy.isSelected(normalizedName, entry.isDirectory, normalizedRemovals)) {
                            removed++
                            onProgress(index, total, "跳过：${entry.name}")
                            continue
                        }
                        var outputName = normalizedName
                        if (rename != null) {
                            val matches = if (rename.directory) {
                                normalizedName.trimEnd('/') == renameOld || normalizedName.startsWith("$renameOld/")
                            } else normalizedName == renameOld
                            if (matches) {
                                val suffix = if (rename.directory) normalizedName.removePrefix(renameOld!!) else ""
                                outputName = renameNew!! + suffix
                                if (entry.isDirectory && !outputName.endsWith('/')) outputName += "/"
                                renamed++
                            }
                        }
                        val safeName = ZipSelectionPolicy.safeRelativePath(outputName, entry.isDirectory)
                        pathGuard.reserve(safeName, entry.isDirectory)

                        val outEntry = ZipEntry(safeName + if (entry.isDirectory) "/" else "")
                        outEntry.time = entry.time
                        entry.comment?.let { outEntry.comment = it }
                        outEntry.method = entry.method
                        if (entry.method == ZipEntry.STORED) {
                            if (entry.size < 0L || entry.crc < 0L) throw IOException("无法安全重建未压缩条目：${entry.name}")
                            outEntry.size = entry.size
                            outEntry.compressedSize = entry.size
                            outEntry.crc = entry.crc
                        }
                        output.putNextEntry(outEntry)
                        if (!entry.isDirectory) {
                            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "ZIP 修改条目")
                            var entryBytes = 0L
                            val crc = CRC32()
                            input.getInputStream(entry).use { stream ->
                                while (true) {
                                    if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 修改已取消")
                                    val count = stream.read(buffer)
                                    if (count < 0) break
                                    ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, copied, count)
                                    entryBytes += count.toLong()
                                    copied += count.toLong()
                                    crc.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                }
                            }
                            if (entry.size >= 0L && entryBytes != entry.size) throw IOException("条目长度不匹配：${entry.name}")
                            if (entry.crc >= 0L && crc.value != entry.crc) throw IOException("CRC 校验失败：${entry.name}")
                        }
                        output.closeEntry()
                        kept++
                        onProgress(index, total, entry.name)
                    }
                    if (rename != null && renamed == 0) throw IOException("没有找到要重命名的条目：${rename.oldName}")
                    if (removeNames.isNotEmpty() && removed == 0) throw IOException("没有找到要删除的条目")
                    if (addFiles.isNotEmpty()) {
                        val totalAdditions = addFiles.size
                        val visitedDirectories = HashSet<String>()
                        fun append(source: File, entryName: String, depth: Int) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 添加已取消")
                            if (depth > 128) throw IOException("待添加目录层级过深：${source.path}")
                            if (java.nio.file.Files.isSymbolicLink(source.toPath())) throw IOException("不允许添加符号链接：${source.name}")
                            if (!source.exists() || !source.canRead()) throw IOException("待添加项目不可读取：${source.name}")
                            if (source.canonicalFile == archive.canonicalFile) throw IOException("不能把 ZIP 压缩包自身添加到压缩包")
                            val safeName = ZipSelectionPolicy.safeRelativePath(entryName, source.isDirectory)
                            if (source.isDirectory) {
                                val canonicalPath = source.canonicalPath
                                if (!visitedDirectories.add(canonicalPath)) return
                                ArchiveSafetyPolicy.validateEntryCount(kept + 1, "ZIP 添加")
                                pathGuard.reserve(safeName, true)
                                output.putNextEntry(ZipEntry("$safeName/"))
                                output.closeEntry()
                                kept++
                                added++
                                java.nio.file.Files.newDirectoryStream(source.toPath()).use { children ->
                                    for (childPath in children) {
                                        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 添加已取消")
                                        val child = childPath.toFile()
                                        append(child, "$safeName/${child.name}", depth + 1)
                                    }
                                }
                            } else if (source.isFile) {
                                ArchiveSafetyPolicy.validateEntryCount(kept + 1, "ZIP 添加")
                                pathGuard.reserve(safeName, false)
                                val additionLength = source.length()
                                val additionModified = source.lastModified()
                                ArchiveSafetyPolicy.validateDeclaredSize(additionLength, "待添加文件")
                                val outEntry = ZipEntry(safeName).apply { time = additionModified }
                                output.putNextEntry(outEntry)
                                var entryBytes = 0L
                                FileInputStream(source).buffered().use { stream ->
                                    while (true) {
                                        if (Thread.currentThread().isInterrupted) throw InterruptedException("ZIP 添加已取消")
                                        val count = stream.read(buffer)
                                        if (count < 0) break
                                        ArchiveSafetyPolicy.validateIncomingBytes(entryBytes, copied, count)
                                        entryBytes += count.toLong()
                                        copied += count.toLong()
                                        output.write(buffer, 0, count)
                                    }
                                }
                                if (source.length() != additionLength || source.lastModified() != additionModified || entryBytes != additionLength) {
                                    throw IOException("文件在添加过程中发生变化：${source.name}")
                                }
                                output.closeEntry()
                                kept++
                                added++
                            } else {
                                throw IOException("不支持添加的文件类型：${source.name}")
                            }
                        }
                        addFiles.forEachIndexed { additionIndex, source ->
                            append(source, source.name, 0)
                            onProgress(additionIndex + 1, totalAdditions, "添加：${source.name}")
                        }
                    }
                    if (kept == 0) throw IOException("不能将 ZIP 修改为空归档")
                }
            }
            if (archive.length() != sourceLength || archive.lastModified() != sourceModified) {
                throw IOException("ZIP 文件在修改过程中发生变化，请重试")
            }
            try {
                Files.move(temp.toPath(), archive.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return Result(kept, removed, renamed, copied, added)
        } catch (e: Exception) {
            try { Files.deleteIfExists(temp.toPath()) } catch (_: Exception) {}
            throw e
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
