#!/usr/bin/env python3
"""Apply bounded multi-core GZIP/BZIP2/XZ encoding to the complete Android source."""
from pathlib import Path
import hashlib
import os
import zipfile

ROOT = Path(".")
STREAM = ROOT / "app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt"
CODEC = ROOT / "app/src/main/java/com/example/videostego/archive/ParallelArchiveCodecStreams.kt"
TAR_CREATE = ROOT / "app/src/main/java/com/example/videostego/archive/TarArchiveCreator.kt"
BENCH = ROOT / "app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt"
TASK_EXECUTOR = ROOT / "app/src/main/java/com/example/videostego/ArchiveTaskExecutor.kt"
CODEC_TEST = ROOT / "app/src/test/java/com/example/videostego/archive/ParallelArchiveCodecStreamsTest.kt"
STREAM_TEST = ROOT / "app/src/test/java/com/example/videostego/archive/ParallelMemberCompressorOutputStreamTest.kt"
for path in (STREAM, CODEC, TAR_CREATE, BENCH, TASK_EXECUTOR, CODEC_TEST, STREAM_TEST):
    if not path.is_file():
        raise SystemExit(f"Missing required archive source: {path}")

s = STREAM.read_text(encoding="utf-8")
if "private const val MAX_WORKERS = 2" in s:
    s = s.replace("private const val MAX_WORKERS = 2", "private const val MAX_WORKERS = 3", 1)
elif "private const val MAX_WORKERS = 3" not in s:
    raise SystemExit("Parallel stream worker-limit anchor missing.")
STREAM.write_text(s, encoding="utf-8")

codec = """package com.example.videostego.archive

import com.example.videostego.core.DevicePerformanceProfile
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.Deflater
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream

/** Parallel independent-member encoders for GZIP, BZIP2 and XZ streams that permit concatenation. */
internal object ParallelArchiveCodecStreams {
    private const val MAX_BZIP2_WORKERS = 3
    private const val MAX_GZIP_WORKERS = 3
    private const val MAX_XZ_WORKERS = 3
    private const val DEFAULT_WORKERS = 2
    private const val MIN_PARALLEL_HEAP_BYTES = 256L * 1024L * 1024L

    fun gzip(
        target: OutputStream,
        isCancelled: () -> Boolean,
        requestedThreads: Int = DevicePerformanceProfile.cryptoThreads()
    ): OutputStream {
        val workers = workerCount(requestedThreads = requestedThreads, maxWorkers = MAX_GZIP_WORKERS)
        if (workers == 1) return gzipMember(target)
        return ParallelMemberCompressorOutputStream(
            target = target,
            chunkSizeBytes = ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES,
            parallelism = workers,
            checkActive = { checkActive(isCancelled, "GZIP") },
            encodeMember = { bytes -> encodeMember(bytes, ::gzipMember) }
        )
    }

    private fun gzipMember(output: OutputStream): OutputStream =
        GzipCompressorOutputStream(output, GzipParameters().apply {
            setCompressionLevel(Deflater.BEST_SPEED)
        })

    fun bzip2(
        target: OutputStream,
        isCancelled: () -> Boolean,
        requestedThreads: Int = DevicePerformanceProfile.cryptoThreads()
    ): OutputStream {
        val workers = workerCount(requestedThreads = requestedThreads, maxWorkers = MAX_BZIP2_WORKERS)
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

    fun xz(
        target: OutputStream,
        isCancelled: () -> Boolean,
        requestedThreads: Int = DevicePerformanceProfile.cryptoThreads()
    ): OutputStream {
        val workers = workerCount(requestedThreads = requestedThreads, maxWorkers = MAX_XZ_WORKERS)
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

    /** Transfer the backing array without the second copy made by ByteArrayOutputStream.toByteArray(). */
    private fun encodeMember(input: ByteArray, compressor: (OutputStream) -> OutputStream): EncodedMember {
        val initialCapacity = (input.size.toLong() + 64L * 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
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
            buf = ByteArray(0)
            count = 0
            return result
        }

        fun resetAndClear() {
            buf.fill(0)
            reset()
        }
    }

    /** Keep the user's configured thread ceiling; fall back to one worker under heap pressure. */
    fun workerCount(
        availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
        requestedThreads: Int = DEFAULT_WORKERS,
        maxWorkers: Int = DEFAULT_WORKERS
    ): Int {
        val limit = maxWorkers.coerceIn(1, MAX_BZIP2_WORKERS)
        if (requestedThreads < 2 || availableProcessors < 2 || maxHeapBytes < MIN_PARALLEL_HEAP_BYTES) return 1
        return minOf(requestedThreads, availableProcessors, limit).coerceAtLeast(1)
    }

    private fun checkActive(isCancelled: () -> Boolean, codec: String) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("$codec 归档压缩已取消")
    }
}
"""
CODEC.write_text(codec, encoding="utf-8")

