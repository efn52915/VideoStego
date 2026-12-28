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
    "                appendLine(\"预热独立统计：\${warmupSamples.size} 项；创建 \${warmupCreateMs} ms；扫描子项 \${warmupScanMs} ms；解压 \${warmupExtractMs} ms；校验 \${warmupVerifyMs} ms。预热不计入正式三次成绩。\")\n"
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
