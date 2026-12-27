package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DirectoryScrollPreferencePolicyTest {
    @Test
    fun touchMovesExistingKeyToNewestPosition() {
        val update = DirectoryScrollPreferencePolicy.touch("b", "a\nb", emptySet())!!
        assertEquals(listOf("a", "b"), update.orderedKeys)
        assertEquals(emptyList<String>(), update.evictedKeys)
    }

    @Test
    fun migratesLegacyUnorderedSetDeterministically() {
        val update = DirectoryScrollPreferencePolicy.touch("z", null, setOf("c", "a", "b"))!!
        assertEquals(listOf("a", "b", "c", "z"), update.orderedKeys)
    }

    @Test
    fun fallsBackToLegacyIndexWhenOrderedIndexIsCorrupt() {
        val update = DirectoryScrollPreferencePolicy.touch("z", "", setOf("b", "a"))!!
        assertEquals(listOf("a", "b", "z"), update.orderedKeys)
    }

    @Test
    fun evictsOldestEntryWhenCapacityIsExceeded() {
        val keys = (0 until DirectoryScrollPreferencePolicy.MAX_ENTRIES).map { "k$it" }
        val update = DirectoryScrollPreferencePolicy.touch("new", keys.joinToString("\n"), null)!!
        assertEquals(DirectoryScrollPreferencePolicy.MAX_ENTRIES, update.orderedKeys.size)
        assertEquals(listOf("k0"), update.evictedKeys)
        assertEquals("new", update.orderedKeys.last())
    }

    @Test
    fun rejectsInvalidKeysAndOrderPayloads() {
        assertNull(DirectoryScrollPreferencePolicy.touch("", "", emptySet()))
        assertNull(DirectoryScrollPreferencePolicy.encodeOrder(listOf("a", "b\nc")))
        assertNotNull(DirectoryScrollPreferencePolicy.encodeOrder(listOf("a", "b")))
    }
}