s = TAR_CREATE.read_text(encoding="utf-8")
old = """                        "tar.gz" -> GzipCompressorOutputStream(raw, GzipParameters().apply {
                            // Use DEFLATE's fastest real compression level rather than level 0 (STORE).
                            // Level 0 makes .tar.gz nearly as large as the raw TAR; BEST_SPEED
                            // preserves a useful compression ratio without the cost of NORMAL.
                            // GzipParameters.bufferSize is read-only in the bundled
                            // Commons Compress version; buffering is applied to the
                            // underlying stream above instead.
                            setCompressionLevel(Deflater.BEST_SPEED)
                        })"""
new = """                        // GZIP permits concatenated members. Encode independent 2 MiB
                        // members on bounded workers; standard readers still see one stream.
                        "tar.gz" -> ParallelArchiveCodecStreams.gzip(raw, isCancelled)"""
if old in s:
    s = s.replace(old, new, 1)
elif '"tar.gz" -> ParallelArchiveCodecStreams.gzip(raw, isCancelled)' not in s:
    raise SystemExit("TAR.GZ encoder anchor missing; refusing to guess.")
s = s.replace("import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream\n", "")
s = s.replace("import org.apache.commons.compress.compressors.gzip.GzipParameters\n", "")
s = s.replace("import java.util.zip.Deflater\n", "")
s = s.replace("""                        // BZIP2 and XZ permit concatenated streams. On multi-core devices,
                        // encode fixed-size independent members on two bounded workers and
                        // write completed members in order. Single-core devices keep the
                        // original single-stream encoder to avoid reset/dispatch overhead.""",
"""                        // BZIP2 and XZ also permit concatenated streams. The shared encoder
                        // caps queued members and writes completed members in source order;
                        // low-memory or thermally constrained devices use one worker.""")
TAR_CREATE.write_text(s, encoding="utf-8")

s = BENCH.read_text(encoding="utf-8")
replacements = {
    '"tar.gz" -> "Deflate compressionLevel=BEST_SPEED"':
        '"tar.gz" -> "GZIP workers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}; level=BEST_SPEED; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"',
    '"tar.bz2" -> "BZIP2 workers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = DevicePerformanceProfile.cryptoThreads())}; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"':
        '"tar.bz2" -> "BZIP2 workers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}; blockSize=1; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"',
    '"tar.xz" -> "XZ workers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = DevicePerformanceProfile.cryptoThreads())}; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"':
        '"tar.xz" -> "XZ workers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}; preset=0; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"'
}
for old, new in replacements.items():
    if old in s:
        s = s.replace(old, new, 1)
    elif new not in s:
        raise SystemExit(f"Benchmark diagnostics anchor missing: {old}")
BENCH.write_text(s, encoding="utf-8")

# Keep task diagnostics aligned with the isolated native engine name and real codec limits.
s = TASK_EXECUTOR.read_text(encoding="utf-8")
s = s.replace('engine == "7zip-26.06-jni-mt"', 'engine.startsWith("7zip-26.06-jni-mt")')
s = s.replace('"tar.gz" -> "codec=commons-compress-gzip; gzipLevel=1(best_speed)"',
              '"tar.gz" -> "codec=commons-compress-gzip-members; gzipLevel=1(best_speed); parallelMembers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}"')
