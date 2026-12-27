package com.example.videostego

import java.io.IOException

/**
 * Shared archive extraction limits used by the stego extractor and file manager.
 * Keep these rules in one place so both entry points enforce identical safeguards.
 */
internal object ArchiveSafetyPolicy {
    const val MAX_ENTRIES: Int = 100_000
    const val MAX_SINGLE_FILE_BYTES: Long = 32L * 1024L * 1024L * 1024L
    const val MAX_TOTAL_BYTES: Long = 64L * 1024L * 1024L * 1024L
    /** Allows bounded container/manifest overhead around a maximum-size encrypted bundle. */
    const val MAX_CARRIER_PAYLOAD_BYTES: Long = MAX_TOTAL_BYTES + 256L * 1024L * 1024L

    @Throws(IOException::class)
    fun validateEntryCount(count: Int, label: String = "压缩包") {
        if (count > MAX_ENTRIES) throw IOException("${label}包含过多文件条目，已停止处理")
    }

    @Throws(IOException::class)
    fun validateDeclaredSize(size: Long, label: String = "文件") {
        // ZIP entries may report exactly -1 when the size is not known until the stream is read.
        // Other negative values are corrupt metadata and must not be treated as "unknown".
        if (size < -1L) throw IOException("${label}大小元数据无效")
        if (size > MAX_SINGLE_FILE_BYTES) throw IOException("${label}超过单文件安全处理上限")
    }

    /** Validates a declared archive-wide expansion budget without overflowing Long. */
    @Throws(IOException::class)
    fun validateDeclaredTotalSize(currentTotalBytes: Long, nextEntryBytes: Long, label: String = "压缩包") {
        if (currentTotalBytes < 0L || currentTotalBytes > MAX_TOTAL_BYTES) throw IOException("${label}目录大小数据无效")
        if (nextEntryBytes < -1L) throw IOException("${label}条目大小元数据无效")
        if (nextEntryBytes == -1L) return // Unknown sizes are checked against streamed bytes during extraction.
        if (nextEntryBytes > MAX_SINGLE_FILE_BYTES) throw IOException("${label}包含超过单文件安全上限的条目")
        if (currentTotalBytes > MAX_TOTAL_BYTES || nextEntryBytes > MAX_TOTAL_BYTES - currentTotalBytes) {
            throw IOException("${label}声明的总展开体积超过安全上限")
        }
    }

    @Throws(IOException::class)
    fun validateDeclaredEntries(sizes: Iterable<Long>, label: String = "压缩包"): Long {
        var total = 0L
        sizes.forEach { size ->
            validateDeclaredSize(size, "$label 条目")
            validateDeclaredTotalSize(total, size, label)
            if (size >= 0L) total += size
        }
        return total
    }

    /** Reserves a collision-free display name without modifying an existing file. */
    fun reserveUniqueName(originalName: String, reservedNames: MutableSet<String>): String {
        val cleanName = originalName.ifBlank { "extracted_file" }
        val dot = cleanName.lastIndexOf('.')
        val stem = if (dot > 0) cleanName.substring(0, dot).lowercase(java.util.Locale.ROOT) else cleanName
        val extension = if (dot > 0) cleanName.substring(dot) else ""
        var candidate = cleanName
        var suffix = 1
        while (!reservedNames.add(candidate.lowercase(java.util.Locale.ROOT))) {
            candidate = "$stem($suffix)$extension"
            suffix++
        }
        return candidate
    }

    @Throws(IOException::class)
    fun validateIncomingBytes(currentFileBytes: Long, totalBytes: Long, incoming: Int) {
        if (incoming < 0 || currentFileBytes < 0 || totalBytes < 0 ||
            incoming.toLong() > MAX_SINGLE_FILE_BYTES - currentFileBytes ||
            incoming.toLong() > MAX_TOTAL_BYTES - totalBytes) {
            throw IOException("解压数据超过安全上限，已停止处理")
        }
    }
}
