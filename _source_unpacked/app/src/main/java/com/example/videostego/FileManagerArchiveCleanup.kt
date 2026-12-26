package com.example.videostego

import java.io.File

/** Delete archive inputs only after the complete archive batch has committed. */
internal fun FileManagerActivity.deleteSourceEntriesAndSync(sources: List<File>): Int {
    var deleted = 0
    val paths = ArrayList<String>()
    try {
        sources.forEach { src ->
            if (!src.exists()) return@forEach
            val path = src.absolutePath
            val ok = src.deleteRecursively() || src.delete()
            if (ok || !src.exists()) {
                deleted++
                paths.add(path)
            }
        }
    } finally {
        if (paths.isNotEmpty()) {
            // A batch may remove many entries from the same directory. Invalidate each
            // affected parent once, immediately after the filesystem mutation, rather than
            // waiting for the foreground dialog's generic refresh (which may target a
            // different directory if the operation was launched from a chooser). The
            // finally block also covers partial deletion followed by an exception.
            val invalidationTargets = LinkedHashMap<String, File>()
            paths.forEach { path ->
                val deletedEntry = File(path)
                invalidationTargets[deletedEntry.absolutePath] = deletedEntry
                deletedEntry.parentFile?.let { parent ->
                    invalidationTargets[parent.absolutePath] = parent
                }
            }
            invalidationTargets.values.forEach(::invalidateFolderSizeCache)
            runCatching {
                android.media.MediaScannerConnection.scanFile(applicationContext, paths.toTypedArray(), null, null)
            }
        }
    }
    return deleted
}