s = s.replace('"tar.bz2" -> "codec=commons-compress-bzip2; blockSize=1; parallelMembers=${ParallelArchiveCodecStreams.workerCount()}"',
              '"tar.bz2" -> "codec=commons-compress-bzip2; blockSize=1; parallelMembers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}"')
s = s.replace('"tar.xz" -> "codec=commons-compress-xz; xzPreset=0; parallelMembers=${ParallelArchiveCodecStreams.workerCount()}"',
              '"tar.xz" -> "codec=commons-compress-xz; xzPreset=0; parallelMembers=${ParallelArchiveCodecStreams.workerCount(requestedThreads = com.example.videostego.core.DevicePerformanceProfile.cryptoThreads(), maxWorkers = 3)}"')
TASK_EXECUTOR.write_text(s, encoding="utf-8")

s = CODEC_TEST.read_text(encoding="utf-8")
if "import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream" not in s:
    s = s.replace(
        "import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream\n",
        "import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream\nimport org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream\nimport java.util.zip.GZIPInputStream\n",
        1
    )
if "fun gzipMemberStreamsDecodeWithJdkAndCommonsReaders()" not in s:
    marker = "    @Test\n    fun bzip2MemberStreamsDecodeToTheOriginalByteSequence() {"
    if marker not in s:
        raise SystemExit("Codec test insertion anchor missing.")
    test = """    @Test
    fun gzipMemberStreamsDecodeWithJdkAndCommonsReaders() {
        val source = ByteArray(7 * 1024 * 1024 + 73) { index ->
            ((index * 73 + (index ushr 8) + index / 31) and 0xff).toByte()
        }
        val encoded = ByteArrayOutputStream()
        ParallelArchiveCodecStreams.gzip(encoded, { false }, requestedThreads = 3).use { it.write(source) }
        assertArrayEquals(source, GZIPInputStream(ByteArrayInputStream(encoded.toByteArray())).use { it.readBytes() })
        assertArrayEquals(source, GzipCompressorInputStream(ByteArrayInputStream(encoded.toByteArray()), true).use { it.readBytes() })
    }

"""
    s = s.replace(marker, test + marker, 1)
s = s.replace("ParallelArchiveCodecStreams.bzip2(encoded) { false }",
              "ParallelArchiveCodecStreams.bzip2(encoded, { false }, requestedThreads = 3)")
s = s.replace("ParallelArchiveCodecStreams.xz(encoded) { false }",
              "ParallelArchiveCodecStreams.xz(encoded, { false }, requestedThreads = 3)")
s = s.replace("ByteArray(3 * 1024 * 1024 + 73)", "ByteArray(7 * 1024 * 1024 + 73)")
CODEC_TEST.write_text(s, encoding="utf-8")

s = STREAM_TEST.read_text(encoding="utf-8")
if "assertEquals(3, ParallelArchiveCodecStreams.workerCount(8, 1024L * 1024L * 1024L, 4, 3))" not in s:
    marker = "        assertEquals(2, ParallelArchiveCodecStreams.workerCount(8, 1024L * 1024L * 1024L, 4))"
    if marker not in s:
        raise SystemExit("Worker-policy test anchor missing.")
    s = s.replace(marker, marker + """
        assertEquals(3, ParallelArchiveCodecStreams.workerCount(8, 1024L * 1024L * 1024L, 4, 3))
        assertEquals(2, ParallelArchiveCodecStreams.workerCount(2, 1024L * 1024L * 1024L, 4, 3))
        assertEquals(1, ParallelArchiveCodecStreams.workerCount(8, 128L * 1024L * 1024L, 4, 3)""", 1)
s = s.replace("workerLimitUsesAtMostTwoCoresAndDoesNotInventParallelismOnSingleCore",
              "workerLimitUsesAtMostThreeCoresAndDoesNotInventParallelismOnSingleCore")
STREAM_TEST.write_text(s, encoding="utf-8")

