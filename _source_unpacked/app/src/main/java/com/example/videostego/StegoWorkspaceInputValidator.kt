package com.example.videostego

import java.io.File
import java.io.IOException

/**
 * Validates the complete selection before a hide/extract task is queued.
 * Canonical paths are used so aliases and symbolic-link spellings cannot silently
 * schedule the same input twice or hide a carrier inside itself.
 */
internal object StegoWorkspaceInputValidator {
    data class EmbedSelection(
        val carriers: List<File>,
        val hiddenFiles: List<File>,
        val hiddenBytes: Long
    )

    @Throws(IOException::class)
    fun validateEmbed(carriers: List<File>, hiddenFiles: List<File>): EmbedSelection {
        if (carriers.isEmpty()) throw IOException("请选择至少一个载体文件")
        if (hiddenFiles.isEmpty()) throw IOException("请选择至少一个待隐藏文件")
        if (carriers.size > ArchiveSafetyPolicy.MAX_ENTRIES || hiddenFiles.size > ArchiveSafetyPolicy.MAX_ENTRIES ||
            carriers.size.toLong() + hiddenFiles.size.toLong() > ArchiveSafetyPolicy.MAX_ENTRIES.toLong()) {
            throw IOException("本次选择的文件数量超过安全上限")
        }

        val checkedCarriers = validateFiles(carriers, "载体文件")
        val checkedHidden = validateFiles(hiddenFiles, "待隐藏文件")
        val carrierPaths = checkedCarriers.mapTo(HashSet()) { it.path }
        val overlap = checkedHidden.firstOrNull { it.path in carrierPaths }
        if (overlap != null) throw IOException("同一个文件不能同时作为载体和待隐藏文件：${overlap.name}")

        var total = 0L
        checkedHidden.forEach { file ->
            val length = file.length()
            ArchiveSafetyPolicy.validateDeclaredSize(length, "待隐藏文件 ${file.name}")
            if (length > ArchiveSafetyPolicy.MAX_TOTAL_BYTES - total) {
                throw IOException("待隐藏文件总量超过安全处理上限")
            }
            total += length
        }
        return EmbedSelection(checkedCarriers, checkedHidden, total)
    }

    @Throws(IOException::class)
    fun validateExtract(stegoFiles: List<File>): List<File> {
        if (stegoFiles.isEmpty()) throw IOException("请选择至少一个隐写文件")
        if (stegoFiles.size > ArchiveSafetyPolicy.MAX_ENTRIES) throw IOException("隐写文件数量超过安全上限")
        return validateFiles(stegoFiles, "隐写文件")
    }

    private fun validateFiles(files: List<File>, label: String): List<File> {
        val result = ArrayList<File>(files.size)
        val seen = HashSet<String>(files.size)
        files.forEach { selected ->
            val canonical = try {
                selected.canonicalFile
            } catch (error: Exception) {
                throw IOException("无法解析${label}路径：${selected.name}", error)
            }
            if (!canonical.isFile || !canonical.canRead()) {
                throw IOException("${label}不可读取：${selected.name}")
            }
            if (canonical.length() <= 0L) throw IOException("${label}为空：${selected.name}")
            if (!seen.add(canonical.path)) throw IOException("重复选择了同一个$label：${canonical.name}")
            result += canonical
        }
        return result
    }
}
