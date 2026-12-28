#!/usr/bin/env python3
"""Apply the integrated benchmark control/reporting changes to the unpacked source ZIP."""
from pathlib import Path
import os
import zipfile

benchmark = Path("app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt")
s = benchmark.read_text(encoding="utf-8")

def replace_once(old: str, new: str, label: str) -> None:
    global s
    if old not in s:
        if new in s:
            return
        raise SystemExit(f"Benchmark control patch anchor missing ({label}); refusing partial update.")
    s = s.replace(old, new, 1)

replace_once(
    "    private val testSizes = longArrayOf(\n",
    "    private val activeCancellation = AtomicReference<AtomicBoolean?>(null)\n"
    "    @Volatile private var lastCleanupSucceeded: Boolean? = null\n\n"
    "    fun cancelFromNotification() { activeCancellation.get()?.set(true) }\n\n"
    "    private val testSizes = longArrayOf(\n",
    "shared cancellation state"
)
replace_once(
    "        val cancelled = AtomicBoolean(false)\n        val workerThread = AtomicReference<Thread?>()\n",
    "        val cancelled = AtomicBoolean(false)\n        activeCancellation.set(cancelled)\n        lastCleanupSucceeded = null\n        val workerThread = AtomicReference<Thread?>()\n",
    "register active benchmark"
)
replace_once(
    "        } catch (error: Exception) {\n            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)\n",
    "        } catch (error: Exception) {\n            activeCancellation.compareAndSet(cancelled, null)\n            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)\n",
    "clear cancellation after service startup failure"
)
replace_once(
    "                if (cancelled.get()) {\n                    Toast.makeText(activity, \"测试已取消，临时文件已清理\", Toast.LENGTH_LONG).show()\n",
    "                activeCancellation.compareAndSet(cancelled, null)\n"
    "                if (cancelled.get()) {\n"
    "                    val cleanupText = if (lastCleanupSucceeded == true) \"临时文件已清理\" else if (lastCleanupSucceeded == false) \"警告：临时文件清理未完成\" else \"清理状态未知\"\n"
    "                    Toast.makeText(activity, \"测试已取消，$cleanupText\", Toast.LENGTH_LONG).show()\n",
    "accurate cancellation cleanup result"
)
replace_once(
    "                results.forEach { result ->\n",
    "                val warmupSamples = results.mapNotNull { it.warmup }\n"
    "                val warmupCreateMs = warmupSamples.sumOf { it.createMs ?: 0L }\n"
    "                val warmupExtractMs = warmupSamples.sumOf { it.extractMs }\n"
    "                val warmupVerifyMs = warmupSamples.sumOf { it.verifyMs }\n"
    "                val warmupScanMs = warmupSamples.mapNotNull { it.scanMs }.sum()\n"
    "                appendLine(\"预热独立统计：${warmupSamples.size} 项；创建 ${warmupCreateMs} ms；扫描子项 ${warmupScanMs} ms；解压 ${warmupExtractMs} ms；校验 ${warmupVerifyMs} ms。预热不计入正式三次成绩。\")\n"
    "                results.forEach { result ->\n",
    "separate warmup totals"
)
replace_once(
    "        } finally {\n            root.deleteRecursively()\n        }\n",
    "        } finally {\n"
    "            lastCleanupSucceeded = runCatching { !root.exists() || root.deleteRecursively() }.getOrDefault(false)\n"
    "        }\n",
    "record cleanup outcome"
)

