package com.example.videostego.storage

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.widget.TextView
import android.widget.Toast
import com.example.videostego.ui.fm.FmDialogFactory
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Shizuku / Root capability bridge for privileged Android storage paths
 * (Android/data, Android/obb). Uses dev.rikka.shizuku:api & provider:13.1.5.
 */
internal object PrivilegedStorageBridge {

    const val REQUEST_CODE_SHIZUKU = 73210
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val OK_MARKER = "__SHIZUKU_OK__"
    private const val ERR_MARKER_PREFIX = "__SHIZUKU_ERR__:"

    private val commonSuPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/system/sd/xbin/su",
        "/vendor/bin/su"
    )

    @Volatile
    private var cachedNewProcessMethod: java.lang.reflect.Method? = null

    data class Entry(
        val file: File,
        val isDirectory: Boolean,
        val isRegularFile: Boolean,
        val size: Long,
        val lastModifiedMs: Long
    )

    sealed class ListResult {
        data class Success(val entries: List<Entry>) : ListResult()
        data class Failure(val message: String) : ListResult()
    }

    sealed class OpResult {
        data class Success(val message: String = "操作完成") : OpResult()
        data class Failure(val message: String) : OpResult()
    }

    private data class ShellResult(
        val exitCode: Int,
        val stdoutLines: List<String>,
        val stderr: String
    )

    data class CapabilityStatus(
        val androidApi: Int,
        val shizukuInstalled: Boolean,
        val shizukuBinderAlive: Boolean,
        val shizukuGranted: Boolean,
        val shizukuVersion: Int,
        val suBinaryPresent: Boolean,
        val restrictedStorageEnforced: Boolean,
        val allFilesAccessGranted: Boolean
    )

    fun isShizukuReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Returns true when [path] points to Android/data, Android/obb, or any descendant inside them
     * on shared external storage (which Android 11–15 blocks via direct File / NIO calls).
     */
    fun isRestrictedAndroidPath(path: String): Boolean {
        val normalized = path.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        val rootPath = runCatching {
            Environment.getExternalStorageDirectory().absolutePath
                .replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
        }.getOrDefault("/storage/emulated/0")
        val restrictedBases = buildSet {
            add("$rootPath/android/data")
            add("$rootPath/android/obb")
            add("/storage/emulated/0/android/data")
            add("/storage/emulated/0/android/obb")
            add("/sdcard/android/data")
            add("/sdcard/android/obb")
        }
        return restrictedBases.any { base ->
            normalized == base || normalized.startsWith("$base/")
        }
    }

    private fun newShizukuProcess(cmd: Array<String>): Process {
        val method = cachedNewProcessMethod ?: synchronized(this) {
            cachedNewProcessMethod ?: Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }.also { cachedNewProcessMethod = it }
        }
        return method.invoke(null, cmd, null, null) as Process
    }

    private fun runShellScript(
        script: String,
        args: List<String>,
        timeoutMs: Long = 30_000L
    ): ShellResult {
        val cmd = Array(4 + args.size) { idx ->
            when (idx) {
                0 -> "/system/bin/sh"
                1 -> "-c"
                2 -> script
                3 -> "sh"
                else -> args[idx - 4]
            }
        }
        var process: Process? = null
        return try {
            val proc = newShizukuProcess(cmd)
            process = proc
            val stdoutLines = ArrayList<String>(256)
            val stderrBuilder = StringBuilder()

            val stdoutReader = thread(isDaemon = true, name = "shizuku-cmd-out") {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            stdoutLines.add(line)
                        }
                    }
                }
            }
            val stderrReader = thread(isDaemon = true, name = "shizuku-cmd-err") {
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (stderrBuilder.length < 1024) {
                                if (stderrBuilder.isNotEmpty()) stderrBuilder.append('\n')
                                stderrBuilder.append(line)
                            }
                        }
                    }
                }
            }

            val finished = runCatching {
                proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            }.getOrElse {
                proc.waitFor()
                true
            }
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                return ShellResult(-1, stdoutLines, "Shizuku 操作超时（${timeoutMs / 1000}s）")
            }

            stdoutReader.join(2_000L)
            stderrReader.join(1_000L)
            val code = runCatching { proc.exitValue() }.getOrDefault(-1)
            ShellResult(code, stdoutLines, stderrBuilder.toString().trim())
        } catch (interrupted: InterruptedException) {
            runCatching { process?.destroyForcibly() }
            Thread.currentThread().interrupt()
            ShellResult(-2, emptyList(), "Shizuku 操作已取消")
        } catch (error: Throwable) {
            runCatching { process?.destroyForcibly() }
            ShellResult(-3, emptyList(), "Shizuku 调用失败：${error.message ?: error.javaClass.simpleName}")
        } finally {
            runCatching { process?.destroy() }
        }
    }

    /**
     * Lists immediate children of [directoryPath] using a Shizuku-privileged shell process.
     */
    fun listDirectory(
        directoryPath: String,
        includeHidden: Boolean,
        timeoutMs: Long = 15_000L
    ): ListResult {
        if (!isShizukuReady()) {
            return ListResult.Failure("Shizuku 未运行或未授权")
        }
        val script = buildString {
            append("dir=\"$1\"; ")
            append("show_hidden=\"$2\"; ")
            append("cd \"\$dir\" || { printf '")
            append(ERR_MARKER_PREFIX)
            append("%s\\n' \"\$?\"; exit 13; }; ")
            append("printf '")
            append(OK_MARKER)
            append("\\n'; ")
            append("if [ \"\$show_hidden\" = \"1\" ]; then ")
            append("find . -maxdepth 1 -mindepth 1 -print0 2>/dev/null | xargs -0 -r stat -c '%F|%s|%Y|%n' 2>/dev/null; ")
            append("else ")
            append("find . -maxdepth 1 -mindepth 1 ! -name '.*' -print0 2>/dev/null | xargs -0 -r stat -c '%F|%s|%Y|%n' 2>/dev/null; ")
            append("fi")
        }
        val res = runShellScript(script, listOf(directoryPath, if (includeHidden) "1" else "0"), timeoutMs)
        val okIndex = res.stdoutLines.indexOfFirst { it == OK_MARKER }
        if (okIndex < 0) {
            val errLine = res.stdoutLines.firstOrNull { it.startsWith(ERR_MARKER_PREFIX) }
            val detail = when {
                errLine != null -> "无法访问目录（code=${errLine.removePrefix(ERR_MARKER_PREFIX)}）"
                res.stderr.isNotEmpty() -> res.stderr
                else -> "Shizuku 返回异常退出码 ${res.exitCode}"
            }
            return ListResult.Failure(detail)
        }

        val parentDir = File(directoryPath)
        val entries = ArrayList<Entry>((res.stdoutLines.size - okIndex - 1).coerceAtLeast(0))
        for (i in (okIndex + 1) until res.stdoutLines.size) {
            val line = res.stdoutLines[i]
            if (line.isEmpty()) continue
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) continue
            val typeLabel = parts[0].trim().lowercase(Locale.ROOT)
            val isDir = typeLabel == "directory"
            val isFile = typeLabel == "regular file" || typeLabel == "regular empty file"
            if (!isDir && !isFile) continue
            val size = parts[1].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val lastModifiedSec = parts[2].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val name = parts[3].removePrefix("./")
            if (name.isEmpty() || name == "." || name == "..") continue
            if (!includeHidden && name.startsWith(".")) continue
            entries.add(
                Entry(
                    file = File(parentDir, name),
                    isDirectory = isDir,
                    isRegularFile = isFile,
                    size = size,
                    lastModifiedMs = lastModifiedSec * 1000L
                )
            )
        }
        return ListResult.Success(entries)
    }

    fun exists(path: String): Boolean {
        if (!isShizukuReady()) return false
        val res = runShellScript("[ -e \"\$1\" ] || [ -L \"\$1\" ]", listOf(path), 8_000L)
        return res.exitCode == 0
    }

    fun createDirectory(path: String): OpResult {
        if (!isShizukuReady()) return OpResult.Failure("Shizuku 未运行或未授权")
        val res = runShellScript(
            "if [ -e \"\$1\" ]; then exit 17; fi; mkdir -p -- \"\$1\"",
            listOf(path),
            12_000L
        )
        return when (res.exitCode) {
            0 -> OpResult.Success("文件夹创建成功")
            17 -> OpResult.Failure("创建失败：同名项目已存在")
            else -> OpResult.Failure(res.stderr.ifBlank { "创建文件夹失败（code=${res.exitCode}）" })
        }
    }

    fun createEmptyFile(path: String): OpResult {
        if (!isShizukuReady()) return OpResult.Failure("Shizuku 未运行或未授权")
        val res = runShellScript(
            "if [ -e \"\$1\" ]; then exit 17; fi; : > \"\$1\"",
            listOf(path),
            12_000L
        )
        return when (res.exitCode) {
            0 -> OpResult.Success("文件创建成功")
            17 -> OpResult.Failure("文件已存在")
            else -> OpResult.Failure(res.stderr.ifBlank { "创建文件失败（code=${res.exitCode}）" })
        }
    }

    fun renamePath(sourcePath: String, targetPath: String): OpResult {
        if (!isShizukuReady()) return OpResult.Failure("Shizuku 未运行或未授权")
        val res = runShellScript(
            "if [ -e \"\$2\" ]; then exit 17; fi; mv -- \"\$1\" \"\$2\"",
            listOf(sourcePath, targetPath),
            20_000L
        )
        return when (res.exitCode) {
            0 -> OpResult.Success("重命名成功")
            17 -> OpResult.Failure("目标名称已存在")
            else -> OpResult.Failure(res.stderr.ifBlank { "重命名失败（code=${res.exitCode}）" })
        }
    }

    data class BatchDeleteReport(
        val succeededPaths: List<String>,
        val succeededDirectoryPaths: Set<String>,
        val failedPaths: Map<String, String>
    ) {
        val message: String get() = "删除结果：成功 ${succeededPaths.size} 项，失败 ${failedPaths.size} 项"
    }

    /**
     * Deletes each selected path independently and reports exact outcomes. A single rm
     * invocation over all paths can return one non-zero exit code after partial success,
     * which used to make the UI either clear every selection or retain already-deleted rows.
     */
    fun deletePathsWithReport(paths: List<String>, timeoutMs: Long = 60_000L): BatchDeleteReport {
        if (paths.isEmpty()) return BatchDeleteReport(emptyList(), emptySet(), emptyMap())
        if (!isShizukuReady()) {
            return BatchDeleteReport(emptyList(), emptySet(), paths.associateWith { "Shizuku 未运行或未授权" })
        }
        // Capture directory kind inside the privileged shell before rm removes the path;
        // app-process File.isDirectory() can be false for Android/data and Android/obb.
        val script = "index=0; for path in \"\$@\"; do kind=F; if [ -d \"\$path\" ]; then kind=D; fi; if rm -rf -- \"\$path\"; then printf '__VS_DELETE_OK__%s:%s\\n' \"\$index\" \"\$kind\"; else printf '__VS_DELETE_FAIL__%s\\n' \"\$index\"; fi; index=\$((index + 1)); done"
        val result = runShellScript(script, paths, timeoutMs)
        val successRecords = result.stdoutLines.mapNotNull { line ->
            val record = line.removePrefix("__VS_DELETE_OK__").takeIf { it != line } ?: return@mapNotNull null
            val parts = record.split(':', limit = 2)
            val index = parts.firstOrNull()?.toIntOrNull() ?: return@mapNotNull null
            index to (parts.getOrNull(1) == "D")
        }
        val succeededIndexes = successRecords.map { it.first }.toSet()
        val succeededDirectoryIndexes = successRecords.filter { it.second }.map { it.first }.toSet()
        val failedIndexes = result.stdoutLines.mapNotNull { line ->
            line.removePrefix("__VS_DELETE_FAIL__").takeIf { it != line }?.toIntOrNull()
        }.toSet()
        val succeeded = paths.indices.filter { it in succeededIndexes && it !in failedIndexes }.map(paths::get)
        val failed = LinkedHashMap<String, String>()
        paths.indices.filter { it !in succeededIndexes || it in failedIndexes }.forEach { index ->
            failed[paths[index]] = when {
                index in failedIndexes -> result.stderr.ifBlank { "系统拒绝删除或目录仍被占用" }
                result.exitCode == -1 -> "删除命令超时，无法确认此项目结果"
                result.exitCode != 0 -> result.stderr.ifBlank { "删除命令未确认此项目结果（code=${result.exitCode}）" }
                else -> "删除命令未返回此项目的成功标记"
            }
        }
        val succeededDirectories = paths.indices.filter { it in succeededDirectoryIndexes }.map(paths::get).toSet()
        return BatchDeleteReport(succeeded, succeededDirectories, failed)
    }

    fun deletePaths(paths: List<String>, timeoutMs: Long = 60_000L): OpResult {
        val report = deletePathsWithReport(paths, timeoutMs)
        return if (report.failedPaths.isEmpty() && report.succeededPaths.size == paths.size) {
            OpResult.Success("已删除 ${paths.size} 项")
        } else {
            OpResult.Failure(report.message + report.failedPaths.values.firstOrNull()?.let { "；$it" }.orEmpty())
        }
    }

    fun copyPath(sourcePath: String, targetPath: String, overwrite: Boolean, timeoutMs: Long = 120_000L): OpResult {
        if (!isShizukuReady()) return OpResult.Failure("Shizuku 未运行或未授权")
        val script = if (overwrite) {
            "if [ \"\$1\" = \"\$2\" ]; then exit 0; fi; if [ -e \"\$2\" ]; then rm -rf -- \"\$2\" || exit \$?; fi; cp -rf -- \"\$1\" \"\$2\""
        } else {
            "if [ -e \"\$2\" ]; then exit 17; fi; cp -rf -- \"\$1\" \"\$2\""
        }
        val res = runShellScript(script, listOf(sourcePath, targetPath), timeoutMs)
        return when (res.exitCode) {
            0 -> OpResult.Success("复制成功")
            17 -> OpResult.Failure("目标已存在，已跳过")
            else -> OpResult.Failure(res.stderr.ifBlank { "复制失败（code=${res.exitCode}）" })
        }
    }

    fun movePath(sourcePath: String, targetPath: String, overwrite: Boolean, timeoutMs: Long = 120_000L): OpResult {
        if (!isShizukuReady()) return OpResult.Failure("Shizuku 未运行或未授权")
        val script = if (overwrite) {
            "if [ \"\$1\" = \"\$2\" ]; then exit 0; fi; if [ -e \"\$2\" ]; then rm -rf -- \"\$2\" || exit \$?; fi; mv -- \"\$1\" \"\$2\""
        } else {
            "if [ -e \"\$2\" ]; then exit 17; fi; mv -- \"\$1\" \"\$2\""
        }
        val res = runShellScript(script, listOf(sourcePath, targetPath), timeoutMs)
        return when (res.exitCode) {
            0 -> OpResult.Success("移动成功")
            17 -> OpResult.Failure("目标已存在，已跳过")
            else -> OpResult.Failure(res.stderr.ifBlank { "移动失败（code=${res.exitCode}）" })
        }
    }

    fun resolveUniqueTarget(parentDir: String, name: String): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val parent = File(parentDir)
        var candidate = File(parent, name)
        if (!exists(candidate.absolutePath)) return candidate.absolutePath
        for (i in 1..999) {
            candidate = File(parent, "$stem ($i)$ext")
            if (!exists(candidate.absolutePath)) return candidate.absolutePath
        }
        return File(parent, "${stem}_${System.currentTimeMillis()}$ext").absolutePath
    }

    /** Computes recursive byte size of a restricted directory via Shizuku `du`. */
    fun computeDirectorySize(directoryPath: String, timeoutMs: Long = 30_000L): Long? {
        if (!isShizukuReady()) return null
        val res = runShellScript(
            "du -sb -- \"\$1\" 2>/dev/null || du -sk -- \"\$1\" 2>/dev/null | awk '{print \$1 * 1024}'",
            listOf(directoryPath),
            timeoutMs
        )
        if (res.exitCode != 0 || res.stdoutLines.isEmpty()) return null
        val firstToken = res.stdoutLines.first().trim().split(Regex("\\s+")).firstOrNull() ?: return null
        return firstToken.toLongOrNull()?.coerceAtLeast(0L)
    }

    /**
     * Streams a restricted file via Shizuku into the app's private cache directory so it can
     * be opened, shared, installed as APK, or browsed as an archive via standard FileProvider/APIs.
     */
    fun stageToCache(
        context: Context,
        remotePath: String,
        expectedSize: Long = -1L,
        expectedModifiedMs: Long = 0L,
        timeoutMs: Long = 60_000L
    ): File? {
        if (!isShizukuReady()) return null
        val stageDir = File(context.cacheDir, "shizuku_stage").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(remotePath.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
            .take(16)
        val safeName = File(remotePath).name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
        val stagedFile = File(stageDir, "${digest}_$safeName")
        if (stagedFile.isFile && expectedSize > 0L && stagedFile.length() == expectedSize &&
            expectedModifiedMs > 0L && stagedFile.lastModified() >= expectedModifiedMs) {
            return stagedFile
        }
        val tmpFile = File(stageDir, "${digest}_${safeName}.tmp")
        var process: Process? = null
        return try {
            val proc = newShizukuProcess(arrayOf("/system/bin/sh", "-c", "cat -- \"\$1\"", "sh", remotePath))
            process = proc
            val stderrBuilder = StringBuilder()
            val stderrReader = thread(isDaemon = true, name = "shizuku-stage-err") {
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (stderrBuilder.length < 512) stderrBuilder.append(line).append('\n')
                        }
                    }
                }
            }
            var copiedBytes = 0L
            BufferedInputStream(proc.inputStream, 64 * 1024).use { input ->
                BufferedOutputStream(FileOutputStream(tmpFile), 64 * 1024).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copiedBytes += read
                    }
                    output.flush()
                }
            }
            val finished = runCatching { proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }.getOrElse {
                proc.waitFor()
                true
            }
            stderrReader.join(1_000L)
            if (!finished || runCatching { proc.exitValue() }.getOrDefault(-1) != 0) {
                tmpFile.delete()
                return null
            }
            if (stagedFile.exists()) stagedFile.delete()
            if (!tmpFile.renameTo(stagedFile)) {
                tmpFile.copyTo(stagedFile, overwrite = true)
                tmpFile.delete()
            }
            if (expectedModifiedMs > 0L) {
                stagedFile.setLastModified(expectedModifiedMs)
            }
            stagedFile
        } catch (_: Throwable) {
            runCatching { process?.destroyForcibly() }
            tmpFile.delete()
            null
        } finally {
            runCatching { process?.destroy() }
        }
    }

    fun inspect(context: Context): CapabilityStatus {
        val shizukuInstalled = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)

        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = binderAlive && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val version = if (binderAlive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1

        val suPresent = commonSuPaths.any { path ->
            runCatching { File(path).exists() }.getOrDefault(false)
        }

        val allFilesGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

        return CapabilityStatus(
            androidApi = Build.VERSION.SDK_INT,
            shizukuInstalled = shizukuInstalled,
            shizukuBinderAlive = binderAlive,
            shizukuGranted = granted,
            shizukuVersion = version,
            suBinaryPresent = suPresent,
            restrictedStorageEnforced = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            allFilesAccessGranted = allFilesGranted
        )
    }

    fun requestShizukuPermission(activity: Activity) {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(activity, "Shizuku 服务未启动，请先在 Shizuku 应用中启动服务", Toast.LENGTH_LONG).show()
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(activity, "Shizuku 已授权", Toast.LENGTH_SHORT).show()
                return
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
        } catch (error: Throwable) {
            Toast.makeText(
                activity,
                "请求 Shizuku 授权失败：${error.message ?: error.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun showStatusDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val status = inspect(activity)
        val p = FmDialogFactory.palette(activity)
        val dp = { v: Int -> FmDialogFactory.dp(activity, v) }

        val message = buildString {
            append("Android API：").append(status.androidApi).append('\n')
            append("所有文件访问权限：").append(if (status.allFilesAccessGranted) "已授权" else "未授权").append('\n')
            append("Shizuku 应用：").append(if (status.shizukuInstalled) "已安装" else "未检测到").append('\n')
            append("Shizuku 服务：").append(if (status.shizukuBinderAlive) "运行中（API v${status.shizukuVersion}）" else "未启动").append('\n')
            append("Shizuku 授权：").append(if (status.shizukuGranted) "已授权" else "未授权").append('\n')
            append("Root (su) 环境：").append(if (status.suBinaryPresent) "检测到 su 二进制" else "未检测到").append("\n\n")
            if (status.restrictedStorageEnforced) {
                append("已接入 Shizuku 完整文件 I/O：Android/data 与 obb 的浏览、新建、重命名、删除、复制移动、预览暂存、分享与压缩包打开均自动走 Shizuku。")
            }
        }

        val body = TextView(activity).apply {
            text = message
            textSize = 13.5f
            setTextColor(FmDialogFactory.bodyColor(p))
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        val builder = AlertDialog.Builder(activity)
            .setCustomTitle(FmDialogFactory.themedHeader(activity, "Root / Shizuku 权限状态"))
            .setView(body)
            .setNegativeButton("关闭", null)
        if (!status.shizukuGranted && status.shizukuBinderAlive) {
            builder.setPositiveButton("请求 Shizuku 授权") { _, _ ->
                requestShizukuPermission(activity)
            }
        } else {
            builder.setPositiveButton("确定", null)
        }
        val dialog = builder.create()
        dialog.setOnShowListener { FmDialogFactory.applyTheme(dialog, activity) }
        dialog.show()
    }
}
