package com.example.videostego

import android.app.AlertDialog
import android.app.ProgressDialog
import android.net.Uri
import android.os.CancellationSignal
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

import java.util.Locale
import java.io.File

internal fun FileManagerActivity.showSafBrowserContent(treeUri: Uri, directoryUri: Uri, displayPath: String) {
        val activity = this
        val importDestination = current
        val generation = ++safBrowseGeneration
        activeSafBrowseTask?.let { previous ->
            runCatching { activeSafBrowseSignal?.cancel() }
            previous.cancel(true)
            safBrowseExecutor.remove(previous)
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancellationSignal = CancellationSignal()
        val loading = ProgressDialog(this).apply {
            setMessage("正在读取目录…")
            setCancelable(true)
            show()
        }
        lateinit var task: java.util.concurrent.FutureTask<Unit>
        task = java.util.concurrent.FutureTask {
            val result = try {
                val entries = unifiedStorage.list(
                    StorageRef.Document(directoryUri, treeUri),
                    isCancelled = {
                        cancelled.get() || Thread.currentThread().isInterrupted ||
                            generation != safBrowseGeneration || isFinishing || isDestroyed
                    },
                    cancellationSignal = cancellationSignal
                )
                val compareChecks = java.util.concurrent.atomic.AtomicInteger(0)
                Result.success(entries.sortedWith(Comparator { left, right ->
                    if ((compareChecks.incrementAndGet() and 255) == 0 &&
                        (cancelled.get() || Thread.currentThread().isInterrupted || generation != safBrowseGeneration)) {
                        throw java.util.concurrent.CancellationException("SAF 排序已取消")
                    }
                    val directoryOrder = right.isDirectory.compareTo(left.isDirectory)
                    if (directoryOrder != 0) directoryOrder
                    else left.name.compareTo(right.name, ignoreCase = true)
                }))
            } catch (error: Exception) {
                Result.failure<List<StorageEntry>>(error)
            }
            runOnUiThread {
                if (activeSafBrowseTask === task) {
                    activeSafBrowseTask = null
                    activeSafBrowseSignal = null
                }
                if (isFinishing || isDestroyed || cancelled.get() || generation != safBrowseGeneration) {
                    runCatching { loading.dismiss() }
                    return@runOnUiThread
                }
                runCatching { loading.dismiss() }
                val entries = result.getOrElse {
                    if (it !is java.util.concurrent.CancellationException) {
                        toast("无法读取 SAF 目录：${it.message ?: it.javaClass.simpleName}")
                    }
                    return@runOnUiThread
                }
                val builder = AlertDialog.Builder(this).setTitle("SAF：$displayPath")
                if (entries.isEmpty()) {
                    builder.setMessage("此目录为空，或系统文件提供方未返回可浏览内容。")
                } else {
                    val rowAdapter = object : android.widget.BaseAdapter() {
                        override fun getCount(): Int = entries.size
                        override fun getItem(position: Int): Any = entries[position]
                        override fun getItemId(position: Int): Long = entries[position].ref.hashCode().toLong()
                        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                            val entry = entries[position]
                            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(12), dp(7), dp(12), dp(7))
                                val preview = ImageView(activity).apply {
                                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                                    scaleType = ImageView.ScaleType.CENTER_CROP
                                }
                                val label = TextView(activity).apply {
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
                                    textSize = 14f
                                    maxLines = 2
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                }
                                addView(preview)
                                addView(label)
                                tag = preview to label
                            }
                            val (preview, label) = row.tag as Pair<ImageView, TextView>
                            label.text = (if (entry.isDirectory) "文件夹  ·  " else "") + entry.name +
                                (entry.size?.let { "  ·  ${formatSize(it)}" } ?: "")
                            val documentUri = (entry.ref as StorageRef.Document).uri
                            val mime = entry.mimeType.orEmpty()
                            val extension = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                            val previewable = mime.startsWith("image/") || mime.startsWith("video/") ||
                                extension in FileManagerFileTypeIndex.SAF_PREVIEW_EXTENSIONS
                            if (!entry.isDirectory && previewable) {
                                GlideThumbnailLoader.load(
                                    imageView = preview, source = documentUri,
                                    signature = "${entry.size ?: -1}_${entry.modifiedAt ?: -1}",
                                    width = 96, height = 96, placeholder = null, centerCrop = true
                                )
                            } else {
                                GlideThumbnailLoader.clear(preview)
                                preview.setImageDrawable(null)
                                preview.setBackgroundColor(if (entry.isDirectory) fmPalette.accentSoft else fmPalette.surfaceRaised)
                                preview.contentDescription = if (entry.isDirectory) "文件夹" else "文件"
                            }
                            return row
                        }
                    }
                    builder.setAdapter(rowAdapter) { _, index ->
                        val entry = entries[index]
                        val childUri = (entry.ref as StorageRef.Document).uri
                        if (entry.isDirectory) showSafBrowserContent(treeUri, childUri, "$displayPath/${entry.name}")
                        else enqueueSafDocumentImport(treeUri, childUri, importDestination)
                    }
                }
                builder.setNeutralButton("导入此目录全部内容") { _, _ ->
                    enqueueSafDocumentImport(treeUri, directoryUri, importDestination)
                }
                builder.setNegativeButton("返回", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
            }
        }
        loading.setOnCancelListener {
            cancelled.set(true)
            runCatching { cancellationSignal.cancel() }
            task.cancel(true)
            safBrowseExecutor.remove(task)
            if (activeSafBrowseTask === task) {
                activeSafBrowseTask = null
                activeSafBrowseSignal = null
            }
        }
        activeSafBrowseTask = task
        activeSafBrowseSignal = cancellationSignal
        try {
            safBrowseExecutor.execute(task)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            activeSafBrowseTask = null
            activeSafBrowseSignal = null
            task.cancel(false)
            runCatching { loading.dismiss() }
            toast("SAF 目录读取队列繁忙，请稍后重试")
        }
    }



