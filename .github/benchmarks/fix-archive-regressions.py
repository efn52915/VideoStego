from pathlib import Path
import re
import hashlib

ROOT = Path(".")
CHANGES = []

def replace_once(rel, old, new, label):
    path = ROOT / rel
    if not path.is_file():
        raise SystemExit(f"Required source missing: {rel}")
    source = path.read_text(encoding="utf-8")
    if old in source:
        source = source.replace(old, new, 1)
        path.write_text(source, encoding="utf-8")
        CHANGES.append(rel)
        print(f"{label}: patched")
    elif new in source:
        print(f"{label}: already patched")
    else:
        raise SystemExit(f"Unexpected source anchor in {rel}: {label}")

replace_once(
    "app/src/test/java/com/example/videostego/archive/ArchivePasswordRetryIntegrationTest.kt",
    'assertTrue("wrong 7Z AES password/checksum ambiguity must be explained", failure?.message.orEmpty().contains("密码错误") || failure?.cause?.message.orEmpty().contains("密码错误"))',
    'assertTrue("wrong 7Z AES password/checksum ambiguity must be explained: type=${failure?.javaClass?.name}, message=${failure?.message}, cause=${failure?.cause?.javaClass?.name}: ${failure?.cause?.message}", failure?.message.orEmpty().contains("密码错误") || failure?.cause?.message.orEmpty().contains("密码错误"))',
    "7Z wrong-password failure diagnostics"
)

extractor = "app/src/main/java/com/example/videostego/archive/SevenZipArchiveExtractor.kt"
encrypted_old = "activeSevenZipEntryEncrypted = entry.contentMethods.any { it.method.name.contains(\"AES\", ignoreCase = true) }"
encrypted_intermediate = "activeSevenZipEntryEncrypted = entry.contentMethods.orEmpty().any { it.method.name.contains(\"AES\", ignoreCase = true) }"
encrypted_new = "activeSevenZipEntryEncrypted = entry.contentMethods?.any { it.method.name.contains(\"AES\", ignoreCase = true) } == true"
extractor_path = ROOT / extractor
extractor_source = extractor_path.read_text(encoding="utf-8")
if encrypted_old in extractor_source:
    extractor_source = extractor_source.replace(encrypted_old, encrypted_new, 1)
    extractor_path.write_text(extractor_source, encoding="utf-8")
    CHANGES.append(extractor)
    print("7Z optional content-method metadata: patched")
elif encrypted_intermediate in extractor_source:
    extractor_source = extractor_source.replace(encrypted_intermediate, encrypted_new, 1)
    extractor_path.write_text(extractor_source, encoding="utf-8")
    CHANGES.append(extractor)
    print("7Z optional content-method metadata: corrected intermediate patch")
elif encrypted_new in extractor_source:
    print("7Z optional content-method metadata: already patched")
else:
    raise SystemExit("Unexpected source anchor in " + extractor + ": 7Z optional content-method metadata")
# The progress counter must represent bytes actually written to selected outputs.
# Some earlier source revisions used a separate processedBytes counter; accept that
# form only when its increment is inside the chosen-entry branch.
progress_path = ROOT / extractor
progress_source = progress_path.read_text(encoding="utf-8")
consume_at = progress_source.find("totalRead = Math.addExact(totalRead, read.toLong())")
chosen_at = progress_source.find("if (chosen) {", consume_at)
if consume_at < 0 or chosen_at < 0:
    raise SystemExit("Unexpected 7Z entry-consumption block; refusing to guess progress semantics")

processed_inside = """                                totalRead = Math.addExact(totalRead, read.toLong())
                                if (chosen) {
                                    processedBytes = Math.addExact(processedBytes, read.toLong())
                                    expanded = Math.addExact(expanded, read.toLong())"""
processed_outside = """                                totalRead = Math.addExact(totalRead, read.toLong())
                                processedBytes = Math.addExact(processedBytes, read.toLong())
                                if (chosen) {
                                    expanded = Math.addExact(expanded, read.toLong())"""
if "processedBytes" in progress_source:
    if processed_outside in progress_source:
        progress_source = progress_source.replace(processed_outside, processed_inside, 1)
        progress_path.write_text(progress_source, encoding="utf-8")
        CHANGES.append(extractor)
        print("7Z selected-output progress: moved processedBytes inside chosen-entry branch")
    elif processed_inside in progress_source:
        print("7Z selected-output progress: processedBytes already counts chosen outputs only")
    else:
        raise SystemExit("7Z processedBytes counter is not in a recognized safe location")
    counter = "processedBytes"
