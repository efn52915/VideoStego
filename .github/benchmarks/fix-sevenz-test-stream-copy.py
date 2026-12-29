from pathlib import Path

root = Path(".")
targets = [
    "app/src/test/java/com/example/videostego/archive/ArchivePasswordRetryIntegrationTest.kt",
    "app/src/test/java/com/example/videostego/archive/SevenZipArchiveExtractorProgressTest.kt",
]
old = "source.inputStream().use { it.copyTo(output) }"
new = """source.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }"""
for rel in targets:
    path = root / rel
    if not path.is_file():
        raise SystemExit(f"Required test file not found: {rel}")
    content = path.read_text(encoding="utf-8")
    count = content.count(old)
    if count:
        content = content.replace(old, new)
        path.write_text(content, encoding="utf-8")
    elif "output.write(buffer, 0, count)" not in content:
        raise SystemExit(f"Unexpected test implementation: {rel}")
    print(f"{rel}: {count} replacement(s)")
