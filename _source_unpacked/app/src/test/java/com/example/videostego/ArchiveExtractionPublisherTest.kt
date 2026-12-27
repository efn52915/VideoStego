package com.example.videostego

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Properties

class ArchiveExtractionPublisherTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun publishKeepsExistingFilesAndPublishesDirectories() {
        val target = temp.newFolder("target")
        File(target, "same.txt").writeText("keep")
        val stage = File(target, ".stage").apply { mkdirs() }
        File(stage, "same.txt").writeText("new")
        File(stage, "folder/inside.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals(2, ArchiveExtractionPublisher.publish(stage, target))
        assertEquals("keep", File(target, "same.txt").readText())
        assertEquals("new", File(target, "same (1).txt").readText())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(target, "folder/inside.bin").readBytes())
    }

    @Test fun recoverRollsBackMoveInterruptedBeforeJournalCheckpoint() {
        val target = temp.newFolder("target")
        val stage = File(target, ".stage").apply { mkdirs() }
        val bytes = "orphan".toByteArray()
        File(target, "orphan.txt").writeBytes(bytes)
        val md = MessageDigest.getInstance("SHA-256").apply {
            update(0.toByte()); update(2.toByte()); update(bytes)
        }
        val props = Properties().apply {
            setProperty("version", "1"); setProperty("state", "publishing")
            setProperty("stage", stage.name); setProperty("count", "1")
            setProperty("item.0.source", "orphan.txt"); setProperty("item.0.target", "orphan.txt")
            setProperty("item.0.length", bytes.size.toString())
            setProperty("item.0.sha256", md.digest().joinToString("") { "%02x".format(it) })
            setProperty("item.0.moved", "false")
        }
        File(target, ".vst-extract-commit-test.properties").outputStream().use { props.store(it, "test") }
        assertEquals(1, ArchiveExtractionPublisher.recover(target))
        assertFalse(File(target, "orphan.txt").exists())
        assertFalse(stage.exists())
    }

    @Test fun committedJournalNeverDeletesPublishedOutputs() {
        val target = temp.newFolder("target")
        val stage = File(target, ".stage").apply { mkdirs() }
        val output = File(target, "done.txt").apply { writeText("complete") }
        val props = Properties().apply {
            setProperty("version", "1"); setProperty("state", "committed")
            setProperty("stage", stage.name); setProperty("count", "1")
        }
        File(target, ".vst-extract-commit-test.properties").outputStream().use { props.store(it, "test") }
        assertEquals(0, ArchiveExtractionPublisher.recover(target))
        assertEquals("complete", output.readText())
        assertFalse(stage.exists())
    }
}
