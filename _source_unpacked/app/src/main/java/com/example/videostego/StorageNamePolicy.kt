package com.example.videostego

/** Validates a single display-name segment before creating a File or SAF document. */
internal object StorageNamePolicy {
    fun isSafeSegment(value: String): Boolean {
        val name = value.trim()
        if (name.isEmpty() || name == "." || name == ".." || name.length > 240) return false
        return name.none { it == '/' || it == '\\' || it == '\u0000' || it.code < 32 }
    }

    fun normalized(value: String): String? = value.trim().takeIf(::isSafeSegment)
}
