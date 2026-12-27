package com.example.videostego

import com.example.videostego.ui.fm.FileManagerNavigationEngine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileManagerNavigationEngineTest {
    @Test fun backFromDownloadReturnsToStorageRoot() {
        val root = File(System.getProperty("java.io.tmpdir"), "fm-nav-root")
        val engine = FileManagerNavigationEngine(root)
        val download = File(root, "Download")
        assertTrue(engine.navigateTo(download))
        assertEquals(download.absolutePath, engine.currentPath)
        assertEquals(root.absolutePath, engine.moveToParent()?.absolutePath)
        assertTrue(engine.isAtStorageRoot)
    }

    @Test fun backFromNestedFolderReturnsOneLevelAtATime() {
        val root = File(System.getProperty("java.io.tmpdir"), "fm-nav-root")
        val engine = FileManagerNavigationEngine(root)
        val download = File(root, "Download")
        val nested = File(download, "Nagram")
        assertTrue(engine.navigateTo(download))
        assertTrue(engine.navigateTo(nested))
        assertEquals(download.absolutePath, engine.moveToParent()?.absolutePath)
        assertEquals(root.absolutePath, engine.moveToParent()?.absolutePath)
        assertNull(engine.moveToParent())
    }

    @Test fun refusesPathsOutsideSharedStorageRoot() {
        val root = File(System.getProperty("java.io.tmpdir"), "fm-nav-root")
        val engine = FileManagerNavigationEngine(root)
        assertFalse(engine.navigateTo(File(root.parentFile, "outside")))
        assertEquals(root.absolutePath, engine.currentPath)
    }
}