report = ROOT / "第二阶段归档性能整合记录_20261228.md"
report.write_text("""# 第二阶段归档性能整合记录（2026-12-28）

## 本次集中改动

- TAR.GZ：改为独立 GZIP 成员并行压缩，仍使用 BEST_SPEED；GZIP 标准允许成员连续拼接，读取端按一个连续数据流处理。
- TAR.BZ2：保留 BZIP2 block size 1 和 2 MiB 分块，最大并行编码线程提高到 3。
- TAR.XZ：保留 XZ preset 0 和 2 MiB 分块，最大并行编码线程提高到 3。
- 三种格式均受应用性能线程设置、CPU 核心数和堆内存保护约束；低内存/单核环境仍走单线程。
- 测速诊断同步显示实际线程数、压缩等级/算法和成员分块大小；任务记录修正为识别隔离进程原生 7-Zip 的真实引擎名称。
- 新增 GZIP 多成员兼容测试（JDK 与 Commons Compress 读取器），并扩大 BZIP2/XZ 多成员往返测试数据。

## 保留范围

- ZIP、7Z、纯 TAR、RAR 的既有行为不在本次改动中；7Z 原生引擎资格失败原因继续由现有诊断记录。
- 视频隐写核心及其速度相关代码完全不改。
- 本记录只说明源码改动和新增测试覆盖；云端测试/构建结果以本阶段 GitHub Actions 记录为准，真机性能仍需在目标设备实测。
""", encoding="utf-8")

checksums = ROOT / "SOURCE_SHA256SUMS.txt"
if checksums.is_file():
    updated, seen = [], set()
    for line in checksums.read_text(encoding="utf-8").splitlines():
        if "  " not in line:
            continue
        _, shown_path = line.split("  ", 1)
        rel = shown_path[2:] if shown_path.startswith("./") else shown_path
        target = ROOT / rel
        if target.is_file():
            updated.append(f"{hashlib.sha256(target.read_bytes()).hexdigest()}  {shown_path}")
            seen.add(rel)
    for target in (STREAM, CODEC, TAR_CREATE, BENCH, TASK_EXECUTOR, CODEC_TEST, STREAM_TEST, report):
        rel = target.as_posix()
        if rel not in seen:
            updated.append(f"{hashlib.sha256(target.read_bytes()).hexdigest()}  ./{rel}")
    checksums.write_text("\n".join(updated) + "\n", encoding="utf-8")

# Repack the single complete source ZIP after editing extracted files. The build
# workflow consumes this ZIP again on later runs, so never leave it stale.
archives = [path for path in ROOT.glob("*.zip") if path.is_file()]
if len(archives) != 1:
    raise SystemExit(f"Expected exactly one project ZIP, found {len(archives)}")
source_zip = archives[0]
temp_zip = source_zip.with_suffix(".zip.tmp")
with zipfile.ZipFile(temp_zip, "w", zipfile.ZIP_DEFLATED) as archive:
    for item in ROOT.rglob("*"):
        if item.is_file() and item not in (source_zip, temp_zip) and ".git" not in item.parts and ".github" not in item.parts:
            archive.write(item, item.relative_to(ROOT))
os.replace(temp_zip, source_zip)
with zipfile.ZipFile(source_zip) as archive:
    bad_entry = archive.testzip()
    if bad_entry:
        raise SystemExit(f"Repacked source ZIP integrity failure: {bad_entry}")

assert "fun gzip(" in CODEC.read_text(encoding="utf-8")
assert "ParallelArchiveCodecStreams.gzip(raw, isCancelled)" in TAR_CREATE.read_text(encoding="utf-8")
assert "gzipMemberStreamsDecodeWithJdkAndCommonsReaders" in CODEC_TEST.read_text(encoding="utf-8")
assert "MAX_WORKERS = 3" in STREAM.read_text(encoding="utf-8")
task_text = TASK_EXECUTOR.read_text(encoding="utf-8")
assert task_text.count('engine.startsWith("7zip-26.06-jni-mt")') == 2
assert "codec=commons-compress-gzip-members" in task_text
assert "maxWorkers = 3" in task_text
assert "maxWorkers = 3" in BENCH.read_text(encoding="utf-8")
print("Integrated GZIP/BZIP2/XZ bounded parallel encoding and regression checks applied.")
