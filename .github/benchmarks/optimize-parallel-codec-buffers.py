#!/usr/bin/env python3
"""Apply the bounded zero-copy BZIP2/XZ member-buffer optimization deterministically."""
from pathlib import Path

stream_path = Path("app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt")
codec_path = Path("app/src/main/java/com/example/videostego/archive/ParallelArchiveCodecStreams.kt")
test_path = Path("app/src/test/java/com/example/videostego/archive/ParallelMemberCompressorOutputStreamTest.kt")
for path in (stream_path, codec_path, test_path):
    if not path.is_file():
        raise SystemExit(f"Required archive optimization source is missing: {path}")

def replace_once(text: str, old: str, new: str, label: str) -> str:
    if old not in text:
        if new in text:
            return text
        raise SystemExit(f"Optimization patch anchor missing ({label}); refusing partial update.")
    return text.replace(old, new, 1)

# Rebuild this declaration boundary deterministically. The class declaration itself
# remains present after insertion, so a simple replace-once is not idempotent.
s = stream_path.read_text(encoding="utf-8")
class_marker = "internal class ParallelMemberCompressorOutputStream("
class_position = s.index(class_marker)
imports_end = s.index("/**\n * Bounded parallel encoder", 0)
imports = s[:imports_end].rstrip()
encoded_member = """/** Owns a codec output buffer until it has been written or discarded. */
internal class EncodedMember(
    val bytes: ByteArray,
    val length: Int
) {
    init {
        require(length in 0..bytes.size)
    }

    fun clear() = bytes.fill(0)
}

"""
class_doc = """/**
 * Bounded parallel encoder for formats that explicitly permit concatenated streams
 * (currently BZIP2 and XZ). Each input chunk becomes one complete independent member;
 * members are emitted in original byte order, so the decoded byte stream is unchanged.
 *
 * At most [parallelism] chunks are in flight. This bounds queued input, encoded output,
 * and codec working memory on mobile devices. The wrapped stream is not closed here;
 * its owner remains responsible for closing the outer file stream.
 */
"""
s = imports + "\n\n" + encoded_member + class_doc + class_marker + s[class_position + len(class_marker):]
s = s.replace("private val encodeMember: (ByteArray) -> ByteArray", "private val encodeMember: (ByteArray) -> EncodedMember")
s = s.replace("ArrayDeque<Future<ByteArray>>(workerCount)", "ArrayDeque<Future<EncodedMember>>(workerCount)")
s = s.replace("executor.submit<ByteArray>", "executor.submit<EncodedMember>")
s = s.replace(
    "target.write(encoded)\n        } finally {\n            encoded.fill(0)\n        }",
    "target.write(encoded.bytes, 0, encoded.length)\n        } finally {\n            encoded.clear()\n        }"
)
s = s.replace("future.get().fill(0)", "future.get().clear()")
if "private val encodeMember: (ByteArray) -> EncodedMember" not in s:
    raise SystemExit("Parallel encoder callback type was not corrected.")
if "ArrayDeque<Future<EncodedMember>>(workerCount)" not in s or "executor.submit<EncodedMember>" not in s:
    raise SystemExit("Parallel encoder future types were not corrected.")
if "target.write(encoded.bytes, 0, encoded.length)" not in s:
    raise SystemExit("Parallel encoder does not write the bounded encoded-member length.")
stream_path.write_text(s, encoding="utf-8")

