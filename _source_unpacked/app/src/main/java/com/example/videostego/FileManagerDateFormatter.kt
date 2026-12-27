package com.example.videostego

import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/** Bounded, thread-safe date formatter cache shared by file-row binding and detail views. */
internal object FileManagerDateFormatter {
    private val lock = Any()
    private val formatters = LinkedHashMap<String, java.text.SimpleDateFormat>()

    fun format(timestamp: Long, pattern: String): String {
        val locale = Locale.getDefault()
        val key = "${locale.toLanguageTag()}|$pattern"
        val formatter = synchronized(lock) {
            formatters[key] ?: java.text.SimpleDateFormat(pattern, locale).also {
                formatters[key] = it
                while (formatters.size > 8) {
                    val oldest = formatters.keys.firstOrNull() ?: break
                    formatters.remove(oldest)
                }
            }
        }
        return synchronized(formatter) { formatter.format(Date(timestamp)) }
    }
}
