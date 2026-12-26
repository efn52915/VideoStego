package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.NoSuchFileException
import java.nio.file.AccessDeniedException

class StorageListingPolicyTest {
    @Test fun includesOnlyRegularFilesAndDirectoriesWithoutFollowingLinks() {
        assertTrue(StorageListingPolicy.includeNode(true, false, false))
        assertTrue(StorageListingPolicy.includeNode(false, true, false))
        assertFalse(StorageListingPolicy.includeNode(false, false, false))
        assertFalse(StorageListingPolicy.includeNode(true, false, true))
        assertFalse(StorageListingPolicy.includeNode(false, true, true))
    }

    @Test fun onlyConcurrentRemovalIsIgnoredDuringSnapshot() {
        assertTrue(StorageListingPolicy.isConcurrentRemoval(NoSuchFileException("gone")))
        assertFalse(StorageListingPolicy.isConcurrentRemoval(AccessDeniedException("private")))
        assertFalse(StorageListingPolicy.isConcurrentRemoval(IllegalStateException("provider error")))
    }
}