else:
    expanded_at = progress_source.find("expanded = Math.addExact(expanded, read.toLong())", consume_at)
    chosen_end = progress_source.find("\n                                }", chosen_at)
    if expanded_at <= chosen_at or chosen_end < expanded_at:
        raise SystemExit("7Z expanded counter is not confined to selected output writes")
    counter = "expanded"
    print("7Z selected-output progress: expanded counter already confined to chosen outputs")

required_callbacks = (
    f"onProgressWithTotal(count, {counter}, declaredTotalBytes, name)",
    f"onProgress(count, {counter}, name)",
)
if any(anchor not in progress_source for anchor in required_callbacks):
    raise SystemExit("7Z progress callbacks do not use the selected-output byte counter")
print("7Z progress callbacks and Result.bytesWritten semantics verified")


def replace_region(rel, start_marker, end_marker, replacement, label):
    path = ROOT / rel
    source = path.read_text(encoding="utf-8")
    start = source.find(start_marker)
    end = source.find(end_marker, start + len(start_marker)) if start >= 0 else -1
    if start < 0 or end < 0:
        if replacement.strip() in source:
            print(f"{label}: already patched")
            return
        raise SystemExit(f"Unexpected source region in {rel}: {label}")
    source = source[:start] + replacement + source[end:]
    path.write_text(source, encoding="utf-8")
    CHANGES.append(rel)
    print(f"{label}: patched")

# Give SevenZFile a private password copy: closing a metadata-only reader must
# never clear the caller's password before the actual extraction starts.
replace_region(
    extractor,
    "    private fun open(file: File, password: CharArray?): SevenZFile {",
    "\n\n    private data class NativePlan",
    """    private fun open(file: File, password: CharArray?): SevenZFile {
        val passwordCopy = password?.takeIf { it.isNotEmpty() }?.copyOf()
        if (file.name.endsWith(".7z.001", true)) {
            val channel = SevenZipMultiVolumeChannel.open(file)
            return try {
                val builder = SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setMaxMemoryLimitKb(128 * 1024)
                if (passwordCopy != null) builder.setPassword(passwordCopy)
                builder.get()
            } catch (error: Exception) {
                passwordCopy?.fill('\\u0000')
                runCatching { channel.close() }
                throw error
            }
        }
        return try {
            if (passwordCopy == null) SevenZFile(file) else SevenZFile(file, passwordCopy)
        } catch (error: Exception) {
            passwordCopy?.fill('\\u0000')
            throw error
        }
    }""",
    "7Z password array ownership"
)

replace_once(
    extractor,
    """        try {
            val nativePlan = if (context != null""",
    """        try {
            onProgressWithTotal(0, 0L, 0L, "正在读取 7Z 目录并计算总量")
            val nativePlan = if (context != null""",
    "7Z preflight progress visibility"
)

replace_once(
    extractor,
    """                // Progress measures decompressed stream bytes consumed, not only bytes
                // written to selected outputs. Solid 7Z entries before a selected item
                // still have to be decoded and otherwise make selective extraction look stuck.""",
    """                // Visible progress counts bytes actually written to selected outputs.
                // Skipped solid-stream bytes are still consumed and tracked by totalRead
                // for safety limits, but are not added to the user's output-byte counter.""",
    "7Z selective progress semantics comment"
)

replace_once(
    extractor,
    """        val checksumFailure = chain.any {
            val message = it.message.orEmpty()
            message.contains("checksum", true) || message.contains("crc", true) || message.contains("authentication", true)
        }
        val passwordException = chain.any {""",
    """        val checksumFailure = chain.any {
            val message = it.message.orEmpty()
            message.contains("checksum", true) || message.contains("crc", true) || message.contains("authentication", true)
        }
        // LZMA/XZ may report a wrong 7Z AES password as CorruptedInputException.
        val compressedDataCorruption = chain.any {
            it.javaClass.simpleName.contains("CorruptedInputException", true) ||
                it.message.orEmpty().contains("compressed data is corrupt", true)
        }
        val passwordException = chain.any {""",
    "7Z AES compressed-data corruption classification"
)
replace_once(
    extractor,
    "if ((checksumFailure || passwordException) && (encryptedEntry || (password != null && password.isNotEmpty()))) {",
    "if ((checksumFailure || passwordException || compressedDataCorruption) &&\n            (encryptedEntry || (password != null && password.isNotEmpty()))) {",
    "7Z AES wrong-password ambiguity classification"
)

