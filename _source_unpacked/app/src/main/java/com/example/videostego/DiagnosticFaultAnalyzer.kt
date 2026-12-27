package com.example.videostego

import java.security.MessageDigest
import java.util.Locale
import java.util.LinkedHashMap

/** Offline rule-based fault hints. A classification is a candidate, never a definitive diagnosis. */
internal object DiagnosticFaultAnalyzer {
    data class Analysis(
        val faultClass: String,
        val rootCause: String,
        val signature: String,
        val recommendation: String,
        val repeatedCount: Int
    )

    private const val MAX_TRACKED_SIGNATURES = 1024
    private val occurrenceLock = Any()
    // Access-ordered and bounded: a long-running app must not retain every distinct
    // exception signature forever. Synchronization also makes the displayed count exact.
    private val occurrences = LinkedHashMap<String, Int>(128, 0.75f, true)

    fun analyze(error: Throwable, detail: String = ""): Analysis {
        var root = error
        val seen = HashSet<Throwable>()
        val chain = ArrayList<Throwable>(4)
        while (seen.add(root) && chain.size < 16) {
            chain.add(root)
            root = root.cause ?: break
        }
        root = chain.lastOrNull() ?: error
        val rootName = root.javaClass.name
        val message = (root.message ?: "").take(240)
        val text = "$rootName $message $detail".lowercase(Locale.ROOT)
        val (faultClass, recommendation) = when {
            listOf("no space", "enospc", "edquot", "disk quota exceeded", "存储空间", "空间不足").any(text::contains) ->
                "存储空间不足" to "检查目标卷可用空间；清理临时文件后重试，并确认失败输出已回滚。"
            chain.any { it is SecurityException } || listOf("permission", "denied", "eacces", "eperm", "operation not permitted", "read-only file system", "权限不足", "拒绝访问", "授权失效").any(text::contains) ->
                "访问权限或 URI 授权失效" to "检查 SAF 授权是否仍有效及目标目录是否可写；不要自动切换到其他目录。"
            listOf("wrong password", "bad password", "incorrect password", "invalid password", "password required", "authentication tag", "mac check", "密码错误", "密码不正确", "需要密码", "密码缺失").any(text::contains) ->
                "密码或加密校验失败" to "确认密码来源和字符输入，检查加密算法及文件是否完整；不要反复覆盖原始文件。"
            ("zip" in text || "archive" in text || "归档" in text) &&
                listOf("eof", "central directory", "corrupt", "crc", "invalid", "end header", "unexpected end", "完整性").any(text::contains) ->
                "归档结构或完整性异常" to "保留原文件；检查归档是否完整、是否被其他进程修改，并重新执行完整性校验。"
            listOf("outofmemory", "heap space").any(text::contains) ->
                "内存压力" to "检查是否存在整文件读入或大对象缓存；优先采用流式处理并限制并发。"
            listOf("sockettimeoutexception", "timeout", "timed out", "network is unreachable", "unknownhostexception", "网络超时", "连接超时").any(text::contains) ->
                "网络或提供方响应超时" to "检查网络、远程存储服务和 URI 提供方状态；确认任务支持安全续传后再重试。"
            listOf("unsupported", "not supported", "unknown format", "unsupported format", "不支持的格式", "格式不受支持", "codec").any(text::contains) ->
                "格式或编解码器不受支持" to "确认文件真实格式与扩展名一致，并检查对应解码/归档组件是否已正确打包。"
            listOf("deadobjectexception", "provider died", "provider unavailable", "broken pipe", "e pipe", "documentsprovider", "提供方已停止", "文档提供方").any(text::contains) ->
                "文件提供方或存储连接中断" to "重新授权并确认外部存储/SAF 提供方仍可用；检查目标文件是否被移除，不要自动改写到其他目录。"
            listOf("checksum mismatch", "hash mismatch", "crc mismatch", "校验和不匹配", "摘要不匹配").any(text::contains) ->
                "数据校验失败" to "保留原始输入和失败报告，重新读取源文件并校验传输完整性；不要发布未通过校验的输出。"
            listOf("cancel", "取消", "interrupted", "中断").any(text::contains) ->
                "任务被取消或中断" to "检查用户取消、页面生命周期和系统回收原因；确认临时文件已回滚。"
            listOf("filenotfound", "nosuchfile", "no such file", "enoent", "文件不存在").any(text::contains) ->
                "源路径或目标路径失效" to "重新确认源文件存在、目录未被移动，并检查 URI 授权及目标父目录。"
            listOf("illegalargument", "invalid").any(text::contains) ->
                "参数或输入状态异常" to "检查任务参数、文件类型和边界条件；不要覆盖原始输入文件。"
            else -> "未分类异常" to "结合异常链、任务阶段、权限和存储快照进一步定位。"
        }
        val safeMessage = DiagnosticLogSanitizer.sanitize(message)
        val normalized = (rootName + ":" + safeMessage.replace(Regex("0x[0-9a-f]+|\\d+"), "#")).take(360)
        val signature = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
        val repeated = synchronized(occurrenceLock) {
            val next = (occurrences[signature] ?: 0) + 1
            occurrences[signature] = next
            while (occurrences.size > MAX_TRACKED_SIGNATURES) {
                val eldest = occurrences.entries.iterator()
                if (!eldest.hasNext()) break
                eldest.next()
                eldest.remove()
            }
            next
        }
        // Analysis is also consumed by detail views; sanitize at the boundary rather than
        // relying exclusively on the final log writer to redact the candidate text.
        return Analysis(faultClass, "$rootName: ${safeMessage.ifBlank { "(无异常消息)" }}", signature, recommendation, repeated)
    }
}
