#!/usr/bin/env python3
"""Remove stale archive benchmark data after an interrupted run and verify cleanup."""
from pathlib import Path
import os
import zipfile

SOURCE = Path("app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt")
TEST = Path("app/src/test/java/com/example/videostego/archive/ArchiveBenchmarkCleanupTest.kt")

def replace_once(source: str, old: str, new: str, label: str) -> str:
    if new in source:
        return source
    if old not in source:
        raise SystemExit(f"{label}: expected source anchor missing")
    return source.replace(old, new, 1)

s = SOURCE.read_text(encoding="utf-8")
s = replace_once(s, "import java.io.File\n", "import java.io.File\nimport java.io.IOException\nimport java.nio.file.Files\n", "cleanup imports")
helper = '''internal fun cleanupStaleBenchmarkDirectories(cacheDir: File): Int {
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
s = replace_once(s, "internal object ArchiveSpeedBenchmark {", helper + "internal object ArchiveSpeedBenchmark {", "cleanup helpers")
s = replace_once(
    s,
    "        fun checkCancelled() {\n            if (cancelled.get()) throw InterruptedException(\"测试已取消\")\n        }\n        val parent = context.cacheDir.canonicalFile",
    "        fun checkCancelled() {\n            if (cancelled.get()) throw InterruptedException(\"测试已取消\")\n        }\n        update(\"正在清理上次异常退出遗留的测速临时文件…\")\n        checkCancelled()\n        val staleDirectoriesRemoved = cleanupStaleBenchmarkDirectories(context.cacheDir)\n        val parent = context.cacheDir.canonicalFile",
    "startup stale cleanup"
)
s = replace_once(s, "                    archive.delete()\n                    val label", "                    check(deleteBenchmarkTemporary(archive)) { \"无法清理上一轮归档文件：${archive.name}\" }\n                    val label", "round archive cleanup")
s = replace_once(s, "                    destination.deleteRecursively()\n                    update(\"$name：正在解压并校验（$label）\")", "                    check(deleteBenchmarkTemporary(destination)) { \"无法清理上一轮解压目录：${destination.name}\" }\n                    update(\"$name：正在解压并校验（$label）\")", "round output pre-cleanup")
s = replace_once(s, "                    destination.deleteRecursively()\n                    val sample", "                    check(deleteBenchmarkTemporary(destination)) { \"无法清理解压结果：${destination.name}\" }\n                    val sample", "round output post-cleanup")
s = replace_once(s, "                archive.delete()\n                results += Result(name", "                check(deleteBenchmarkTemporary(archive)) { \"无法清理归档文件：${archive.name}\" }\n                results += Result(name", "archive final cleanup")
s = replace_once(s, "                    destination.deleteRecursively()\n                    update(\"$name：正在解压并校验", "                    check(deleteBenchmarkTemporary(destination)) { \"无法清理上一轮解压目录：${destination.name}\" }\n                    update(\"$name：正在解压并校验", "RAR output pre-cleanup")
s = replace_once(s, "                    destination.deleteRecursively()\n                    val sample = Sample", "                    check(deleteBenchmarkTemporary(destination)) { \"无法清理解压结果：${destination.name}\" }\n                    val sample = Sample", "RAR output post-cleanup")
s = replace_once(s, "                archive.delete()\n                results += Result(name", "                check(deleteBenchmarkTemporary(archive)) { \"无法清理归档文件：${archive.name}\" }\n                results += Result(name", "RAR archive final cleanup")
s = replace_once(s, "                appendLine(\"准备耗时：正式测试数据生成（含同步 SHA-256）${datasetGenerationMs} ms；8 MiB 预热数据生成 ${warmupDatasetGenerationMs} ms。\")", "                appendLine(\"准备耗时：正式测试数据生成（含同步 SHA-256）${datasetGenerationMs} ms；8 MiB 预热数据生成 ${warmupDatasetGenerationMs} ms。\")\n                appendLine(\"启动时清理上次异常退出遗留的测速目录：${staleDirectoriesRemoved} 个。\")", "cleanup report")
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
}
''', encoding="utf-8")

# Repack the sole project source ZIP, preserving the complete project tree.
archives = [p for p in Path(".").glob("*.zip") if p.is_file()]
if len(archives) != 1:
    raise SystemExit(f"Expected exactly one project ZIP, found {len(archives)}")
source_zip = archives[0]
temp = source_zip.with_suffix(".zip.tmp")
with zipfile.ZipFile(temp, "w", zipfile.ZIP_DEFLATED) as archive:
    for item in Path(".").rglob("*"):
        if item.is_file() and item not in (source_zip, temp) and ".git" not in item.parts and ".github" not in item.parts:
            archive.write(item, item.relative_to("."))
os.replace(temp, source_zip)
with zipfile.ZipFile(source_zip) as archive:
    bad = archive.testzip()
    if bad:
        raise SystemExit(f"Source ZIP integrity failure: {bad}")
print(f"Updated {source_zip} with crash-recovery cleanup and regression tests.")