replace_once(
    "private data class Sample(val createMs: Long?, val extractMs: Long, val size: Long, val engine: String? = null, val verifyMs: Long = 0L, val scanMs: Long? = null, val round: Int = 0)",
    "private data class Sample(val createMs: Long?, val extractMs: Long, val size: Long, val engine: String? = null, val verifyMs: Long = 0L, val scanMs: Long? = null, val round: Int = 0, val inputBytes: Long = 0L)",
    "sample input byte tracking"
)
replace_once(
    "            val datasetGenerationMs = ((System.nanoTime() - datasetStartedAt) / 1_000_000L).coerceAtLeast(1L)\n            val totalBytes = sources.sumOf { it.length() }\n",
    """            val datasetGenerationMs = ((System.nanoTime() - datasetStartedAt) / 1_000_000L).coerceAtLeast(1L)
            val totalBytes = sources.sumOf { it.length() }
            // Warm-up exercises the engine/JIT/cache on a small sample, not another full-size pass.
            val warmupDatasetStartedAt = System.nanoTime()
            val warmupHashes = linkedMapOf<String, String>()
            val warmupSources = (0 until 8).map { index ->
                checkCancelled()
                File(root, "warmup-$index.bin").also { file ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var offset = 0L
                        val fileBytes = 1024L * 1024L
                        while (offset < fileBytes) {
                            checkCancelled()
                            val count = minOf(buffer.size.toLong(), fileBytes - offset).toInt()
                            for (i in 0 until count) {
                                val position = offset + i.toLong()
                                buffer[i] = if (position % 4096L < 3072L) {
                                    ((position / 17L + index * 11L) % 31L).toByte()
                                } else {
                                    ((position * 73L + position / 101L + index * 29L + (position ushr 7)) and 255L).toByte()
                                }
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            offset += count.toLong()
                        }
                    }
                    warmupHashes[file.name] = digest.digest().joinToString("") { "%02x".format(it) }
                }
            }
            val warmupDatasetGenerationMs = ((System.nanoTime() - warmupDatasetStartedAt) / 1_000_000L).coerceAtLeast(1L)
            val warmupBytes = warmupSources.sumOf { it.length() }
""",
    "small 8 MiB warmup dataset"
)
replace_once(
    "            fun verifyOutput(destination: File) {\n                hashes.forEach { (name, expected) ->",
    "            fun verifyOutput(destination: File, expectedHashes: Map<String, String>) {\n                expectedHashes.forEach { (name, expected) ->",
    "verify selected warmup or measured hashes"
)
replace_once(
    "                check(destination.listFiles()?.count { it.isFile } == hashes.size) { \"解压文件数量不正确\" }",
    "                check(destination.listFiles()?.count { it.isFile } == expectedHashes.size) { \"文件数量不正确\" }",
    "verify selected output count"
)
replace_once(
    "                create: (File, (String) -> Unit) -> Unit,",
    "                create: (List<File>, File, (String) -> Unit) -> Unit,",
    "roundtrip source list signature"
)
replace_once(
    "                    val label = if (round == 0) \"预热\" else \"第${round}次\"\n",
    "                    val label = if (round == 0) \"预热（8 MiB）\" else \"第${round}次\"\n                    val runSources = if (round == 0) warmupSources else sources\n                    val expectedHashes = if (round == 0) warmupHashes else hashes\n                    val runBytes = runSources.sumOf { it.length() }\n",
    "select 8 MiB warmup inputs"
)
replace_once(
    "                    val createMs = elapsed { create(archive, scanStage) }",
    "                    val createMs = elapsed { create(runSources, archive, scanStage) }",
    "use selected source list"
)
replace_once(
    "                    val verifyMs = elapsed { verifyOutput(destination) }",
    "                    val verifyMs = elapsed { verifyOutput(destination, expectedHashes) }",
    "verify matching input hashes"
)
replace_once(
    "                    val sample = Sample(createMs, extractMs, archiveSize, engine, verifyMs, scanMs, round)",
    "                    val sample = Sample(createMs, extractMs, archiveSize, engine, verifyMs, scanMs, round, runBytes)",
    "record bytes per sample"
)
replace_once(
    "val sample = Sample(null, time, archive.length(), verifyMs = verifyMs, round = round)",
    "val sample = Sample(null, time, archive.length(), verifyMs = verifyMs, round = round, inputBytes = 14L)",
    "record RAR fixture bytes"
)
replace_once(
    "{ archive, stage -> Zip4jArchiveCreator.createWithProgress(archive, sources, zipLevel, null, null, totalBytes, null, { _, detail -> stage(detail) }, 4, archiveBufferBytes) },",
    "{ runSources, archive, stage -> Zip4jArchiveCreator.createWithProgress(archive, runSources, zipLevel, null, null, runSources.sumOf { it.length() }, null, { _, detail -> stage(detail) }, 4, archiveBufferBytes) },",
    "ZIP warmup inputs"
)
replace_once(
    "{ archive, stage ->\n                        sevenZipEngine = SevenZipArchiveCreator.create(\n                            sources, archive, null, null, bufferSize = archiveBufferBytes,",
    "{ runSources, archive, stage ->\n                        sevenZipEngine = SevenZipArchiveCreator.create(\n                            runSources, archive, null, null, bufferSize = archiveBufferBytes,",
    "7Z warmup inputs"
)
replace_once(
    "{ archive, stage -> TarArchiveCreator.create(sources, archive, format, bufferSize = archiveBufferBytes, onProgress = { _, _, entry -> stage(entry) }) },",
    "{ runSources, archive, stage -> TarArchiveCreator.create(runSources, archive, format, bufferSize = archiveBufferBytes, onProgress = { _, _, entry -> stage(entry) }) },",
    "TAR warmup inputs"
)
replace_once(
    "                appendLine(\"准备耗时：测试数据生成（含同步 SHA-256）${datasetGenerationMs} ms；源文件基准哈希随数据写入完成，无额外整文件读取。\")",
    "                appendLine(\"准备耗时：正式测试数据生成（含同步 SHA-256）${datasetGenerationMs} ms；8 MiB 预热数据生成 ${warmupDatasetGenerationMs} ms。\")\n                appendLine(\"预热数据量：${warmupBytes / (1024 * 1024)} MiB；正式数据量：${totalBytes / (1024 * 1024)} MiB。预热只用于引擎/JIT/缓存热身，不再重复压缩解压整份正式数据。\")",
    "separate preparation and warmup data"
)
replace_once(
    "appendLine(\"预热独立统计：${warmupSamples.size} 项；创建 ${warmupCreateMs} ms；扫描子项 ${warmupScanMs} ms；解压 ${warmupExtractMs} ms；校验 ${warmupVerifyMs} ms。预热不计入正式三次成绩。\")",
    "appendLine(\"预热独立统计：${warmupSamples.size} 项；创建 ${warmupCreateMs} ms；扫描子项 ${warmupScanMs} ms；解压 ${warmupExtractMs} ms；校验 ${warmupVerifyMs} ms；数据生成 ${warmupDatasetGenerationMs} ms。预热不计入正式三次成绩。\")",
    "warmup aggregate includes data generation"
)
replace_once(
    "appendLine(\"预热：扫描 ${warm.scanMs?.let { \"$it ms\" } ?: \"未单独暴露，计入创建\"}；创建 ${warm.createMs ?: 0L} ms；解压 ${warm.extractMs} ms；校验 ${warm.verifyMs} ms；归档 ${warm.size / 1024} KiB\")",
    "appendLine(\"预热：输入 ${warm.inputBytes / (1024 * 1024)} MiB；扫描 ${warm.scanMs?.let { \"$it ms\" } ?: \"未单独暴露，计入创建\"}；创建 ${warm.createMs ?: 0L} ms；解压 ${warm.extractMs} ms；校验 ${warm.verifyMs} ms；归档 ${warm.size / 1024} KiB\")",
    "show warmup input size"
)


