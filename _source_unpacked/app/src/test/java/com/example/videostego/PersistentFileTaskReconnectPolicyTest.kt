package com.example.videostego

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersistentFileTaskReconnectPolicyTest {
    @Test
    fun reconnectsOnlyNonTerminalTasksAndKeepsSourceAlignment() {
        val running = UUID.randomUUID()
        val queued = UUID.randomUUID()
        val done = UUID.randomUUID()

        val batch = PersistentFileTaskReconnectPolicy.build(
            listOf(
                PersistentFileTaskReconnectPolicy.Candidate(
                    running, PersistentFileTaskReconnectPolicy.State.RUNNING,
                    PersistentFileTaskWorker.OP_COPY, "/storage/source-a"
                ),
                PersistentFileTaskReconnectPolicy.Candidate(
                    queued, PersistentFileTaskReconnectPolicy.State.BLOCKED,
                    PersistentFileTaskWorker.OP_COPY, null
                ),
                PersistentFileTaskReconnectPolicy.Candidate(
                    done, PersistentFileTaskReconnectPolicy.State.SUCCEEDED,
                    PersistentFileTaskWorker.OP_COPY, "/storage/finished"
                )
            )
        )

        assertEquals(listOf(running, queued), batch?.ids)
        assertEquals(listOf("/storage/source-a", null), batch?.sourcePaths)
        assertEquals("复制", batch?.operationLabel)
    }

    @Test
    fun mixedOperationBatchUsesNeutralLabel() {
        val batch = PersistentFileTaskReconnectPolicy.build(
            listOf(
                PersistentFileTaskReconnectPolicy.Candidate(
                    UUID.randomUUID(), PersistentFileTaskReconnectPolicy.State.RUNNING,
                    PersistentFileTaskWorker.OP_COPY, "/a"
                ),
                PersistentFileTaskReconnectPolicy.Candidate(
                    UUID.randomUUID(), PersistentFileTaskReconnectPolicy.State.ENQUEUED,
                    PersistentFileTaskWorker.OP_DELETE, "/b"
                )
            )
        )

        assertEquals("文件任务", batch?.operationLabel)
    }

    @Test
    fun returnsNullWhenEveryTaskIsTerminal() {
        val batch = PersistentFileTaskReconnectPolicy.build(
            listOf(
                PersistentFileTaskReconnectPolicy.Candidate(
                    UUID.randomUUID(), PersistentFileTaskReconnectPolicy.State.CANCELLED,
                    PersistentFileTaskWorker.OP_MOVE, "/a"
                )
            )
        )
        assertNull(batch)
    }
}
