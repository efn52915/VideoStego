from pathlib import Path
import hashlib
import os
import zipfile

source = Path("app/src/main/java/com/example/videostego/archive/ArchiveSpeedBenchmark.kt")
text = source.read_text(encoding="utf-8")
focus_gate = "\n".join([
    "                if (!activity.hasWindowFocus()) {",
    "                    handler.postDelayed(this, 500L)",
    "                    return",
    "                }",
    ""
])
if text.count(focus_gate) != 1:
    raise SystemExit("测速弹窗焦点判断与预期不符，停止修改")
text = text.replace(focus_gate, "", 1)

cancel_old = "\n".join([
    "            getButton(ProgressDialog.BUTTON_NEGATIVE).setOnClickListener {",
    "                activity.startService(Intent(activity, ArchiveBenchmarkForegroundService::class.java).setAction(ArchiveBenchmarkForegroundService.ACTION_CANCEL))",
    "                setMessage(\"已请求取消，正在停止当前操作并清理临时文件…\")",
    "                getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = false",
    "            }",
    ""
])
cancel_new = "\n".join([
    "            getButton(ProgressDialog.BUTTON_NEGATIVE).setOnClickListener {",
    "                val cancelMessage = \"已请求取消，正在停止当前操作并清理临时文件…\"",
    "                runtime.edit().putString(\"status\", \"cancelling\").putString(\"message\", cancelMessage).apply()",
    "                try {",
    "                    activity.startService(",
    "                        Intent(activity, ArchiveBenchmarkForegroundService::class.java)",
    "                            .setAction(ArchiveBenchmarkForegroundService.ACTION_CANCEL)",
    "                    )",
    "                    setMessage(cancelMessage)",
    "                    getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = false",
    "                } catch (error: Exception) {",
    "                    val detail = error.message ?: error.javaClass.simpleName",
    "                    runtime.edit().putString(\"status\", \"running\")",
    "                        .putString(\"message\", \"取消请求发送失败：$detail\").apply()",
    "                    setMessage(\"取消请求发送失败，请重试：$detail\")",
    "                    getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = true",
    "                }",
    "            }",
    ""
])
if text.count(cancel_old) != 1:
    raise SystemExit("测速取消按钮代码与预期不符，停止修改")
text = text.replace(cancel_old, cancel_new, 1)
source.write_text(text, encoding="utf-8")

sums = Path("SOURCE_SHA256SUMS.txt")
if sums.exists():
    lines = sums.read_text(encoding="utf-8").splitlines()
    rel = "./" + str(source)
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    for i, line in enumerate(lines):
        if line.endswith("  " + rel):
            lines[i] = digest + "  " + rel
            break
    else:
        lines.append(digest + "  " + rel)
    sums.write_text("\n".join(lines) + "\n", encoding="utf-8")

archives = list(Path(".").glob("*.zip"))
if len(archives) != 1:
    raise SystemExit(f"预期根目录只有一个项目 ZIP，实际找到 {len(archives)} 个")
archive = archives[0]
temp = archive.with_suffix(archive.suffix + ".tmp")
with zipfile.ZipFile(temp, "w", zipfile.ZIP_DEFLATED) as output:
    for path in Path(".").rglob("*"):
        if path.is_file() and path not in (archive, temp) and ".git" not in path.parts and ".github" not in path.parts:
            output.write(path, path.relative_to("."))
with zipfile.ZipFile(temp) as check:
    bad = check.testzip()
    if bad:
        raise SystemExit(f"源码 ZIP 完整性检查失败：{bad}")
os.replace(temp, archive)
print("已修复测速弹窗状态轮询和取消反馈，并重新打包完整源码。")
