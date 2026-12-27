package com.example.videostego

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

/** A successful file operation and the selection paths it consumes or renames. */
internal data class FileManagerSelectionMutation(
    val source: File,
    val target: File? = null,
    val sourceIsDirectory: Boolean = false
)

/**
 * Reconciles the current selection after a batch. Only confirmed successful operations are
 * passed in: failed, cancelled, and unconfirmed paths therefore remain selected. Directory
 * mutations apply to selected descendants without following symbolic links or doing I/O.
 */
internal object FileManagerSelectionResultPolicy {
    fun reconcile(
        selected: List<File>,
        successfulMutations: List<FileManagerSelectionMutation>
    ): List<File> {
        var current = LinkedHashMap<String, File>().apply {
            selected.forEach { file -> putIfAbsent(normalize(file), file) }
        }.values.toList()

        successfulMutations.forEach { mutation ->
            val source = path(mutation.source)
            val target = mutation.target?.let(::path)
            val reconciled = LinkedHashMap<String, File>()
            current.forEach { selectedFile ->
                val candidate = path(selectedFile)
                val affected = candidate == source ||
                    (mutation.sourceIsDirectory && candidate.startsWith(source))
                if (!affected) {
                    reconciled.putIfAbsent(candidate.toString(), selectedFile)
                } else if (target != null) {
                    val relative = source.relativize(candidate)
                    val newPath = if (relative.toString().isEmpty()) target else target.resolve(relative).normalize()
                    reconciled.putIfAbsent(newPath.toString(), File(newPath.toString()))
                }
                // A consumed/deleted source is intentionally omitted. An unsuccessful path
                // is never passed here and therefore remains in its original position.
            }
            current = reconciled.values.toList()
        }
        return current
    }

    private fun path(file: File): Path = Paths.get(file.absolutePath).normalize()
    private fun normalize(file: File): String = path(file).toString()
}
