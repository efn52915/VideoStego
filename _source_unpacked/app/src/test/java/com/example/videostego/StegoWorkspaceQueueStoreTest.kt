package com.example.videostego

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StegoWorkspaceQueueStoreTest {
    private fun tempDir(): File = Files.createTempDirectory("stego-queue-test").toFile()
    private fun source(dir: File, name: String, text: String = "content"): File =
        File(dir, name).apply { writeText(text) }

    @Test fun restoresPendingEntriesAndExactFileStamps() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        val entry = StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))
        StegoWorkspaceQueueStore.save(root, listOf(entry))
        val restored = StegoWorkspaceQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(0, restored.discardedEntries)
        assertEquals(1, restored.entries.size)
        assertEquals(carrier.canonicalPath, restored.entries.single().carrier.canonicalPath)
        assertEquals(payload.canonicalPath, restored.entries.single().payloads.single().canonicalPath)
    }

    @Test fun dropsWholeEntryWhenAnySourceFileChanges() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))))
        payload.appendText("changed")
        val restored = StegoWorkspaceQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(1, restored.discardedEntries)
        assertTrue(restored.entries.isEmpty())
    }

    @Test fun dropsOnlyInvalidQueueEntryAndKeepsOtherEntries() {
        val root = tempDir()
        val carrierA = source(root, "carrier-a.mp4")
        val payloadA = source(root, "payload-a.bin")
        val carrierB = source(root, "carrier-b.mp4")
        val payloadB = source(root, "payload-b.bin")
        StegoWorkspaceQueueStore.save(root, listOf(
            StegoWorkspaceQueueStore.Entry(carrierA, listOf(payloadA)),
            StegoWorkspaceQueueStore.Entry(carrierB, listOf(payloadB))
        ))
        carrierA.delete()
        val restored = StegoWorkspaceQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(1, restored.discardedEntries)
        assertEquals(1, restored.entries.size)
        assertEquals(carrierB.canonicalPath, restored.entries.single().carrier.canonicalPath)
    }

    @Test fun rejectsChecksumTamperingAndClearsCorruptQueue() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))))
        val queueFile = File(root, "workspace_embed_queue.bin")
        val bytes = queueFile.readBytes()
        bytes[bytes.lastIndex - 9] = (bytes[bytes.lastIndex - 9].toInt() xor 0x40).toByte()
        queueFile.writeBytes(bytes)
        val restored = StegoWorkspaceQueueStore.load(root)
        assertTrue(restored.wasCorrupt)
        assertTrue(restored.entries.isEmpty())
        assertFalse(queueFile.exists())
    }

    @Test fun clearRemovesCommittedAndRecoveryFiles() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))))
        StegoWorkspaceQueueStore.clear(root)
        assertTrue(StegoWorkspaceQueueStore.load(root).entries.isEmpty())
        assertFalse(File(root, "workspace_embed_queue.bin").exists())
    }
    @Test fun failedQueueSaveKeepsPreviouslyCommittedQueue() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        val original = StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))
        StegoWorkspaceQueueStore.save(root, listOf(original))

        val missing = File(root, "missing.bin")
        try {
            StegoWorkspaceQueueStore.save(root, listOf(
                original,
                StegoWorkspaceQueueStore.Entry(source(root, "second.mp4"), listOf(missing))
            ))
            throw AssertionError("Expected invalid queue input to fail")
        } catch (_: java.io.IOException) {
            // Expected: validation fails before replacing the committed queue.
        }

        val restored = StegoWorkspaceQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(1, restored.entries.size)
        assertEquals(carrier.canonicalPath, restored.entries.single().carrier.canonicalPath)
    }


    @Test fun restoresVerifiedBackupWhenCommittedQueueIsCorrupt() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))))
        val target = File(root, "workspace_embed_queue.bin")
        File(root, ".workspace_embed_queue.bak").writeBytes(target.readBytes())
        target.writeBytes(byteArrayOf(1, 2, 3))
        val restored = StegoWorkspaceQueueStore.load(root)
        assertFalse(restored.wasCorrupt)
        assertEquals(1, restored.entries.size)
        assertTrue(target.length() > 16L)
    }

    @Test fun rejectsDuplicateQueueJobsBeforeReplacingCommittedQueue() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        val entry = StegoWorkspaceQueueStore.Entry(carrier, listOf(payload))
        StegoWorkspaceQueueStore.save(root, listOf(entry))
        try {
            StegoWorkspaceQueueStore.save(root, listOf(entry, entry))
            throw AssertionError("Expected duplicate queue job to fail")
        } catch (_: java.io.IOException) { }
        assertEquals(1, StegoWorkspaceQueueStore.load(root).entries.size)
    }

    @Test fun rejectsSymbolicLinkInputs() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        val link = File(root, "carrier-link.mp4")
        Files.createSymbolicLink(link.toPath(), carrier.toPath())
        try {
            StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(link, listOf(payload))))
            throw AssertionError("Expected symbolic link input to fail")
        } catch (_: java.io.IOException) { }
    }

    @Test fun rejectsRepeatedPayloadWithinOneJobBeforeReplacingCommittedQueue() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val payload = source(root, "payload.bin")
        try {
            StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(payload, payload))))
            throw AssertionError("Expected repeated payload to fail")
        } catch (_: java.io.IOException) { }
        assertTrue(StegoWorkspaceQueueStore.load(root).entries.isEmpty())
    }

    @Test fun keepsPayloadOrderIndependentQueueIdentityWithoutDelimiterCollisions() {
        val root = tempDir()
        val carrier = source(root, "carrier.mp4")
        val first = source(root, "a|b.bin")
        val second = source(root, "c.bin")
        StegoWorkspaceQueueStore.save(root, listOf(StegoWorkspaceQueueStore.Entry(carrier, listOf(first, second))))
        try {
            StegoWorkspaceQueueStore.save(root, listOf(
                StegoWorkspaceQueueStore.Entry(carrier, listOf(first, second)),
                StegoWorkspaceQueueStore.Entry(carrier, listOf(second, first))
            ))
            throw AssertionError("Expected order-independent duplicate job to fail")
        } catch (_: java.io.IOException) { }
        assertEquals(1, StegoWorkspaceQueueStore.load(root).entries.size)
    }

}
