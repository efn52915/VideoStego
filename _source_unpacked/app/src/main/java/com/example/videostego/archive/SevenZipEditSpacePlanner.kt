package com.example.videostego.archive

import java.io.IOException

/** Conservative peak-space estimate for the staging-based 7Z editor. */
internal object SevenZipEditSpacePlanner {
    private const val FIXED_RESERVE_BYTES = 64L * 1024L * 1024L

    fun requiredBytes(expandedPayloadBytes: Long): Long {
        if (expandedPayloadBytes < 0L) throw IOException("7Z 编辑数据总量无效")
        if (expandedPayloadBytes > (Long.MAX_VALUE - FIXED_RESERVE_BYTES) / 2L) {
            throw IOException("7Z 编辑所需磁盘空间计算溢出")
        }
        return expandedPayloadBytes * 2L + FIXED_RESERVE_BYTES
    }

    fun ensureAvailable(requiredBytes: Long, usableBytes: Long) {
        if (requiredBytes < 0L || usableBytes < 0L) throw IOException("无法读取可用磁盘空间")
        if (usableBytes < requiredBytes) {
            val requiredMiB = requiredBytes / (1024L * 1024L)
            val usableMiB = usableBytes / (1024L * 1024L)
            throw IOException("7Z 编辑磁盘空间不足：预计至少需要 ${requiredMiB}MB，当前可用 ${usableMiB}MB")
        }
    }
}
