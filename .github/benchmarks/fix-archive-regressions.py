from pathlib import Path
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
replace_once(
    extractor,
    "        var expanded = 0L\n        var totalRead = 0L",
    "        var expanded = 0L\n        var processedBytes = 0L\n        var totalRead = 0L",
    "7Z decoded-progress counter"
)
replace_once(
    extractor,
    "                        onProgressWithTotal(count, expanded, declaredTotalBytes, name)\n                        onProgress(count, expanded, name)",
    "                        onProgressWithTotal(count, processedBytes, declaredTotalBytes, name)\n                        onProgress(count, processedBytes, name)",
    "7Z progress reports consumed bytes"
)
replace_once(
    extractor,
    "            runCatching { onProgress(count, expanded, destination.name) }",
    "            runCatching { onProgress(count, processedBytes, destination.name) }",
    "7Z final progress reports consumed bytes"
)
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

# Progress callbacks and result.bytesWritten use the same meaning: bytes
# actually written to selected outputs. Skipped solid-stream bytes are read
# internally for decoding, but must not inflate visible output progress.
progress_path = ROOT / extractor
progress_source = progress_path.read_text(encoding="utf-8")
progress_inside = """                                totalRead = Math.addExact(totalRead, read.toLong())
                                if (chosen) {
                                    processedBytes = Math.addExact(processedBytes, read.toLong())"""
progress_outside = """                                totalRead = Math.addExact(totalRead, read.toLong())
                                processedBytes = Math.addExact(processedBytes, read.toLong())
                                if (chosen) {"""
if progress_inside in progress_source:
    print("7Z selected-output progress: already counts only bytes written")
elif progress_outside in progress_source:
    progress_source = progress_source.replace(progress_outside, progress_inside, 1)
    progress_path.write_text(progress_source, encoding="utf-8")
    CHANGES.append(extractor)
    print("7Z selected-output progress: restored counter inside selected-entry branch")
else:
    raise SystemExit("Unexpected source anchor in " + extractor + ": selected-output progress")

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

parallel = "app/src/main/java/com/example/videostego/archive/ParallelMemberCompressorOutputStream.kt"
for old, new, label in [
    ("            checkActive()\n            val copy = minOf(remaining, chunk.size - used)", "            checkActiveIo()\n            val copy = minOf(remaining, chunk.size - used)", "parallel stream chunk cancellation"),
    ("        checkActive()\n        if (used > 0) submitChunk()", "        checkActiveIo()\n        if (used > 0) submitChunk()", "parallel stream flush cancellation"),
    ("        checkActive()\n    }\n\n    private fun submitChunk()", "        checkActiveIo()\n    }\n\n    private fun submitChunk()", "parallel stream writable guard"),
    ("        checkActive()\n        // Apply back-pressure", "        checkActiveIo()\n        // Apply back-pressure", "parallel stream back-pressure cancellation"),
    ("            checkActive()\n            drainOne()", "            checkActiveIo()\n            drainOne()", "parallel stream drain cancellation"),
    ("                checkActive()\n                try {\n                    completed = future.get", "                checkActiveIo()\n                try {\n                    completed = future.get", "parallel stream pending wait cancellation"),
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
import re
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
