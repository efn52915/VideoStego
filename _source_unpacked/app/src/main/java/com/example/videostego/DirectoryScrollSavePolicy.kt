package com.example.videostego

/** Guards persisted viewport writes against stale adapter contents and transient searches. */
internal object DirectoryScrollSavePolicy {
    fun shouldSave(requestedPath: String, displayedPath: String?, hasActiveSearch: Boolean): Boolean =
        requestedPath.isNotBlank() && requestedPath == displayedPath && !hasActiveSearch
}
