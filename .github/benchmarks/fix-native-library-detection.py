#!/usr/bin/env python3
"""Allow ARM64 JNI detection when Android loads uncompressed .so files directly from an APK."""
from pathlib import Path

bridge = Path("app/src/main/java/com/example/videostego/archive/NativeSevenZipBridge.kt")
runner = Path("app/src/main/java/com/example/videostego/archive/NativeSevenZipRunner.kt")
if not bridge.is_file() or not runner.is_file():
    raise SystemExit("7-Zip source files are missing; refusing to patch an incomplete project.")

b = bridge.read_text(encoding="utf-8")
if "ZipFile(apkPath)" not in b:
    if "import java.util.zip.ZipEntry" not in b:
        marker = "import java.util.concurrent.atomic.AtomicReference\n"
        if marker not in b:
            raise SystemExit("Native bridge import anchor missing.")
        b = b.replace(marker, marker + "import java.util.zip.ZipEntry\nimport java.util.zip.ZipFile\n", 1)
    start = b.index("    fun isAvailable(context: Context): Boolean {")
    end = b.index("\n    @Throws(IOException::class, InterruptedException::class)", start)
    replacement = '''    fun isAvailable(context: Context): Boolean {
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) return false
        val appInfo = context.applicationInfo
        val libraryName = "libvideostego_7zip.so"
        val nativeDirectory = appInfo.nativeLibraryDir
        if (!nativeDirectory.isNullOrBlank() && java.io.File(nativeDirectory, libraryName).isFile) return true

        // With extractNativeLibs=false, Android can load an uncompressed, page-aligned
        // JNI library straight from the APK. In that case nativeLibraryDir may be empty.
        val apkEntry = "lib/arm64-v8a/$libraryName"
        val apkPaths = buildList {
            appInfo.sourceDir?.takeIf { it.isNotBlank() }?.let(::add)
            appInfo.splitSourceDirs?.forEach { path -> if (path.isNotBlank()) add(path) }
        }
        return apkPaths.any { apkPath ->
            runCatching {
                ZipFile(apkPath).use { apk ->
                    val entry = apk.getEntry(apkEntry)
                    entry != null && entry.method == ZipEntry.STORED
                }
            }.getOrDefault(false)
        }
    }
'''
    b = b[:start] + replacement + b[end:]
    bridge.write_text(b, encoding="utf-8")

r = runner.read_text(encoding="utf-8")
if "ARM64原生7-Zip库未打包，或APK内库无法读取" not in r:
    start = r.index("        val libraryPath = context.applicationInfo.nativeLibraryDir")
    end = r.index("        val parent = runCatching", start)
    replacement = '''        if (!NativeSevenZipBridge.isAvailable(context)) {
            return "ARM64原生7-Zip库未打包，或APK内库无法读取：libvideostego_7zip.so"
        }
'''
    r = r[:start] + replacement + r[end:]
    runner.write_text(r, encoding="utf-8")

# Kotlin internal declarations are JVM-name-mangled (nativeRun$app), while the
# C++ library exports Java_..._nativeRun. Keep this JNI entry point public.
bridge_text = bridge.read_text(encoding="utf-8")
old_decl = "    internal external fun nativeRun("
new_decl = "    external fun nativeRun("
if old_decl in bridge_text:
    bridge_text = bridge_text.replace(old_decl, new_decl, 1)
elif new_decl not in bridge_text:
    raise SystemExit("JNI nativeRun declaration not found; refusing to guess.")
bridge.write_text(bridge_text, encoding="utf-8")

print("Patched APK-embedded ARM64 JNI library detection.")
