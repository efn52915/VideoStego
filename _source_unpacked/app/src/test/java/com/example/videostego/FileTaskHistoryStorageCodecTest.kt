package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTaskHistoryStorageCodecTest {
    @Test fun decodesLegacyRowsWithoutSessionAndResultUris() {
        val rows = FileTaskHistoryStorageCodec.decode("""[{"id":7,"title":"旧任务","threadName":"legacy","startedAt":10,"finishedAt":0,"state":"RUNNING"}]""")!!
        assertEquals(1, rows.size)
        assertEquals("", rows.single().sessionId)
        assertTrue(rows.single().resultUris.isEmpty())
    }
    @Test fun malformedPayloadDiffersFromValidEmptyHistory() {
        assertNull(FileTaskHistoryStorageCodec.decode("{broken"))
        assertTrue(FileTaskHistoryStorageCodec.decode("[]")!!.isEmpty())
    }
    @Test fun activeRowsAreNotEvictedByTerminalHistoryLimit() {
        // Active rows are always persisted; terminal rows fill whatever the record cap
        // leaves, keeping the newest finished entries.
        val active = (1L..5L).map { id ->
            FileTaskHistory.Record(id, "active$id", "test", id, 0L, FileTaskHistory.State.RUNNING)
        }
        val terminal = (100L..159L).map { id ->
            FileTaskHistory.Record(id, "done$id", "test", id, id + 1, FileTaskHistory.State.FINISHED)
        }
        val decoded = FileTaskHistoryStorageCodec.decode(FileTaskHistoryStorageCodec.encode(terminal + active))!!
        assertEquals(50, decoded.size)
        assertEquals(5, decoded.count { it.state == FileTaskHistory.State.RUNNING })
        assertEquals((115L..159L).toList(), decoded.filter { it.state == FileTaskHistory.State.FINISHED }.map { it.id })
    }
    @Test fun invalidIdsAreSkippedAndCountersAreClamped() {
        val rows = FileTaskHistoryStorageCodec.decode("""[{"id":-1,"state":"RUNNING"},{"id":9,"state":"RUNNING","progress":-4,"total":-2}]""")!!
        assertEquals(1, rows.size)
        assertEquals(0L, rows.single().progress)
        assertEquals(0L, rows.single().total)
    }
}
