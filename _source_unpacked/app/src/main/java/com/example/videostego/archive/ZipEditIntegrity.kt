package com.example.videostego.archive

import java.io.IOException

/** Entry-level manifest comparison used before a rebuilt ZIP can replace its source. */
internal object ZipEditIntegrity {
    data class EntryDigest(val name: String, val directory: Boolean, val size: Long, val crc32: Long)

    @Throws(IOException::class)
    fun verify(expected: List<EntryDigest>, actual: List<EntryDigest>) {
        if (expected.size != actual.size) {
            throw IOException("ZIP 重建校验失败：条目数量不一致（预期 ${expected.size}，实际 ${actual.size}）")
        }
        fun index(entries: List<EntryDigest>, label: String): Map<String, EntryDigest> {
            val result = LinkedHashMap<String, EntryDigest>(entries.size)
            entries.forEach { entry ->
                val normalized = entry.name.replace('\\', '/').trimEnd('/')
                if (normalized.isEmpty() || result.put(normalized, entry) != null) {
                    throw IOException("ZIP 重建校验失败：$label 存在空名称或重复条目：${entry.name}")
                }
                if (entry.size < 0L) throw IOException("ZIP 重建校验失败：条目长度无效：${entry.name}")
                if (entry.directory && (entry.size != 0L || entry.crc32 != 0L)) {
                    throw IOException("ZIP 重建校验失败：目录条目包含文件数据：${entry.name}")
                }
            }
            return result
        }
        val expectedByName = index(expected, "预期清单")
        val actualByName = index(actual, "输出归档")
        expectedByName.forEach { (name, wanted) ->
            val found = actualByName[name] ?: throw IOException("ZIP 重建校验失败：缺少条目：$name")
            if (wanted.directory != found.directory || wanted.size != found.size || wanted.crc32 != found.crc32) {
                throw IOException("ZIP 重建校验失败：条目内容或类型不一致：$name")
            }
        }
        val unexpected = actualByName.keys - expectedByName.keys
        if (unexpected.isNotEmpty()) throw IOException("ZIP 重建校验失败：出现非预期条目：${unexpected.first()}")
    }
}
