package com.example.videostego

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** Privacy boundary for persisted diagnostics and exported reports. */
internal object DiagnosticLogSanitizer {
    private val PATH_PATTERNS = listOf(
        Regex("""/storage/(?:emulated/\d+|self/primary)/[^\s"'`<>()\[\]]+"""),
        Regex("""/storage/[A-Fa-f0-9-]{8,}/[^\s"'`<>()\[\]]+"""),
        Regex("""/mnt/media_rw/[^/\s]+/[^\s"'`<>()\[\]]*"""),
        Regex("""/sdcard/[^\s"'`<>()\[\]]+"""),
        Regex("""/data/(?:user/\d+|user_de/\d+|data)/[^\s"'`<>()\[\]]+"""),
        Regex("""[A-Za-z]:\\[^\s"'<>|]+"""),
        Regex("""file://[^\s"'`<>()\[\]]+"""),
        Regex("""content://[^\s"'`<>()\[\]]+""")
    )
    private val SECRET_NAMES = "password|passphrase|passwd|pwd|secret|client[_-]?secret|token|access[_-]?token|refresh[_-]?token|id[_-]?token|session[_-]?id|x-api-key|api[_-]?key|private[_-]?key|jwt|signature|sig|x-auth-token|auth[_-]?code"
    private val SECRET_PATTERN = Regex(
        """(?i)\b($SECRET_NAMES)\b\s*[:=]\s*[^\s,;&\]})]+"""
    )
    private val AUTH_HEADER_PATTERN = Regex("""(?im)^(\s*authorization\s*:\s*).+$""")
    private val AUTH_ASSIGNMENT_PATTERN = Regex("""(?i)\bauthorization\b\s*[:=]\s*(?:Bearer|Basic)\s+[^\s,;]+""")
    private val COOKIE_HEADER_PATTERN = Regex("""(?im)^(\s*(?:cookie|set-cookie)\s*:\s*).+$""")
    private val QUOTED_SECRET_PATTERN = Regex(
        """(?i)([\"'](?:$SECRET_NAMES|authorization|cookie|set-cookie)[\"']\s*:\s*)('[^']*'|\"[^\"]*\")"""
    )
    private val URL_SECRET_PATTERN = Regex(
        """(?i)([?&](?:$SECRET_NAMES|authorization|cookie|set-cookie|password|code)=)[^&#\s]+"""
    )

    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        PATH_PATTERNS.forEach { pattern -> out = pattern.replace(out) { match ->
            val suffix = extensionSuffix(match.value)
            "[redacted-path]$suffix"
        } }
        out = QUOTED_SECRET_PATTERN.replace(out) { match ->
            val quote = match.groupValues[2].firstOrNull() ?: '\"'
            "${match.groupValues[1]}$quote[REDACTED]$quote"
        }
        out = SECRET_PATTERN.replace(out) { match -> "${match.groupValues[1]}=[REDACTED]" }
        out = URL_SECRET_PATTERN.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = AUTH_ASSIGNMENT_PATTERN.replace(out, "authorization=[REDACTED]")
        // Apply whole-header rules last so the generic key/value pass cannot add a second
        // closing bracket or expose later cookie attributes.
        out = COOKIE_HEADER_PATTERN.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = AUTH_HEADER_PATTERN.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        return out
    }

    private fun extensionSuffix(path: String): String {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        return if (dot in 1 until name.length - 1 && name.length - dot <= 10) name.substring(dot) else ""
    }

    fun appendSanitized(logFile: File, content: String, maxBytes: Long = 1024L * 1024L) {
        val limit = maxBytes.coerceIn(4096L, 8L * 1024L * 1024L).toInt()
        val bytes = sanitize(content).toByteArray(Charsets.UTF_8)
        logFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        if (logFile.exists() && logFile.length() + bytes.size > limit) {
            val backup = File(logFile.parentFile, "${logFile.name}.1")
            if (backup.exists()) backup.delete()
            if (logFile.renameTo(backup)) {
                trimFileToTailBoundary(backup, limit)
            } else {
                trimFileToTailBoundary(logFile, (limit / 2).coerceAtLeast(2048))
            }
        }
        val available = (limit - logFile.length().coerceAtMost(limit.toLong()).toInt()).coerceAtLeast(0)
        val writeBytes = if (bytes.size > available) tailFromEventBoundary(bytes, available) else bytes
        try {
            FileOutputStream(logFile, true).use { if (writeBytes.isNotEmpty()) it.write(writeBytes) }
        } finally {
            if (writeBytes !== bytes) writeBytes.fill(0)
            bytes.fill(0)
        }
    }

    /** Append only the newest bounded portion of a legacy log; never materialize the full file. */
    fun appendSanitizedFromFile(logFile: File, sourceFile: File, maxBytes: Long = 1024L * 1024L) {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return
        val limit = maxBytes.coerceIn(4096L, 8L * 1024L * 1024L).toInt()
        val bytes = readTailBytes(sourceFile, limit)
        try {
            val boundary = findEventBoundary(bytes, 0)
            val start = boundary.coerceIn(0, bytes.size)
            val text = bytes.copyOfRange(start, bytes.size).toString(Charsets.UTF_8)
            appendSanitized(logFile, text, limit.toLong())
        } finally {
            bytes.fill(0)
        }
    }

    private fun trimFileToTailBoundary(file: File, maxBytes: Int) {
        if (!file.isFile || file.length() <= maxBytes) return
        val bytes = readTailBytes(file, maxBytes)
        try {
            val safeStart = findEventBoundary(bytes, 0)
            val end = minOf(bytes.size, safeStart + maxBytes)
            FileOutputStream(file, false).use { out ->
                if (safeStart < end) out.write(bytes, safeStart, end - safeStart)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun readTailBytes(file: File, maxBytes: Int): ByteArray {
        RandomAccessFile(file, "r").use { input ->
            val length = input.length().coerceAtLeast(0L)
            val count = minOf(length, maxBytes.toLong()).toInt()
            val bytes = ByteArray(count)
            input.seek(length - count)
            input.readFully(bytes)
            return bytes
        }
    }

    private fun tailFromEventBoundary(bytes: ByteArray, maxBytes: Int): ByteArray {
        if (maxBytes <= 0 || bytes.isEmpty()) return ByteArray(0)
        if (bytes.size <= maxBytes) return bytes
        val start = (bytes.size - maxBytes).coerceAtLeast(0)
        val safeStart = findEventBoundary(bytes, start)
        val end = minOf(bytes.size, safeStart + maxBytes)
        return if (safeStart < end) bytes.copyOfRange(safeStart, end) else ByteArray(0)
    }

    private fun findEventBoundary(bytes: ByteArray, start: Int): Int {
        val marker = "========== DIAGNOSTIC EVENT ==========".toByteArray(Charsets.UTF_8)
        val lastCandidate = bytes.size - marker.size
        if (lastCandidate >= 0) {
            var lastBefore = -1
            val safeOffset = start.coerceIn(0, bytes.size)
            for (index in 0..lastCandidate) {
                if (bytes[index] != marker[0]) continue
                var match = true
                for (offset in marker.indices) {
                    if (bytes[index + offset] != marker[offset]) { match = false; break }
                }
                if (match) {
                    if (index >= safeOffset) return index
                    lastBefore = index
                }
            }
            if (lastBefore >= 0) return lastBefore
        }
        val safeOffset = start.coerceIn(0, bytes.size)
        var newline = -1
        for (index in safeOffset until bytes.size) {
            if (bytes[index] == '\n'.code.toByte()) { newline = index; break }
        }
        return if (newline >= 0) newline + 1 else safeOffset
    }


}
