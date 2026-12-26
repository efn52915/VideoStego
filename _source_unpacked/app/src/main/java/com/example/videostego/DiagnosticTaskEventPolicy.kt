package com.example.videostego

/** Stable, side-effect-free classification shared by the durable task journal and tests. */
internal object DiagnosticTaskEventPolicy {
    data class Classification(
        val severity: String,
        val status: String,
        val shouldMirrorToCentralLog: Boolean
    )

    fun isCancellationLike(value: String): Boolean =
        listOf("取消", "中止", "中断", "停止").any(value::contains)

    fun terminalSeverity(result: String, hasError: Boolean): String {
        val cancelled = isCancellationLike(result)
        val failed = !cancelled &&
            (listOf("失败", "错误", "异常").any(result::contains) || hasError)
        return when {
            failed -> "ERROR"
            cancelled -> "WARN"
            else -> "INFO"
        }
    }

    fun statusForStage(stage: String, severity: String): String = when {
        isCancellationLike(stage) -> "CANCELLED"
        stage.contains("暂停") -> "PAUSED"
        isRetryTransition(stage) -> "RETRYING"
        severity.equals("ERROR", true) || stage.contains("失败") || stage.contains("错误") -> "FAILED"
        stage.contains("排队") || stage.contains("加入队列") -> "QUEUED"
        stage.contains("完成") || stage.contains("成功") -> "COMPLETED"
        stage.contains("开始") -> "STARTED"
        else -> "RUNNING"
    }

    private fun isRetryTransition(event: String): Boolean =
        event.contains("请求重试") || event.contains("正在重试") ||
            event.contains("改由") && (event.contains("执行") || event.contains("恢复"))

    fun classify(event: String): Classification {
        val cancelledOrInterrupted = isCancellationLike(event)
        val paused = event.contains("暂停")
        // A recoverable handoff failure is a route change, not a terminal task failure.
        // Likewise, an exception explicitly followed by a retry request must remain RETRYING.
        val retrying = !cancelledOrInterrupted &&
            (isRetryTransition(event) || (event.contains("恢复") && event.contains("接管失败")))
        val failed = !cancelledOrInterrupted && !retrying &&
            listOf("失败", "异常", "冲突").any(event::contains)
        val recoveryMilestone = event.contains("恢复") &&
            (event.contains("成功") || event.contains("接管") || event.contains("重试"))
        val severity = when {
            cancelledOrInterrupted || paused || retrying -> "WARN"
            failed -> "ERROR"
            else -> "INFO"
        }
        val status = when {
            cancelledOrInterrupted -> "CANCELLED"
            paused -> "PAUSED"
            retrying -> "RETRYING"
            failed -> "FAILED"
            event.contains("加入队列") || event.contains("排队") -> "QUEUED"
            event.contains("成功") || event.contains("完成") || event.contains("已结束") -> "COMPLETED"
            event.contains("开始") || event.contains("接管") || event.contains("进入") -> "STARTED"
            else -> "RUNNING"
        }
        return Classification(
            severity = severity,
            status = status,
            shouldMirrorToCentralLog = failed || cancelledOrInterrupted || retrying || recoveryMilestone
        )
    }
}
