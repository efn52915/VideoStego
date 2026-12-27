package com.example.videostego

import org.junit.Assert.*
import org.junit.Test

class SafTreePermissionPolicyTest {
    @Test fun requiresBothReadAndWriteReceipts() {
        assertTrue(SafTreePermissionPolicy.hasReadWrite(true, true))
        assertFalse(SafTreePermissionPolicy.hasReadWrite(true, false))
        assertFalse(SafTreePermissionPolicy.hasReadWrite(false, true))
        assertFalse(SafTreePermissionPolicy.hasReadWrite(false, false))
    }

    @Test fun pickerMustGrantBothCapabilitiesBeforePersisting() {
        val read = 1
        val write = 2
        assertTrue(SafTreePermissionPolicy.pickerGrantIsComplete(read or write, read, write))
        assertFalse(SafTreePermissionPolicy.pickerGrantIsComplete(read, read, write))
        assertFalse(SafTreePermissionPolicy.pickerGrantIsComplete(write, read, write))
        assertFalse(SafTreePermissionPolicy.pickerGrantIsComplete(0, read, write))
    }
}
