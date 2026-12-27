package com.example.videostego

import java.io.File
import java.util.UUID
import java.nio.file.Files

/** Filesystem-only cleanup policy for task-owned staged inputs. */
internal object TaskInputCleanup {
    fun cleanupTaskOwnedInputs(inputRoot: File, id: String, manifestInputPaths: List<String>): Boolean {
        if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false).not()) return false
        val canonicalRoot = runCatching { inputRoot.canonicalFile }.getOrNull() ?: return false
        val candidates = LinkedHashSet<File>()
        manifestInputPaths.forEach { path -> candidates += File(path) }
        if (canonicalRoot.isDirectory && !Files.isSymbolicLink(canonicalRoot.toPath())) {
            runCatching {
                Files.newDirectoryStream(canonicalRoot.toPath()).use { entries ->
                    for (entry in entries) {
                        val file = entry.toFile()
                        if (file.name.startsWith("${id}_") || file.name.startsWith(".${id}_")) {
                            candidates += file
                        }
                    }
                }
            }.onFailure { return false }
        }
        var success = true
        candidates.forEach { candidate ->
            if (runCatching { java.nio.file.Files.isSymbolicLink(candidate.toPath()) }.getOrDefault(true)) return@forEach
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return@forEach
            if (canonical.parentFile != canonicalRoot || !canonical.isFile) return@forEach
            if (!canonical.name.startsWith("${id}_") && !canonical.name.startsWith(".${id}_")) return@forEach
            if (canonical.exists() && !canonical.delete()) success = false
        }
        return success
    }
}
