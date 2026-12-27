package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryMetadataRetentionPolicyTest {
    @Test
    fun keepsSmallAndBoundarySnapshotsButReleasesLargeOnes() {
        assertFalse(DirectoryMetadataRetentionPolicy.shouldReleaseOnUiHidden(0))
        assertFalse(DirectoryMetadataRetentionPolicy.shouldReleaseOnUiHidden(12_000))
        assertTrue(DirectoryMetadataRetentionPolicy.shouldReleaseOnUiHidden(12_001))
    }

    @Test
    fun negativeCountsAreNeverTreatedAsLarge() {
        assertFalse(DirectoryMetadataRetentionPolicy.shouldReleaseOnUiHidden(-1))
    }
}
