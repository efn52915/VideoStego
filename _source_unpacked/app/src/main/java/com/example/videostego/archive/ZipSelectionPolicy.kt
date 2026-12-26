package com.example.videostego.archive

import java.io.IOException

/** Path normalization and directory-aware matching for selective ZIP extraction. */
internal object ZipSelectionPolicy {

    /**
     * Zip Slip / 路径穿越防护：要求输出文件的 canonical 路径位于根目录之下。
     * 使用 separator 后缀比较，避免 /dest 与 /dest2 的前缀误判。
     */
    fun isContainedInRoot(outputCanonical: java.io.File, rootCanonicalDir: java.io.File): Boolean {
        val root = rootCanonicalDir.canonicalPath.trimEnd('/', '\\')
        val out = outputCanonical.canonicalPath
        if (out == root) return true
        val prefix = root + java.io.File.separator
        return out.startsWith(prefix)
    }

    fun normalizeSelectedNames(names: List<String>): Set<String> =
        names.map { it.replace('\\', '/').trimEnd('/') }.filter { it.isNotBlank() }.toSet()

    fun isSelected(entryName: String, isDirectory: Boolean, selectedNames: Set<String>): Boolean {
        val normalized = entryName.replace('\\', '/')
        val safeName = if (isDirectory) normalized.trimEnd('/') else normalized
        return selectedNames.any { selected ->
            safeName == selected || safeName.startsWith("$selected/")
        }
    }


    /** Detects duplicate names and file/directory prefix conflicts before writing an archive. */
    class EntryPathGuard {
        private val kinds = HashMap<String, Boolean>()
        // Tracks prefixes that already have descendants. This replaces an O(n) scan of
        // every reserved path for each new file, which became quadratic on large archives.
        private val pathsWithDescendants = HashSet<String>()

        @Throws(IOException::class)
        fun reserve(entryName: String, isDirectory: Boolean) {
            // Accept names already shortened by safeRelativePathForCreate.
            val clean = safeRelativePathForCreate(entryName, isDirectory)
            val key = clean.lowercase(java.util.Locale.ROOT)
            if (kinds.containsKey(key)) throw IOException("ZIP 条目重名：$clean")

            // First validate all ancestors without mutating either index. A failed reserve
            // must leave the guard unchanged so callers may safely handle/retry the error.
            var separator = key.indexOf('/')
            while (separator >= 0) {
                val parent = key.substring(0, separator)
                if (kinds[parent] == false) throw IOException("ZIP 文件与目录路径冲突：$clean")
                separator = key.indexOf('/', separator + 1)
            }
            if (!isDirectory && key in pathsWithDescendants) {
                throw IOException("ZIP 文件与已有子目录冲突：$clean")
            }

            // Only retain prefixes that do not already have an explicit directory entry.
            // This keeps the auxiliary set small for archives that include directory rows.
            if (isDirectory) pathsWithDescendants.remove(key)
            separator = key.indexOf('/')
            while (separator >= 0) {
                val parent = key.substring(0, separator)
                if (!kinds.containsKey(parent)) pathsWithDescendants.add(parent)
                separator = key.indexOf('/', separator + 1)
            }
            kinds[key] = isDirectory
        }
    }

    @Throws(IOException::class)
    fun safeRelativePath(entryName: String, isDirectory: Boolean): String {
        val normalized = entryName.replace('\\', '/')
        val safeName = if (isDirectory) normalized.trimEnd('/') else normalized
        val components = safeName.split('/')
        val invalidComponent = components.any { component ->
            component.isBlank() || component == "." || component == ".." ||
                component.toByteArray(Charsets.UTF_8).size > MAX_COMPONENT_UTF8_BYTES ||
                component.any { character -> character == '\u0000' || character.code < 0x20 || character.code == 0x7f }
        }
        if (safeName.isBlank() || safeName.length > MAX_PATH_CHARS || safeName.startsWith("/") ||
            invalidComponent || Regex("^[A-Za-z]:").containsMatchIn(safeName)) {
            throw IOException("压缩包包含非法或过长的路径：$entryName")
        }
        return safeName
    }

    /**
     * Create-side names may exceed classic 255-byte path components (long Chinese titles).
     * Shorten only the leaf component so ZIP creation still starts instead of failing hard.
     */
    @Throws(IOException::class)
    fun safeRelativePathForCreate(entryName: String, isDirectory: Boolean): String {
        return try {
            safeRelativePath(entryName, isDirectory)
        } catch (error: IOException) {
            val normalized = entryName.replace('\\', '/').let { if (isDirectory) it.trimEnd('/') else it }
            val slash = normalized.lastIndexOf('/')
            val parent = if (slash >= 0) normalized.substring(0, slash + 1) else ""
            val leaf = if (slash >= 0) normalized.substring(slash + 1) else normalized
            val shortened = shortenLeaf(leaf)
            val candidate = parent + shortened
            try {
                safeRelativePath(candidate, isDirectory)
            } catch (retry: IOException) {
                throw IOException("文件名过长且无法自动缩短：$entryName", retry)
            }
        }
    }

    private fun shortenLeaf(leaf: String): String {
        val cleaned = leaf.filter { it.code >= 0x20 && it.code != 0x7f && it != '\u0000' }
        if (cleaned.isBlank()) return "file"
        val dot = cleaned.lastIndexOf('.')
        val hasExt = dot > 0 && dot < cleaned.length - 1 && cleaned.length - dot <= 12
        val stem = if (hasExt) cleaned.substring(0, dot) else cleaned
        val ext = if (hasExt) cleaned.substring(dot) else ""
        val maxStemBytes = 180
        val end = utf8PrefixEnd(stem, maxStemBytes)
        if (end == stem.length) return cleaned
        return stem.substring(0, end) + "…" + ext
    }

    /** Find a code-point boundary within a UTF-8 byte budget without allocating substrings. */
    private fun utf8PrefixEnd(value: String, maxBytes: Int): Int {
        var index = 0
        var usedBytes = 0
        while (index < value.length) {
            val first = value[index]
            val codePoint: Int
            val charCount: Int
            if (Character.isHighSurrogate(first) && index + 1 < value.length &&
                Character.isLowSurrogate(value[index + 1])) {
                codePoint = Character.toCodePoint(first, value[index + 1])
                charCount = 2
            } else {
                // An unpaired surrogate is encoded as the single-byte replacement '?'.
                codePoint = if (Character.isSurrogate(first)) '?'.code else first.code
                charCount = 1
            }
            val encodedBytes = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + encodedBytes > maxBytes) break
            usedBytes += encodedBytes
            index += charCount
        }
        return index
    }

    private const val MAX_COMPONENT_UTF8_BYTES = 512
    private const val MAX_PATH_CHARS = 8192
}
