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
    if new in source:
        print(f"{label}: already patched")
    elif old in source:
        source = source.replace(old, new, 1)
        path.write_text(source, encoding="utf-8")
        CHANGES.append(rel)
        print(f"{label}: patched")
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
    'detail.contains("正在确认归档目录") ||\n                    detail.contains("完整性校验")',
    'detail.contains("正在确认归档目录") ||\n                    detail.contains("7Z 目录") ||\n                    detail.contains("完整性校验")',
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

replace_once(
    "app/src/test/java/com/example/videostego/archive/SevenZipArchiveCreatorTest.kt",
    """    fun selectiveExtractionProgressCountsSequentiallyConsumedSkippedEntries() {""",
    """    fun selectiveExtractionProgressCountsOnlySelectedOutputBytes() {""",
    "rename 7Z selective progress test to match output-byte semantics"
)

replace_once(
    "app/src/test/java/com/example/videostego/archive/SevenZipArchiveCreatorTest.kt",
    """            assertTrue("the skipped entry must still contribute to sequential decode progress", reports.isNotEmpty())
            assertTrue("processed bytes must include the skipped entry", (reports.maxOrNull() ?: 0L) >= skipped.length() + selected.length())""",
    """            assertTrue("selected extraction should report progress", reports.isNotEmpty())
            assertEquals("progress must equal bytes written to selected output", selected.length(), reports.maxOrNull() ?: 0L)""",
    "align 7Z selective progress assertion with bytes actually written"
)

