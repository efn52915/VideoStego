package com.example.videostego

/** Pure structural gate for recovery manifests; deliberately does not touch Android Keystore. */
internal object PersistentStegoTaskManifestPolicy {
    fun isStructurallyValid(
        requestedId: String,
        manifestId: String,
        version: Int,
        operation: String,
        inputCount: Int,
        sourceCount: Int,
        sourceUriCount: Int,
        outputTreeUri: String,
        outputName: String,
        tag: String,
        hashIterations: Int,
        createdAtMs: Long,
        encryptedPasswordPresent: Boolean
    ): Boolean {
        if (!requestedId.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return false
        if (!requestedId.equals(manifestId, ignoreCase = true)) return false
        if (version !in 1..2) return false
        if (operation != "EMBED" && operation != "EXTRACT") return false
        if (inputCount !in 0..2048 || sourceCount !in 0..2048) return false
        if ((inputCount == 0 && sourceCount == 0) || (inputCount > 0 && sourceCount > 0)) return false
        if (version >= 2 && sourceUriCount != sourceCount) return false
        if (sourceUriCount != 0 && sourceUriCount != sourceCount) return false
        if (outputName.isBlank() || outputName.length > 180 || outputName.contains('/') || outputName.contains('\\')) return false
        if (tag.toByteArray(Charsets.UTF_8).size != 6) return false
        if (hashIterations !in 10_000..2_000_000 || createdAtMs <= 0L || !encryptedPasswordPresent) return false
        if (operation == "EMBED" && !outputTreeUri.startsWith("content://")) return false
        return true
    }
}
