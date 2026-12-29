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
    "                                totalRead = Math.addExact(totalRead, read.toLong())\n                                if (chosen) {",
    "                                totalRead = Math.addExact(totalRead, read.toLong())\n                                processedBytes = Math.addExact(processedBytes, read.toLong())\n                                if (chosen) {",
    "7Z count skipped solid-stream bytes"
)
replace_once(
    extractor,
    "            runCatching { onProgress(count, expanded, destination.name) }",
    "            runCatching { onProgress(count, processedBytes, destination.name) }",
    "7Z final progress reports consumed bytes"
)
replace_once(
    extractor,
    "        val selected = selectedNames?.let { ZipSelectionPolicy.normalizeSelectedNames(it.toList()) }\n        return open(archive, password).use { reader ->",
    "        return open(archive, password).use { reader ->",
    "7Z preflight total independent of selected outputs"
)
replace_once(
    extractor,
    "                    val chosen = selected == null || ZipSelectionPolicy.isSelected(entry.name, false, selected)\n                    if (chosen) {\n                        if (entry.size < 0L) known = false\n                        else {",
    "                    if (entry.size < 0L) known = false\n                    else {",
    "7Z preflight counts all sequentially decoded bytes"
)
replace_once(
    extractor,
    "                            total = Math.addExact(total, entry.size)\n                        }\n                    }\n                }",
    "                        total = Math.addExact(total, entry.size)\n                    }\n                }",
    "7Z preflight total byte calculation"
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
    r"(?ms)^    private fun checkActiveIo\\(\\) \\{\\n.*?^    \\}\\n"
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