replace_once(
    "    @Volatile private var lastCleanupSucceeded: Boolean? = null\n\n    fun cancelFromNotification() { activeCancellation.get()?.set(true) }",
    "    @Volatile private var lastCleanupSucceeded: Boolean? = null\n    private val cancelRequestedAtMs = AtomicLong(0L)\n\n    fun cancelFromNotification() {\n        cancelRequestedAtMs.compareAndSet(0L, System.currentTimeMillis())\n        activeCancellation.get()?.set(true)\n    }",
    "record notification cancellation request time"
)
replace_once(
    "        activeCancellation.set(cancelled)\n        lastCleanupSucceeded = null\n",
    "        activeCancellation.set(cancelled)\n        lastCleanupSucceeded = null\n        cancelRequestedAtMs.set(0L)\n",
    "reset cancellation request timestamp"
)
replace_once(
    "                if (cancelled.compareAndSet(false, true)) {\n                    setMessage(\"正在停止当前操作并清理临时文件…\")",
    "                if (cancelled.compareAndSet(false, true)) {\n                    cancelRequestedAtMs.compareAndSet(0L, System.currentTimeMillis())\n                    setMessage(\"正在停止当前操作并清理临时文件…\")",
    "record dialog cancellation request time"
)
replace_once(
    "            }\n            activity.runOnUiThread {\n                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)",
    """            }
            if (cancelled.get()) {
                val cleanupState = when (lastCleanupSucceeded) {
                    true -> "success"
                    false -> "failed"
                    else -> "unknown"
                }
                runCatching {
                    File(activity.applicationContext.filesDir, "archive-speed-benchmark-cancellations.log").appendText(
                        "status=cancelled; requestedAtMs=${cancelRequestedAtMs.get()}; finishedAtMs=${System.currentTimeMillis()}; requestedBytes=${sizeBytes}; cleanup=${cleanupState}\\n"
                    )
                }
            }
            activity.runOnUiThread {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)""",
    "persist cancellation lifecycle and cleanup result"
)
replace_once(
    "            fun verifyOutput(destination: File, expectedHashes: Map<String, String>) {\n                expectedHashes.forEach { (name, expected) ->\n                    val output = File(destination, name)\n                    check(output.isFile && sha256(output) == expected) { \"文件校验失败：$name\" }\n                }",
    """            fun verifyOutput(destination: File, expectedHashes: Map<String, String>, expectedSizes: Map<String, Long>) {
                expectedHashes.forEach { (name, expected) ->
                    val output = File(destination, name)
                    val expectedSize = expectedSizes[name] ?: error("缺少预期文件大小：$name")
                    check(output.isFile && output.length() == expectedSize) { "文件大小校验失败：$name" }
                    check(sha256(output) == expected) { "SHA-256 内容校验失败：$name" }
                }""",
    "explicit extracted file-size and SHA-256 verification"
)
replace_once(
    "                    val expectedHashes = if (round == 0) warmupHashes else hashes\n                    val runBytes = runSources.sumOf { it.length() }",
    "                    val expectedHashes = if (round == 0) warmupHashes else hashes\n                    val expectedSizes = runSources.associate { it.name to it.length() }\n                    val runBytes = runSources.sumOf { it.length() }",
    "collect expected file sizes"
)
replace_once(
    "                    val verifyMs = elapsed { verifyOutput(destination, expectedHashes) }",
    "                    val verifyMs = elapsed { verifyOutput(destination, expectedHashes, expectedSizes) }",
    "verify sizes and hashes"
)
replace_once(
    "                        expected.forEach { (filename, contents) ->\n                            check(File(destination, filename).readText() == contents) { \"$name 文件校验失败：$filename\" }\n                        }",
    """                        expected.forEach { (filename, contents) ->
                            val extracted = File(destination, filename)
                            check(extracted.length() == contents.toByteArray().size.toLong()) { "$name 文件大小校验失败：$filename" }
                            check(extracted.readText() == contents) { "$name 文件内容校验失败：$filename" }
                        }""",
    "RAR fixture size and content verification"
)


