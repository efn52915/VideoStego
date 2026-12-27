package com.example.videostego

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.io.OutputStream

private object DiscardingOutputStream : OutputStream() {
    override fun write(value: Int) = Unit
    override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
}

/** Stable reference for either a normal filesystem node or a SAF document. */
sealed class StorageRef {
    data class Path(val file: File) : StorageRef()
    data class Document(val uri: Uri, val treeUri: Uri) : StorageRef()
}

/** Verified stream-copy result. The digest is the hash of the exact byte stream written. */
internal data class VerifiedStorageCopy(val bytesCopied: Long, val sha256: ByteArray)

data class StorageEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long?,
    val modifiedAt: Long?,
    val mimeType: String?,
    val ref: StorageRef
)

/**
 * Shared storage gateway. File-based engines can keep using File paths; SAF callers use
 * document URIs and streams without attempting to turn content:// URIs into filesystem paths.
 */
class UnifiedStorage(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun rememberTree(uri: Uri, grantedFlags: Int) {
        val flags = grantedFlags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(flags != 0) { "系统未授予目录访问权限" }
        app.contentResolver.takePersistableUriPermission(uri, flags)
        val values = prefs.getStringSet(KEY_TREES, emptySet()).orEmpty().toMutableSet()
        values.remove(uri.toString())
        values.add(uri.toString())
        prefs.edit().putStringSet(KEY_TREES, values).apply()
    }

    /** Persist a picker-granted document URI so a queued task can reopen it after process death. */
    fun rememberDocument(uri: Uri, grantedFlags: Int) {
        require(uri.scheme == "content") { "SAF 文档 URI 无效" }
        val flags = grantedFlags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(flags and android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "SAF 文档缺少读取权限" }
        app.contentResolver.takePersistableUriPermission(uri, flags)
        val values = prefs.getStringSet(KEY_DOCUMENTS, emptySet()).orEmpty().toMutableSet()
        values.remove(uri.toString())
        values.add(uri.toString())
        prefs.edit().putStringSet(KEY_DOCUMENTS, values).apply()
    }

    /** True only while Android still exposes a persisted read grant for this exact document. */
    fun hasPersistedDocumentRead(uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        return app.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
    }

    fun savedDocuments(): List<Uri> = prefs.getStringSet(KEY_DOCUMENTS, emptySet()).orEmpty()
        .mapNotNull { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
        .filter(::hasPersistedDocumentRead)

    fun forgetDocument(uri: Uri) {
        val values = prefs.getStringSet(KEY_DOCUMENTS, emptySet()).orEmpty().toMutableSet()
        values.remove(uri.toString())
        prefs.edit().putStringSet(KEY_DOCUMENTS, values).apply()
        val permission = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        var flags = 0
        if (permission?.isReadPermission == true) flags = flags or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (permission?.isWritePermission == true) flags = flags or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags != 0) runCatching { app.contentResolver.releasePersistableUriPermission(uri, flags) }
    }

    fun forgetTree(uri: Uri) {
        val values = prefs.getStringSet(KEY_TREES, emptySet()).orEmpty().toMutableSet()
        values.remove(uri.toString())
        prefs.edit().putStringSet(KEY_TREES, values).apply()
        val permission = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        var flags = 0
        if (permission?.isReadPermission == true) flags = flags or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (permission?.isWritePermission == true) flags = flags or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags != 0) runCatching { app.contentResolver.releasePersistableUriPermission(uri, flags) }
    }

    fun savedTrees(): List<Uri> = prefs.getStringSet(KEY_TREES, emptySet()).orEmpty()
        .mapNotNull { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
        .filter { uri -> app.contentResolver.persistedUriPermissions.any { it.uri == uri && (it.isReadPermission || it.isWritePermission) } }

    fun tree(uri: Uri): DocumentFile? = DocumentFile.fromTreeUri(app, uri)?.takeIf { it.exists() && it.isDirectory }

    /**
     * 枚举目录。SAF 查询可被 [isCancelled] 中断，避免慢 Provider 结果覆盖当前界面，
     * 或在用户已切换目录后仍把旧列表推回 UI。
     */
    fun list(
        ref: StorageRef,
        isCancelled: () -> Boolean = { false },
        cancellationSignal: android.os.CancellationSignal? = null
    ): List<StorageEntry> {
        fun checkCancelled() {
            if (isCancelled() || cancellationSignal?.isCanceled == true) {
                throw java.util.concurrent.CancellationException("SAF 目录读取已取消")
            }
            cancellationSignal?.throwIfCanceled()
        }
        checkCancelled()
        return when (ref) {
            is StorageRef.Path -> {
                val directory = ref.file.toPath()
                if (java.nio.file.Files.isSymbolicLink(directory)) {
                    throw java.io.IOException("拒绝读取符号链接目录：${ref.file.absolutePath}")
                }
                val rootAttributes = try {
                    java.nio.file.Files.readAttributes(
                        directory,
                        java.nio.file.attribute.BasicFileAttributes::class.java,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS
                    )
                } catch (error: Exception) {
                    throw java.io.IOException("无法读取本地目录：${ref.file.absolutePath}", error)
                }
                if (!rootAttributes.isDirectory || rootAttributes.isSymbolicLink) {
                    throw java.io.IOException("本地目录不存在或类型不正确：${ref.file.absolutePath}")
                }
                val entries = ArrayList<StorageEntry>()
                try {
                    java.nio.file.Files.newDirectoryStream(directory).use { children ->
                        for (child in children) {
                            checkCancelled()
                            val attributes = try {
                                // NOFOLLOW_LINKS prevents a directory entry from smuggling a
                                // symlink into a later recursive copy/move operation.
                                java.nio.file.Files.readAttributes(
                                    child,
                                    java.nio.file.attribute.BasicFileAttributes::class.java,
                                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                                )
                            } catch (error: Exception) {
                                // A concurrent deletion is a benign snapshot race; access or
                                // provider failures must abort rather than masquerade as empty.
                                if (StorageListingPolicy.isConcurrentRemoval(error)) continue
                                throw java.io.IOException("无法读取目录项目：$child", error)
                            }
                            if (!StorageListingPolicy.includeNode(
                                    attributes.isDirectory, attributes.isRegularFile, attributes.isSymbolicLink
                                )) continue
                            entries.add(
                                StorageEntry(
                                    child.fileName.toString(),
                                    attributes.isDirectory,
                                    if (attributes.isRegularFile) attributes.size().coerceAtLeast(0L) else null,
                                    attributes.lastModifiedTime().toMillis(),
                                    null,
                                    StorageRef.Path(child.toFile())
                                )
                            )
                        }
                    }
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw java.io.IOException("无法完整读取本地目录：${ref.file.absolutePath}", error)
                }
                entries
            }
            is StorageRef.Document -> {
                // The picker returns a tree URI for its root, while nested entries use document URIs.
                val parentId = if (ref.uri == ref.treeUri) {
                    runCatching { android.provider.DocumentsContract.getTreeDocumentId(ref.treeUri) }.getOrNull()
                } else {
                    runCatching { android.provider.DocumentsContract.getDocumentId(ref.uri) }.getOrNull()
                } ?: throw java.io.IOException("无法解析 SAF 目录标识，授权可能已失效")
                checkCancelled()
                val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(ref.treeUri, parentId)
                val columns = arrayOf(
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                    android.provider.DocumentsContract.Document.COLUMN_SIZE,
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
                )
                // Provider query failures must not be converted into an empty directory: workers
                // would otherwise report a successful zero-byte import for an inaccessible tree.
                val cursor = try {
                    if (cancellationSignal != null) {
                        resolver.query(childrenUri, columns, null, null, null, cancellationSignal)
                    } else {
                        resolver.query(childrenUri, columns, null, null, null)
                    }
                } catch (error: SecurityException) {
                    throw error
                } catch (error: Exception) {
                    throw java.io.IOException("系统文件提供方读取目录失败", error)
                } ?: throw java.io.IOException("系统文件提供方未返回目录数据，目录可能暂时不可用")
                cursor.use { c ->
                    checkCancelled()
                    val idCol = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    if (idCol < 0) throw java.io.IOException("系统文件提供方缺少文档标识列")
                    val nameCol = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)
                    val modifiedCol = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    buildList {
                        var walked = 0
                        while (c.moveToNext()) {
                            if ((++walked and 31) == 0) checkCancelled()
                            val documentId = c.getString(idCol)
                                ?: throw java.io.IOException("系统文件提供方返回了无效文档条目")
                            val name = if (nameCol >= 0) c.getString(nameCol).orEmpty() else documentId
                            val mime = if (mimeCol >= 0) c.getString(mimeCol) else null
                            val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else null
                            val modified = if (modifiedCol >= 0 && !c.isNull(modifiedCol)) c.getLong(modifiedCol) else null
                            val isDirectory = mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR
                            val childUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(ref.treeUri, documentId)
                            add(StorageEntry(name, isDirectory, size, modified, mime, StorageRef.Document(childUri, ref.treeUri)))
                        }
                        checkCancelled()
                    }
                }
            }
        }
    }
    fun openInput(ref: StorageRef): InputStream? = when (ref) {
        is StorageRef.Path -> ref.file.takeIf { it.isFile && it.canRead() }?.inputStream()
        is StorageRef.Document -> resolver.openInputStream(ref.uri)?.let { stream ->
            // Quick Win (优化方案 Phase 0): SAF 顺序读取预读缓冲。
            // ContentResolver 的原始流每次 read 都可能触发跨进程 Binder 往返，
            // 8MB 缓冲将大文件顺序读取的往返次数降低约 3 个数量级。
            java.io.BufferedInputStream(stream, SAF_READ_BUFFER_BYTES)
        }
    }

    fun openOutput(ref: StorageRef, truncate: Boolean = true): OutputStream? = when (ref) {
        is StorageRef.Path -> java.io.FileOutputStream(ref.file, !truncate)
        is StorageRef.Document -> resolver.openOutputStream(ref.uri, if (truncate) "wt" else "wa")
    }

    fun createFile(treeUri: Uri, displayName: String, mimeType: String = "application/octet-stream"): Uri? {
        val safe = safeDisplayName(displayName) ?: return null
        val root = tree(treeUri) ?: return null
        if (root.findFile(safe)?.exists() == true) return null
        return root.createFile(mimeType, safe)?.uri
    }

    fun createDirectory(treeUri: Uri, displayName: String): Uri? {
        val safe = safeDisplayName(displayName) ?: return null
        val root = tree(treeUri) ?: return null
        return root.findFile(safe)?.takeIf { it.isDirectory }?.uri ?: root.createDirectory(safe)?.uri
    }

    fun createFile(parent: StorageRef.Document, displayName: String, mimeType: String = "application/octet-stream"): Uri? {
        val safe = safeDisplayName(displayName) ?: return null
        if (!isDirectory(parent)) return null
        val parentUri = documentUriForParent(parent) ?: return null
        val parentDoc = DocumentFile.fromSingleUri(app, parentUri) ?: return null
        if (parentDoc.findFile(safe)?.exists() == true) return null
        // Do not swallow SecurityException: a revoked tree grant must be reported as
        // an authorization failure, not disguised as a generic create failure.
        return android.provider.DocumentsContract.createDocument(resolver, parentUri, mimeType, safe)
    }

    fun createDirectory(parent: StorageRef.Document, displayName: String): Uri? {
        val safe = safeDisplayName(displayName) ?: return null
        if (!isDirectory(parent)) return null
        val parentUri = documentUriForParent(parent) ?: return null
        val parentDoc = DocumentFile.fromSingleUri(app, parentUri) ?: return null
        if (parentDoc.findFile(safe)?.exists() == true) return null
        return android.provider.DocumentsContract.createDocument(
            resolver,
            parentUri,
            android.provider.DocumentsContract.Document.MIME_TYPE_DIR,
            safe
        )
    }


    private fun documentUriForParent(parent: StorageRef.Document): Uri? {
        if (parent.uri != parent.treeUri) return parent.uri
        val documentId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(parent.treeUri) }.getOrNull()
            ?: return null
        return runCatching {
            android.provider.DocumentsContract.buildDocumentUriUsingTree(parent.treeUri, documentId)
        }.getOrNull()
    }

    fun isDirectory(ref: StorageRef): Boolean = when (ref) {
        is StorageRef.Path -> ref.file.isDirectory
        is StorageRef.Document -> (if (ref.uri == ref.treeUri) DocumentFile.fromTreeUri(app, ref.uri)
            else DocumentFile.fromSingleUri(app, ref.uri))?.isDirectory == true
    }

    /** Strict existence probe used only when an operation must prove rollback completed. */
    fun exists(ref: StorageRef): Boolean = when (ref) {
        is StorageRef.Path -> java.nio.file.Files.exists(ref.file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        is StorageRef.Document -> {
            val cursor = resolver.query(
                ref.uri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            ) ?: throw java.io.IOException("无法确认 SAF 文档是否仍存在")
            cursor.use { it.moveToFirst() }
        }
    }

    fun delete(ref: StorageRef): Boolean {
        return when (ref) {
            is StorageRef.Path -> ref.file.delete()
            is StorageRef.Document -> {
                val deleted = try {
                    android.provider.DocumentsContract.deleteDocument(resolver, ref.uri)
                } catch (error: SecurityException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                deleted ?: (DocumentFile.fromSingleUri(app, ref.uri) ?: return false).delete()
            }
        }
    }

    fun rename(ref: StorageRef, newName: String): Boolean {
        val safe = safeDisplayName(newName) ?: return false
        return when (ref) {
            is StorageRef.Path -> {
                val source = ref.file
                val parent = source.parentFile ?: return false
                val target = File(parent, safe)
                !target.exists() && source.renameTo(target)
            }
            is StorageRef.Document -> {
                val renamed = try {
                    android.provider.DocumentsContract.renameDocument(resolver, ref.uri, safe)
                } catch (error: SecurityException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                renamed != null || (DocumentFile.fromSingleUri(app, ref.uri) ?: return false).renameTo(safe)
            }
        }
    }

    /** Copies a SAF document into a new private/local file using a same-directory staging file. */
    fun copyDocumentToFile(
        documentUri: Uri,
        destination: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> }
    ): Long {
        val parent = destination.parentFile ?: throw IllegalArgumentException("目标目录无效")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("无法创建目标目录")
        if (destination.exists()) throw IllegalStateException("目标文件已存在")
        val staging = File(parent, ".${destination.name}.${java.util.UUID.randomUUID()}.partial")
        try {
            val total = querySize(documentUri)
            val input = resolver.openInputStream(documentUri)?.let { stream ->
                java.io.BufferedInputStream(stream, SAF_READ_BUFFER_BYTES)
            } ?: throw IllegalStateException("无法读取 SAF 文件")
            val result = input.use { from -> staging.outputStream().buffered().use { to ->
                StorageStreamTransfer.copy(from, to, total, isCancelled, onProgress, calculateSha256 = false)
            } }
            if (isCancelled()) throw java.util.concurrent.CancellationException("导入已取消")
            if (!staging.renameTo(destination)) throw IllegalStateException("无法提交复制结果")
            return result.bytesCopied
        } catch (error: Exception) {
            staging.delete()
            throw error
        }
    }

    /** Copies a local file to an already-created SAF document. SAF providers may not support atomic rename. */
    fun copyFileToDocument(
        source: File,
        documentUri: Uri,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> }
    ): Long {
        require(source.isFile && source.canRead()) { "源文件不可读" }
        // Acquire the destination only after the source is already protected by use.
        // If a SAF provider refuses the output stream, the local input is still closed.
        return source.inputStream().buffered().use { from ->
            val output = resolver.openOutputStream(documentUri, "wt")
                ?: throw IllegalStateException("无法写入 SAF 文件")
            output.buffered().use { to ->
                StorageStreamTransfer.copy(from, to, source.length(), isCancelled, onProgress, calculateSha256 = false).bytesCopied
            }
        }
    }

    /** Cross-backend stream copy. Path targets are staged and atomically published; SAF targets are caller-owned. */
    internal fun copyToNew(
        source: StorageRef,
        destination: StorageRef,
        expectedLength: Long? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (copied: Long, total: Long?) -> Unit = { _, _ -> },
        documentTargetIsNew: Boolean = false,
        onPathStagingCreated: (File) -> Unit = {}
    ): VerifiedStorageCopy {
        val input = openInput(source) ?: throw java.io.IOException("无法打开源文件")
        input.use { from ->
            when (destination) {
                is StorageRef.Path -> {
                    val target = destination.file
                    val parent = target.parentFile ?: throw java.io.IOException("目标目录无效")
                    if (!parent.exists() && !parent.mkdirs()) throw java.io.IOException("无法创建目标目录")
                    if (target.exists()) throw java.io.IOException("目标文件已存在")
                    val staging = File(parent, ".${target.name}.${java.util.UUID.randomUUID()}.partial")
                    var published = false
                    try {
                        // Persist the intended random staging path before creation, then
                        // refresh its identity after creation to close the crash window.
                        onPathStagingCreated(staging)
                        if (!staging.createNewFile()) throw java.io.IOException("无法创建复制暂存文件")
                        onPathStagingCreated(staging)
                        val copied = staging.outputStream().buffered().use { to ->
                            StorageStreamTransfer.copy(from, to, expectedLength, isCancelled, onProgress)
                        }
                        if (isCancelled()) throw java.util.concurrent.CancellationException("复制已取消")
                        // Force the completed staging bytes before publishing the atomic rename.
                        java.io.FileOutputStream(staging, true).use { it.fd.sync() }
                        // No REPLACE_EXISTING: a target created after the preflight check is never overwritten.
                        java.nio.file.Files.move(staging.toPath(), target.toPath())
                        published = true
                        val readBack = target.inputStream().buffered().use { input ->
                            StorageStreamTransfer.copy(input, DiscardingOutputStream, copied.bytesCopied, isCancelled)
                        }
                        if (!java.security.MessageDigest.isEqual(copied.sha256, readBack.sha256)) {
                            throw java.io.IOException("目标文件 SHA-256 校验失败")
                        }
                        return VerifiedStorageCopy(copied.bytesCopied, copied.sha256)
                    } catch (error: Exception) {
                        staging.delete()
                        if (published) target.delete()
                        throw error
                    }
                }
                is StorageRef.Document -> {
                    require(documentTargetIsNew) { "SAF 目标必须由当前任务新建；已有文件请使用 SafOutputPublisher 安全发布" }
                    try {
                        val output = openOutput(destination, true) ?: throw java.io.IOException("无法打开 SAF 目标")
                        val copied = output.use { to -> StorageStreamTransfer.copy(from, to, expectedLength, isCancelled, onProgress) }
                        val readBackInput = openInput(destination) ?: throw java.io.IOException("无法回读 SAF 目标进行校验")
                        val readBack = readBackInput.use { input ->
                            StorageStreamTransfer.copy(input, DiscardingOutputStream, copied.bytesCopied, isCancelled)
                        }
                        if (!java.security.MessageDigest.isEqual(copied.sha256, readBack.sha256)) {
                            throw java.io.IOException("SAF 目标 SHA-256 校验失败")
                        }
                        return VerifiedStorageCopy(copied.bytesCopied, copied.sha256)
                    } catch (error: Exception) {
                        // This branch is permitted only for a task-owned, newly created document.
                        // Preserve cancellation/provider errors; a failed cleanup is retained
                        // as suppressed evidence and the worker's ownership journal retries it.
                        try {
                            if (!delete(destination)) throw java.io.IOException("无法确认 SAF 未完成目标已删除")
                        } catch (cleanupError: Exception) {
                            error.addSuppressed(cleanupError)
                        }
                        throw error
                    }
                }
            }
        }
    }

    internal fun querySize(uri: Uri): Long? = resolver.query(
        uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_SIZE), null, null, null
    )?.use { cursor ->
        if (!cursor.moveToFirst()) null else {
            val index = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)
            if (index < 0 || cursor.isNull(index)) null else cursor.getLong(index).takeIf { it >= 0L }
        }
    }

    fun displayName(uri: Uri): String? = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    private fun safeDisplayName(value: String): String? = StorageNamePolicy.normalized(value)

    companion object {
        private const val PREFS = "unified_storage_access"
        private const val KEY_TREES = "persisted_tree_uris"
        private const val KEY_DOCUMENTS = "persisted_document_uris"
        /** Quick Win (优化方案 Phase 0): SAF 预读缓冲大小，8MB。 */
        internal const val SAF_READ_BUFFER_BYTES = 8 * 1024 * 1024
    }
}