replace_region(
    extractor,
    "    private fun inspectExtractionPlan(archive: File, password: CharArray?, selectedNames: Set<String>?): ExtractionPlan {",
    "\n    private fun normalizeSevenZipFailure",
    """    private fun inspectExtractionPlan(archive: File, password: CharArray?, selectedNames: Set<String>?): ExtractionPlan {
        val selected = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }
        return open(archive, password).use { reader ->
            var count = 0
            var total = 0L
            var known = true
            for (entry in reader.getEntries()) {
                ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 压缩包")
                if (!entry.isDirectory &&
                    (selected == null || ZipSelectionPolicy.isSelected(entry.name, false, selected))) {
                    if (entry.size < 0L) known = false
                    else {
                        ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "7Z 包内文件")
                        ArchiveSafetyPolicy.validateDeclaredTotalSize(total, entry.size, "7Z 压缩包")
                        total = Math.addExact(total, entry.size)
                    }
                }
            }
            if (count == 0) throw IOException("7Z 压缩包没有可读取的条目")
            ExtractionPlan(count, total, known)
        }
    }
""",
    "7Z selected-output preflight total"
)



replace_once(
    "app/src/main/java/com/example/videostego/ArchiveTaskExecutor.kt",
    """                    val effectiveCodecWorkers = ParallelArchiveCodecStreams.workerCount(
                        requestedThreads = requestedCodecThreads, maxWorkers = 3
                    )""",
    """                    val effectiveCodecWorkers = if (format == "tar") 0 else ParallelArchiveCodecStreams.workerCount(
                        requestedThreads = requestedCodecThreads, maxWorkers = 3
                    )""",
    "plain TAR codec-worker diagnostic"
)


replace_once(
    "app/src/main/java/com/example/videostego/ArchiveTaskExecutor.kt",
    """                detail.contains("正在检查中央目录") || detail.contains("正在确认归档目录") ||
                    detail.contains("完整性校验") || detail.contains("正在校验") -> "verification" """,
    """                detail.contains("正在检查中央目录") || detail.contains("正在确认归档目录") ||
                    detail.contains("7Z 目录") || detail.contains("完整性校验") ||
                    detail.contains("正在校验") -> "verification" """,
    "7Z directory preflight is measured separately from extraction throughput"
)

replace_once(
    "app/src/main/java/com/example/videostego/FileManagerActivity.kt",
    """                        val displayPercent = when {
                            archiveFormat == com.example.videostego.archive.ArchiveFormat.ZIP -> countOrPercent.coerceIn(0, 99)
                            archiveFormat == com.example.videostego.archive.ArchiveFormat.SEVEN_ZIP && total > 0L ->
                                ((bytes.coerceAtMost(total).toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                            else -> 0
                        }""",
    """                        val displayPercent = if (
                            archiveFormat in setOf(
                                com.example.videostego.archive.ArchiveFormat.ZIP,
                                com.example.videostego.archive.ArchiveFormat.SEVEN_ZIP
                            ) && total > 0L
                        ) {
                            ((bytes.coerceAtMost(total).toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                        } else 0""",
    "selected archive import progress derives percent from actual bytes"
)

replace_once(
    "app/src/main/java/com/example/videostego/FileManagerActivity.kt",
    """                    onProgress = { countOrPercent, bytes, name ->
                        val displayPercent = if (archiveFormat == com.example.videostego.archive.ArchiveFormat.ZIP) {
                            countOrPercent.coerceIn(0, 99)
                        } else 0 // 没有可靠总量的格式只显示已处理字节数，不伪造百分比。
                        progress(displayPercent, "提取 $name · ${formatSize(bytes)}")
                    }""",
    """                    onProgress = { countOrPercent, bytes, name ->
                        // This callback has no declared total; countOrPercent is an entry count, not a percent.
                        progress(0, "提取 $name · 条目 $countOrPercent · ${formatSize(bytes)}")
                    }""",
    "selected archive import never treats entry count as percent"
)

test_path = ROOT / "app/src/test/java/com/example/videostego/archive/ParallelMemberCompressorOutputStreamTest.kt"
test_source = test_path.read_text(encoding="utf-8")
test_pattern = re.compile(
    r"(?ms)^    @Test\n    fun cancellationWipesPendingPlaintextBeforeWorkerReturns\(\) \{.*?^    \}\n"
)
test_matches = list(test_pattern.finditer(test_source))
if not test_matches:
    raise SystemExit("Required parallel codec plaintext-cancellation regression test is missing")