replace_once(
    "app/src/test/java/com/example/videostego/archive/SevenZipArchiveExtractorProgressTest.kt",
    """        assertTrue(declaredTotals.all { it == selected.length() })""",
    """        assertEquals(selected.length(), declaredTotals.last())
        assertTrue(declaredTotals.all { it in 0L..selected.length() })""",
    "allow unknown total during 7Z preflight and require resolved total before extraction"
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



# 2026-12-29: encrypted 7Z must never be replayed through a second decoder.
extractor = "app/src/main/java/com/example/videostego/archive/SevenZipArchiveExtractor.kt"
replace_once(
    extractor,
    "private data class NativePlan(val entryCount: Int, val totalBytes: Long)",
    "private data class NativePlan(val entryCount: Int, val totalBytes: Long, val hasEncryptedEntries: Boolean)",
    "track encrypted 7Z entries in the native extraction plan"
)
replace_once(
    extractor,
    """                } catch (nativeFailure: IOException) {
                    // A password/checksum rejection is already definitive enough to stop;
                    // do not invoke a second decoder with the same wrong secret.
                    if (nativeFailure is SevenZipPasswordOrIntegrityException ||
                        nativeFailure.message.orEmpty().contains("7Z 文件需要密码")) throw nativeFailure
                    // A failed native attempt is never allowed to contaminate the Java
                    // fallback tree. Delete without following archive-created symlinks.
                    deleteTreeNoFollow(staging.toPath())""",
    """                } catch (nativeFailure: IOException) {
                    // Encrypted entries must never be decoded a second time by the Java
                    // fallback after the native engine has already attempted them.
                    if (nativePlan.hasEncryptedEntries) {
                        if (nativeFailure is SevenZipPasswordOrIntegrityException ||
                            nativeFailure.message.orEmpty().contains("7Z 文件需要密码")) throw nativeFailure
                        if (isEncryptedDataFailure(nativeFailure)) {
                            if (password == null || password.isEmpty()) {
                                throw IOException("7Z 文件需要密码，或加密数据校验失败（归档文件也可能已损坏）", nativeFailure)
                            }
                            throw SevenZipPasswordOrIntegrityException(nativeFailure)
                        }
                        // A storage/IPC/native-runtime failure is not evidence of a bad
                        // password. Stop without replaying an expensive encrypted solid stream.
                        throw IOException(
                            "原生 7Z 加密解压失败，已停止二次解码：${nativeFailure.message ?: nativeFailure.javaClass.simpleName}",
                            nativeFailure
                        )
                    }
                    if (nativeFailure is SevenZipPasswordOrIntegrityException ||
                        nativeFailure.message.orEmpty().contains("7Z 文件需要密码")) throw nativeFailure
                    // A failed native attempt is never allowed to contaminate the Java
                    // fallback tree. Delete without following archive-created symlinks.
                    deleteTreeNoFollow(staging.toPath())""",
    "stop encrypted 7Z from being decoded twice after native failure"
)
native_helper = """    private fun isEncryptedDataFailure(error: Throwable): Boolean {
        val pending = java.util.ArrayDeque<Throwable>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        pending.add(error)
        while (pending.isNotEmpty() && seen.size < 32) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            val message = (current.javaClass.simpleName + " " + current.message.orEmpty())
                .lowercase(java.util.Locale.ROOT)
            if (listOf(
                    "wrong password", "incorrect password", "password required", "password is required",
                    "data error", "headers error", "checksum", "crc failed", "authentication",
                    "encrypted file", "cannot open encrypted", "can not open encrypted",
                    "corruptedinputexception", "密码错误", "需要密码", "加密数据校验"
                ).any(message::contains)
            ) return true
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
        return false
    }

"""
replace_once(
    extractor,
    "    private data class NativePlan(val entryCount: Int, val totalBytes: Long, val hasEncryptedEntries: Boolean)",
    native_helper + "    private data class NativePlan(val entryCount: Int, val totalBytes: Long, val hasEncryptedEntries: Boolean)",
    "classify encrypted 7Z native failures without masking storage errors"
)
replace_once(
    extractor,
    """                var count = 0
                var totalBytes = 0L
                // This is a metadata-only plan.""",
    """                var count = 0
                var totalBytes = 0L
                var hasEncryptedEntries = false
                // This is a metadata-only plan.""",
    "detect encrypted 7Z entries from headers only"
)
replace_once(
    extractor,
    """                    ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 压缩包")
                    if (entry.isAntiItem""",
    """                    ArchiveSafetyPolicy.validateEntryCount(++count, "7Z 压缩包")
                    hasEncryptedEntries = hasEncryptedEntries ||
                        entry.contentMethods?.any { it.method.name.contains("AES", ignoreCase = true) } == true
                    if (entry.isAntiItem""",
    "detect AES content methods before native extraction"
)
replace_once(
    extractor,
    "if (count == 0) null else NativePlan(count, totalBytes)",
    "if (count == 0) null else NativePlan(count, totalBytes, hasEncryptedEntries)",
    "carry encrypted-entry state into native extraction"
)

device_test = "app/src/androidTest/java/com/example/videostego/archive/NativeSevenZipDeviceSmokeTest.kt"
device_test_block = """    @Test
    fun encrypted7zUsesNativeExtractorAndWrongOrMissingPasswordStopsWithoutJavaReplay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("This encrypted 7Z smoke test requires an ARM64 Android device", Build.SUPPORTED_ABIS.contains("arm64-v8a"))
        assertTrue("APK must contain libvideostego_7zip.so", NativeSevenZipBridge.isAvailable(context))
        val root = File(context.cacheDir, "native-7zip-aes-" + System.nanoTime()).apply { mkdirs() }
        try {
            val password = "correct-device-password"
            val payload = ByteArray(2 * 1024 * 1024 + 37) { index -> ((index * 97 + index / 23 + (index ushr 4)) and 0xff).toByte() }
            val source = File(root, "encrypted-payload.bin").apply { writeBytes(payload) }
            val archive = File(root, "encrypted.7z")
            org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive, password.toCharArray()).use { output ->
                output.setContentCompression(SevenZMethod.LZMA2)
                output.putArchiveEntry(output.createArchiveEntry(source, source.name))
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
                output.closeArchiveEntry()
            }

            val correctDestination = File(root, "correct-output")
            val result = SevenZipArchiveExtractor.extract(
                archive, correctDestination, password.toCharArray(), context = context
            )
            assertTrue("Encrypted 7Z must use the native multi-thread engine, got ${result.engine}", result.engine.startsWith("7zip"))
            assertArrayEquals(payload, File(correctDestination, source.name).readBytes())

            val wrongDestination = File(root, "wrong-output")
            val wrongFailure = runCatching {
                SevenZipArchiveExtractor.extract(archive, wrongDestination, "wrong-device-password".toCharArray(), context = context)
            }.exceptionOrNull()
            assertTrue("Wrong AES password must be reported as password/integrity failure: $wrongFailure", wrongFailure is SevenZipPasswordOrIntegrityException)
            assertTrue(wrongFailure?.message.orEmpty().contains("密码错误"))
            assertTrue("Wrong-password attempt must not publish partial output", !wrongDestination.exists())

            val missingDestination = File(root, "missing-output")
            val missingFailure = runCatching {
                SevenZipArchiveExtractor.extract(archive, missingDestination, null, context = context)
            }.exceptionOrNull()
            assertTrue("Missing AES password must be reported clearly: $missingFailure", missingFailure?.message.orEmpty().contains("需要密码"))
            assertTrue("Missing-password attempt must not publish partial output", !missingDestination.exists())
            assertTrue("Failed encrypted attempts must remove staging directories", root.listFiles().orEmpty().none { it.name.endsWith(".partial") })
        } finally {
            root.deleteRecursively()
        }
    }

"""
replace_once(
    device_test,
    "    @Test\n    fun cancellationInterruptsNativeSevenZipCompression() {",
    device_test_block + "    @Test\n    fun cancellationInterruptsNativeSevenZipCompression() {",
    "add real ARM64 encrypted 7Z native extraction regression test"
)

rar = "app/src/main/java/com/example/videostego/archive/RarArchiveExtractor.kt"
replace_once(
    rar,
    "        var entryCount = 0\n        var totalBytes = 0L",
    "        var entryCount = 0\n        var totalBytes = 0L\n        var archivePasswordProtected = false",
    "track RAR archive encryption for error classification"
)
replace_once(
    rar,
    """            Archive(archiveFile, options).use { archive ->
                val headers = archive.fileHeaders""",
    """            Archive(archiveFile, options).use { archive ->
                archivePasswordProtected = runCatching { archive.isPasswordProtected() }.getOrDefault(false)
                val headers = archive.fileHeaders""",
    "detect RAR password protection from Junrar metadata"
)
replace_once(
    rar,
    """        } catch (error: Exception) {
            runCatching { staging.deleteRecursively() }
            throw error
        } finally {""",
    """        } catch (error: Exception) {
            runCatching { staging.deleteRecursively() }
            throw normalizeFailure(error, password?.isNotEmpty() == true, archivePasswordProtected)
        } finally {""",
    "show actionable RAR password failures"
)
rar_normalizer = """    /** Converts Junrar's password/header/CRC failures into an actionable result. */
    internal fun normalizeFailure(
        error: Exception,
        passwordProvided: Boolean,
        archivePasswordProtected: Boolean
    ): Exception {
        if (error is InterruptedException || error is SecurityException) return error
        val chain = ArrayList<Throwable>()
        val pending = java.util.ArrayDeque<Throwable>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        pending.add(error)
        while (pending.isNotEmpty() && chain.size < 32) {
            val current = pending.removeFirst()
            if (!seen.add(current)) continue
            chain += current
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
        val text = chain.joinToString(" ") { "${it.javaClass.simpleName} ${it.message.orEmpty()}" }
            .lowercase(java.util.Locale.ROOT)
        val passwordHint = listOf(
            "password", "wrong password", "incorrect password", "password check", "encrypted header",
            "encrypted file", "decrypt", "decryption", "密码", "口令"
        ).any(text::contains)
        val integrityHint = listOf(
            "crc", "checksum", "data error", "corrupt", "corrupted", "header error", "header crc",
            "校验", "损坏", "文件头"
        ).any(text::contains)
        if (passwordHint) {
            return IOException(
                if (passwordProvided) "RAR 密码错误，或加密数据校验失败（归档文件也可能已损坏）"
                else "RAR 文件需要密码，请输入密码",
                error
            )
        }
        if (archivePasswordProtected && integrityHint) {
            return IOException(
                if (passwordProvided) "RAR 密码错误，或加密数据校验失败（归档文件也可能已损坏）"
                else "RAR 文件需要密码，或加密数据校验失败（归档文件也可能已损坏）",
                error
            )
        }
        return error
    }

"""
replace_once(
    rar,
    "    private fun checkCancelled(isCancelled: () -> Boolean) {",
    rar_normalizer + "    private fun checkCancelled(isCancelled: () -> Boolean) {",
    "classify RAR password and encrypted integrity errors"
)

rar_test = "app/src/test/java/com/example/videostego/archive/RarArchiveExtractorTest.kt"
rar_test_block = """    @Test
    fun mapsRarPasswordAndEncryptedIntegrityFailuresToClearMessages() {
        val missing = RarArchiveExtractor.normalizeFailure(IOException("Encrypted header cannot be decoded"), false, false)
        assertTrue(missing.message.orEmpty().contains("RAR 文件需要密码"))

        val wrong = RarArchiveExtractor.normalizeFailure(IOException("Bad password"), true, false)
        assertTrue(wrong.message.orEmpty().contains("RAR 密码错误"))

        val encryptedCrc = RarArchiveExtractor.normalizeFailure(IOException("CRC check failed"), true, true)
        assertTrue(encryptedCrc.message.orEmpty().contains("RAR 密码错误"))

        val plainCrc = IOException("CRC check failed")
        assertTrue("Unencrypted corruption must not be mislabeled as a password error",
            RarArchiveExtractor.normalizeFailure(plainCrc, true, false) === plainCrc)
    }

"""
replace_once(
    rar_test,
    "    @Test\n    fun rejectsExistingDestinationWithoutChangingIt() {",
    rar_test_block + "    @Test\n    fun rejectsExistingDestinationWithoutChangingIt() {",
    "add RAR password/error classification regression tests"
)

rar_integrity = "app/src/main/java/com/example/videostego/archive/RarIntegrityTester.kt"
replace_once(
    rar_integrity,
    """        var count = 0
        var bytesRead = 0L
        Archive(file, password).use { archive ->
            val headers = archive.fileHeaders""",
    """        var count = 0
        var bytesRead = 0L
        var archivePasswordProtected = false
        try {
            Archive(file, password).use { archive ->
                archivePasswordProtected = runCatching { archive.isPasswordProtected() }.getOrDefault(false)
                val headers = archive.fileHeaders""",
    "track RAR encryption during integrity tests"
)
replace_once(
    rar_integrity,
    """            }
        }
        return Result(count, bytesRead)
    }
}""",
    """            }
            }
        } catch (error: Exception) {
            throw RarArchiveExtractor.normalizeFailure(error, password.isNotEmpty(), archivePasswordProtected)
        }
        return Result(count, bytesRead)
    }
}""",
    "normalize RAR integrity-test password errors"
)



# Kotlin CharArray has no nullable isNullOrEmpty extension.
replace_once(
    extractor,
    "if (password == null || password.isEmpty()) {",
    "if (password == null || password.isEmpty()) {",
    "use explicit nullable CharArray password check"
)

# Retain password/integrity diagnostics even when later progress lines evict them
# from the bounded recent-output window.
runner = "app/src/main/java/com/example/videostego/archive/NativeSevenZipRunner.kt"
replace_once(
    runner,
    """        val recentOutput = ArrayDeque<String>()
        val exitCode = NativeSevenZipBridge.run(
            context,
            args,
            workingDirectory.absolutePath,
            NativeSevenZipCancel { isCancelled() },
            NativeSevenZipOutput { line ->
                if (recentOutput.size >= 8) recentOutput.removeFirst()
                recentOutput.addLast(line.take(512))
                val percent = progressPercentPattern.find(line)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (percent != null) {
                    val bounded = percent.coerceIn(0, 99)
                    val bytes = if (totalBytes > 0L) totalBytes * bounded / 100L else 0L
                    val entries = (entryCount.toLong() * bounded / 100L).toInt()
                    onProgress(entries, bytes, archive.name)
                }
            }
        )""",
    """        val recentOutput = ArrayDeque<String>()
        var encryptedDiagnosticSeen = false
        val exitCode = NativeSevenZipBridge.run(
            context,
            args,
            workingDirectory.absolutePath,
            NativeSevenZipCancel { isCancelled() },
            NativeSevenZipOutput { line ->
                val lowerLine = line.lowercase(java.util.Locale.ROOT)
                if (listOf(
                        "wrong password", "data error", "headers error", "checksum",
                        "authentication", "crc failed", "encrypted file",
                        "cannot open encrypted", "can not open encrypted", "password required"
                    ).any(lowerLine::contains)
                ) encryptedDiagnosticSeen = true
                if (recentOutput.size >= 8) recentOutput.removeFirst()
                recentOutput.addLast(line.take(512))
                val percent = progressPercentPattern.find(line)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (percent != null) {
                    val bounded = percent.coerceIn(0, 99)
                    val bytes = if (totalBytes > 0L) totalBytes * bounded / 100L else 0L
                    val entries = (entryCount.toLong() * bounded / 100L).toInt()
                    onProgress(entries, bytes, archive.name)
                }
            }
        )""",
    "retain native 7Z AES diagnostics across progress output"
)
replace_once(
    runner,
    "            val encryptedDiagnostic = recentOutput.any { line ->",
    "            val encryptedDiagnostic = encryptedDiagnosticSeen || recentOutput.any { line ->",
    "use retained native encrypted-diagnostic flag"
)



# Make the RAR fixes safe to replay against an already patched source ZIP.
import re
rar_path = ROOT / "app/src/main/java/com/example/videostego/archive/RarArchiveExtractor.kt"
rar_source = rar_path.read_text(encoding="utf-8")
duplicate_var = "        var archivePasswordProtected = false\n        var archivePasswordProtected = false"
while duplicate_var in rar_source:
    rar_source = rar_source.replace(duplicate_var, "        var archivePasswordProtected = false", 1)
duplicate_assignment = (
    "                archivePasswordProtected = runCatching { archive.isPasswordProtected() }.getOrDefault(false)\n"
    "                archivePasswordProtected = runCatching { archive.isPasswordProtected() }.getOrDefault(false)"
)
while duplicate_assignment in rar_source:
    rar_source = rar_source.replace(
        duplicate_assignment,
        "                archivePasswordProtected = runCatching { archive.isPasswordProtected() }.getOrDefault(false)",
        1
    )
normalizer_pattern = re.compile(
    r"    /\*\* Converts Junrar's password/header/CRC failures into an actionable result\. \*/\n"
    r"    internal fun normalizeFailure\(.*?\n    \}\n",
    re.S
)
normalizers = normalizer_pattern.findall(rar_source)
if len(normalizers) > 1:
    first = normalizers[0]
    first_at = rar_source.find(first)
    prefix = rar_source[:first_at + len(first)]
    suffix = rar_source[first_at + len(first):]
    suffix = normalizer_pattern.sub("", suffix)
    rar_source = prefix + suffix
rar_path.write_text(rar_source, encoding="utf-8")

# RAR3 encrypted-header failures can surface as CorruptHeader/decipherer errors
# before Archive.isPasswordProtected() becomes queryable.
replace_once(
    "app/src/main/java/com/example/videostego/archive/RarArchiveExtractor.kt",
    '"encrypted file", "decrypt", "decryption", "密码", "口令"',
    '"encrypted file", "decrypt", "decryption", "decipher", "密码", "口令"',
    "recognize Junrar encrypted-header decipherer failures"
)
replace_once(
    "app/src/main/java/com/example/videostego/archive/RarArchiveExtractor.kt",
    "        if (archivePasswordProtected && integrityHint) {",
    "        val headerFailure = text.contains(\"header\") || text.contains(\"文件头\")\n"
    "        if (integrityHint && (archivePasswordProtected || headerFailure)) {",
    "classify RAR encrypted-header CRC failures before archive metadata is available"
)
replace_once(
    "app/src/main/java/com/example/videostego/archive/RarArchiveExtractor.kt",
    """                if (passwordProvided) "RAR 密码错误，或加密数据校验失败（归档文件也可能已损坏）"
                else "RAR 文件需要密码，或加密数据校验失败（归档文件也可能已损坏）",""",
    """                when {
                    passwordProvided -> "RAR 密码错误，或加密数据校验失败（归档文件也可能已损坏）"
                    archivePasswordProtected -> "RAR 文件需要密码，或加密数据校验失败（归档文件也可能已损坏）"
                    else -> "RAR 文件可能需要密码，或文件头校验失败（归档文件也可能已损坏）"
                },""",
    "give an actionable but non-categorical RAR encrypted-header message"
)

replace_once(
    "app/src/test/java/com/example/videostego/archive/RarArchiveExtractorTest.kt",
    """        val wrong = RarArchiveExtractor.normalizeFailure(IOException("Bad password"), true, false)
        assertTrue(wrong.message.orEmpty().contains("RAR 密码错误"))

        val encryptedCrc""",
    """        val wrong = RarArchiveExtractor.normalizeFailure(IOException("Bad password"), true, false)
        assertTrue(wrong.message.orEmpty().contains("RAR 密码错误"))

        val missingHeaderPassword = RarArchiveExtractor.normalizeFailure(
            IOException("CorruptHeaderException: header CRC failed"), false, false
        )
        assertTrue(missingHeaderPassword.message.orEmpty().contains("可能需要密码"))

        val wrongHeaderPassword = RarArchiveExtractor.normalizeFailure(
            IOException("CorruptHeaderException: header CRC failed"), true, false
        )
        assertTrue(wrongHeaderPassword.message.orEmpty().contains("RAR 密码错误"))

        val encryptedCrc""",
    "test RAR3 encrypted-header wrong/missing password diagnostics"
)

audit_note = ROOT / "归档AES与多格式密码审计补充记录_20261229.md"
audit_note.write_text("""# 归档 AES 与多格式密码审计补充记录（2026-12-29）

## 本轮源码审计发现

1. 7Z AES 解压已接入隔离进程原生 7-Zip，但原生引擎在某些错误情况下会回退到 Commons Compress。对于已经开始尝试解码的加密条目，这可能导致同一个固实 AES 归档再次完整解码，表现为耗时异常。
2. 原生 7-Zip 只保留最近 8 行输出；错误提示如果早于后续进度行，可能被挤出诊断窗口，导致错误密码提示不稳定。
3. RAR/RAR5 解压与完整性检查直接暴露 Junrar 的部分底层异常，错误密码、加密头校验失败和普通损坏的提示不够清楚。
4. ZIP AES 通过 Zip4j 单一解码路径处理；TAR、GZIP、BZIP2、XZ 不具备密码解密路径，不存在 ZIP/7Z 式 AES 解码回退问题。任务级重试仍只允许明确的临时 I/O 错误。

## 本轮源码调整

- 7Z 预读条目元数据时识别 AES 内容方法；原生引擎一旦尝试加密条目，失败后不再交给第二个解码器重放。
- 将原生失败区分为密码/加密数据校验错误与存储、IPC、原生运行时错误；避免把所有错误都误报成密码错误。
- 将密码/校验诊断改为跨进度输出保留，即使后续进度行超过最近输出窗口，也不会丢失错误类别。
- 增加 ARM64 Android 设备测试源码：正确密码必须走原生 7-Zip 并校验输出；错误密码和缺少密码必须拒绝发布部分文件。
- RAR/RAR5 解压和完整性检查统一整理密码、加密头、CRC/校验失败提示；同时覆盖 RAR3 加密头解密器初始化失败。
- 保留 ZIP/7Z 创建路径、RAR 不创建边界、隐写核心和测速弹窗 UI；未升级依赖。

## 验证边界

- 源码包内新增 ZIP/7Z/RAR 测试源码；是否通过以本次 GitHub Actions 项目级测试和构建结果为准。
- Android ARM64 原生 AES 设备测试源码需要在真实 ARM64 Android 设备运行；GitHub 编译通过不等于真机测试通过。
- 当前项目测试资源没有真实加密 RAR/RAR5 样本，因此 RAR 错误密码映射有分类单元测试，但不声称已完成真实加密 RAR 引擎测试。
- 未在本轮重新测量 7Z AES 真机耗时；没有生成虚构速度或中位数。
""", encoding="utf-8")
