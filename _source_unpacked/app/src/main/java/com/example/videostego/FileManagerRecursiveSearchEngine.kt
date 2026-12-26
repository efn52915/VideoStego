package com.example.videostego

import java.io.File
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.Locale

/** Bounded, iterative recursive search. Never follows symbolic links or recurses on the JVM stack. */
internal object FileManagerRecursiveSearchEngine {
    data class Result(
        val matches: List<File>,
        val metadata: Map<File, FileRowMetadata>,
        val directoriesVisited: Int,
        val entriesVisited: Int,
        val inaccessibleDirectories: Int,
        val truncated: Boolean
    )

    data class Limits(
        val maxDepth: Int = 24,
        val maxDirectories: Int = 100_000,
        val maxEntries: Int = 500_000,
        val maxMatches: Int = 20_000
    ) {
        init {
            require(maxDepth >= 0 && maxDirectories > 0 && maxEntries > 0 && maxMatches > 0)
        }
    }

    fun search(
        root: File,
        query: String,
        limits: Limits = Limits(),
        shouldStop: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Result {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return Result(emptyList(), emptyMap(), 0, 0, 0, false)
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val rootAttributes = try {
            Files.readAttributes(rootPath, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            return Result(emptyList(), emptyMap(), 0, 0, 1, false)
        }
        if (!rootAttributes.isDirectory || rootAttributes.isSymbolicLink) {
            return Result(emptyList(), emptyMap(), 0, 0, 0, false)
        }

        data class PendingDirectory(val path: Path, val depth: Int)
        val pending = ArrayDeque<PendingDirectory>()
        val visited = HashSet<String>()
        val matches = ArrayList<File>()
        val metadata = LinkedHashMap<File, FileRowMetadata>()
        pending.addLast(PendingDirectory(rootPath, 0))
        var directoriesVisited = 0
        var entriesVisited = 0
        var inaccessibleDirectories = 0
        var truncated = false

        fun identity(path: Path, attrs: java.nio.file.attribute.BasicFileAttributes): String =
            attrs.fileKey()?.toString() ?: path.toAbsolutePath().normalize().toString()

        while (pending.isNotEmpty()) {
            if (shouldStop()) break
            if (directoriesVisited >= limits.maxDirectories || entriesVisited >= limits.maxEntries || matches.size >= limits.maxMatches) {
                truncated = true
                break
            }
            val current = pending.removeLast()
            if (current.depth > limits.maxDepth) {
                truncated = true
                continue
            }
            val directoryAttrs = try {
                Files.readAttributes(current.path, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                inaccessibleDirectories++
                continue
            }
            if (!directoryAttrs.isDirectory || directoryAttrs.isSymbolicLink || !visited.add(identity(current.path, directoryAttrs))) continue
            directoriesVisited++
            val children = ArrayList<PendingDirectory>()
            try {
                Files.newDirectoryStream(current.path).use { stream: DirectoryStream<Path> ->
                    for (entry in stream) {
                        if (shouldStop()) break
                        if (entriesVisited >= limits.maxEntries || matches.size >= limits.maxMatches) {
                            truncated = true
                            break
                        }
                        entriesVisited++
                        val attrs = try {
                            Files.readAttributes(entry, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        } catch (_: Exception) {
                            continue
                        }
                        if (attrs.isSymbolicLink || (!attrs.isDirectory && !attrs.isRegularFile)) continue
                        val file = entry.toFile()
                        val row = FileRowMetadata(
                            attrs.isDirectory, attrs.isRegularFile,
                            attrs.size().coerceAtLeast(0L), attrs.lastModifiedTime().toMillis()
                        )
                        if (file.name.lowercase(Locale.ROOT).contains(needle)) {
                            matches.add(file)
                            metadata[file] = row
                        }
                        // Android/data is intentionally not traversed: access is restricted on modern Android.
                        val restrictedAndroidData = attrs.isDirectory &&
                            current.path.fileName?.toString().equals("Android", true) &&
                            file.name.equals("data", true)
                        if (attrs.isDirectory && !restrictedAndroidData && current.depth < limits.maxDepth) {
                            children.add(PendingDirectory(entry, current.depth + 1))
                        } else if (attrs.isDirectory && !restrictedAndroidData && current.depth >= limits.maxDepth) {
                            truncated = true
                        }
                    }
                }
            } catch (_: SecurityException) {
                inaccessibleDirectories++
            } catch (_: java.io.IOException) {
                inaccessibleDirectories++
            }
            // Reverse insertion order to retain the natural directory-stream traversal order with a LIFO stack.
            for (index in children.indices.reversed()) pending.addLast(children[index])
        }
        return Result(matches, metadata, directoriesVisited, entriesVisited, inaccessibleDirectories, truncated)
    }
}
