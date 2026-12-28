#!/usr/bin/env python3
"""Remove stale archive benchmark data after an interrupted run and verify cleanup."""
from pathlib import Path
import hashlib
import os
import zipfile

SOURCE = Path("app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt")
TEST = Path("app/src/test/java/com/example/videostego/archive/ArchiveBenchmarkCleanupTest.kt")

def once(source, old, new, label):
    if new in source and old not in source:
        return source
    if old not in source:
        raise SystemExit(f"{label}: source anchor missing")
    return source.replace(old, new, 1)

def all_exact(source, old, new, expected, label):
    count = source.count(old)
    if count == 0 and new in source:
        return source
    if count != expected:
        raise SystemExit(f"{label}: expected {expected} occurrences, found {count}")
    return source.replace(old, new)

s = SOURCE.read_text(encoding="utf-8")
if "import java.io.IOException\n" not in s and "import java.nio.file.Files\n" not in s:
    s = once(s, "import java.io.File\n", "import java.io.File\nimport java.io.IOException\nimport java.nio.file.Files\n", "cleanup imports")
elif "import java.io.IOException\n" not in s or "import java.nio.file.Files\n" not in s:
    raise SystemExit("cleanup imports: partial import set detected")
helper = r'''internal fun cleanupStaleBenchmarkDirectories(cacheDir: File): Int {
    if (!cacheDir.isDirectory) throw IOException("无法访问测速缓存目录")
    val children = cacheDir.listFiles() ?: throw IOException("无法读取测速缓存目录")
    val stale = children.filter {
        it.name.startsWith("archive-speed-") && it.isDirectory && !Files.isSymbolicLink(it.toPath())
    }
    var removed = 0
    stale.forEach { directory ->
        if (!directory.deleteRecursively() && directory.exists()) {
            throw IOException("无法清理上次测速遗留文件：${directory.name}")
        }
        if (directory.exists()) throw IOException("测速遗留目录仍然存在：${directory.name}")
        removed += 1
    }
    return removed
}

internal fun deleteBenchmarkTemporary(file: File): Boolean {
    if (!file.exists()) return true
    val deleted = if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
        file.deleteRecursively()
    } else {
        file.delete()
    }
    return deleted && !file.exists()
}

'''
if "internal fun cleanupStaleBenchmarkDirectories(" not in s and "internal fun deleteBenchmarkTemporary(" not in s:
    s = once(s, "internal object ArchiveSpeedBenchmark {", helper + "internal object ArchiveSpeedBenchmark {", "cleanup helpers")
elif "internal fun cleanupStaleBenchmarkDirectories(" not in s or "internal fun deleteBenchmarkTemporary(" not in s:
    raise SystemExit("cleanup helpers: partial helper set detected")
s = once(
    s,
    "        fun checkCancelled() {\n            if (cancelled.get()) throw InterruptedException(\"测试已取消\")\n        }\n        val parent = context.cacheDir.canonicalFile",
    "        fun checkCancelled() {\n            if (cancelled.get()) throw InterruptedException(\"测试已取消\")\n        }\n        update(\"正在清理上次异常退出遗留的测速临时文件…\")\n        checkCancelled()\n        val staleDirectoriesRemoved = cleanupStaleBenchmarkDirectories(context.cacheDir)\n        val parent = context.cacheDir.canonicalFile",
    "startup cleanup"
)
s = once(s, "                    archive.delete()", '                    check(deleteBenchmarkTemporary(archive)) { "无法清理上一轮归档文件：${archive.name}" }', "round archive cleanup")
s = all_exact(s, "                    destination.deleteRecursively()", '                    check(deleteBenchmarkTemporary(destination)) { "无法清理解压临时目录：${destination.name}" }', 4, "extraction directory cleanup")
s = all_exact(s, "                archive.delete()", '                check(deleteBenchmarkTemporary(archive)) { "无法清理归档文件：${archive.name}" }', 2, "archive final cleanup")
s = once(s, "lastCleanupSucceeded = runCatching { !root.exists() || root.deleteRecursively() }.getOrDefault(false)", "lastCleanupSucceeded = runCatching { deleteBenchmarkTemporary(root) }.getOrDefault(false)", "final cleanup verification")
SOURCE.write_text(s, encoding="utf-8")

