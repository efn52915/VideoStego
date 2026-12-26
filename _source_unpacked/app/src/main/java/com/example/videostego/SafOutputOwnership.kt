package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** Byte-level ownership check for a possibly partial SAF document. */
internal object SafOutputOwnership {
    /**
     * Returns true only when the document is a non-empty exact prefix of sourceFile.
     * Empty documents are intentionally rejected: their contents cannot prove ownership.
     */
    fun matchesSourceDocument(
        sourceFile: File,
        document: InputStream,
        actualLength: Long,
        requireCompleteDocument: Boolean = false
    ): Boolean {
        if (!sourceFile.isFile) return false
        val initialLength = sourceFile.length()
        val initialModified = sourceFile.lastModified()
        if (requireCompleteDocument && actualLength != initialLength) return false
        val matches = matchesSourcePrefix(sourceFile, document, actualLength)
        // Do not authorize deletion if the private source changed while comparison ran.
        return matches && sourceFile.isFile && sourceFile.length() == initialLength &&
            sourceFile.lastModified() == initialModified
    }

    fun matchesSourcePrefix(sourceFile: File, document: InputStream, actualLength: Long): Boolean {
        if (!sourceFile.isFile || actualLength <= 0L || actualLength > sourceFile.length()) return false
        return FileInputStream(sourceFile).use { source ->
            val documentBuffer = ByteArray(64 * 1024)
            val sourceBuffer = ByteArray(64 * 1024)
            var remaining = actualLength
            try {
                while (remaining > 0L) {
                    val wanted = minOf(documentBuffer.size.toLong(), remaining).toInt()
                    val documentRead = readChunk(document, documentBuffer, wanted)
                    val sourceRead = readChunk(source, sourceBuffer, wanted)
                    if (documentRead != wanted || sourceRead != wanted) return@use false
                    for (index in 0 until wanted) {
                        if (documentBuffer[index] != sourceBuffer[index]) return@use false
                    }
                    remaining -= wanted.toLong()
                }
                // Reject a document longer than the source even if its reported length lied.
                document.read() == -1
            } finally {
                documentBuffer.fill(0)
                sourceBuffer.fill(0)
            }
        }
    }

    private fun readChunk(input: InputStream, buffer: ByteArray, wanted: Int): Int {
        var offset = 0
        while (offset < wanted) {
            val count = input.read(buffer, offset, wanted - offset)
            if (count < 0) break
            if (count > 0) offset += count
            else {
                val single = input.read()
                if (single < 0) break
                buffer[offset++] = single.toByte()
            }
        }
        return offset
    }
}
