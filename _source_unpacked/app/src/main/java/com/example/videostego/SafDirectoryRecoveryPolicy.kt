package com.example.videostego

/** Pure decision rule: never adopt or delete a directory without a durable identity receipt. */
internal object SafDirectoryRecoveryPolicy {
    enum class Decision { RETRY_CREATION, RESUME_OWNED, BLOCK_UNKNOWN }

    fun decide(receiptCreated: Boolean, targetExists: Boolean, identityMatches: Boolean): Decision = when {
        !targetExists -> Decision.RETRY_CREATION
        !receiptCreated -> Decision.BLOCK_UNKNOWN
        identityMatches -> Decision.RESUME_OWNED
        else -> Decision.BLOCK_UNKNOWN
    }
}
