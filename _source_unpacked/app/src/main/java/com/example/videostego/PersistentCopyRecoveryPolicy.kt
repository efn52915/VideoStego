package com.example.videostego

/** Pure recovery decision for a durable copy manifest and its three filesystem artifacts. */
internal object PersistentCopyRecoveryPolicy {
    enum class Action { COMPLETE, PUBLISH_STAGING, RESTORE_BACKUP_AND_RETRY, RETRY, CONFLICT }

    fun decide(
        targetMatchesReceipt: Boolean,
        targetExists: Boolean,
        stagingExists: Boolean,
        backupExists: Boolean,
        overwriteAllowed: Boolean
    ): Action = when {
        targetMatchesReceipt -> Action.COMPLETE
        stagingExists && targetExists && (!overwriteAllowed || backupExists) -> Action.CONFLICT
        stagingExists -> Action.PUBLISH_STAGING
        !targetExists && backupExists -> Action.RESTORE_BACKUP_AND_RETRY
        !targetExists && !backupExists -> Action.RETRY
        else -> Action.CONFLICT
    }
}
