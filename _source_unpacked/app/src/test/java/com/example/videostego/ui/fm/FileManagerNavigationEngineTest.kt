package com.example.videostego.ui.fm

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileManagerNavigationEngineTest {
    private val root = File("/storage/emulated/0")

    @Test
    fun downloadBackReturnsToSharedStorageRoot() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.navigateTo(File(root, "Download")))
        assertEquals(File(root, "Download"), engine.currentDirectory)
        assertEquals(root, engine.moveToParent())
        assertTrue(engine.isAtStorageRoot)
        assertNull(engine.moveToParent())
    }

    @Test
    fun nestedDirectoryBackMovesOneLevelAtATime() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.navigateTo(File(root, "Download")))
        assertTrue(engine.navigateTo(File(root, "Download/Nagram")))
        assertEquals(File(root, "Download"), engine.moveToParent())
        assertEquals(root, engine.moveToParent())
    }

    @Test
    fun directBranchNavigationRebuildsAConsistentParentRoute() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.jumpTo(File(root, "Download/Nagram")))
        assertTrue(engine.jumpTo(File(root, "Pictures/Camera")))
        assertEquals(File(root, "Pictures"), engine.moveToParent())
        assertEquals(root, engine.moveToParent())
        assertNull(engine.moveToParent())
    }

    @Test
    fun navigatingToAnExistingAncestorTruncatesStaleDescendants() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.navigateTo(File(root, "Download/Nagram")))
        assertTrue(engine.navigateTo(File(root, "Download")))
        assertEquals(listOf(root.absolutePath, File(root, "Download").absolutePath), engine.historySnapshot())
        assertEquals(root, engine.moveToParent())
    }


    @Test
    fun ordinaryNestedBrowsingUsesOnlyFilesystemParentRoute() {
        val engine = FileManagerNavigationEngine(root)
        val download = File(root, "Download")
        val nested = File(download, "Nagram")
        assertTrue(engine.navigateTo(download))
        assertTrue(engine.navigateTo(nested))
        assertNull(engine.moveBack())
        assertEquals(download, engine.moveToParent())
        assertEquals(root, engine.moveToParent())
    }

    @Test
    fun directShortcutJumpPreservesPreviousDirectoryForBack() {
        val engine = FileManagerNavigationEngine(root)
        val original = File(root, "DCIM/Camera")
        val download = File(root, "Download")
        assertTrue(engine.jumpTo(original))
        assertTrue(engine.jumpTo(download))
        assertEquals(original, engine.moveBack())
        assertEquals(original, engine.currentDirectory)
    }

    @Test
    fun nestedBrowsingInsideShortcutReturnsParentBeforeShortcutOrigin() {
        val engine = FileManagerNavigationEngine(root)
        val original = File(root, "Pictures/Camera")
        val download = File(root, "Download")
        val nested = File(download, "Nagram")
        assertTrue(engine.jumpTo(original))
        assertTrue(engine.jumpTo(download))
        assertTrue(engine.navigateTo(nested))
        assertEquals(download, engine.moveBack())
        assertEquals(original, engine.moveBack())
    }

    @Test
    fun explicitParentAboveShortcutDestinationClearsItsReturnPoint() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.jumpTo(File(root, "Pictures/Camera")))
        assertTrue(engine.jumpTo(File(root, "Download")))
        assertEquals(root, engine.moveToParent())
        assertNull(engine.moveBack())
    }

    @Test
    fun sequentialShortcutJumpsReturnInReverseOrder() {
        val engine = FileManagerNavigationEngine(root)
        val first = File(root, "Pictures")
        val second = File(root, "Download")
        val third = File(root, "DCIM")
        assertTrue(engine.jumpTo(first))
        assertTrue(engine.jumpTo(second))
        assertTrue(engine.jumpTo(third))
        assertEquals(second, engine.moveBack())
        assertEquals(first, engine.moveBack())
        assertEquals(root, engine.moveBack())
    }

    @Test
    fun pathOutsidePrimaryStorageIsRejected() {
        val engine = FileManagerNavigationEngine(root)
        assertFalse(engine.navigateTo(File("/")))
        assertFalse(engine.navigateTo(File("/storage")))
        assertEquals(root, engine.currentDirectory)
    }

    @Test
    fun navigationCanReconcileEngineToDirectoryStillDisplayedByList() {
        val engine = FileManagerNavigationEngine(root)
        val displayedDownload = File(root, "Download")
        assertTrue(engine.navigateTo(displayedDownload))

        // Simulate a stale navigation state that has moved to root while the list still
        // belongs to Download. Re-applying the displayed path must restore the route.
        assertTrue(engine.navigateTo(root))
        assertTrue(engine.navigateTo(displayedDownload))
        assertEquals(displayedDownload, engine.currentDirectory)
        assertEquals(root, engine.moveToParent())
    }

    @Test
    fun restoreResetsNavigationStateToRestoredPath() {
        val engine = FileManagerNavigationEngine(root)
        assertTrue(engine.navigateTo(File(root, "Download")))
        assertTrue(engine.restoreTo(File(root, "Pictures")))
        assertEquals(File(root, "Pictures"), engine.currentDirectory)
        assertEquals(root, engine.moveToParent())
    }
}