if len(test_matches) > 1:
    for match in reversed(test_matches[1:]):
        test_source = test_source[:match.start()] + test_source[match.end():]
    test_path.write_text(test_source, encoding="utf-8")
    CHANGES.append(str(test_path.relative_to(ROOT)))
    print(f"Removed {len(test_matches) - 1} duplicate plaintext-cancellation test definitions")
else:
    print("Parallel codec plaintext-cancellation regression test already exists exactly once")

replace_once(
    "app/src/test/java/com/example/videostego/archive/ParallelMemberCompressorOutputStreamTest.kt",
    """        assertTrue("worker should still be waiting until released", returned.count == 1L)
        release.countDown()""",
    """        assertTrue("worker should still be waiting until released", returned.count == 1L)
        Thread.interrupted()
        release.countDown()""",
    "clear caller interrupt before awaiting codec worker cleanup"
)


parallel = "app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt"
replace_once(
    parallel,
    """    private val pending = ArrayDeque<Future<EncodedMember>>(workerCount)
    private val executor: ExecutorService = Executors.newFixedThreadPool(workerCount, CodecThreadFactory())""",
    """    private val pending = ArrayDeque<Future<EncodedMember>>(workerCount)
    // Keep a reference to every submitted plaintext chunk so cancellation can wipe it
    // even when Future.cancel prevents the worker callable from ever starting.
    private val pendingInputs = java.util.IdentityHashMap<Future<EncodedMember>, ByteArray>()
    private val executor: ExecutorService = Executors.newFixedThreadPool(workerCount, CodecThreadFactory())""",
    "parallel codec pending-input ownership"
)
replace_once(
    parallel,
    """        try {
            pending.addLast(executor.submit<EncodedMember> {
                try {
                    val encoded = encodeMember(input)
                    // Some codecs may finish after Future.cancel(true); clear output before discarding it.
                    if (aborted || Thread.currentThread().isInterrupted) {
                        encoded.clear()
                        throw InterruptedException("归档并行编码任务已取消")
                    }
                    encoded
                } finally {
                    input.fill(0)
                }
            })
        } catch (error: Throwable) {
            input.fill(0)
            throw IOException("无法提交归档并行编码任务", error)
        }""",
    """        var submitted: Future<EncodedMember>? = null
        try {
            val future = executor.submit<EncodedMember> {
                try {
                    val encoded = encodeMember(input)
                    // Some codecs may finish after Future.cancel(true); clear output before discarding it.
                    if (aborted || Thread.currentThread().isInterrupted) {
                        encoded.clear()
                        throw InterruptedException("归档并行编码任务已取消")
                    }
                    encoded
                } finally {
                    input.fill(0)
                }
            }
            submitted = future
            pendingInputs[future] = input
            pending.addLast(future)
        } catch (error: Throwable) {
            submitted?.cancel(true)
            submitted?.let { pendingInputs.remove(it) }
            input.fill(0)
            throw IOException("无法提交归档并行编码任务", error)
        }""",
    "parallel codec pending-input tracking"
)
replace_once(
    parallel,
    """        try {
            checkActive()
            target.write(encoded.bytes, 0, encoded.length)""",
    """        try {
            checkActiveIo()
            target.write(encoded.bytes, 0, encoded.length)""",
    "normalize cancellation after codec future completion"
)

