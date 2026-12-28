#!/usr/bin/env python3
"""Give ZIP/7Z/TAR creators explicit scan-duration callbacks and wire them to benchmark samples."""
from pathlib import Path
import os, zipfile

def replace(path, old, new, label):
    p = Path(path)
    s = p.read_text(encoding="utf-8")
    if new in s:
        return
    if old not in s:
        raise SystemExit(f"{label}: expected source anchor not found in {path}")
    p.write_text(s.replace(old, new, 1), encoding="utf-8")

def replace_variant(path, variants, new, label):
    p = Path(path)
    s = p.read_text(encoding="utf-8")
    if new in s:
        return
    for old in variants:
        if old in s:
            p.write_text(s.replace(old, new, 1), encoding="utf-8")
            return
    raise SystemExit(f"{label}: expected source anchor not found in {path}")

p="app/src/main/java/com/example/videostego/archive/Zip4jArchiveCreator.kt"
replace(p,
'''        encryptionMode: Int = 4,
        bufferSize: Int = IO_BUFFER_SIZE
    ): Result = try {
        createInternal(output, sources, compressionLevel, password, splitSizeBytes, onByteProgress, onProgress, encryptionMode, bufferSize)''',
'''        encryptionMode: Int = 4,
        bufferSize: Int = IO_BUFFER_SIZE,
        onScanTiming: ((Long) -> Unit)? = null
    ): Result = try {
        createInternal(output, sources, compressionLevel, password, splitSizeBytes, onByteProgress, onProgress, encryptionMode, bufferSize, onScanTiming)''', "ZIP public callback")
replace(p,
'''        encryptionMode: Int,
        requestedBufferSize: Int
    ): Result {''',
'''        encryptionMode: Int,
        requestedBufferSize: Int,
        onScanTiming: ((Long) -> Unit)?
    ): Result {''', "ZIP internal callback")
replace(p,
'''        onProgress(0, "正在扫描压缩条目：${output.name}")
        val sourceEntries = ArrayList<SourceEntry>()''',
'''        val scanStartedAtNanos = System.nanoTime()
        onProgress(0, "正在扫描压缩条目：${output.name}")
        val sourceEntries = ArrayList<SourceEntry>()''', "ZIP scan start")
replace(p,
'''        if (sourceEntries.isEmpty()) throw IOException("所选项目没有可压缩的内容")
        // Choose the transfer size after directory enumeration''',
'''        if (sourceEntries.isEmpty()) throw IOException("所选项目没有可压缩的内容")
        onScanTiming?.invoke(((System.nanoTime() - scanStartedAtNanos) / 1_000_000L).coerceAtLeast(1L))
        // Choose the transfer size after directory enumeration''', "ZIP scan finish")

p="app/src/main/java/com/example/videostego/archive/SevenZipArchiveCreator.kt"
new_public='''        context: Context? = null,
        onScanTiming: ((Long) -> Unit)? = null,
        onProgress: (String, Long, Long, String) -> Unit = { _, _, _, _ -> }
    ): Result = try {
        createInternal(context, sources, output, password, splitSizeBytes, bufferSize, contentCompression, codecThreads, solidMode, compressionLevel, isCancelled, onScanTiming, onProgress)'''
old_public_clean='''        context: Context? = null,
        onProgress: (String, Long, Long, String) -> Unit = { _, _, _, _ -> }
    ): Result = try {
        createInternal(context, sources, output, password, splitSizeBytes, bufferSize, contentCompression, codecThreads, solidMode, compressionLevel, isCancelled, onProgress)'''
old_public_previous='''        context: Context? = null,
        onProgress: (String, Long, Long, String) -> Unit = { _, _, _, _ -> },
        onScanTiming: ((Long) -> Unit)? = null
    ): Result = try {
        createInternal(context, sources, output, password, splitSizeBytes, bufferSize, contentCompression, codecThreads, solidMode, compressionLevel, isCancelled, onProgress, onScanTiming)'''
replace_variant(p,[old_public_previous,old_public_clean],new_public,"7Z public callback order")
new_internal='''        isCancelled: () -> Boolean,
        onScanTiming: ((Long) -> Unit)?,
        onProgress: (String, Long, Long, String) -> Unit
    ): Result {'''
old_internal_clean='''        isCancelled: () -> Boolean,
        onProgress: (String, Long, Long, String) -> Unit
    ): Result {'''
old_internal_previous='''        isCancelled: () -> Boolean,
        onProgress: (String, Long, Long, String) -> Unit,
        onScanTiming: ((Long) -> Unit)?
    ): Result {'''
replace_variant(p,[old_internal_previous,old_internal_clean],new_internal,"7Z internal callback order")
replace(p,
'''        onProgress("正在扫描待压缩项目", 0L, 0L, "正在枚举目录与文件")
        val entries = collect(sources, output, partial, isCancelled, onProgress)
        onProgress("扫描完成，准备压缩", 0L, 0L, output.name)''',
'''        val scanStartedAtNanos = System.nanoTime()
        onProgress("正在扫描待压缩项目", 0L, 0L, "正在枚举目录与文件")
        val entries = collect(sources, output, partial, isCancelled, onProgress)
        onScanTiming?.invoke(((System.nanoTime() - scanStartedAtNanos) / 1_000_000L).coerceAtLeast(1L))
        onProgress("扫描完成，准备压缩", 0L, 0L, output.name)''', "7Z scan timing")

