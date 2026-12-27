package com.example.videostego

import java.io.File
import kotlin.concurrent.thread
import com.example.videostego.ui.fm.ArchiveBrowseSession
import com.example.videostego.ui.fm.ArchiveVirtualBrowserDialog
import com.example.videostego.ui.fm.VirtualArchiveEntry

/** ZIP browsing and hierarchical archive browser presentation. */
internal fun FileManagerActivity.browseZipContent(file: File) {
    val zipCharset = prefs.getString("zip_filename_charset", "AUTO") ?: "AUTO"
    thread(name = "fm-zip-list") {
        val entries = try {
            com.example.videostego.archive.Zip4jArchiveReader.list(file, zipCharset)
        } catch (error: Exception) {
            runOnUiThread { toast("无法读取 ZIP 目录：${error.message}") }
            return@thread
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val hierarchicalEntries = entries.map { Triple(it.name, it.directory, it.size.coerceAtLeast(0L)) }
            val canEdit = !hasSplitZipParts(file)
            showHierarchicalArchiveBrowser(
                file = file,
                entries = hierarchicalEntries,
                onExtractSelected = { names -> extractZipEntries(file, names) },
                onExtractAll = { extractZip(file) },
                onManageSelected = if (canEdit) ({ names: List<String> -> showZipEntryManagement(file, names) }) else null,
                onPreviewSelected = { names ->
                    if (names.size != 1) toast("请只选择一个文件进行预览")
                    else {
                        val selected = entries.firstOrNull { it.name.trimEnd('/') == names.single().trimEnd('/') }
                        if (selected == null || selected.directory) toast("请选择单个文件进行预览")
                        else showZipEntryPreview(file, selected.name, zipCharset)
                    }
                },
                onConfigure = {
                    val next = if (zipCharset.equals("GBK", true)) "UTF-8" else "GBK"
                    prefs.edit().putString("zip_filename_charset", next).apply()
                    toast("已切换为 $next，正在重新读取目录")
                    browseZip(file)
                },
                onUseAsPayload = if (returnSelectionTarget == 2) ({ names ->
                    withZipPassword(file) { password -> importArchiveEntriesAsPayload(file, names, password) }
                }) else null
            )
            if (entries.size >= 2_000) toast("目录条目较多；统一浏览器按当前目录建立索引，全部解压不受显示数量限制")
        }
    }
}

internal fun FileManagerActivity.showHierarchicalArchiveBrowserContent(
    file: File,
    entries: List<Triple<String, Boolean, Long>>,
    onExtractSelected: (List<String>) -> Unit,
    onExtractAll: () -> Unit,
    onManageSelected: ((List<String>) -> Unit)? = null,
    onPreviewSelected: ((List<String>) -> Unit)? = null,
    onConfigure: (() -> Unit)? = null,
    onUseAsPayload: ((List<String>) -> Unit)? = null
) {
    thread(name = "fm-archive-index") {
        val session = try {
            ArchiveBrowseSession(
                archiveName = file.name,
                formatLabel = when {
                    file.name.endsWith(".7z", true) || file.name.contains(".7z.", true) -> "7Z"
                    file.name.endsWith(".rar", true) || file.name.contains(".part", true) -> "RAR"
                    file.name.endsWith(".tar", true) || file.name.endsWith(".tar.gz", true) ||
                        file.name.endsWith(".tar.bz2", true) || file.name.endsWith(".tar.xz", true) ||
                        file.name.endsWith(".tgz", true) || file.name.endsWith(".tbz2", true) ||
                        file.name.endsWith(".txz", true) -> "TAR"
                    else -> "ZIP"
                },
                rawEntries = entries.map { (path, directory, size) ->
                    val normalized = path.replace('\\', '/').trimEnd('/')
                    VirtualArchiveEntry(
                        fullPath = normalized,
                        name = normalized.substringAfterLast('/'),
                        isDirectory = directory,
                        size = size.coerceAtLeast(0L)
                    )
                },
                canEdit = onManageSelected != null
            )
        } catch (error: Exception) {
            runOnUiThread { if (!isFinishing && !isDestroyed) toast("无法建立压缩包目录索引：${error.message}") }
            return@thread
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            ArchiveVirtualBrowserDialog.show(
                activity = this,
                session = session,
                onPreviewFile = onPreviewSelected?.let { preview -> { path -> preview(listOf(path)) } },
                onExtractSelected = onExtractSelected,
                onManageSelected = onManageSelected,
                onExtractAll = onExtractAll,
                onConfigure = onConfigure,
                onUseAsPayload = onUseAsPayload
            )
            if (session.rejectedUnsafeEntryCount > 0) {
                toast("已忽略 ${session.rejectedUnsafeEntryCount} 个不安全或冲突的压缩包路径条目")
            }
        }
   }
}
