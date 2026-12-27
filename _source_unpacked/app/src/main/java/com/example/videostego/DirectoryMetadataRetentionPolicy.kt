package com.example.videostego

/** Retention threshold for the active directory metadata map while the UI is hidden. */
internal object DirectoryMetadataRetentionPolicy {
    const val MAX_BACKGROUND_RETAINED_ENTRIES = 12_000

    fun shouldReleaseOnUiHidden(entryCount: Int): Boolean =
        entryCount > MAX_BACKGROUND_RETAINED_ENTRIES
}