codec = Path("app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt")
codec_text = codec.read_text(encoding="utf-8")
old_chunk = "const val DEFAULT_CHUNK_BYTES = 1024 * 1024"
new_chunk = "const val DEFAULT_CHUNK_BYTES = 2 * 1024 * 1024"
if old_chunk in codec_text:
    codec.write_text(codec_text.replace(old_chunk, new_chunk, 1), encoding="utf-8")
elif new_chunk not in codec_text:
    raise SystemExit("Parallel codec chunk-size anchor missing; refusing to change an unknown configuration.")


replace_once(
    "    private val cancelRequestedAtMs = AtomicLong(0L)\n\n    fun cancelFromNotification() {\n        cancelRequestedAtMs.compareAndSet(0L, System.currentTimeMillis())\n        activeCancellation.get()?.set(true)\n    }",
    "    private val cancelRequestedAtMs = AtomicLong(0L)\n    private val activeWorkerThread = AtomicReference<Thread?>(null)\n\n    fun cancelFromNotification() {\n        cancelRequestedAtMs.compareAndSet(0L, System.currentTimeMillis())\n        activeCancellation.get()?.set(true)\n        activeWorkerThread.get()?.interrupt()\n    }",
    "interrupt the active benchmark when notification cancel is pressed"
)
replace_once(
    "            }\n            if (cancelled.get()) {\n                val cleanupState = when (lastCleanupSucceeded) {",
    "            }\n            activeWorkerThread.compareAndSet(Thread.currentThread(), null)\n            activeCancellation.compareAndSet(cancelled, null)\n            if (cancelled.get()) {\n                val cleanupState = when (lastCleanupSucceeded) {",
    "release active worker and cancellation state"
)
replace_once(
    "        workerThread.set(worker)\n        worker.start()",
    "        workerThread.set(worker)\n        activeWorkerThread.set(worker)\n        worker.start()",
    "publish worker thread for notification cancellation"
)

benchmark.write_text(s, encoding="utf-8")

source_zips = [p for p in Path(".").glob("*.zip") if not p.name.endswith(".tmp.zip")]
if len(source_zips) != 1:
    raise SystemExit(f"Expected exactly one project ZIP, found {len(source_zips)}")
source_zip = source_zips[0]
temp = source_zip.with_name(source_zip.name + ".tmp")
with zipfile.ZipFile(temp, "w", zipfile.ZIP_DEFLATED) as archive:
    for item in Path(".").rglob("*"):
        if item.is_file() and item not in (source_zip, temp) and ".git" not in item.parts and ".github" not in item.parts:
            archive.write(item, item.relative_to("."))
os.replace(temp, source_zip)
with zipfile.ZipFile(source_zip) as archive:
    bad = archive.testzip()
    if bad:
        raise SystemExit(f"Repacked source ZIP failed integrity check: {bad}")
print("Applied benchmark notification-cancel linkage, accurate cleanup reporting, and independent warmup totals.")
