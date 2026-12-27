package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class StegoWorkspaceInputValidatorTest {
    private fun file(directory: File, name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)): File =
        File(directory, name).apply { writeBytes(bytes) }

    @Test
    fun validatesAndCanonicalizesHideSelection() {
        val root = Files.createTempDirectory("stego-selection").toFile()
        try {
            val carrier = file(root, "carrier.mp4")
            val payload = file(root, "payload.bin", ByteArray(17))
            val result = StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), listOf(payload))
            assertEquals(carrier.canonicalPath, result.carriers.single().path)
            assertEquals(payload.canonicalPath, result.hiddenFiles.single().path)
            assertEquals(17L, result.hiddenBytes)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun rejectsCarrierAlsoSelectedAsHiddenPayload() {
        val root = Files.createTempDirectory("stego-overlap").toFile()
        try {
            val carrier = file(root, "same.bin")
            expectIOException { StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), listOf(carrier)) }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun rejectsDuplicateCarrierAliasesAndDuplicatePayloads() {
        val root = Files.createTempDirectory("stego-duplicates").toFile()
        try {
            val carrier = file(root, "carrier.bin")
            val payload = file(root, "payload.bin")
            expectIOException { StegoWorkspaceInputValidator.validateEmbed(listOf(carrier, File(root, "./carrier.bin")), listOf(payload)) }
            expectIOException { StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), listOf(payload, File(root, "./payload.bin"))) }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun rejectsMissingUnreadableOrEmptyInputs() {
        val root = Files.createTempDirectory("stego-invalid").toFile()
        try {
            val carrier = file(root, "carrier.bin")
            val empty = file(root, "empty.bin", byteArrayOf())
            expectIOException { StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), listOf(empty)) }
            expectIOException { StegoWorkspaceInputValidator.validateExtract(listOf(File(root, "missing.vst"))) }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun validatesAllSelectedExtractFilesBeforeStartingQueue() {
        val root = Files.createTempDirectory("stego-extract-selection").toFile()
        try {
            val first = file(root, "first.vst")
            val second = file(root, "second.pdf")
            assertEquals(listOf(first.canonicalPath, second.canonicalPath),
                StegoWorkspaceInputValidator.validateExtract(listOf(first, second)).map { it.path })
            expectIOException { StegoWorkspaceInputValidator.validateExtract(listOf(first, second, first)) }
        } finally { root.deleteRecursively() }
    }

    private fun expectIOException(block: () -> Unit) {
        try { block(); fail("Expected IOException") } catch (_: IOException) { }
    }
}
