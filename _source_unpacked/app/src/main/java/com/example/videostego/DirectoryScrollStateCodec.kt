package com.example.videostego

import java.util.Base64

/** Stable, bounded persistence format for a directory's visible scroll anchor. */
internal object DirectoryScrollStateCodec {
    data class State(
        val anchorPath: String?,
        val position: Int,
        val offset: Int
    )

    private const val VERSION_PREFIX = "2:"
    private const val MAX_POSITION = 1_000_000
    private const val MAX_OFFSET_PX = 10_000
    private const val MAX_ENCODED_ANCHOR_LENGTH = 16_384

    fun encode(anchorPath: String?, position: Int, offset: Int): String? {
        if (position !in 0..MAX_POSITION) return null
        val anchor = anchorPath?.takeIf { it.isNotBlank() }?.let {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8))
        } ?: "-"
        if (anchor.length > MAX_ENCODED_ANCHOR_LENGTH) return null
        return "$VERSION_PREFIX$anchor:$position:${offset.coerceIn(-MAX_OFFSET_PX, MAX_OFFSET_PX)}"
    }

    /** Reads v2 anchor records and the legacy `position,offset` format. */
    fun decode(raw: String?): State? {
        if (raw.isNullOrBlank() || raw.length > MAX_ENCODED_ANCHOR_LENGTH + 64) return null
        if (raw.startsWith(VERSION_PREFIX)) {
            val parts = raw.split(':', limit = 4)
            if (parts.size != 4) return null
            val position = parts[2].toIntOrNull()?.takeIf { it in 0..MAX_POSITION } ?: return null
            val anchor = parts[1].takeUnless { it == "-" || it.isEmpty() }?.let {
                runCatching {
                    String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8)
                }.getOrNull()
            }
            return State(anchor, position, parts[3].toIntOrNull()?.coerceIn(-MAX_OFFSET_PX, MAX_OFFSET_PX) ?: 0)
        }

        val parts = raw.split(',', limit = 2)
        val position = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it in 0..MAX_POSITION } ?: return null
        val offset = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(-MAX_OFFSET_PX, MAX_OFFSET_PX) ?: 0
        return State(null, position, offset)
    }
}
