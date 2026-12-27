package com.example.videostego.archive

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import org.apache.commons.compress.archivers.sevenz.SevenZMethod

/** Guarded ARM64 fast path using the official 7-Zip engine through JNI. */
internal object NativeSevenZipRunner {
    // Native 7-Zip may emit hundreds of progress lines on large archives. Compile the
    // progress matcher once rather than constructing a Regex for every callback.
    private val progressPercentPattern = Regex("(?:^|\\s)(\\d{1,3})%")
    private const val MAX_NATIVE_THREADS = 4

    internal fun effectiveThreadCount(requested: Int, availableProcessors: Int = Runtime.getRuntime().availableProcessors()): Int =
        requested.coerceIn(1, minOf(MAX_NATIVE_THREADS, availableProcessors.coerceAtLeast(1)))

    internal fun nativeThreadArgument(requested: Int, availableProcessors: Int = Runtime.getRuntime().availableProcessors()): String =
        "-mmt=${effectiveThreadCount(requested, availableProcessors)}"

    internal fun solidModeArgument(enabled: Boolean): String = if (enabled) "-ms=on" else "-ms=off"
    internal fun compressionLevelArgument(level: Int): String = "-mx=${level.coerceIn(0, 9)}"
    /** Conservative heuristic: native codec allocations are not bounded by the Java heap. */
    internal fun dictionaryBytes(totalBytes: Long, threads: Int, heapBytes: Long): Int {
        val mib = 1024 * 1024
        val budget = heapBytes.coerceAtLeast(0L) / 4L / (threads.coerceAtLeast(1) * 12L)
        val ceiling = minOf(budget, totalBytes.coerceAtLeast(0L), 16L * mib)
        return listOf(16, 8, 4, 2, 1).firstOrNull { it.toLong() * mib <= ceiling }?.times(mib)
            ?: (256 * 1024)
    }

    fun canCreate(
        context: Context,
        sources: List<File>,
        password: CharArray?,
        splitSizeBytes: Long?,
        method: SevenZMethod
    ): Boolean {
        if ((password != null && password.isNotEmpty()) || splitSizeBytes != null || sources.isEmpty() || sources.size > 128) return false
        if (method != SevenZMethod.LZMA2) return false
        if (sources.any { it.name.isBlank() || it.name == "." || it.name == ".." || it.name.contains('\\') }) return false
        if (!NativeSevenZipBridge.isAvailable(context)) return false
        val parent = runCatching { sources.first().canonicalFile.parentFile }.getOrNull() ?: return false
        return runCatching { sources.all { it.canonicalFile.parentFile == parent } }.getOrDefault(false)
    }

    @Throws(IOException::class, InterruptedException::class)
    fun create(
        context: Context,
        sources: List<File>,
        output: File,
        totalBytes: Long,
        codecThreads: Int,
        solidMode: Boolean,
        compressionLevel: Int,
        isCancelled: () -> Boolean,
        onProgress: (String, Long, Long, String) -> Unit
    ) {
        if (sources.isEmpty()) throw IOException("没有待压缩文件")
        val workingDirectory = sources.first().canonicalFile.parentFile
            ?: throw IOException("原生 7Z 工作目录无效")
        if (sources.any { it.canonicalFile.parentFile != workingDirectory }) {
            throw IOException("原生 7Z 快速路径要求所选项目位于同一目录")
        }
        val args = ArrayList<String>(sources.size + 12)
        args.addAll(listOf(
            "videostego-7zip", "a", "-t7z", "-m0=lzma2", nativeThreadArgument(codecThreads),
            solidModeArgument(solidMode),
            compressionLevelArgument(compressionLevel), "-md=${dictionaryBytes(totalBytes, effectiveThreadCount(codecThreads), Runtime.getRuntime().maxMemory())}b", "-spd", "-sccUTF-8", "-y", "-bsp1", "-bso1", output.absolutePath, "--"
        ))
        sources.forEach { source ->
            val name = source.name
            if (name.isBlank() || name == "." || name == ".." || name.contains(File.separator)) {
                throw IOException("原生 7Z 源文件名无效")
            }
            args.add("./$name")
        }

        val recentOutput = ArrayDeque<String>()
        val exitCode = NativeSevenZipBridge.run(
            context,
            args.toTypedArray(),
            workingDirectory.absolutePath,
            NativeSevenZipCancel { isCancelled() },
            NativeSevenZipOutput { line ->
                if (recentOutput.size >= 8) recentOutput.removeFirst()
                recentOutput.addLast(line.take(512))
                val percent = progressPercentPattern.find(line)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (percent != null) {
                    val bounded = percent.coerceIn(0, 99)
                    val bytes = if (totalBytes > 0L) totalBytes * bounded / 100L else 0L
                    onProgress("原生多线程压缩", bytes, totalBytes, output.name)
                }
            }
        )
        if (isCancelled() || exitCode == 255) throw InterruptedException("7Z 原生压缩已取消")
        if (exitCode != 0) {
            throw IOException("原生 7Z 压缩失败，退出码=$exitCode" +
                if (recentOutput.isEmpty()) "" else "：" + recentOutput.joinToString(" | "))
        }
        if (!output.isFile || output.length() <= 0L) throw IOException("原生 7Z 未生成有效归档")
        onProgress("原生多线程压缩完成", totalBytes, totalBytes, output.name)
    }
    @Throws(IOException::class, InterruptedException::class)
    fun extract(
        context: Context,
        archive: File,
        destination: File,
        totalBytes: Long,
        entryCount: Int,
        codecThreads: Int,
        isCancelled: () -> Boolean,
        onProgress: (Int, Long, String) -> Unit
    ) {
        val workingDirectory = archive.canonicalFile.parentFile
            ?: throw IOException("原生 7Z 解压工作目录无效")
        val args = arrayOf(
            "videostego-7zip", "x", "-spd", "-sccUTF-8", "-y", nativeThreadArgument(codecThreads), "-bsp1", "-bso1",
            "-o${destination.absolutePath}", archive.absolutePath
        )
        val recentOutput = ArrayDeque<String>()
        val exitCode = NativeSevenZipBridge.run(
            context,
            args,
            workingDirectory.absolutePath,
            NativeSevenZipCancel { isCancelled() },
            NativeSevenZipOutput { line ->
                if (recentOutput.size >= 8) recentOutput.removeFirst()
                recentOutput.addLast(line.take(512))
                val percent = progressPercentPattern.find(line)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (percent != null) {
                    val bounded = percent.coerceIn(0, 99)
                    val bytes = if (totalBytes > 0L) totalBytes * bounded / 100L else 0L
                    val entries = (entryCount.toLong() * bounded / 100L).toInt()
                    onProgress(entries, bytes, archive.name)
                }
            }
        )
        if (isCancelled() || exitCode == 255) throw InterruptedException("7Z 原生解压已取消")
        if (exitCode != 0) {
            throw IOException("原生 7Z 解压失败，退出码=$exitCode" +
                if (recentOutput.isEmpty()) "" else "：" + recentOutput.joinToString(" | "))
        }
        onProgress(entryCount, totalBytes, archive.name)
    }

}
