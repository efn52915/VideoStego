package com.example.videostego

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.videostego.core.StegoProEngine
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import java.security.MessageDigest

/** SAF publication with byte-level progress, length checks, and a fallback for providers without rename support. */
internal object SafOutputPublisher {
    fun publish(
        context: Context,
        treeUri: Uri,
        sourceFile: File,
        displayName: String,
        isCancelled: () -> Boolean,
        onProgress: (copied: Long, total: Long) -> Unit,
        pendingDocumentName: String? = null,
        expectedSourceSha256: ByteArray? = null,
        onDocumentCreated: (Uri) -> Unit = {},
        onDocumentPublished: (Uri) -> Unit = {}
    ): Uri {
        if (!sourceFile.isFile) throw IOException("待输出文件不存在：$displayName")
        val total = sourceFile.length()
        if (total < 0L) throw IOException("待输出文件长度无效：$displayName")
        // Reuse a digest already produced by the core/checkpoint pipeline. When a
        // caller has no trusted digest, compute it once here as the compatibility path.
        // The SAF destination is still read back and verified after publication.
        val expectedDigest = expectedSourceSha256?.let {
            if (it.size != 32) throw IOException("源文件 SHA-256 长度无效：$displayName")
            it.copyOf()
        } ?: (StegoProEngine.parseSha256Hex(
            FastIntegrityDigest.computeFileDigestHex(sourceFile, isCancelled)
        ) ?: throw IOException("无法生成源文件完整性摘要：$displayName"))
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        val pendingName = pendingDocumentName?.takeIf { it.isNotBlank() }
            ?: ".$displayName.${UUID.randomUUID()}.pending"
        if (pendingDocumentName != null) ensurePendingNameAvailable(context, treeUri, pendingName)
        var pending: Uri? = null
        var finalCreated: Uri? = null
        // Keep a provider identity snapshot for newly-created empty documents. Byte-prefix
        // ownership cannot prove an empty file, but the exact URI plus an unchanged provider
        // identity can safely authorize cleanup of an empty document created by this call.
        var pendingEmptySnapshot: SafDocumentSnapshot? = null
        var finalEmptySnapshot: SafDocumentSnapshot? = null
        try {
            val staging = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", pendingName)
                ?: throw IOException("无法创建输出暂存文件：$displayName")
            pending = staging
            pendingEmptySnapshot = runCatching { queryDocumentSnapshot(context, staging) }.getOrNull()?.takeIf { it.size == 0L }
            onDocumentCreated(staging)
            copyAndVerify(context, staging, sourceFile, displayName, isCancelled) { copied, _ -> onProgress(copied, total) }
            if (isCancelled()) throw java.util.concurrent.CancellationException("输出已取消")

            val renamed = try {
                DocumentsContract.renameDocument(resolver, staging, displayName)
            } catch (error: SecurityException) {
                // A revoked write grant is not equivalent to an unsupported rename.
                throw error
            } catch (_: Exception) {
                null
            }
            if (renamed != null) {
                // The provider may return a different URI after rename. Persist ownership
                // before verification so a process death cannot strand an untracked file.
                pending = renamed
                pendingEmptySnapshot = runCatching { queryDocumentSnapshot(context, renamed) }.getOrNull()?.takeIf { it.size == 0L }
                onDocumentCreated(renamed)
                try {
                    verifyProviderLength(context, renamed, total, displayName)
                    verifyProviderDigest(context, renamed, expectedDigest, total, displayName, isCancelled)
                } catch (error: Exception) {
                    if (deleteCreatedDocumentIfSourcePrefix(context, renamed, sourceFile)) pending = null
                    throw error
                }
                onDocumentPublished(renamed)
                pending = null
                pendingEmptySnapshot = null
                return renamed
            }

            // Some SAF providers cannot rename. Re-create using the final name, then
            // copy from the verified private staging document and remove staging.
            val created = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", displayName)
                ?: throw IOException("文件提供器不支持重命名，也无法按最终名称创建文件：$displayName")
            finalCreated = created
            finalEmptySnapshot = runCatching { queryDocumentSnapshot(context, created) }.getOrNull()?.takeIf { it.size == 0L }
            onDocumentCreated(created)
            copyDocument(context, staging, created, total, displayName, isCancelled) { copied, _ -> onProgress(copied, total) }
            // Providers may report success from write() while committing asynchronously.
            // Query the final document after the stream is closed before treating it as published.
            verifyProviderLength(context, created, total, displayName)
            verifyProviderDigest(context, created, expectedDigest, total, displayName, isCancelled)
            if (!deleteCreatedDocumentIfSourcePrefix(context, staging, sourceFile)) {
                throw IOException("最终文件已发布，但暂存文件内容已变化或无法安全清理：$displayName")
            }
            onDocumentPublished(created)
            pending = null
            pendingEmptySnapshot = null
            finalCreated = null
            finalEmptySnapshot = null
            return created
        } catch (error: Exception) {
            val cleanupFailures = mutableListOf<Uri>()
            pending?.let { uri ->
                val removed = deleteCreatedDocumentIfSourcePrefix(context, uri, sourceFile) ||
                    deleteEmptyCreatedDocumentIfUnchanged(context, uri, pendingEmptySnapshot)
                if (!removed) cleanupFailures += uri
            }
            finalCreated?.let { uri ->
                val removed = deleteCreatedDocumentIfSourcePrefix(context, uri, sourceFile) ||
                    deleteEmptyCreatedDocumentIfUnchanged(context, uri, finalEmptySnapshot)
                if (!removed) cleanupFailures += uri
            }
            if (cleanupFailures.isNotEmpty()) {
                throw IOException("SAF 输出失败；${cleanupFailures.size} 个文档无法证明仍属于本次写入，已保留以保护用户数据", error)
            }
            throw error
        }
    }

