#!/usr/bin/env python3
"""Remove the redundant compressed-member byte-array copy in parallel BZIP2/XZ encoding."""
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

s = stream_path.read_text(encoding="utf-8")
s = replace_once(
    s,
    "internal class ParallelMemberCompressorOutputStream(",
    """/** Owns a codec output buffer until it has been written or discarded. */
internal class EncodedMember(
    val bytes: ByteArray,
    val length: Int
) {
    init {
        require(length in 0..bytes.size)
    }

    fun clear() = bytes.fill(0)
}

internal class ParallelMemberCompressorOutputStream(""",
    "encoded member ownership type"
)
s = replace_once(s, "private val encodeMember: (ByteArray) -> ByteArray", "private val encodeMember: (ByteArray) -> EncodedMember", "encoded member result type")
s = replace_once(s, "private val pending = ArrayDeque<Future<ByteArray>>(workerCount)", "private val pending = ArrayDeque<Future<EncodedMember>>(workerCount)", "bounded queue result type")
s = replace_once(s, "            target.write(encoded)\n        } finally {\n            encoded.fill(0)\n        }", "            target.write(encoded.bytes, 0, encoded.length)\n        } finally {\n            encoded.clear()\n        }", "write only the valid encoded bytes")
s = replace_once(s, "if (!cancelled && future.isDone) runCatching { future.get().fill(0) }", "if (!cancelled && future.isDone) runCatching { future.get().clear() }", "clear completed encoded buffers")
stream_path.write_text(s, encoding="utf-8")

s = codec_path.read_text(encoding="utf-8")
s = replace_once(
    s,
    """                val encoded = ByteArrayOutputStream(bytes.size)
                BZip2CompressorOutputStream(encoded, 1).use { it.write(bytes) }
                encoded.toByteArray()""",
    """                encodeMember(bytes) { output -> BZip2CompressorOutputStream(output, 1) }""",
    "BZIP2 backing-buffer transfer"
)
s = replace_once(
    s,
    """                val encoded = ByteArrayOutputStream(bytes.size)
                XZCompressorOutputStream(encoded, 0).use { it.write(bytes) }
                encoded.toByteArray()""",
    """                encodeMember(bytes) { output -> XZCompressorOutputStream(output, 0) }""",
    "XZ backing-buffer transfer"
)
helper = """    /**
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

"""
s = replace_once(s, "    fun workerCount(\n", helper + """    /**
     * Two workers use a second core while keeping codec working memory bounded.
     * Devices with a small application heap or only one CPU core stay on the original
     * single-stream path to avoid memory pressure and parallel-dispatch overhead.
     */
    fun workerCount(
""", "bounded codec worker policy placement")
codec_path.write_text(s, encoding="utf-8")

s = test_path.read_text(encoding="utf-8")
s = replace_once(
    s,
    "if (member[0] == 0x11.toByte()) Thread.sleep(80)\n                member.copyOf()",
    "if (member[0] == 0x11.toByte()) Thread.sleep(80)\n                EncodedMember(member.copyOf(), member.size)",
    "ordered worker test result type"
)
s = replace_once(
    s,
    "release.await(5, TimeUnit.SECONDS)\n                    member.copyOf()",
    "release.await(5, TimeUnit.SECONDS)\n                    EncodedMember(member.copyOf(), member.size)",
    "parallel worker test result type"
)
s = replace_once(s, "encodeMember = { it.copyOf() }", "encodeMember = { EncodedMember(it.copyOf(), it.size) }", "cancellation test result type")
if "fun encodedMemberWritesOnlyItsValidBytesAndClearsTransferredBuffer()" not in s:
    s = replace_once(
        s,
        "    @Test\\n    fun workerLimitUsesAtMostTwoCoresAndDoesNotInventParallelismOnSingleCore() {",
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
print("Applied bounded zero-copy ownership for BZIP2/XZ encoded member buffers.")
