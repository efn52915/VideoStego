package com.example.videostego.ui.fm

import java.io.File
import java.nio.file.Path
import java.util.ArrayDeque

/**
 * Owns the single-pane file browser's navigation state.
 *
 * Paths are normalized lexically and constrained to the primary shared-storage root.
 * No filesystem I/O is performed here, so navigation state changes are safe on the UI thread.
 */
class FileManagerNavigationEngine(storageRoot: File) {
    private val root: Path = storageRoot.toPath().toAbsolutePath().normalize()
    /** Ordered route from the storage root to the current directory. */
    private val pathStack = ArrayDeque<Path>()
    /** Explicit shortcut/favorite/recent jumps; ordinary child browsing never enters this stack. */
    private data class Jump(val source: Path, val destination: Path)
    private val jumpHistory = ArrayDeque<Jump>()

    init {
        pathStack.addLast(root)
    }

    private val path: Path
        @Synchronized get() = pathStack.peekLast() ?: root

    val currentPath: String
        @Synchronized get() = path.toString()

    val currentDirectory: File
        @Synchronized get() = path.toFile()

    val storageRoot: File
        get() = root.toFile()

    val isAtStorageRoot: Boolean
        @Synchronized get() = path == root

    val canNavigateUp: Boolean
        @Synchronized get() = path != root && path.parent?.startsWith(root) == true

    /**
     * Enter a directory as part of ordinary filesystem browsing.
     * This updates only the parent route; it never creates a shortcut Back entry.
     */
    @Synchronized
    fun navigateTo(directory: File): Boolean {
        val target = normalize(directory)
        if (!target.startsWith(root)) return false
        if (target == path) return true

        val targetParts = ancestors(target)
        val currentParts = pathStack.toList()
        var common = 0
        while (common < currentParts.size && common < targetParts.size &&
            currentParts[common] == targetParts[common]) common++

        // A user-selected ancestor/branch outside a shortcut destination invalidates that
        // shortcut return point. Descending beneath its destination keeps the return point.
        while (jumpHistory.isNotEmpty() &&
            !target.startsWith(jumpHistory.peekLast().destination)) {
            jumpHistory.removeLast()
        }

        while (pathStack.size > common.coerceAtLeast(1)) pathStack.removeLast()
        for (index in common until targetParts.size) pathStack.addLast(targetParts[index])
        trimHistory()
        return path == target
    }

    /** Jump to a shortcut, favorite, recent location or explicitly entered path. */
    @Synchronized
    fun jumpTo(directory: File): Boolean {
        val target = normalize(directory)
        if (!target.startsWith(root)) return false
        if (target == path) return true

        // Choosing an ancestor is ordinary route navigation, not a cross-destination jump.
        if (pathStack.contains(target)) return navigateTo(directory)

        val source = path
        if (jumpHistory.peekLast()?.destination != target) {
            jumpHistory.addLast(Jump(source, target))
            while (jumpHistory.size > MAX_HISTORY) jumpHistory.removeFirst()
        }
        rebuildRoute(target)
        return path == target
    }

    /** Replace current route without recording a user navigation transition. */
    @Synchronized
    fun restoreTo(directory: File): Boolean {
        val target = normalize(directory)
        if (!target.startsWith(root)) return false
        pathStack.clear()
        jumpHistory.clear()
        ancestors(target).forEach(pathStack::addLast)
        trimHistory()
        return true
    }

    /**
     * Back within a shortcut destination first walks its real child route, then returns to
     * the directory from which that shortcut was opened. Without a shortcut entry, callers
     * use moveToParent() for normal filesystem Back behavior.
     */
    @Synchronized
    fun moveBack(): File? {
        while (jumpHistory.isNotEmpty()) {
            val jump = jumpHistory.peekLast()
            val current = path
            when {
                current == jump.destination -> {
                    jumpHistory.removeLast()
                    rebuildRoute(jump.source)
                    return jump.source.toFile()
                }
                current.startsWith(jump.destination) -> {
                    return moveToParentInternal()
                }
                else -> jumpHistory.removeLast()
            }
        }
        return null
    }

    /** Move exactly one directory level upward; never crosses the shared-storage root. */
    @Synchronized
    fun moveToParent(): File? {
        if (path == root) return null
        val parent = path.parent ?: return null
        if (!parent.startsWith(root)) return null

        // If the user explicitly moves above a shortcut's destination, that shortcut return
        // point is no longer relevant. Moving within its descendants keeps it intact.
        while (jumpHistory.isNotEmpty() &&
            !parent.startsWith(jumpHistory.peekLast().destination)) {
            jumpHistory.removeLast()
        }
        return moveToParentInternal()
    }

    private fun moveToParentInternal(): File? {
        if (path == root) return null
        val parent = path.parent ?: return null
        if (!parent.startsWith(root)) return null
        if (pathStack.size > 1 && pathStack.elementAt(pathStack.size - 2) == parent) {
            pathStack.removeLast()
        } else {
            rebuildRoute(parent)
        }
        return parent.toFile()
    }

    private fun rebuildRoute(target: Path) {
        pathStack.clear()
        ancestors(target).forEach(pathStack::addLast)
        trimHistory()
    }

    @Synchronized
    fun resetToStorageRoot(): File {
        pathStack.clear()
        jumpHistory.clear()
        pathStack.addLast(root)
        return root.toFile()
    }

    @Synchronized
    fun isCurrent(directory: File): Boolean = path == normalize(directory)

    @Synchronized
    fun historySnapshot(): List<String> = pathStack.map(Path::toString)

    @Synchronized
    fun backHistorySnapshot(): List<String> = jumpHistory.map { "${it.source} -> ${it.destination}" }

    private fun normalize(file: File): Path =
        file.toPath().toAbsolutePath().normalize()

    private fun ancestors(target: Path): List<Path> {
        val result = ArrayDeque<Path>()
        var cursor: Path? = target
        while (cursor != null && cursor.startsWith(root)) {
            result.addFirst(cursor)
            if (cursor == root) break
            cursor = cursor.parent
        }
        if (result.peekFirst() != root) return listOf(root)
        return result.toList()
    }

    private fun trimHistory() {
        // A route is bounded even if an unusual path contains many nested components.
        if (pathStack.size <= MAX_HISTORY) return
        val tail = pathStack.toList().takeLast(MAX_HISTORY - 1)
        pathStack.clear()
        pathStack.addLast(root)
        tail.filter { it != root }.forEach(pathStack::addLast)
    }

    private companion object {
        const val MAX_HISTORY = 64
    }
}