# This file is small; write its canonical content to prevent duplicate helper blocks
# when the workflow is rerun against a source ZIP that already contains this change.
codec = """package com.example.videostego.archive

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream

/** Parallel independent-member encoders for formats whose specifications allow concatenation. */
internal object ParallelArchiveCodecStreams {
    private const val MAX_WORKERS = 2
    private const val MIN_PARALLEL_HEAP_BYTES = 256L * 1024L * 1024L

    fun bzip2(target: OutputStream, isCancelled: () -> Boolean): OutputStream {
        val workers = workerCount()
        if (workers == 1) return BZip2CompressorOutputStream(target, 1)
        return ParallelMemberCompressorOutputStream(
            target = target,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = workers,
            checkActive = { checkActive(isCancelled, "BZIP2") },
            encodeMember = { bytes ->
                encodeMember(bytes) { output -> BZip2CompressorOutputStream(output, 1) }
            }
        )
    }

    fun xz(target: OutputStream, isCancelled: () -> Boolean): OutputStream {
        val workers = workerCount()
        if (workers == 1) return XZCompressorOutputStream(target, 0)
        return ParallelMemberCompressorOutputStream(
            target = target,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = workers,
            checkActive = { checkActive(isCancelled, "XZ") },
            encodeMember = { bytes ->
                encodeMember(bytes) { output -> XZCompressorOutputStream(output, 0) }
            }
        )
    }

    /**
     * Transfer ownership of the backing array instead of calling ByteArrayOutputStream.toByteArray(),
     * which copies every compressed member a second time. A small headroom avoids the common
     * growth-and-copy path for BZIP2/XZ framing while keeping the existing bounded worker queue.
     */
    private fun encodeMember(
        input: ByteArray,
        compressor: (OutputStream) -> OutputStream
    ): EncodedMember {
        val headroom = 64 * 1024
        val initialCapacity = (input.size.toLong() + headroom).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val output = OwnedByteArrayOutputStream(initialCapacity)
        try {
            compressor(output).use { it.write(input) }
            return output.transfer()
        } catch (error: Throwable) {
            output.resetAndClear()
            throw error
        }
    }

    private class OwnedByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun transfer(): EncodedMember {
            val result = EncodedMember(buf, count)
            // Detach the transferred array so reset/close cannot mutate worker output.
            buf = ByteArray(0)
            count = 0
            return result
        }

        fun resetAndClear() {
            buf.fill(0)
            reset()
        }
    }

    /**
     * Two workers use a second core while keeping codec working memory bounded.
     * Devices with a small application heap or only one CPU core stay on the original
     * single-stream path to avoid memory pressure and parallel-dispatch overhead.
     */
    fun workerCount(
        availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory()
    ): Int = if (availableProcessors >= 2 && maxHeapBytes >= MIN_PARALLEL_HEAP_BYTES) MAX_WORKERS else 1

    private fun checkActive(isCancelled: () -> Boolean, codec: String) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("$codec 归档压缩已取消")
        }
    }
}
"""
codec_path.write_text(codec, encoding="utf-8")

s = test_path.read_text(encoding="utf-8")
s = s.replace(
    "if (member[0] == 0x11.toByte()) Thread.sleep(80)\n                member.copyOf()",
    "if (member[0] == 0x11.toByte()) Thread.sleep(80)\n                EncodedMember(member.copyOf(), member.size)"
)
s = s.replace(
    "release.await(5, TimeUnit.SECONDS)\n                    member.copyOf()",
    "release.await(5, TimeUnit.SECONDS)\n                    EncodedMember(member.copyOf(), member.size)"
)
s = s.replace(
    "encodeMember = { it.copyOf() }",
    "encodeMember = { EncodedMember(it.copyOf(), it.size) }"
)
if "fun encodedMemberWritesOnlyItsValidBytesAndClearsTransferredBuffer()" not in s:
    s = replace_once(
        s,
        "    @Test\n    fun workerLimitUsesAtMostTwoCoresAndDoesNotInventParallelismOnSingleCore() {",
        """    @Test
    fun encodedMemberWritesOnlyItsValidBytesAndClearsTransferredBuffer() {
        val backing = byteArrayOf(9, 8, 7, 6)
        val output = ByteArrayOutputStream()
        val stream = ParallelMemberCompressorOutputStream(
            target = output,
            chunkSizeBytes = 256 * 1024,
            parallelism = 1,
            checkActive = {},
            encodeMember = { EncodedMember(backing, 2) }
        )
        stream.use { it.write(byteArrayOf(1)) }
        assertArrayEquals(byteArrayOf(9, 8), output.toByteArray())
        assertArrayEquals(ByteArray(4), backing)
    }

    @Test
    fun workerLimitUsesAtMostTwoCoresAndDoesNotInventParallelismOnSingleCore() {""",
        "encoded member ownership regression test"
    )
test_path.write_text(s, encoding="utf-8")
print("Applied canonical bounded zero-copy ownership for BZIP2/XZ encoded member buffers.")
