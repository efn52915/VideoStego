package com.example.videostego

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

/**
 * Durable private staging for SAF inputs that must remain readable after the Activity is gone.
 * Cache files may be evicted by Android at any time; WorkManager tasks must not depend on them.
 */
internal object PersistentTaskInputStore {
    private const val DIRECTORY = "persistent_task_inputs"

    fun copyFromUri(context: Context, uri: Uri, bufferSize: Int): File? {
        val resolver = context.contentResolver
        return try {
            val metadata = querySafMetadata(resolver, uri)
            val identityText = listOf(
                uri.toString(),
                metadata.first,
                metadata.second?.toString() ?: "unknown-size",
                metadata.third?.toString() ?: "unknown-modified"
            ).joinToString("\n")
            val identity = java.security.MessageDigest.getInstance("SHA-256")
                .digest(identityText.toByteArray(Charsets.UTF_8))
            val root = File(context.applicationContext.noBackupFilesDir, DIRECTORY)
            val staged = ResumableStreamStager.copy(
                root = root,
                identity = identity,
                displayName = metadata.first,
                expectedSize = metadata.second,
                bufferSize = bufferSize,
                openSource = {
                    resolver.openInputStream(uri)
                        ?: throw java.io.IOException("无法打开 SAF 文件")
                }
            )
            if (staged != null) rememberSourceUri(context, staged, uri)
            staged
        } catch (cancelled: java.util.concurrent.CancellationException) {
            // A cancellation is not an import failure: keep its durable .part/.resume pair.
            throw cancelled
        } catch (_: Exception) {
            // I/O failures retain the last committed checkpoint for a later retry.
            null
        }
    }

    private const val SOURCE_PREFS = "persistent_task_input_source_refs"

    private fun rememberSourceUri(context: Context, staged: File, uri: Uri) {
        if (uri.scheme != "content") return
        val prefs = context.applicationContext.getSharedPreferences(SOURCE_PREFS, Context.MODE_PRIVATE)
        val values = prefs.getStringSet("staged_to_uri", emptySet()).orEmpty().toMutableSet()
        val path = runCatching { staged.canonicalPath }.getOrDefault(staged.absolutePath)
        // Store path and URI as two JSON strings so provider URIs containing delimiters remain intact.
        val pair = org.json.JSONArray().put(path).put(uri.toString()).toString()
        values.removeAll { raw ->
            runCatching { org.json.JSONArray(raw).optString(0) == path }.getOrDefault(false)
        }
        values.add(pair)
        prefs.edit().putStringSet("staged_to_uri", values).apply()
    }

    /** Original SAF document provenance aligned with the staged source-file list. */
    fun sourceDocumentUrisForFiles(context: Context, files: List<File>): List<Uri?> {
        val prefs = context.applicationContext.getSharedPreferences(SOURCE_PREFS, Context.MODE_PRIVATE)
        val byPath = prefs.getStringSet("staged_to_uri", emptySet()).orEmpty().mapNotNull { raw ->
            runCatching {
                val pair = org.json.JSONArray(raw)
                pair.optString(0) to Uri.parse(pair.getString(1))
            }.getOrNull()
        }.toMap()
        return files.map { file ->
            val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            byPath[path]?.takeIf { it.scheme == "content" }
        }
    }

