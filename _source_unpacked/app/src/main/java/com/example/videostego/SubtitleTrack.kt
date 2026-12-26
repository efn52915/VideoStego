package com.example.videostego

import java.io.File

/** Small bounded SRT/WebVTT parser for external subtitles next to a video. */
internal class SubtitleTrack private constructor(private val cues: List<Cue>) {
    private data class Cue(val startMs: Long, val endMs: Long, val text: String)

    fun textAt(positionMs: Long): String? {
        if (cues.isEmpty()) return null
        val index = cues.binarySearch { cue ->
            when {
                positionMs < cue.startMs -> 1
                positionMs > cue.endMs -> -1
                else -> 0
            }
        }
        return cues.getOrNull(index)?.text
    }

    companion object {
        private val TIMESTAMP = Regex("(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})(?:\\s+.*)?")

        fun loadAdjacent(video: File): SubtitleTrack? {
            val parent = video.parentFile ?: return null
            val candidates = listOf(
                File(parent, video.nameWithoutExtension + ".srt"),
                File(parent, video.nameWithoutExtension + ".vtt"),
                File(parent, video.nameWithoutExtension + ".SRT"),
                File(parent, video.nameWithoutExtension + ".VTT")
            ).distinctBy { it.absolutePath }
            val subtitle = candidates.firstOrNull { it.isFile && it.canRead() && it.length() in 1..(2L * 1024L * 1024L) }
                ?: return null
            val text = runCatching { subtitle.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            return parse(text)
        }

        fun parse(raw: String): SubtitleTrack? {
            val lines = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').lines()
            val result = ArrayList<Cue>()
            var index = 0
            while (index < lines.size && result.size < 20_000) {
                val timeLine = lines[index].trim()
                val match = TIMESTAMP.matchEntire(timeLine)
                if (match == null) {
                    index++
                    continue
                }
                val start = timestamp(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
                val end = timestamp(match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8])
                index++
                val cueText = ArrayList<String>()
                while (index < lines.size && lines[index].isNotBlank()) {
                    cueText += lines[index].trim().replace(Regex("<[^>]{1,80}>"), "")
                    index++
                }
                if (start >= 0L && end > start && cueText.isNotEmpty()) {
                    result += Cue(start, end, cueText.joinToString("\n").take(500))
                }
                index++
            }
            return result.sortedBy { it.startMs }.takeIf { it.isNotEmpty() }?.let(::SubtitleTrack)
        }

        private fun timestamp(hours: String, minutes: String, seconds: String, millis: String): Long {
            val h = hours.toLongOrNull() ?: 0L
            val m = minutes.toLongOrNull() ?: return -1L
            val s = seconds.toLongOrNull() ?: return -1L
            val ms = millis.toLongOrNull() ?: return -1L
            if (m > 59L || s > 59L) return -1L
            return (((h * 60L + m) * 60L + s) * 1000L) + ms
        }
    }
}
