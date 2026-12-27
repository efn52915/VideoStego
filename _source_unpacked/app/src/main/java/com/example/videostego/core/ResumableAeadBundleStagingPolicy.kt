package com.example.videostego.core

/** Recognizes package payloads and their resumable journal siblings without a large allow-list. */
internal object ResumableAeadBundleStagingPolicy {
    private val fixedNames = setOf("manifest.sg3m", ".complete", ".complete.tmp", ".manifest.sg3m.part")
    private val journalSuffixes = arrayOf(".resume.tmp", ".resume", ".part")

    fun isAllowedStagingName(name: String, expectedPayloadNames: Set<String>): Boolean {
        if (name in fixedNames || name in expectedPayloadNames) return true
        if (!name.startsWith('.')) return false
        for (suffix in journalSuffixes) {
            if (name.endsWith(suffix) && name.length > suffix.length + 1) {
                if (name.substring(1, name.length - suffix.length) in expectedPayloadNames) return true
            }
        }
        return false
    }
}