replace_once(
    parallel,
    """        val future = pending.removeFirst()
        val encoded = try {""",
    """        val future = pending.removeFirst()
        val pendingInput = pendingInputs.remove(future)
        val encoded = try {""",
    "parallel codec drain input ownership"
)
replace_once(
    parallel,
    """        } catch (error: ExecutionException) {
            val cause = error.cause ?: error
            if (cause is IOException) throw cause
            throw IOException("归档压缩成员编码失败", cause)
        }
        try {
            checkActive()
            target.write(encoded.bytes, 0, encoded.length)""",
    """        } catch (error: ExecutionException) {
            val cause = error.cause ?: error
            if (cause is IOException) throw cause
            throw IOException("归档压缩成员编码失败", cause)
        } finally {
            // Also covers cancellation before the worker callable starts.
            pendingInput?.fill(0)
        }
        try {
            checkActive()
            target.write(encoded.bytes, 0, encoded.length)""",
    "parallel codec drain input wipe"
)
replace_once(
    parallel,
    """        pending.forEach { future ->
            val cancelled = future.cancel(true)
            // Completed futures may still retain a compressed byte array; clear it
            // immediately instead of waiting for the queue and task graph to be GC'd.
            if (!cancelled && future.isDone) runCatching { future.get().clear() }
        }
        pending.clear()
        executor.shutdownNow()""",
    """        pending.forEach { future ->
            val pendingInput = pendingInputs.remove(future)
            val cancelled = future.cancel(true)
            // Wipe plaintext even if cancellation prevents the callable from starting.
            pendingInput?.fill(0)
            // Completed futures may still retain a compressed byte array; clear it
            // immediately instead of waiting for the queue and task graph to be GC'd.
            if (!cancelled && future.isDone) runCatching { future.get().clear() }
        }
        pending.clear()
        pendingInputs.clear()
        executor.shutdownNow()""",
    "parallel codec abort input wipe"
)

parallel = "app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt"
for old, new, label in [
    ("            checkActive()\n            val copy = minOf(remaining, chunk.size - used)", "            checkActiveIo()\n            val copy = minOf(remaining, chunk.size - used)", "parallel stream chunk cancellation"),
    ("        checkActive()\n        if (used > 0) submitChunk()", "        checkActiveIo()\n        if (used > 0) submitChunk()", "parallel stream flush cancellation"),
    ("        checkActive()\n    }\n\n    private fun submitChunk()", "        checkActiveIo()\n    }\n\n    private fun submitChunk()", "parallel stream writable guard"),
    ("        checkActive()\n        // Apply back-pressure", "        checkActiveIo()\n        // Apply back-pressure", "parallel stream back-pressure cancellation"),
    ("            checkActive()\n            drainOne()", "            checkActiveIo()\n            drainOne()", "parallel stream drain cancellation"),
    ("                checkActiveIo()\n                try {\n                    completed = future.get", "                checkActive()\n                try {\n                    completed = future.get", "preserve pending future cancellation path"),
]:
    replace_once(parallel, old, new, label)

insert_anchor = "    private fun ensureWritable() {"
helper = """    private fun checkActiveIo() {
        try {
            checkActive()
        } catch (error: InterruptedException) {
            throw InterruptedIOException("归档并行编码等待被取消").also { it.initCause(error) }
        }
    }

"""
parallel_path = ROOT / parallel
parallel_source = parallel_path.read_text(encoding="utf-8")
# Earlier stages could insert the same helper more than once before this
# final synchronization step. Keep exactly one complete definition.
helper_pattern = re.compile(
    r"(?ms)^    private fun checkActiveIo\(\) \{\n.*?^    \}\n"
)
helper_matches = list(helper_pattern.finditer(parallel_source))
if len(helper_matches) > 1:
    first = helper_matches[0]
    tail = parallel_source[first.end():]
    for match in reversed(helper_matches[1:]):
        parallel_source = parallel_source[:match.start()] + parallel_source[match.end():]
    parallel_path.write_text(parallel_source, encoding="utf-8")
    CHANGES.append(parallel)
    print(f"parallel stream cancellation helper: removed {len(helper_matches) - 1} duplicate definition(s)")
elif len(helper_matches) == 1:
    print("parallel stream cancellation exception normalization: already patched (single definition)")
else:
    if insert_anchor not in parallel_source:
        raise SystemExit("Unexpected source anchor in " + parallel + ": parallel stream cancellation exception normalization")
    parallel_source = parallel_source.replace(insert_anchor, helper + insert_anchor, 1)
    parallel_path.write_text(parallel_source, encoding="utf-8")
    CHANGES.append(parallel)
    print("parallel stream cancellation exception normalization: patched")

# Refresh checksums for every modified source file.
manifest = ROOT / "SOURCE_SHA256SUMS.txt"
if manifest.exists():
    lines = manifest.read_text(encoding="utf-8").splitlines()
    for rel in sorted(set(CHANGES)):
        path = ROOT / rel
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        prefix = "./" + rel
        for index, line in enumerate(lines):
            if line.endswith("  " + prefix):
                lines[index] = digest + "  " + prefix
                break
        else:
            lines.append(digest + "  " + prefix)
    manifest.write_text("\n".join(lines) + "\n", encoding="utf-8")

print("7Z metadata, selective progress, and parallel cancellation fixes applied.")
