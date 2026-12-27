package com.example.videostego.archive

import java.util.Locale

/** Deterministic filename decoding policy for ZIPs created by Windows/Chinese tools. */
internal object ZipFilenameCharsetPolicy {
    const val AUTO = "AUTO"
    val candidates = listOf("UTF-8", "GBK", "GB18030", "Big5", "Shift_JIS", "CP437")

    fun normalize(requested: String?): String = requested?.trim()?.takeIf { it.isNotEmpty() }
        ?.uppercase(Locale.ROOT) ?: AUTO

    private val mojibakeMarkers = arrayOf("Ã", "Â", "锟斤拷", "馃", "ï¿½")

    fun score(names: Iterable<String>): Int {
        var score = 0
        var count = 0
        names.forEach { name ->
            count++
            name.forEach { ch ->
                when {
                    ch == '\uFFFD' -> score -= 160
                    ch.code < 0x20 && ch != '\t' -> score -= 40
                    ch in '\u4E00'..'\u9FFF' -> score += 5
                    ch in '\u3400'..'\u4DBF' -> score += 4
                    ch in '\uE000'..'\uF8FF' -> score -= 12
                }
            }
            mojibakeMarkers.forEach { marker ->
                if (name.contains(marker)) score -= 45
            }
        }
        return if (count == 0) 0 else score
    }
}
