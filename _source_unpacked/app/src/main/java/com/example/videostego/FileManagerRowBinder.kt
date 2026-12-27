package com.example.videostego

import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.WindowCompat
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import com.example.videostego.archive.ZipSelectionPolicy
import com.example.videostego.archive.ZipArchiveEditor
import com.example.videostego.archive.Zip4jArchiveEditor
import com.example.videostego.archive.SevenZipArchiveEditor
import com.example.videostego.security.AppLockManager
import com.example.videostego.security.AppSecurityExtras
import com.example.videostego.security.PrivacyVaultHelper
import com.example.videostego.ui.fm.ArchiveBrowseSession
import com.example.videostego.ui.fm.ArchiveVirtualBrowserDialog
import com.example.videostego.ui.fm.VirtualArchiveEntry
import com.example.videostego.tools.StorageAnalyzerTools
import com.example.videostego.ui.fm.ArchiveProDialog
import com.example.videostego.ui.fm.BreadcrumbBarController
import com.example.videostego.ui.fm.FileTabsController
import com.example.videostego.ui.fm.ZArchiverPalette
import com.example.videostego.ui.fm.ZArchiverSettingsDialog
import com.example.videostego.ui.fm.ZArchiverTheme
import com.example.videostego.ui.fm.FileManagerCacheHub
import com.example.videostego.ui.fm.FileManagerStableSort
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread



/** Full row binding and async thumbnail coordination, separated from RecyclerView ownership. */
/** Applies the single square/thumbnail scale policy so all binding paths stay consistent. */
private fun FileManagerActivity.applyThumbnailScaleType(iconView: android.widget.ImageView) {
    iconView.scaleType = if (prefs.getBoolean("square_thumbnails", false)) {
        android.widget.ImageView.ScaleType.CENTER_CROP
    } else {
        android.widget.ImageView.ScaleType.FIT_CENTER
    }
}

/** One activation path for the thumbnail/icon and the rest of a row. */
@androidx.media3.common.util.UnstableApi
private fun FileManagerActivity.activateFileManagerRow(file: File, isDirectory: Boolean) {
    if (pickerMode) {
        if (isDirectory) {
            navigateDirectoryEntry(file)
        } else if (pickerAllowMultiple) {
            toggleSelected(file)
        } else {
            selected.clear()
            selected.add(file)
            finishPickerSelection()
        }
        return
    }
    if (multiSelectMode || selected.isNotEmpty()) {
        toggleSelected(file)
    } else if (isDirectory) {
        navigateDirectoryEntry(file)
    } else if (FileManagerArchiveActions.isArchiveByDisplayName(file)) {
        openArchiveDirect(file)
    } else if (prefs.getBoolean("file_action_menu", true)) {
        showFileContextMenu(file)
    } else {
        openFile(file)
    }
}

/** Long-press policy shared by the thumbnail/icon and the row surface. */
@androidx.media3.common.util.UnstableApi
private fun FileManagerActivity.activateFileManagerRowLongPress(file: File, isDirectory: Boolean) {
    if (pickerMode && isDirectory) {
        navigateDirectoryEntry(file)
    } else if (pickerMode && !pickerAllowMultiple) {
        selected.clear()
        selected.add(file)
        finishPickerSelection()
    } else if (pickerMode) {
        toggleSelected(file)
    } else {
        showFileContextMenu(file)
    }
}