    /** True only for a complete, byte-identical document whose provider identity stayed stable during verification. */
    internal fun isCompleteOwnedDocument(context: Context, uri: Uri, sourceFile: File): Boolean {
        return try {
            val before = queryDocumentSnapshot(context, uri) ?: return false
            if (before.size <= 0L || before.size != sourceFile.length()) return false
            val input = context.contentResolver.openInputStream(uri) ?: return false
            val matches = input.use { document ->
                SafOutputOwnership.matchesSourceDocument(sourceFile, document, before.size, requireCompleteDocument = true)
            }
            matches && queryDocumentSnapshot(context, uri) == before
        } catch (_: Exception) { false }
    }

    /** Confirm absence without attempting to delete a possibly user-modified published file. */
    internal fun isDocumentAbsent(context: Context, uri: Uri): Boolean = isDocumentConfirmedAbsent(context, uri)

    /** Delete a task-created SAF document only while its bytes still prove source ownership. */
    internal fun deleteIfOwned(
        context: Context,
        uri: Uri,
        sourceFile: File,
        requireCompleteDocument: Boolean = false
    ): Boolean = deleteCreatedDocumentIfSourcePrefix(context, uri, sourceFile, requireCompleteDocument)

    /** A deterministic pending name collision is not proof of ownership. */
    private fun ensurePendingNameAvailable(context: Context, treeUri: Uri, exactName: String) {
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val cursor = context.contentResolver.query(children, projection, null, null, null)
            ?: throw IOException("无法检查 SAF 暂存文件名是否冲突")
        cursor.use {
            val nameColumn = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (nameColumn < 0) throw IOException("SAF 提供器未返回文件名字段")
            while (it.moveToNext()) {
                if (it.getString(nameColumn) == exactName) {
                    throw IOException("检测到同名 SAF 暂存文件，已保留原文件避免误删：$exactName")
                }
            }
        }
    }

    /**
     * Delete only if bytes and provider identity still match the task-owned document.
     * SAF has no compare-and-delete primitive; the second metadata read narrows the
     * provider-side replacement window and rejects common URI/document replacement races.
     */
    private fun deleteCreatedDocumentIfSourcePrefix(
        context: Context,
        uri: Uri,
        sourceFile: File,
        requireCompleteDocument: Boolean = false
    ): Boolean {
        return try {
            val before = queryDocumentSnapshot(context, uri)
                ?: return isDocumentConfirmedAbsent(context, uri)
            if (before.size <= 0L) return false
            val input = context.contentResolver.openInputStream(uri) ?: return false
            val matches = input.use { document ->
                SafOutputOwnership.matchesSourceDocument(sourceFile, document, before.size, requireCompleteDocument)
            }
            if (!matches) return false
            // Re-query after the byte comparison. If the provider changed the document
            // ID, length, name, or reported modification time, retain it rather than delete.
            val after = queryDocumentSnapshot(context, uri) ?: return false
            if (before != after) return false
            deleteAndConfirmAbsent(context, uri)
        } catch (_: Exception) { false }
    }

    /** Delete a zero-byte document only if its provider identity is unchanged since this
     * publish call created it. This closes the empty-pending-file leak without treating an
     * arbitrary empty SAF document as task-owned. */
    private fun deleteEmptyCreatedDocumentIfUnchanged(
        context: Context,
        uri: Uri,
        createdSnapshot: SafDocumentSnapshot?
    ): Boolean {
        if (createdSnapshot == null || createdSnapshot.size != 0L) return false
        return try {
            val current = queryDocumentSnapshot(context, uri) ?: return false
            if (current != createdSnapshot || current.size != 0L) return false
            deleteAndConfirmAbsent(context, uri)
        } catch (_: Exception) { false }
    }

    private data class SafDocumentSnapshot(
        val documentId: String,
        val size: Long,
        val displayName: String?,
        val lastModified: Long?
    )