    private fun querySafMetadata(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): Triple<String, Long?, Long?> {
        var name: String? = null
        var size: Long? = null
        var modified: Long? = null
        val columns = arrayOf(
            android.provider.OpenableColumns.DISPLAY_NAME,
            android.provider.OpenableColumns.SIZE
        )
        runCatching {
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex).takeIf { it >= 0L }?.let { size = it }
                }
            }
        }
        // Some generic content providers reject DocumentsContract columns in the
        // OpenableColumns projection. Query last-modified separately so name/size
        // metadata remains available when that optional field is unsupported.
        runCatching {
            resolver.query(
                uri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index).takeIf { it >= 0L }?.let { modified = it }
                }
            }
        }
        val safeName = (name ?: com.example.videostego.core.StegoProEngine.Saf.displayName(resolver, uri))
            ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            ?.take(120)?.takeIf { it.isNotBlank() } ?: "saf_input"
        return Triple(safeName, size, modified)
    }

    /**
     * Remove only abandoned temporary staging artifacts. Committed input copies may be
     * referenced by the user's saved workspace even when no task manifest exists, so
     * they are deliberately never age-deleted here. A .part with a matching .resume
     * journal is kept because it may still be resumable. Symlinks and nested paths are skipped.
     */
    data class CleanupReport(val inspected: Int, val deleted: Int, val failed: Int)

    fun cleanupExpired(context: Context, nowMs: Long = System.currentTimeMillis()): Int =
        cleanupExpiredDetailed(context, nowMs).deleted

    fun cleanupExpiredDetailed(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: (inspected: Int, total: Int) -> Unit = { _, _ -> }
    ): CleanupReport {
        val root = File(context.applicationContext.noBackupFilesDir, DIRECTORY)
        val referenced = try {
            PersistentStegoTaskRequestStore.referencedInputPaths(context)
        } catch (_: Exception) {
            // The manifest directory could not be enumerated reliably. Do not guess
            // which staged files are orphaned; leave everything untouched for retry.
            onProgress(0, 0)
            return CleanupReport(0, 0, 1)
        }
        return cleanupOrphanedFilesDetailed(root, referenced, nowMs - 24L * 60L * 60L * 1000L, onProgress)
    }

    internal fun cleanupOrphanedFiles(root: File, referencedPaths: Set<String>, cutoffMs: Long): Int =
        cleanupOrphanedFilesDetailed(root, referencedPaths, cutoffMs).deleted

    internal fun cleanupOrphanedFilesDetailed(
        root: File,
        referencedPaths: Set<String>,
        cutoffMs: Long,
        onProgress: (inspected: Int, total: Int) -> Unit = { _, _ -> }
    ): CleanupReport {
        if (runCatching { java.nio.file.Files.isSymbolicLink(root.toPath()) }.getOrDefault(true)) {
            return CleanupReport(0, 0, 1)
        }
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return CleanupReport(0, 0, 0)
        if (!canonicalRoot.exists()) {
            onProgress(0, 0)
            return CleanupReport(0, 0, 0)
        }
        if (!canonicalRoot.isDirectory) {
            onProgress(0, 0)
            return CleanupReport(0, 0, 1)
        }
        // Count first so the existing progress contract (inspected / total) remains
        // accurate without retaining a File[] proportional to the directory size.
        val total = try {
            var count = 0
            java.nio.file.Files.newDirectoryStream(canonicalRoot.toPath()).use { stream ->
                for (ignored in stream) count++
            }
            count
        } catch (_: Exception) {
            onProgress(0, 0)
            return CleanupReport(0, 0, 1)
        }
        var deleted = 0
        var failed = 0
        var inspected = 0
        try {
            java.nio.file.Files.newDirectoryStream(canonicalRoot.toPath()).use { stream ->
                for (path in stream) {
                    val file = path.toFile()
                    inspected++
                    val canonical = runCatching { file.canonicalFile }.getOrNull()
                    if (canonical != null && canonical.parentFile == canonicalRoot && canonical.isFile &&
                        !runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(true) &&
                        canonical.absolutePath !in referencedPaths && canonical.lastModified() in 1 until cutoffMs) {
                        val name = canonical.name
                        val isPart = name.endsWith(".part")
                        val isResume = name.endsWith(".resume")
                        if (name.startsWith(".") && (isPart || isResume)) {
                            // Only generated task UUID artifacts or content-addressed SAF imports
                            // are eligible. Never delete an arbitrary user file named *.part.
                            val hiddenName = name.removePrefix(".")
                            val ownerPrefix = hiddenName.substringBefore('_')
                            val uuidOwned = runCatching { UUID.fromString(ownerPrefix).toString() == ownerPrefix }.getOrDefault(false)
                            val safOwned = hiddenName.startsWith("saf_") &&
                                hiddenName.removePrefix("saf_").substringBefore('_').matches(Regex("[0-9a-f]{24}"))
                            if (uuidOwned || safOwned) {
                                val pairedCheckpointExists = if (isPart) {
                                    File(canonical.parentFile, name.removeSuffix(".part") + ".resume").isFile
                                } else {
                                    File(canonical.parentFile, name.removeSuffix(".resume") + ".part").isFile
                                }
                                if (!pairedCheckpointExists) {
                                    if (runCatching { canonical.delete() }.getOrDefault(false)) deleted++ else failed++
                                }
                            }
                        }
                    }
                    if (inspected % 16 == 0 || inspected == total) onProgress(inspected, total)
                }
            }
        } catch (_: Exception) {
            // Enumeration failure is reported; already deleted eligible artifacts stay
            // deleted, while unvisited files remain untouched for the next cleanup pass.
            failed++
        }
        if (inspected > 0) onProgress(inspected, total)
        if (total == 0) onProgress(0, 0)
        return CleanupReport(inspected, deleted, failed)
    }
}

/** Worker-owned staging for durable embed/extract requests that still reference picker files. */
internal fun saturatingAddBytes(left: Long, right: Long): Long {
    val a = left.coerceAtLeast(0L)
    val b = right.coerceAtLeast(0L)
    return if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
}

internal fun scaledProgress(done: Long, total: Long, scale: Int): Int {
    if (total <= 0L || scale <= 0) return 0
    val bounded = done.coerceIn(0L, total)
    return ((bounded.toDouble() / total.toDouble()) * scale.toDouble()).toInt().coerceIn(0, scale)
}

internal object PersistentTaskInputStager {
    fun stage(
        context: Context,
        taskId: String,
        request: PersistentStegoTaskRequestStore.Request,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): PersistentStegoTaskRequestStore.Request {
        if (request.sourceFiles.isEmpty()) return request
        val sources = request.sourceFiles
        val directInputs = ArrayList<File>(sources.size)
        sources.forEach { source ->
            if (isCancelled()) throw java.util.concurrent.CancellationException("输入读取已取消")
            // Canonicalize only here. ForegroundStegoTaskProcessor captures and validates
            // readability/length once immediately before processing; repeating those
            // metadata probes in both layers added no protection.
            val canonical = source.canonicalFile
            directInputs += canonical
            onProgress(2, "已取得输入文件：${source.name}")
        }
        // These paths are intentionally kept in the manifest's `sourceFiles` field until
        // processing completes. `load()` validates them as existing regular files, while
        // `inputs` is reserved for files physically staged inside persistent_task_inputs.
        // Do not pass ordinary file-manager paths to commitPreparedInputs(): that method
        // correctly rejects anything outside the dedicated staging root, which previously
        // made normal Download/Movies selections fail at 1% with
        // "后台任务输入文件不在受信任的暂存目录中". The task manifest is app-private and
        // records the exact selected canonical paths; this avoids an unnecessary second
        // full-size copy of multi-GB local files without weakening staged-input validation.
        return request.copy(inputFiles = directInputs, sourceFiles = emptyList())
    }
}
