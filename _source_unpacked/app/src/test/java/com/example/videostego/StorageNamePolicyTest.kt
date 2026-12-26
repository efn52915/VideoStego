package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageNamePolicyTest {
    @Test fun acceptsNormalAndUnicodeNames() {
        assertTrue(StorageNamePolicy.isSafeSegment("archive.zip"))
        assertTrue(StorageNamePolicy.isSafeSegment("视频合集 2026"))
    }

    @Test fun rejectsTraversalAndSeparators() {
        assertFalse(StorageNamePolicy.isSafeSegment("."))
        assertFalse(StorageNamePolicy.isSafeSegment(".."))
        assertFalse(StorageNamePolicy.isSafeSegment("../outside"))
        assertFalse(StorageNamePolicy.isSafeSegment("folder\\file"))
        assertFalse(StorageNamePolicy.isSafeSegment("folder/file"))
    }

    @Test fun rejectsControlAndOversizedNames() {
        assertFalse(StorageNamePolicy.isSafeSegment("bad\u0000name"))
        assertFalse(StorageNamePolicy.isSafeSegment("line\nfeed"))
        assertFalse(StorageNamePolicy.isSafeSegment("x".repeat(241)))
    }
}
