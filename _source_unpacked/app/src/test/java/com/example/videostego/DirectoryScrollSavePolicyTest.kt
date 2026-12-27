package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryScrollSavePolicyTest {
    @Test
    fun savesOnlyWhenRequestedDirectoryIsActuallyDisplayed() {
        assertTrue(DirectoryScrollSavePolicy.shouldSave("/storage/emulated/0/Download", "/storage/emulated/0/Download", false))
        assertFalse(DirectoryScrollSavePolicy.shouldSave("/storage/emulated/0/Pictures", "/storage/emulated/0/Download", false))
    }

    @Test
    fun doesNotSaveBlankPathOrSearchViewport() {
        assertFalse(DirectoryScrollSavePolicy.shouldSave("", "", false))
        assertFalse(DirectoryScrollSavePolicy.shouldSave("/storage/emulated/0/Download", "/storage/emulated/0/Download", true))
    }

    @Test
    fun rejectsMissingDisplayedDirectory() {
        assertFalse(DirectoryScrollSavePolicy.shouldSave("/storage/emulated/0/Download", null, false))
    }
}
