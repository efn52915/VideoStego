package com.example.videostego

import android.content.Context
import android.os.StatFs
import java.io.File

/**
 * 隐藏前存储空间预检策略：
 * 在启动 GB 级载体嵌入前预估总需求体积并校验私有暂存区可用空间，避免写至尾声触发 ENOSPC。
 */
internal object StoragePreflightPolicy {
    private const val HEADER_OVERHEAD_BYTES = 16L * 1024L * 1024L

    fun estimateHideRequiredBytes(carrierBytes: Long, payloadTotalBytes: Long): Long {
        val safeCarrier = carrierBytes.coerceAtLeast(0L)
        val safePayload = payloadTotalBytes.coerceAtLeast(0L)
        val base = try {
            Math.addExact(Math.addExact(safeCarrier, safePayload), HEADER_OVERHEAD_BYTES)
        } catch (_: ArithmeticException) {
            return Long.MAX_VALUE
        }
        return if (base > Long.MAX_VALUE / 11L * 10L) Long.MAX_VALUE
        else (base.toDouble() * 1.10).toLong()
    }

    fun hasEnoughSpace(availableBytes: Long, requiredBytes: Long): Boolean =
        availableBytes >= requiredBytes.coerceAtLeast(0L)

    fun availablePrivateStorageBytes(context: Context): Long = runCatching {
        val dir: File = context.noBackupFilesDir ?: context.filesDir
        val stat = StatFs(dir.absolutePath)
        stat.availableBytes
    }.getOrDefault(Long.MAX_VALUE)
}