internal fun FileManagerActivity.showSafTransferDialogContent() {
        val trees = unifiedStorage.savedTrees()
        if (trees.isEmpty()) {
            AlertDialog.Builder(this).setTitle("SAF 授权目录")
                .setMessage("尚未授权可持续访问的系统目录。先选择一个目录并授予读写权限。")
                .setNegativeButton("取消", null)
                .setPositiveButton("授权目录") { _, _ -> pickSafDirectory() }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
            return
        }
        val labels = trees.map { uri ->
            val doc = unifiedStorage.tree(uri)
            "${doc?.name ?: "系统目录"}  ·  ${uri.lastPathSegment?.takeLast(28).orEmpty()}"
        }
        AlertDialog.Builder(this).setTitle("选择 SAF 授权目录")
            .setItems(labels.toTypedArray()) { _, index -> showSafTransferActionsContent(trees[index]) }
            .setNeutralButton("管理授权") { _, _ -> showSafPermissionManagerContent(trees) }
            .setNegativeButton("关闭", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
    }

internal fun FileManagerActivity.showSafPermissionManagerContent(trees: List<Uri>) {
        val labels = trees.map { unifiedStorage.tree(it)?.name ?: it.toString() }
        AlertDialog.Builder(this).setTitle("已保存的 SAF 授权")
            .setItems(labels.toTypedArray()) { _, index ->
                val uri = trees[index]
                AlertDialog.Builder(this).setMessage("移除此目录的持久授权？不会删除目录中的文件。")
                    .setNegativeButton("保留", null)
                    .setPositiveButton("移除授权") { _, _ ->
                        unifiedStorage.forgetTree(uri)
                        toast("已移除授权记录")
                    }.show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
            }.setPositiveButton("完成", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
    }

internal fun FileManagerActivity.showSafTransferActionsContent(treeUri: Uri) {
        val permission = contentResolver.persistedUriPermissions.firstOrNull { it.uri == treeUri }
        val canRead = permission?.isReadPermission == true
        val canWrite = permission?.isWritePermission == true
        val actions = mutableListOf<Pair<String, String>>()
        if (canRead) {
            actions.add("浏览授权目录" to "browse")
            actions.add("导入授权目录全部内容到当前目录" to "import")
        }
        if (canWrite && selected.isNotEmpty()) actions.add("导出已选文件到授权目录" to "export")
        if (actions.isEmpty()) return toast("此目录没有可用的读写授权，请重新授权")
        AlertDialog.Builder(this).setTitle("SAF 文件管理")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                when (actions[which].second) {
                    "browse" -> showSafBrowserContent(treeUri, treeUri, unifiedStorage.tree(treeUri)?.name ?: "授权目录")
                    "import" -> enqueueSafTransferContent(SafTransferWorker.IMPORT, treeUri, listOf(current))
                    "export" -> enqueueSafTransferContent(SafTransferWorker.EXPORT, treeUri, selected.toList())
                }
            }.setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
    }

internal fun FileManagerActivity.enqueueSafDocumentImport(treeUri: Uri, documentUri: Uri, destination: File) {
        val documentName = unifiedStorage.displayName(documentUri) ?: "SAF 文件"
        try {
            val input = androidx.work.Data.Builder()
                .putString(SafTransferWorker.KEY_DIRECTION, SafTransferWorker.IMPORT)
                .putString(SafTransferWorker.KEY_TREE_URI, treeUri.toString())
                .putString(SafTransferWorker.KEY_RECOVERY_ID, java.util.UUID.randomUUID().toString())
                .putStringArray(SafTransferWorker.KEY_PATHS, arrayOf(destination.absolutePath as String?))
                .putStringArray(SafTransferWorker.KEY_DOCUMENT_URIS, arrayOf(documentUri.toString() as String?))
                .putString(PersistentFileTaskWorker.KEY_OPERATION, SafTransferWorker.OPERATION)
                .putString(PersistentFileTaskWorker.KEY_SOURCE, documentName)
                .putString(PersistentFileTaskWorker.KEY_TARGET, destination.absolutePath)
                .build()
            val request = androidx.work.OneTimeWorkRequestBuilder<SafTransferWorker>().setInputData(input).build()
            PersistentTaskMetadataStore.put(applicationContext, request.id, input)
            try {
                androidx.work.WorkManager.getInstance(applicationContext)
                    .beginUniqueWork(SafTransferWorker.QUEUE, androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, request).enqueue()
            } catch (enqueueError: Throwable) {
                runCatching { PersistentTaskMetadataStore.remove(applicationContext, request.id) }
                throw enqueueError
            }
            showPersistentBatchProgressDialog(listOf(request.id), "从 SAF 导入", listOf(File(documentName)), SafTransferWorker.QUEUE)
            observePersistentFileBatchContent("从 SAF 导入：$documentName", listOf(request.id), listOf(destination)) { succeeded, failed, infos ->
                if (succeeded == 1 && failed.isEmpty()) {
                    val bytes = infos.firstOrNull()?.outputData?.getLong(SafTransferWorker.KEY_RESULT_BYTES, 0L) ?: 0L
                    invalidateFolderSizeCache(destination)
                    if (current.absolutePath == destination.absolutePath) loadDirectory()
                    toast("导入完成：$documentName（${formatSize(bytes)}）")
                } else {
                    toast(infos.firstOrNull()?.outputData?.getString(PersistentFileTaskWorker.KEY_ERROR) ?: "SAF 导入失败或已取消")
                }
            }
        } catch (error: Exception) {
            toast("无法加入 SAF 导入任务：${error.message ?: error.javaClass.simpleName}")
        }
    }

internal fun FileManagerActivity.enqueueSafTransferContent(direction: String, treeUri: Uri, paths: List<File>) {
        if (paths.isEmpty()) return toast("没有选择文件")
        val importDestination = current.absoluteFile
        val operationLabel = if (direction == SafTransferWorker.IMPORT) "从 SAF 导入" else "导出到 SAF"
        try {
            // Keep each WorkManager Data payload comfortably below its 10 KiB limit.
            val chunks = ArrayList<List<File>>()
            var bucket = ArrayList<File>()
            var bucketChars = treeUri.toString().length + 512
            paths.forEach { file ->
                val cost = file.absolutePath.length + 64
                if (bucket.isNotEmpty() && bucketChars + cost > 6500) {
                    chunks.add(bucket)
                    bucket = ArrayList()
                    bucketChars = treeUri.toString().length + 512
                }
                require(bucketChars + cost <= 8000) { "单个文件路径过长，无法安全加入 SAF 任务队列" }
                bucket.add(file)
                bucketChars += cost
            }
            if (bucket.isNotEmpty()) chunks.add(bucket)
            val registeredSafMetadataIds = ArrayList<java.util.UUID>(chunks.size)
            val requests = try { chunks.map { chunk ->
                val sourceLabel = chunk.first().absolutePath
                val input = androidx.work.Data.Builder()
                    .putString(SafTransferWorker.KEY_DIRECTION, direction)
                    .putString(SafTransferWorker.KEY_TREE_URI, treeUri.toString())
                    .putString(SafTransferWorker.KEY_RECOVERY_ID, java.util.UUID.randomUUID().toString())
                    .putStringArray(SafTransferWorker.KEY_PATHS, chunk.map { it.absolutePath as String? }.toTypedArray())
                    .putString(PersistentFileTaskWorker.KEY_OPERATION, SafTransferWorker.OPERATION)
                    .putString(PersistentFileTaskWorker.KEY_SOURCE, sourceLabel)
                    .putString(PersistentFileTaskWorker.KEY_TARGET, if (direction == SafTransferWorker.IMPORT) sourceLabel else treeUri.toString())
                    .build()
                androidx.work.OneTimeWorkRequestBuilder<SafTransferWorker>().setInputData(input).build().also { request ->
                    PersistentTaskMetadataStore.put(applicationContext, request.id, input)
                    registeredSafMetadataIds.add(request.id)
                }
            } } catch (buildError: Throwable) {
                registeredSafMetadataIds.forEach { id ->
                    runCatching { PersistentTaskMetadataStore.remove(applicationContext, id) }
                }
                throw buildError
            }
            val manager = androidx.work.WorkManager.getInstance(applicationContext)
            var continuation = manager.beginUniqueWork(
                SafTransferWorker.QUEUE,
                androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
                requests.first()
            )
            if (requests.size > 1) continuation = continuation.then(requests.drop(1))
            try {
                continuation.enqueue()
            } catch (enqueueError: Throwable) {
                requests.forEach { request ->
                    runCatching { PersistentTaskMetadataStore.remove(applicationContext, request.id) }
                }
                throw enqueueError
            }
            val safIds = requests.map { it.id }
            val safSources = chunks.map { it.first() }
            showPersistentBatchProgressDialog(safIds, operationLabel, safSources, SafTransferWorker.QUEUE)
            observePersistentFileBatchContent(operationLabel, safIds, safSources) { succeeded, failed, infos ->
                if (succeeded == requests.size && failed.isEmpty()) {
                    val bytes = infos.sumOf { it.outputData.getLong(SafTransferWorker.KEY_RESULT_BYTES, 0L) }
                    if (direction == SafTransferWorker.IMPORT) {
                        invalidateFolderSizeCache(importDestination)
                        if (current.absolutePath == importDestination.absolutePath) loadDirectory()
                    }
                    toast("$operationLabel 完成：${formatSize(bytes)}")
                } else {
                    val error = infos.firstOrNull { isPersistentTaskFailure(it) }?.outputData?.getString(PersistentFileTaskWorker.KEY_ERROR)
                        ?: "部分 SAF 传输任务失败或已取消（成功 ${succeeded}/${requests.size}）"
                    toast(error)
                }
            }
        } catch (error: Exception) {
            toast("无法加入 SAF 传输任务：${error.message ?: error.javaClass.simpleName}")
        }
    }

