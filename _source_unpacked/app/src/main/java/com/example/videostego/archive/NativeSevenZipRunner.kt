package com.example.videostego.archive

import android.content.Context
import android.os.Build
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Guarded fast path for the official ARM64 7-Zip command-line engine. */
internal object NativeSevenZipRunner {
    fun canCreate(context: Context?, sources: List<File>, password: CharArray?, splitSizeBytes: Long?,
        method: org.apache.commons.compress.archivers.sevenz.SevenZMethod): Boolean {
        if (context == null || Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a") return false
        val bundledEngine = runCatching { context.assets.open("native/arm64-v8a/7zz").use { true } }.getOrDefault(false)
        if (!bundledEngine) return false
        if (!password.isNullOrEmpty() || splitSizeBytes != null || sources.isEmpty()) return false
        if (method != org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2) return false
        val parent = sources.first().canonicalFile.parentFile ?: return false
        return sources.all { it.canonicalFile.parentFile == parent }
    }

    @Throws(IOException::class, InterruptedException::class)
    fun create(context: Context, sources: List<File>, output: File, totalBytes: Long,
        isCancelled: () -> Boolean, onProgress: (String, Long, Long, String) -> Unit) {
        if (sources.isEmpty()) throw IOException("没有待压缩文件")
        val workingDirectory = sources.first().canonicalFile.parentFile ?: throw IOException("原生 7Z 工作目录无效")
        if (sources.any { it.canonicalFile.parentFile != workingDirectory }) throw IOException("原生 7Z 快速路径要求所选项目位于同一目录")
        val executable = executable(context)
        val command = ArrayList<String>(sources.size + 12)
        command.add(executable.absolutePath)
        command.addAll(listOf("a", "-t7z", "-m0=lzma2", "-mmt=on", "-mx=1", "-y", "-bsp1", "-bso1", output.absolutePath))
        sources.forEach { source ->
            val name = source.name
            if (name.isBlank() || name == "." || name == ".." || name.contains(File.separator)) throw IOException("原生 7Z 源文件名无效")
            command.add("./$name")
        }

        val process = try { ProcessBuilder(command).directory(workingDirectory).redirectErrorStream(true).start() }
        catch (error: Exception) { throw IOException("无法启动 ARM64 原生 7Z 引擎", error) }
        val recentOutput = Collections.synchronizedList(ArrayList<String>())
        val readerFailure = AtomicReference<Throwable?>(null)
        val reader = Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { stream ->
                    while (true) {
                        val line = stream.readLine() ?: break
                        synchronized(recentOutput) {
                            recentOutput.add(line.take(512))
                            while (recentOutput.size > 12) recentOutput.removeAt(0)
                        }
                        val percent = Regex("(?:^|\\s)(\\d{1,3})%").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        if (percent != null) {
                            val bounded = percent.coerceIn(0, 99)
                            val bytes = if (totalBytes > 0L) totalBytes * bounded / 100L else 0L
                            onProgress("原生多线程压缩", bytes, totalBytes, output.name)
                        }
                    }
                }
            } catch (error: Throwable) { readerFailure.set(error) }
        }, "VideoStego-7zz-output").apply { isDaemon = true; start() }

        try {
            while (!process.waitFor(200L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (isCancelled() || Thread.currentThread().isInterrupted) {
                    process.destroy()
                    if (!process.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly()
                    throw InterruptedException("7Z 原生压缩已取消")
                }
            }
            reader.join(1500L)
            if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException("7Z 原生压缩已取消")
            val exit = process.exitValue()
            if (exit != 0) {
                val detail = synchronized(recentOutput) { recentOutput.takeLast(4).joinToString(" | ") }
                throw IOException("原生 7Z 压缩失败，退出码=$exit" + if (detail.isBlank()) "" else "：$detail")
            }
            readerFailure.get()?.let { throw IOException("读取原生 7Z 输出失败", it) }
            if (!output.isFile || output.length() <= 0L) throw IOException("原生 7Z 未生成有效归档")
            onProgress("原生多线程压缩完成", totalBytes, totalBytes, output.name)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                runCatching { process.waitFor(1L, java.util.concurrent.TimeUnit.SECONDS) }
            }
            reader.interrupt()
        }
    }

    @Synchronized
    private fun executable(context: Context): File {
        val directory = File(context.noBackupFilesDir, "native/arm64-v8a")
        if (!directory.exists() && !directory.mkdirs()) throw IOException("无法创建原生引擎目录")
        val target = File(directory, "7zz")
        if (target.isFile && target.length() > 0L && target.canExecute()) return target
        val temporary = File(directory, ".7zz.${UUID.randomUUID()}.tmp")
        try {
            context.assets.open("native/arm64-v8a/7zz").use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output); output.fd.sync() }
            }
            if (!temporary.setExecutable(true, true)) throw IOException("无法设置原生 7Z 执行权限")
            if (target.exists() && !target.delete()) throw IOException("无法替换旧版原生 7Z 引擎")
            if (!temporary.renameTo(target)) throw IOException("无法安装原生 7Z 引擎")
            if (!target.setExecutable(true, true) || !target.canExecute()) throw IOException("原生 7Z 引擎不可执行")
            return target
        } finally { if (temporary.exists()) temporary.delete() }
    }
}