p="app/src/main/java/com/example/videostego/archive/TarArchiveCreator.kt"
new_tar='''        bufferSize: Int = 8 * 1024 * 1024,
        onScanTiming: ((Long) -> Unit)? = null,
        onProgress: (processedBytes: Long, totalBytes: Long, entryName: String) -> Unit = { _, _, _ -> }
    ): Result {'''
old_tar_clean='''        bufferSize: Int = 8 * 1024 * 1024,
        onProgress: (processedBytes: Long, totalBytes: Long, entryName: String) -> Unit = { _, _, _ -> }
    ): Result {'''
old_tar_previous='''        bufferSize: Int = 8 * 1024 * 1024,
        onProgress: (processedBytes: Long, totalBytes: Long, entryName: String) -> Unit = { _, _, _ -> },
        onScanTiming: ((Long) -> Unit)? = null
    ): Result {'''
replace_variant(p,[old_tar_previous,old_tar_clean],new_tar,"TAR callback order")
replace(p,
'''        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        onProgress(0L, 0L, "正在扫描压缩条目")
        val entries = collectEntries(sources, isCancelled, output, partial)
        onProgress(0L, 0L, "扫描完成，准备压缩")''',
'''        val partial = File(parent, ".${output.name}.${UUID.randomUUID()}.partial")
        val scanStartedAtNanos = System.nanoTime()
        onProgress(0L, 0L, "正在扫描压缩条目")
        val entries = collectEntries(sources, isCancelled, output, partial)
        onScanTiming?.invoke(((System.nanoTime() - scanStartedAtNanos) / 1_000_000L).coerceAtLeast(1L))
        onProgress(0L, 0L, "扫描完成，准备压缩")''', "TAR scan timing")

p="app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt"
replace(p,
'''                create: (List<File>, File, (String) -> Unit) -> Unit,''',
'''                create: (List<File>, File, (String) -> Unit, (Long) -> Unit) -> Unit,''', "benchmark create callback type")
replace(p,
'''                    var scanStartedAt = 0L
                    var scanMs: Long? = null
                    val scanStage: (String) -> Unit = { stage ->
                        if (stage.contains("正在扫描") && scanStartedAt == 0L) scanStartedAt = System.nanoTime()
                        if (scanStartedAt > 0L && (stage.contains("扫描完成") || stage.contains("打开压缩流"))) {
                            scanMs = ((System.nanoTime() - scanStartedAt) / 1_000_000L).coerceAtLeast(1L)
                        }
                    }
                    val createMs = elapsed { create(runSources, archive, scanStage) }''',
'''                    var scanMs: Long? = null
                    val scanStage: (String) -> Unit = { stage -> update("$name：$stage（$label）") }
                    val createMs = elapsed { create(runSources, archive, scanStage) { duration -> scanMs = duration } }''', "benchmark structured scan capture")
replace(p,
'''{ runSources, archive, stage -> Zip4jArchiveCreator.createWithProgress(archive, runSources, zipLevel, null, null, runSources.sumOf { it.length() }, null, { _, detail -> stage(detail) }, 4, archiveBufferBytes) },''',
'''{ runSources, archive, stage, onScan -> Zip4jArchiveCreator.createWithProgress(archive, runSources, zipLevel, null, null, runSources.sumOf { it.length() }, null, { _, detail -> stage(detail) }, 4, archiveBufferBytes, onScanTiming = onScan) },''', "benchmark ZIP structured callback")
replace(p,
'''{ runSources, archive, stage ->
                        sevenZipEngine = SevenZipArchiveCreator.create(''',
'''{ runSources, archive, stage, onScan ->
                        sevenZipEngine = SevenZipArchiveCreator.create(''', "benchmark 7Z lambda")
replace(p,
'''                            onProgress = { phase, _, _, _ -> stage(phase) }
                        ).engine''',
'''                            onProgress = { phase, _, _, _ -> stage(phase) }, onScanTiming = onScan
                        ).engine''', "benchmark 7Z callback")
replace(p,
'''{ runSources, archive, stage -> TarArchiveCreator.create(runSources, archive, format, bufferSize = archiveBufferBytes, onProgress = { _, _, entry -> stage(entry) }) },''',
'''{ runSources, archive, stage, onScan -> TarArchiveCreator.create(runSources, archive, format, bufferSize = archiveBufferBytes, onProgress = { _, _, entry -> stage(entry) }, onScanTiming = onScan) },''', "benchmark TAR callback")
p=Path(p)
s=p.read_text(encoding="utf-8").replace('"未单独暴露，计入创建"', '"未测得独立扫描耗时"')
p.write_text(s, encoding="utf-8")

zips=[x for x in Path(".").glob("*.zip") if not x.name.endswith(".tmp.zip")]
if zips:
    if len(zips)!=1: raise SystemExit(f"Expected one source ZIP, found {len(zips)}")
    z=zips[0]; tmp=z.with_name(z.name+".tmp")
    with zipfile.ZipFile(tmp,"w",zipfile.ZIP_DEFLATED) as out:
        for item in Path(".").rglob("*"):
            if item.is_file() and item not in (z,tmp) and ".git" not in item.parts and ".github" not in item.parts:
                out.write(item,item.relative_to("."))
    os.replace(tmp,z)
    with zipfile.ZipFile(z) as check:
        bad=check.testzip()
        if bad: raise SystemExit(f"ZIP integrity failure: {bad}")
print("Structured archive scan timing applied successfully.")
