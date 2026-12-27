package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ArchiveSafetyPolicyTest {
    @Test
    fun acceptsEntryCountAtLimitAndRejectsAboveLimit() {
        ArchiveSafetyPolicy.validateEntryCount(ArchiveSafetyPolicy.MAX_ENTRIES)
        try {
            ArchiveSafetyPolicy.validateEntryCount(ArchiveSafetyPolicy.MAX_ENTRIES + 1)
            fail("Expected entry-count limit to reject the archive")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun acceptsDeclaredSizeAtLimitAndRejectsAboveLimit() {
        ArchiveSafetyPolicy.validateDeclaredSize(ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES)
        try {
            ArchiveSafetyPolicy.validateDeclaredSize(ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES + 1)
            fail("Expected single-file size limit to reject the entry")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun incomingByteLimitsAllowExactBoundaryAndRejectOverflow() {
        ArchiveSafetyPolicy.validateIncomingBytes(
            ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES - 1,
            ArchiveSafetyPolicy.MAX_TOTAL_BYTES - 1,
            1
        )
        try {
            ArchiveSafetyPolicy.validateIncomingBytes(
                ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES,
                ArchiveSafetyPolicy.MAX_TOTAL_BYTES,
                1
            )
            fail("Expected byte limit to reject overflow")
        } catch (_: IOException) {
            // Expected.
        }
    }


    @Test
    fun declaredTotalSizeAcceptsBoundaryAndRejectsExcessWithoutOverflow() {
        ArchiveSafetyPolicy.validateDeclaredTotalSize(
            ArchiveSafetyPolicy.MAX_TOTAL_BYTES - 1,
            1
        )
        try {
            ArchiveSafetyPolicy.validateDeclaredTotalSize(ArchiveSafetyPolicy.MAX_TOTAL_BYTES, 1)
            fail("Expected archive-wide declared size limit to reject excess")
        } catch (_: IOException) {
            // Expected.
        }
        try {
            ArchiveSafetyPolicy.validateDeclaredTotalSize(Long.MAX_VALUE, 1)
            fail("Expected overflow-safe validation to reject an invalid accumulated size")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun declaredTotalSizeIgnoresUnknownEntrySizeButChecksKnownEntries() {
        ArchiveSafetyPolicy.validateDeclaredTotalSize(128L, -1L)
        try {
            ArchiveSafetyPolicy.validateDeclaredTotalSize(0L, ArchiveSafetyPolicy.MAX_SINGLE_FILE_BYTES + 1)
            fail("Expected oversized single entry to be rejected")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun uniqueNamePreservesExtensionAndAvoidsCaseInsensitiveCollisions() {
        val reserved = mutableSetOf("photo.jpg")
        assertEquals("photo(1).jpg", ArchiveSafetyPolicy.reserveUniqueName("photo.jpg", reserved))
        // The extension keeps its original case; only the collision stem is normalized.
        assertEquals("photo(2).JPG", ArchiveSafetyPolicy.reserveUniqueName("PHOTO.JPG", reserved))
        assertEquals("readme", ArchiveSafetyPolicy.reserveUniqueName("readme", reserved))
    }
    @Test
    fun rejectsInvalidNegativeDeclaredSizesButAllowsUnknownSizeSentinel() {
        ArchiveSafetyPolicy.validateDeclaredSize(-1L)
        ArchiveSafetyPolicy.validateDeclaredTotalSize(0L, -1L)
        try {
            ArchiveSafetyPolicy.validateDeclaredSize(-2L)
            fail("Expected invalid negative size metadata to be rejected")
        } catch (_: IOException) { }
        try {
            ArchiveSafetyPolicy.validateDeclaredTotalSize(0L, -2L)
            fail("Expected invalid negative total size metadata to be rejected")
        } catch (_: IOException) { }
    }

    @Test
    fun unknownEntryDoesNotBypassInvalidAccumulatedTotal() {
        ArchiveSafetyPolicy.validateDeclaredTotalSize(ArchiveSafetyPolicy.MAX_TOTAL_BYTES, -1L)
        try {
            ArchiveSafetyPolicy.validateDeclaredTotalSize(ArchiveSafetyPolicy.MAX_TOTAL_BYTES + 1, -1L)
            fail("Unknown entry size must not bypass an invalid accumulated total")
        } catch (_: IOException) { }
    }
}