@androidx.media3.common.util.UnstableApi
internal fun FileManagerActivity.bindFileManagerRow(h: FileManagerActivity.FilesAdapter.Holder, position: Int) {
    val activity = this
    val file = adapter.snapshot().getOrNull(position) ?: return
    // Every asynchronous thumbnail callback is tied to the directory generation
    // in which this row was bound, not merely to its reusable ImageView tag.
    val thumbnailBindGeneration = directoryLoadGeneration
    // Metadata is populated by the directory scan before rows are published.
    // A cache miss uses a cheap fallback rather than blocking scrolling with stat().
    val metadata = metadataForBinding(file)
    val isDirectory = metadata.isDirectory
    // Row binding runs on the main thread. ArchiveRegistry.detect() opens files and
    // reads signatures; use the filename for the immediate row presentation instead.
    // Actual open/extract actions still perform full signature detection on demand.
    val archiveForRow = FileManagerArchiveActions.isArchiveByDisplayName(file)
    val currentThumbnailKey = if (shouldUseThumbnail(file, isDirectory)) {
        "thumb-v9|${file.absolutePath}|${metadata.modified}|${metadata.length}"
    } else {
        null
    }
    // A full rebind can move a holder to another file without passing through
    // onViewRecycled. Cancel its previous decode only when the holder is actually
    // bound to a different item, so rebinding the same row never aborts its own decode.
    val previousThumbnailKey = h.icon.tag as? String
    if (previousThumbnailKey?.startsWith("thumb-v9|") == true && previousThumbnailKey != currentThumbnailKey) {
        cancelThumbnailTask(previousThumbnailKey)
    }
    val displayName = displayFileName(file, isDirectory || showExtensions || file.extension.isBlank())
    val isSelected = selected.contains(file)
    h.title.text = if (isSelected) "✓  $displayName" else displayName
    h.title.setTextColor(if (isSelected) (if (fmPaletteIsInitialized()) fmPalette.accent else color(0xFF2468B8)) else (if (fmPaletteIsInitialized()) fmPalette.ink else color(0xFF1D2939)))
    h.title.maxLines = Int.MAX_VALUE
    h.title.isSingleLine = false
    h.title.ellipsize = null
    h.title.contentDescription = file.name
    val kind = fileKind(file, isDirectory, archiveForRow)
    // Never recursively size folders while binding a scrolling list. Folder totals
    // are calculated only when the user explicitly opens Properties.
    h.row.tag = file.absolutePath
    val showSize = prefs.getBoolean("show_size", true)
    val showDate = prefs.getBoolean("show_date", true)
    val showTime = prefs.getBoolean("show_time", true)
    val detailParts = ArrayList<String>(3)
    if (isDirectory) {
        detailParts.add(if (file.name == "..") "" else "文件夹")
    } else {
        if (showSize) detailParts.add(formatSize(metadata.length))
        if (isVideo(file)) {
            val durationKey = "${file.absolutePath}|${metadata.modified}|${metadata.length}"
            val cachedDuration = videoDurationCache.get(durationKey)
            if (cachedDuration != null) detailParts.add(cachedDuration)
            if (cachedDuration == null && videoDurationJobs.add(durationKey)) {
                lateinit var durationTask: java.util.concurrent.FutureTask<Unit>
                durationTask = object : java.util.concurrent.FutureTask<Unit>({
                    try {
                        val duration = readVideoDurationLabel(file)
                        if (duration != null && !durationTask.isCancelled) {
                            videoDurationCache.put(durationKey, duration)
                            runOnUiThread {
                                val pos = h.bindingAdapterPosition
                                if (!durationTask.isCancelled && !isFinishing && !isDestroyed &&
                                    h.row.tag == file.absolutePath && pos != RecyclerView.NO_POSITION &&
                                    adapter.snapshot().getOrNull(pos) == file) {
                                    val parts = h.detail.text.toString().split("  ·  ")
                                        .filter { it.isNotBlank() }.toMutableList()
                                    if (duration !in parts) parts.add((if (showSize) 1 else 0).coerceIn(0, parts.size), duration)
                                    h.detail.text = parts.joinToString("  ·  ")
                                }
                            }
                        }
                    } finally {
                        videoDurationJobs.remove(durationKey)
                    }
                }) {
                    override fun done() {
                        videoDurationJobs.remove(durationKey)
                        videoDurationTasks.remove(durationKey, this)
                    }
                }
                videoDurationTasks[durationKey] = durationTask
                try {
                    videoInfoExecutor.execute(durationTask)
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    durationTask.cancel(false)
                }
            }
            if (showDate || showTime) {
                val videoDatePattern = when {
                    showDate && showTime -> "yyyy/M/d HH:mm"
                    showDate -> "yyyy/M/d"
                    else -> "HH:mm"
                }
                detailParts.add(FileManagerDateFormatter.format(metadata.modified, videoDatePattern))
            }
        }
        if (detailParts.isEmpty()) detailParts.add(kind)
    }
    val baseDetailText = detailParts.filter { it.isNotBlank() }.joinToString("  ·  ")
    h.detail.text = baseDetailText
    // Detail text must never change row geometry after an async metadata callback.
    // APK/video/app-folder metadata is intentionally ellipsized to one stable line.
    h.detail.maxLines = 1
    h.detail.isSingleLine = true
    h.detail.ellipsize = android.text.TextUtils.TruncateAt.END
    if (isDirectory && file.name != "..") {
        // Folder child-count is decorative metadata. Never open every visible child
        // directory from RecyclerView.onBindViewHolder: on large trees this multiplies
        // storage queries by the number of visible folders and starves thumbnails.
    }
    h.row.orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    val itemSizeScale = when (prefs.getInt("ui_list_item_size", 1).coerceIn(0, 2)) { 0 -> 0.88f; 2 -> 1.14f; else -> 1f }
    // Keep the same density as row creation; system SP scaling belongs to TextView only.
    // The list item is wrap-content: long filenames may occupy several lines.
    // Preserve a comfortable minimum without imposing a fixed height that clips text.
    h.row.minimumHeight = (dp(if (grid) 166 else if (compactView) 44 else 64) * itemSizeScale).toInt()
    if (!grid) {
        h.row.layoutParams = (h.row.layoutParams as? RecyclerView.LayoutParams
            ?: RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)).apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
    }
    h.more.visibility = View.GONE
    val fontScale = when (prefs.getInt("ui_font_size", 1).coerceIn(0, 2)) { 0 -> 0.9f; 2 -> 1.16f; else -> 1f }
    if (!grid) {
        h.icon.layoutParams = LinearLayout.LayoutParams(if (compactView) dp(36) else dp(48), if (compactView) dp(36) else dp(48))
        h.title.textSize = (if (compactView) 14f else 15f) * fontScale
        h.detail.textSize = 12f * fontScale
        h.date.visibility = if ((showDate || showTime) && !isVideo(file) && file.name != "..") View.VISIBLE else View.GONE
        val datePattern = when {
            showDate && showTime -> "yyyy/M/d HH:mm"
            showDate -> "yyyy/M/d"
            else -> "HH:mm"
        }
        h.date.text = FileManagerDateFormatter.format(metadata.modified, datePattern)
    } else {
        h.date.visibility = View.GONE
        h.title.textSize = 14f * fontScale
        h.detail.textSize = 11f * fontScale
    }
    h.row.background = android.graphics.drawable.ColorDrawable(
        if (selected.contains(file)) (if (fmPaletteIsInitialized()) fmPalette.accentSoft else color(0xFFE6F0FF))
        else (if (fmPaletteIsInitialized()) fmPalette.canvas else color(0xFFFFFFFF))
    )
    h.icon.contentDescription = when {
        isDirectory -> "文件夹：${file.name}"
        isVideo(file) -> "视频：${file.name}"
        isImage(file) -> "图片：${file.name}"
        archiveForRow -> "压缩包：${file.name}"
        else -> "${fileKind(file, isDirectory, archiveForRow)}：${file.name}"
    }
    val iconPalette = if (fmPaletteIsInitialized()) fmPalette else null
    val iconTint = when {
        isDirectory -> color(0xFF6487C8)
        archiveForRow -> color(0xFFD88735)
        isImage(file) -> color(0xFF159A8A)
        isVideo(file) -> color(0xFF3979D6)
        else -> color(0xFF718096)
    }
    val iconTile = iconPalette?.let {
        ZArchiverTheme.blend(it.surfaceRaised, iconTint, if (it.isDark) 0.24f else 0.10f)
    } ?: when {
        isDirectory -> color(0xFFEAF2FF)
        archiveForRow -> color(0xFFFFF1E5)
        isImage(file) -> color(0xFFF1ECFF)
        isVideo(file) -> color(0xFFFFECEB)
        else -> color(0xFFF0F3F7)
    }
    h.icon.background = if (grid) panel(iconTile, 10) else null
    val thumbnailKey = currentThumbnailKey
    if (thumbnailKey != null) {
        h.icon.tag = thumbnailKey
        if (!isDirectory && file.extension.equals("apk", true) && prefs.getBoolean("apk_icons", true)) {
            // Post until the complete row bind has installed its placeholder/cache
            // image. This prevents a fast APK parse callback from being overwritten.
            h.icon.post {
                if (!isFinishing && !isDestroyed && h.icon.tag == thumbnailKey && h.row.tag == file.absolutePath) {
                    scheduleApkDisplayMetadata(file, metadata, h, baseDetailText)
                }
            }
        }
        if ((isImage(file) || isVideo(file)) && currentThumbnailKey != null) {
            applyThumbnailScaleType(h.icon)
            h.icon.setPadding(0, 0, 0, 0)
            GlideThumbnailLoader.load(
                imageView = h.icon,
                source = file,
                signature = "${metadata.length}_${metadata.modified}",
                // The file-manager tile is at most ~88dp. 192px is sufficient
                // for list rows; grid tiles receive 288px. Avoid decoding 360px
                // video frames for tiny 48dp icons in very large folders.
                width = if (grid) 288 else 192,
                height = if (grid) 288 else 192,
                placeholder = createFileTypeIcon(file, isDirectory, archiveForRow),
                centerCrop = prefs.getBoolean("square_thumbnails", false),
                onLoadFailed = {
                    if (!isFinishing && !isDestroyed && h.icon.tag == thumbnailKey) {
                        // A deduplicated Glide request may outlive a same-file rebind
                        // or same-directory refresh. Its source identity is still valid
                        // when the view tag and file snapshot match, so bind fallback
                        // to the generation current at callback time rather than the
                        // generation captured by the first request creator.
                        enqueueGlideThumbnailFallback(file, metadata, thumbnailKey, h.icon, directoryLoadGeneration)
                    }
                }
            )
        } else if (isImage(file) || isVideo(file)) {
            // Respect both the global thumbnail switch and the per-video switch.
            // A recycled holder may still own a Glide request from its previous file.
            GlideThumbnailLoader.clear(h.icon)
            h.icon.scaleType = ImageView.ScaleType.FIT_CENTER
            h.icon.setPadding(dp(4), dp(4), dp(4), dp(4))
            h.icon.setImageBitmap(createFileTypeIcon(file, isDirectory, archiveForRow))
        } else {
        val cached = thumbCache.get(thumbnailKey)
        if (cached != null && !cached.isRecycled) {
            applyThumbnailScaleType(h.icon)
            h.icon.setPadding(0, 0, 0, 0)
            h.icon.setImageBitmap(cached)
        } else {
            h.icon.scaleType = ImageView.ScaleType.FIT_CENTER
            h.icon.setPadding(dp(4), dp(4), dp(4), dp(4))
            h.icon.setImageBitmap(createFileTypeIcon(file, isDirectory, archiveForRow))
            if (shouldUseThumbnail(file, isDirectory)) {
                if (thumbnailJobs.add(thumbnailKey)) {
                val iconView = h.icon
                var decodeSucceeded = false
                var decodeTask: java.util.concurrent.FutureTask<Unit>? = null
                val task = java.util.concurrent.FutureTask<Unit> {
                    try {
                        // A path can be replaced while its row is visible. Decode from
                        // the captured cache key, then perform one source validation
                        // immediately before publication. A second pre-decode stat
                        // duplicated storage metadata I/O for every visible thumbnail;
                        // the final check remains the authority for cache/UI publication.
                        if (Thread.currentThread().isInterrupted ||
                            directoryLoadGeneration != thumbnailBindGeneration) return@FutureTask
                        val diskCached = loadDiskThumbnail(thumbnailKey)
                        val bmp = diskCached ?: decodeConfiguredThumbnail(file)
                        if (bmp == null && !Thread.currentThread().isInterrupted) {
                            // Do not silently hide decoder failures: this tag makes it
                            // possible to distinguish unsupported/corrupt media from a
                            // task that was never scheduled when collecting device logs.
                            DiagnosticLog.wThrottled("FileManagerThumb", "decode-null:${file.extension.lowercase(Locale.ROOT)}", message = "thumbnail decode returned null ext=${file.extension.lowercase(Locale.ROOT)}")
                        }
                        val sourceMatchesAfterDecode = bmp != null &&
                            !Thread.currentThread().isInterrupted &&
                            decodeTask?.isCancelled == false &&
                            directoryLoadGeneration == thumbnailBindGeneration &&
                            FileSnapshotValidator.matchesRegularFile(file, metadata.length, metadata.modified)
                        val stillCurrent = sourceMatchesAfterDecode
                        if (stillCurrent && bmp != null) {
                            DiagnosticLog.dThrottled("FileManagerThumb", "published:${file.extension.lowercase(Locale.ROOT)}", message = "thumbnail published ext=${file.extension.lowercase(Locale.ROOT)} size=${bmp.width}x${bmp.height} source=${if (diskCached != null) "disk-cache" else "sdk-decode"}")
                            thumbCache.put(thumbnailKey, bmp)
                            decodeSucceeded = true
                            if (diskCached == null) saveDiskThumbnail(thumbnailKey, bmp)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && !decodeTask!!.isCancelled &&
                                    directoryLoadGeneration == thumbnailBindGeneration && iconView.tag == thumbnailKey) {
                                    applyThumbnailScaleType(iconView)
                                    iconView.setPadding(0, 0, 0, 0)
                                    iconView.setImageBitmap(bmp)
                                    DiagnosticLog.dThrottled("FileManagerThumb", "view-updated:${file.extension.lowercase(Locale.ROOT)}", message = "thumbnail view updated ext=${file.extension.lowercase(Locale.ROOT)}")
                                } else {
                                    DiagnosticLog.dThrottled("FileManagerThumb", "view-update-skipped", message = "thumbnail view update skipped finishing=$isFinishing destroyed=$isDestroyed cancelled=${decodeTask!!.isCancelled} tagMatches=${iconView.tag == thumbnailKey}")
                                }
                            }
                        } else if (bmp != null && !bmp.isRecycled) {
                            if (sourceMatchesAfterDecode) {
                                DiagnosticLog.dThrottled("FileManagerThumb", "discarded-stale", message = "decoded bitmap discarded because row task is no longer current size=${bmp.width}x${bmp.height}")
                            } else {
                                DiagnosticLog.dThrottled("FileManagerThumb", "source-changed-after", message = "thumbnail source metadata changed during decode")
                            }
                            bmp.recycle()
                        }
                    } catch (error: Exception) {
                        if (!Thread.currentThread().isInterrupted) {
                            DiagnosticLog.wThrottled("FileManagerThumb", "task-failed:${file.extension.lowercase(Locale.ROOT)}", message = "thumbnail task failed ext=${file.extension.lowercase(Locale.ROOT)} type=${error.javaClass.simpleName}", error = error)
                        }
                        // A cancelled or unreadable thumbnail must not fail directory browsing.
                    } finally {
                        decodeTask?.let { completed ->
                            if (thumbnailTasks.remove(thumbnailKey, completed)) {
                                thumbnailTaskPaths.remove(thumbnailKey)
                                thumbnailTaskGenerations.remove(thumbnailKey)
                                thumbnailJobs.remove(thumbnailKey)
                            }
                        }
                        if (decodeSucceeded) {
                            rebindThumbnailPathIfWaiting(file.absolutePath, thumbnailBindGeneration)
                        }
                        // Retry only rows evicted from this directory generation.
                        // The same drain is also called by Glide fallback completion.
                        retryEvictedThumbnailRows(thumbnailBindGeneration)
                    }
                }
                decodeTask = task
                thumbnailTasks[thumbnailKey] = task
                thumbnailTaskPaths[thumbnailKey] = file.absolutePath
                thumbnailTaskGenerations[thumbnailKey] = thumbnailBindGeneration
                enqueueThumbnailTask(thumbnailKey, task)
                } else {
                    deferThumbnailRowUntilDecodeCompletes(thumbnailKey, file.absolutePath, thumbnailBindGeneration)
                }
            }
        }
        }
    } else {
        GlideThumbnailLoader.clear(h.icon)
        h.icon.tag = file.absolutePath
        h.icon.scaleType = ImageView.ScaleType.FIT_CENTER
        h.icon.setPadding(dp(4), dp(4), dp(4), dp(4))
        if (isDirectory) {
            val folderTint = if (fmPaletteIsInitialized()) fmPalette.folderColor else 0xFF6487C8.toInt()
            if (file.name == "..") {
                h.icon.setImageBitmap(
                    com.example.videostego.ui.fm.AppFolderMetadataResolver.createParentFolderBitmap(folderTint)
                )
            } else if (com.example.videostego.ui.fm.AppFolderMetadataResolver.isAndroidAppDataChild(file)) {
                val pkgName = file.name
                val cachedApp = com.example.videostego.ui.fm.AppFolderMetadataResolver.getCached(pkgName, folderTint)
                if (cachedApp != null) {
                    h.detail.maxLines = 1
                    h.detail.isSingleLine = true
                    h.detail.ellipsize = android.text.TextUtils.TruncateAt.END
                    h.detail.text = cachedApp.label
                    h.icon.setImageBitmap(cachedApp.folderIcon ?: createFileTypeIcon(file, true, archiveForRow))
                } else {
                    h.icon.setImageBitmap(createFileTypeIcon(file, true, archiveForRow))
                    if (!com.example.videostego.ui.fm.AppFolderMetadataResolver.isKnownMissing(pkgName)) {
                        com.example.videostego.ui.fm.AppFolderMetadataResolver.scheduleResolve(
                            activity,
                            pkgName,
                            folderTint
                        ) { resolved ->
                            if (resolved == null || isFinishing || isDestroyed) return@scheduleResolve
                            if (h.row.tag == file.absolutePath && h.icon.tag == file.absolutePath) {
                                h.detail.maxLines = 1
                                h.detail.isSingleLine = true
                                h.detail.ellipsize = android.text.TextUtils.TruncateAt.END
                                h.detail.text = resolved.label
                                resolved.folderIcon?.let { h.icon.setImageBitmap(it) }
                            }
                        }
                    }
                }
            } else {
                val sysIcon = com.example.videostego.ui.fm.AppFolderMetadataResolver.createSystemFolderBitmap(
                    file.name,
                    folderTint
                )
                h.icon.setImageBitmap(sysIcon ?: createFileTypeIcon(file, true, archiveForRow))
            }
        } else {
            h.icon.setImageBitmap(createFileTypeIcon(file, isDirectory, archiveForRow))
        }
    }
    // Icon/thumbnail and row body share exactly one activation policy.
    h.icon.isClickable = true
    h.icon.isFocusable = true
    h.icon.setOnClickListener { activateFileManagerRow(file, isDirectory) }
    h.icon.setOnLongClickListener {
        activateFileManagerRowLongPress(file, isDirectory)
        true
    }
    h.row.setOnClickListener { activateFileManagerRow(file, isDirectory) }
    h.row.setOnLongClickListener {
        activateFileManagerRowLongPress(file, isDirectory)
        true
    }
}
