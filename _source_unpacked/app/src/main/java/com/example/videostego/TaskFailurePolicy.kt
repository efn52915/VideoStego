package com.example.videostego

import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException

/** Publication cleanup could not be confirmed; preserve durable task receipts for explicit recovery. */
internal class TaskOutputCleanupException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Shared retry classification for foreground and WorkManager task paths. */
internal object TaskFailurePolicy {
    private val permanentMessageHints = listOf(
        "密码错误", "认证失败", "认证标签", "bad padding", "aeadbadtag",
        "authentication tag", "authentication failed", "decryption failed", "解密失败",
        "暗号", "格式标记", "不受支持", "文件已损坏", "压缩包损坏", "crc 校验失败",
        "输入文件不存在", "输入文件不可读取", "没有隐藏数据", "长度异常",
        "任务没有可用输入", "任务编号", "任务类型不匹配", "输出目录 uri 无效",
        "没有保存输出目录授权", "权限", "空间不足", "no space left", "not enough space",
        "sha-256", "摘要不一致", "校验失败", "输出长度不一致", "unexpected end",
        "central directory", "invalid zip", "invalid stored block", "unexpected eof",
        "bad zip", "invalid pdf", "no such file", "file not found",
        "文件不存在", "document not found", "file already exists", "不是目录"
    )

    fun isRetryable(error: Throwable): Boolean {
        if (ArchiveTaskCancellationPolicy.isCancellation(error) ||
            error is CancellationException || error is TaskOutputCleanupException || error is SecurityException ||
            error is IllegalArgumentException || error is OutOfMemoryError ||
            error is TaskRequestUnavailableException) return false
        if (error !is IOException) return false
        val message = error.message.orEmpty().lowercase(Locale.ROOT)
        return permanentMessageHints.none(message::contains)
    }
}
