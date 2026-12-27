package com.example.videostego.ui.fm

/**
 * Produces a deterministic name order for case-insensitive file-manager sorting.
 *
 * Filesystems may return entries in different enumeration orders between scans.
 * A case-insensitive comparison alone considers names such as "Photo" and
 * "photo" equal, allowing their relative order to drift and making the list
 * appear to jump after refresh. Exact-name and path tie-breakers make the order
 * stable without changing the primary case-insensitive ordering.
 */
internal object FileManagerStableSort {
    // A per-file name map speeds up small/medium folders, but costs several megabytes
    // in very large folders. Above this threshold the path comparator avoids that map.
    const val MAX_CACHED_SORT_NAMES = 12_000

    fun shouldCacheSortNames(entryCount: Int): Boolean =
        entryCount in 0..MAX_CACHED_SORT_NAMES

    /**
     * Compare already-absolute File.path values without calling File.name /
     * File.absolutePath inside the O(n log n) comparator. File.name derives a
     * basename substring on each call; doing that for every TimSort comparison
     * creates avoidable short-lived strings on large directories.
     */
    fun comparePaths(leftPath: String, rightPath: String, descending: Boolean): Int {
        fun basenameStart(path: String): Int {
            var end = path.length
            while (end > 0 && path[end - 1] == '/') end--
            var start = end
            while (start > 0 && path[start - 1] != '/') start--
            return start
        }

        fun basenameEnd(path: String): Int {
            var end = path.length
            while (end > 0 && path[end - 1] == '/') end--
            return end
        }

        val leftStart = basenameStart(leftPath)
        val rightStart = basenameStart(rightPath)
        val leftEnd = basenameEnd(leftPath)
        val rightEnd = basenameEnd(rightPath)
        var result = compareRangesIgnoreCase(
            leftPath, leftStart, leftEnd, rightPath, rightStart, rightEnd
        )
        if (result == 0) {
            result = compareRangesExact(
                leftPath, leftStart, leftEnd, rightPath, rightStart, rightEnd
            )
        }
        if (result == 0) result = leftPath.compareTo(rightPath)
        return if (descending) -result else result
    }

    /** Compare filename extensions directly from paths without allocating extension strings. */
    fun comparePathExtensions(leftPath: String, rightPath: String): Int {
        fun extensionStart(path: String): Int {
            var end = path.length
            while (end > 0 && path[end - 1] == '/') end--
            var baseStart = end
            while (baseStart > 0 && path[baseStart - 1] != '/') baseStart--
            val dot = path.lastIndexOf('.', (end - 1).coerceAtLeast(0))
            return if (dot >= baseStart) dot + 1 else end
        }
        fun trimmedEnd(path: String): Int {
            var end = path.length
            while (end > 0 && path[end - 1] == '/') end--
            return end
        }
        val leftStart = extensionStart(leftPath)
        val rightStart = extensionStart(rightPath)
        return compareRangesIgnoreCase(
            leftPath, leftStart, trimmedEnd(leftPath),
            rightPath, rightStart, trimmedEnd(rightPath)
        )
    }

    private fun compareRangesIgnoreCase(
        left: String, leftStart: Int, leftEnd: Int,
        right: String, rightStart: Int, rightEnd: Int
    ): Int {
        val leftLength = leftEnd - leftStart
        val rightLength = rightEnd - rightStart
        val commonLength = minOf(leftLength, rightLength)
        for (offset in 0 until commonLength) {
            val leftChar = left[leftStart + offset]
            val rightChar = right[rightStart + offset]
            if (leftChar == rightChar) continue
            val leftUpper = Character.toUpperCase(leftChar)
            val rightUpper = Character.toUpperCase(rightChar)
            if (leftUpper == rightUpper) continue
            val leftLower = Character.toLowerCase(leftUpper)
            val rightLower = Character.toLowerCase(rightUpper)
            if (leftLower != rightLower) return leftLower.code - rightLower.code
        }
        return leftLength.compareTo(rightLength)
    }

    private fun compareRangesExact(
        left: String, leftStart: Int, leftEnd: Int,
        right: String, rightStart: Int, rightEnd: Int
    ): Int {
        val commonLength = minOf(leftEnd - leftStart, rightEnd - rightStart)
        for (offset in 0 until commonLength) {
            val result = left[leftStart + offset].compareTo(right[rightStart + offset])
            if (result != 0) return result
        }
        return (leftEnd - leftStart).compareTo(rightEnd - rightStart)
    }

    fun compareNames(
        leftName: String,
        leftPath: String,
        rightName: String,
        rightPath: String,
        descending: Boolean
    ): Int {
        var result = leftName.compareTo(rightName, ignoreCase = true)
        if (result == 0) result = leftName.compareTo(rightName)
        if (result == 0) result = leftPath.compareTo(rightPath)
        return if (descending) -result else result
    }
}