TEST.parent.mkdir(parents=True, exist_ok=True)
TEST.write_text(r'''package com.example.videostego.archive

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveBenchmarkCleanupTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun removesOnlyStaleBenchmarkDirectoriesAndPreservesOtherCacheFiles() {
        val cache = temporary.newFolder("cache")
        val stale = File(cache, "archive-speed-abandoned")
        val nested = File(stale, "partial-output")
        assertTrue(nested.mkdirs())
        File(nested, "unfinished.bin").writeBytes(ByteArray(32))
        val unrelated = File(cache, "image-cache")
        assertTrue(unrelated.mkdirs())
        File(unrelated, "keep.bin").writeText("keep")
        File(cache, "ordinary.tmp").writeText("keep")

        assertEquals(1, cleanupStaleBenchmarkDirectories(cache))
        assertFalse(stale.exists())
        assertTrue(File(unrelated, "keep.bin").isFile)
        assertTrue(File(cache, "ordinary.tmp").isFile)
    }

    @Test
    fun returnsZeroWhenNoStaleBenchmarkDirectoriesExist() {
        val cache = temporary.newFolder("empty-cache")
        File(cache, "unrelated").mkdirs()
        assertEquals(0, cleanupStaleBenchmarkDirectories(cache))
    }

    @Test
    fun checkedDeleteReportsSuccessForMissingAndExistingFiles() {
        val cache = temporary.newFolder("delete-cache")
        val file = File(cache, "temporary.bin")
        assertTrue(deleteBenchmarkTemporary(file))
        file.writeText("temporary")
        assertTrue(deleteBenchmarkTemporary(file))
        assertFalse(file.exists())
    }

    @Test
    fun checkedDeleteRemovesNestedTemporaryDirectoryAndVerifiesAbsence() {
        val cache = temporary.newFolder("nested-delete-cache")
        val directory = File(cache, "archive-speed-round")
        val nested = File(directory, "partial/output")
        assertTrue(nested.mkdirs())
        File(nested, "unfinished.bin").writeText("partial")
        assertTrue(deleteBenchmarkTemporary(directory))
        assertFalse(directory.exists())
    }
}
''', encoding="utf-8")

checksum_file = Path("SOURCE_SHA256SUMS.txt")
archives = [p for p in Path(".").glob("*.zip") if p.is_file()]
if len(archives) != 1:
    raise SystemExit(f"Expected exactly one project ZIP, found {len(archives)}")
source_zip = archives[0]
temp = source_zip.with_suffix(".zip.tmp")
checksum_inputs = sorted(
    item for item in Path(".").rglob("*")
    if item.is_file()
    and item not in (source_zip, temp, checksum_file)
    and ".git" not in item.parts
    and ".github" not in item.parts
)
checksum_file.write_text(
    "".join(f"{hashlib.sha256(item.read_bytes()).hexdigest()}  ./{item.as_posix()}\n" for item in checksum_inputs),
    encoding="utf-8"
)
with zipfile.ZipFile(temp, "w", zipfile.ZIP_DEFLATED) as archive:
    for item in Path(".").rglob("*"):
        if item.is_file() and item not in (source_zip, temp) and ".git" not in item.parts and ".github" not in item.parts:
            archive.write(item, item.relative_to("."))
os.replace(temp, source_zip)
with zipfile.ZipFile(source_zip) as archive:
    bad = archive.testzip()
    if bad:
        raise SystemExit(f"Source ZIP integrity failure: {bad}")
print(f"Updated {source_zip} with benchmark crash recovery and cleanup tests.")