    private fun queryDocumentSnapshot(context: Context, uri: Uri): SafDocumentSnapshot? {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val cursor = context.contentResolver.query(uri, projection, null, null, null) ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return null
            val idIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val sizeIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            if (idIndex < 0 || sizeIndex < 0 || it.isNull(idIndex) || it.isNull(sizeIndex)) return null
            val modifiedIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val nameIndex = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val size = it.getLong(sizeIndex)
            if (size < 0L) return null
            SafDocumentSnapshot(
                documentId = it.getString(idIndex) ?: return null,
                size = size,
                displayName = if (nameIndex >= 0 && !it.isNull(nameIndex)) it.getString(nameIndex) else null,
                lastModified = if (modifiedIndex >= 0 && !it.isNull(modifiedIndex)) it.getLong(modifiedIndex) else null
            )
        }
    }

    private fun isDocumentConfirmedAbsent(context: Context, uri: Uri): Boolean {
        return try {
            val cursor = context.contentResolver.query(uri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null) ?: return false
            cursor.use { !it.moveToFirst() }
        } catch (_: Exception) { false }
    }

    private fun deleteAndConfirmAbsent(context: Context, uri: Uri): Boolean {
        if (runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)) return true
        return try {
            val cursor = context.contentResolver.query(uri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null) ?: return false
            cursor.use { !it.moveToFirst() }
        } catch (_: Exception) { false }
    }

    private fun copyAndVerify(
        context: Context, target: Uri, sourceFile: File, displayName: String,
        isCancelled: () -> Boolean, onProgress: (Long, Long?) -> Unit
    ) {
        val total = sourceFile.length()
        // Open the local source first and immediately enter use; a failing SAF provider
        // must not leave an already-open output stream or input descriptor behind.
        FileInputStream(sourceFile).use { source ->
            val output = context.contentResolver.openOutputStream(target, "wt")
                ?: throw IOException("无法打开输出流：$displayName")
            output.use { destination ->
                StorageStreamTransfer.copy(source, destination, total, isCancelled, onProgress, calculateSha256 = false)
            }
        }
        verifyProviderLength(context, target, total, displayName)
    }

    private fun copyDocument(
        context: Context, source: Uri, target: Uri, total: Long, displayName: String,
        isCancelled: () -> Boolean, onProgress: (Long, Long?) -> Unit
    ) {
        val input = context.contentResolver.openInputStream(source)
            ?: throw IOException("无法读取暂存文件：$displayName")
        input.use { from ->
            // Keep the source stream in a use scope before asking the provider to open
            // the destination, so a null/throwing output provider cannot leak the source.
            val output = context.contentResolver.openOutputStream(target, "wt")
                ?: throw IOException("无法打开最终输出文件：$displayName")
            output.use { to ->
                StorageStreamTransfer.copy(from, to, total, isCancelled, onProgress, calculateSha256 = false)
            }
        }
        verifyProviderLength(context, target, total, displayName)
    }

    private fun verifyProviderDigest(
        context: Context, uri: Uri, expectedDigest: ByteArray, expectedLength: Long,
        displayName: String, isCancelled: () -> Boolean
    ) {
        // The artifact store deliberately uses full SHA-256 for small files and a
        // length-bound head/middle/tail SHA-256 sample for files above 32 MiB.
        // SAF verification must use the exact same scheme; comparing a sampled
        // source digest with a full destination digest makes every large output fail.
        var actual = readProviderDigest(context, uri, expectedLength, displayName, isCancelled)
        if (!MessageDigest.isEqual(expectedDigest, actual.sha256)) {
            if (isCancelled()) throw java.util.concurrent.CancellationException("输出校验已取消")
            try {
                Thread.sleep(500L)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.util.concurrent.CancellationException("等待 SAF 提交确认时被中断")
            }
            if (isCancelled()) throw java.util.concurrent.CancellationException("输出校验已取消")
            actual = readProviderDigest(context, uri, expectedLength, displayName, isCancelled)
            if (!MessageDigest.isEqual(expectedDigest, actual.sha256)) {
                val expectedHex = expectedDigest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val actualHex = actual.sha256.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val mode = if (expectedLength <= FAST_HASH_THRESHOLD_BYTES) "全量SHA-256" else "长度绑定的首/中/尾采样SHA-256"
                throw IOException(
                    "输出文件 $mode 校验失败：$displayName；" +
                        "预期长度=$expectedLength；提供器报告长度=${queryProviderLength(context, uri)}；" +
                        "本次读取/采样字节=${actual.bytesRead}；预期摘要=$expectedHex；" +
                        "实际摘要=$actualHex；已重试一次仍不一致"
                )
            }
        }
    }

    private data class ProviderDigest(val sha256: ByteArray, val bytesRead: Long)

    private fun readProviderDigest(
        context: Context,
        uri: Uri,
        expectedLength: Long,
        displayName: String,
        isCancelled: () -> Boolean
    ): ProviderDigest {
        if (expectedLength <= FAST_HASH_THRESHOLD_BYTES) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法回读输出文件进行 SHA-256 校验：$displayName")
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            var bytesRead = 0L
            try {
                input.use { stream ->
                    while (true) {
                        if (isCancelled()) throw java.util.concurrent.CancellationException("输出校验已取消")
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            digest.update(buffer, 0, count)
                            bytesRead = Math.addExact(bytesRead, count.toLong())
                        }
                    }
                }
                if (bytesRead != expectedLength) throw IOException("SAF 输出读取长度不一致：$displayName（$bytesRead/$expectedLength）")
                return ProviderDigest(digest.digest(), bytesRead)
            } finally { buffer.fill(0) }
        }

        // Fast path: random-access providers need only expose three 2 MiB windows.
        val sampled = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val channel = FileInputStream(pfd.fileDescriptor).channel
                if (channel.size() != expectedLength) throw IOException("SAF 输出实际长度与源文件不一致：$displayName")
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(java.nio.ByteBuffer.allocate(8).putLong(expectedLength).array())
                val buffer = ByteArray(SAMPLE_WINDOW_BYTES)
                var sampledBytes = 0L
                try {
                    for (offset in FastIntegrityDigest.sampleOffsets(expectedLength)) {
                        if (isCancelled()) throw java.util.concurrent.CancellationException("输出校验已取消")
                        channel.position(offset)
                        val wanted = minOf(SAMPLE_WINDOW_BYTES.toLong(), expectedLength - offset).toInt()
                        var read = 0
                        while (read < wanted) {
                            val n = channel.read(java.nio.ByteBuffer.wrap(buffer, read, wanted - read))
                            if (n < 0) throw IOException("SAF 输出采样读取提前结束：$displayName")
                            if (n == 0) continue
                            read += n
                        }
                        digest.update(buffer, 0, wanted)
                        sampledBytes += wanted.toLong()
                    }
                    ProviderDigest(digest.digest(), sampledBytes)
                } finally { buffer.fill(0) }
            } ?: throw IOException("SAF 提供器不支持文件描述符读取")
        }
        sampled.getOrNull()?.let { return it }
        sampled.exceptionOrNull()?.let {
            if (it is java.util.concurrent.CancellationException) throw it
        }

        // Compatibility fallback for providers that expose only sequential streams.
        // It reads the document once but hashes only the same windows as the source.
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法回读 SAF 输出文件：$displayName", sampled.exceptionOrNull())
        val offsets = FastIntegrityDigest.sampleOffsets(expectedLength)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(java.nio.ByteBuffer.allocate(8).putLong(expectedLength).array())
        val buffer = ByteArray(256 * 1024)
        var position = 0L
        var sampledBytes = 0L
        try {
            input.use { stream ->
                while (true) {
                    if (isCancelled()) throw java.util.concurrent.CancellationException("输出校验已取消")
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val chunkStart = position
                    val chunkEnd = position + count
                    for (offset in offsets) {
                        val windowEnd = offset + SAMPLE_WINDOW_BYTES
                        val overlapStart = maxOf(chunkStart, offset)
                        val overlapEnd = minOf(chunkEnd, windowEnd)
                        if (overlapEnd > overlapStart) {
                            val from = (overlapStart - chunkStart).toInt()
                            val length = (overlapEnd - overlapStart).toInt()
                            digest.update(buffer, from, length)
                            sampledBytes += length.toLong()
                        }
                    }
                    position = chunkEnd
                }
            }
            if (position != expectedLength) throw IOException("SAF 输出读取长度不一致：$displayName（$position/$expectedLength）")
            return ProviderDigest(digest.digest(), sampledBytes)
        } finally { buffer.fill(0) }
    }

    private const val FAST_HASH_THRESHOLD_BYTES = 32L * 1024L * 1024L
    private const val SAMPLE_WINDOW_BYTES = 2 * 1024 * 1024

    private fun queryProviderLength(context: Context, uri: Uri): Long {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_SIZE)
        val cursor = context.contentResolver.query(uri, projection, null, null, null) ?: return -1L
        return cursor.use {
            if (!it.moveToFirst()) return -1L
            val index = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            if (index < 0 || it.isNull(index)) -1L else it.getLong(index)
        }
    }

    private fun verifyProviderLength(context: Context, uri: Uri, expected: Long, displayName: String) {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_SIZE)
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (index >= 0 && !cursor.isNull(index)) {
                    val actual = cursor.getLong(index)
                    if (actual != expected) throw IOException("文件提供器报告的输出长度不一致：$displayName（$actual/$expected）")
                }
            }
        }
    }
}
