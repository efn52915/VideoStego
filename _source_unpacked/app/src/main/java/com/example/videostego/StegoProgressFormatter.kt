package com.example.videostego

import java.util.Locale

/**
 * 统一的进度、速率与剩余时间格式化工具：
 * 配合固定精度小数位，避免高频刷新时数字宽度剧烈跳变引发 UI 抖动。
 */
internal object StegoProgressFormatter {
    fun formatRate(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L) return "计算中…"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytesPerSecond >= gb -> String.format(Locale.US, "%.2f GB/秒", bytesPerSecond / gb)
            bytesPerSecond >= mb -> String.format(Locale.US, "%.2f MB/秒", bytesPerSecond / mb)
            bytesPerSecond >= kb -> String.format(Locale.US, "%.1f KB/秒", bytesPerSecond / kb)
            else -> "$bytesPerSecond B/秒"
        }
    }

    fun formatEta(remainingBytes: Long, bytesPerSecond: Long): String {
        if (remainingBytes <= 0L) return "即将完成"
        if (bytesPerSecond <= 0L) return "--:--"
        val seconds = (remainingBytes / bytesPerSecond).coerceAtLeast(1L)
        val hours = seconds / 3600L
        val minutes = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, secs)
        }
    }
}
