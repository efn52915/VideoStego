package com.example.videostego

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafOutputOwnershipTest {
    @Test fun acceptsExactFullDocument() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val source = File.createTempFile("saf_owner", ".bin").apply { writeBytes(bytes) }
        try {
            assertTrue(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(bytes), bytes.size.toLong()))
        } finally { source.delete() }
    }

    @Test fun acceptsExactPartialWritePrefix() {
        val bytes = ByteArray(150_000) { (it % 239).toByte() }
        val source = File.createTempFile("saf_owner", ".bin").apply { writeBytes(bytes) }
        try {
            val prefix = bytes.copyOf(73_123)
            assertTrue(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(prefix), prefix.size.toLong()))
        } finally { source.delete() }
    }

    @Test fun rejectsModifiedOrForeignDocument() {
        val bytes = ByteArray(90_000) { (it % 223).toByte() }
        val source = File.createTempFile("saf_owner", ".bin").apply { writeBytes(bytes) }
        try {
            val changed = bytes.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
            assertFalse(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(changed), changed.size.toLong()))
            assertFalse(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3L))
        } finally { source.delete() }
    }

    @Test fun completeDocumentModeRejectsTruncatedPrefix() {
        val bytes = ByteArray(120_000) { (it % 197).toByte() }
        val source = File.createTempFile("saf_owner", ".bin").apply { writeBytes(bytes) }
        try {
            val prefix = bytes.copyOf(60_000)
            assertTrue(SafOutputOwnership.matchesSourceDocument(source, ByteArrayInputStream(bytes), bytes.size.toLong(), true))
            assertFalse(SafOutputOwnership.matchesSourceDocument(source, ByteArrayInputStream(prefix), prefix.size.toLong(), true))
            assertTrue(SafOutputOwnership.matchesSourceDocument(source, ByteArrayInputStream(prefix), prefix.size.toLong(), false))
        } finally { source.delete() }
    }

    @Test fun rejectsEmptyOversizedAndLongerThanReportedDocuments() {
        val bytes = byteArrayOf(1, 2, 3)
        val source = File.createTempFile("saf_owner", ".bin").apply { writeBytes(bytes) }
        try {
            assertFalse(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(byteArrayOf()), 0L))
            assertFalse(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), 4L))
            assertFalse(SafOutputOwnership.matchesSourcePrefix(source, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), 3L))
        } finally { source.delete() }
    }
}
