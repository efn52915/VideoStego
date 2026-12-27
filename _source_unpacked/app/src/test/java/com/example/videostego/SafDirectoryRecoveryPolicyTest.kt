package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class SafDirectoryRecoveryPolicyTest {
    @Test fun absentIntentCanBeRetried() {
        assertEquals(SafDirectoryRecoveryPolicy.Decision.RETRY_CREATION,
            SafDirectoryRecoveryPolicy.decide(false, false, false))
    }

    @Test fun intentWithUnexpectedExistingDirectoryIsBlocked() {
        assertEquals(SafDirectoryRecoveryPolicy.Decision.BLOCK_UNKNOWN,
            SafDirectoryRecoveryPolicy.decide(false, true, false))
    }

    @Test fun createdDirectoryWithSameIdentityCanResume() {
        assertEquals(SafDirectoryRecoveryPolicy.Decision.RESUME_OWNED,
            SafDirectoryRecoveryPolicy.decide(true, true, true))
    }

    @Test fun replacedDirectoryIsNeverAdopted() {
        assertEquals(SafDirectoryRecoveryPolicy.Decision.BLOCK_UNKNOWN,
            SafDirectoryRecoveryPolicy.decide(true, true, false))
    }

    @Test fun removedPreviouslyOwnedDirectoryCanBeRecreated() {
        assertEquals(SafDirectoryRecoveryPolicy.Decision.RETRY_CREATION,
            SafDirectoryRecoveryPolicy.decide(true, false, false))
    }
}
