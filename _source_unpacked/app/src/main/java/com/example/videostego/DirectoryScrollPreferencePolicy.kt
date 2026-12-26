package com.example.videostego

/** Deterministic, bounded retention policy for per-directory scroll preferences. */
internal object DirectoryScrollPreferencePolicy {
    const val MAX_ENTRIES = 80
    const val MAX_PATH_LENGTH = 4_096

    data class Update(
        val orderedKeys: List<String>,
        val evictedKeys: List<String>
    )

    /**
     * Touches [key] as the newest entry. When upgrading from the old StringSet-only
     * index, its unordered members are sorted so migration is deterministic.
     */
    fun touch(
        key: String,
        persistedOrder: String?,
        legacyKeys: Set<String>?
    ): Update? {
        if (key.isBlank() || key.length > 8_192) return null
        val decodedOrder = persistedOrder
            ?.takeIf { it.isNotBlank() && it.length <= MAX_ENTRIES * 8_193 }
            ?.split('\n')
            ?.filter { it.isNotBlank() && it.length <= 8_192 }
            ?.takeIf { it.isNotEmpty() }
        val source = decodedOrder
            ?: legacyKeys.orEmpty().filter { it.isNotBlank() && it.length <= 8_192 }.sorted()
        val ordered = source.distinct().toMutableList()
        ordered.remove(key)
        ordered.add(key)
        val evicted = ArrayList<String>()
        while (ordered.size > MAX_ENTRIES) evicted += ordered.removeAt(0)
        return Update(ordered, evicted)
    }

    fun encodeOrder(keys: List<String>): String? {
        if (keys.size > MAX_ENTRIES || keys.any { it.isBlank() || it.length > 8_192 || '\n' in it }) return null
        return keys.joinToString("\n")
    }
}
