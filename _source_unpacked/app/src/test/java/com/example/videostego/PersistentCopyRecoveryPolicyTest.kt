package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class PersistentCopyRecoveryPolicyTest {
    @Test fun verifiedPublishedTargetWinsAndCanFinishCleanup() {
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.COMPLETE,
            PersistentCopyRecoveryPolicy.decide(true, true, false, true, true)
        )
    }

    @Test fun stagedCopyCanResumeAfterOldTargetWasBackedUp() {
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.PUBLISH_STAGING,
            PersistentCopyRecoveryPolicy.decide(false, false, true, true, true)
        )
    }

    @Test fun stagedCopyMayBackUpExistingTargetOnlyWhenOverwriteWasApproved() {
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.PUBLISH_STAGING,
            PersistentCopyRecoveryPolicy.decide(false, true, true, false, true)
        )
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.CONFLICT,
            PersistentCopyRecoveryPolicy.decide(false, true, true, false, false)
        )
    }

    @Test fun oldTargetIsRestoredWhenStagingWasLost() {
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.RESTORE_BACKUP_AND_RETRY,
            PersistentCopyRecoveryPolicy.decide(false, false, false, true, true)
        )
    }

    @Test fun ambiguousPublishedOrExternallyChangedTargetIsNeverOverwritten() {
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.CONFLICT,
            PersistentCopyRecoveryPolicy.decide(false, true, false, false, true)
        )
        assertEquals(
            PersistentCopyRecoveryPolicy.Action.CONFLICT,
            PersistentCopyRecoveryPolicy.decide(false, true, true, true, true)
        )
    }
}
