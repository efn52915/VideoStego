package com.example.videostego


/** Shared task-center labels and duration formatting, independent of Activity layout code. */
internal fun FileManagerActivity.taskRateLabel(record: FileTaskHistory.Record): String =
    if (record.total == 100L && (record.kind == TaskCenterKind.HIDE || record.kind == TaskCenterKind.EXTRACT || record.kind == TaskCenterKind.ARCHIVE)) {
        "${record.ratePerSecond}%/秒"
    } else {
        "${formatSize(record.ratePerSecond)}/秒"
    }

internal fun FileManagerActivity.taskKindLabel(kind: TaskCenterKind): String = when (kind) {
    TaskCenterKind.HIDE -> "隐藏"
    TaskCenterKind.EXTRACT -> "提取"
    TaskCenterKind.ARCHIVE -> "压缩 / 解压"
    TaskCenterKind.FILE -> "文件操作"
    TaskCenterKind.OTHER -> "其他"
}

internal fun FileManagerActivity.formatTaskDuration(secondsValue: Long): String {
    val seconds = secondsValue.coerceAtLeast(0L)
    return when {
        seconds < 60L -> "${seconds}秒"
        seconds < 3600L -> "${seconds / 60L}分${seconds % 60L}秒"
        seconds < 86400L -> "${seconds / 3600L}小时${(seconds % 3600L) / 60L}分"
        else -> "${seconds / 86400L}天${(seconds % 86400L) / 3600L}小时"
    }
}
