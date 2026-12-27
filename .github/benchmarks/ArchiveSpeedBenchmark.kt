package com.example.videostego.archive

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.widget.Toast
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** On-device archive benchmark for formats the app actually supports. */
internal object ArchiveSpeedBenchmark {
    private data class Sample(val createMs: Long?, val extractMs: Long, val size: Long)
    private data class Result(val name: String, val samples: List<Sample>, val peakPssKb: Long)

    private val rar4Fixture = "UmFyIRoHAM+QcwAADQAAAAAAAAAJl3QggCkABwAAAAcAAAACun0Zem4DYz0dMAkAIAAAAEZJTEUxLlRYVGZpbGUxDQo8d3QggCkABwAAAAcAAAAC48NfeHEDYz0dMAkAIAAAAEZJTEUyLlRYVGZpbGUyDQrEPXsAQAcA"
    private val rar5Fixture = "UmFyIRoHAQDz4YLrCwEFBwAGAQGAgIAATS800SUCAwuHAASHACC6fRl6gAAACU ZJTEUxLlRYVAoDAgDwWYPlessBZmlsZTENCqOo3u8lAgMLhwAEhwAg48NfeIAAAAlGSUxFMi5UWFQKAwIAd+2G5XrLAWZpbGUyDQodd1ZRAwUEAA==".replace(" ", "")

    fun show(activity: Activity) {
        AlertDialog.Builder(activity).setTitle("归档速度测试")
            .setMessage("测试 ZIP、7Z、TAR、TAR.GZ、TAR.BZ2、TAR.XZ 的创建与解压；另测试 RAR4、RAR5 解压兼容性。使用约 16 MiB 临时数据，自动校验文件并清理，不会改动你的原文件。RAR 当前仅支持解压，因此不测试创建。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始测试") { _, _ -> start(activity) }.show()
    }

    private fun start(activity: Activity) {
        val dialog = ProgressDialog(activity).apply {
            setTitle("归档速度测试"); setMessage("正在准备…")
            setProgressStyle(ProgressDialog.STYLE_SPINNER); setCancelable(false); show()
        }
        Thread({
            val result = runCatching {
                execute(activity.applicationContext) { message ->
                    activity.runOnUiThread { if (!activity.isFinishing) dialog.setMessage(message) }
                }
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                dialog.dismiss()
                result.onSuccess { report ->
                    AlertDialog.Builder(activity).setTitle("速度测试完成").setMessage(report)
                        .setPositiveButton("复制结果") { _, _ ->
                            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("归档速度测试", report))
                            Toast.makeText(activity, "结果已复制", Toast.LENGTH_SHORT).show()
                        }.setNegativeButton("关闭", null).show()
                }.onFailure { error ->
                    AlertDialog.Builder(activity).setTitle("测试未完成")
                        .setMessage(error.message ?: error.javaClass.simpleName)
                        .setPositiveButton("知道了", null).show()
                }
            }
        }, "archive-speed-benchmark").start()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun elapsed(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
    }

    private fun execute(context: Context, update: (String) -> Unit): String {
        val root = File(context.cacheDir.canonicalFile, "archive-speed-${System.nanoTime()}")
        check(root.mkdirs()) { "无法创建临时测试目录" }
        try {
            val sources = (0 until 8).map { index ->
                File(root, "speed-$index.bin").also { file ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var offset = 0
                        repeat(8) {
                            for (i in buffer.indices) {
                                val position = offset + i
                                buffer[i] = if (position % 4096 < 3072) {
                                    ((position / 17 + index * 11) % 31).toByte()
                                } else {
                                    ((position * 73 + position / 101 + index * 29 + (position ushr 7)) and 255).toByte()
                                }
                            }
                            output.write(buffer)
                            offset += buffer.size
                        }
                    }
                }
            }
            val hashes = sources.associate { it.name to sha256(it) }
            val totalBytes = sources.sumOf { it.length() }
            val results = mutableListOf<Result>()
            val peakPss = AtomicLong(Debug.getPss())
            val sampling = AtomicBoolean(true)
            val sampler = Thread({
                while (sampling.get()) {
                    runCatching { peakPss.updateAndGet { old -> maxOf(old, Debug.getPss()) } }
                    try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
                }
            }, "archive-speed-memory-sampler")
            sampler.start()

            fun verifyOutput(destination: File) {
                hashes.forEach { (name, expected) ->
                    val output = File(destination, name)
                    check(output.isFile && sha256(output) == expected) { "文件校验失败：$name" }
                }
                check(destination.listFiles()?.count { it.isFile } == hashes.size) { "解压文件数量不正确" }
            }

            fun measureRoundTrip(
                name: String,
                extension: String,
                create: (File) -> Unit,
                extract: (File, File) -> Unit
            ) {
                val archive = File(root, "$name.$extension")
                val samples = mutableListOf<Sample>()
                repeat(4) { round ->
                    archive.delete()
                    val label = if (round == 0) "预热" else "第${round}次"
                    update("$name：正在创建（$label）")
                    val createMs = elapsed { create(archive) }
                    check(archive.isFile && archive.length() > 0L) { "$name 未生成归档" }
                    val archiveSize = archive.length()
                    val destination = File(root, "$name-out-$round")
                    destination.deleteRecursively()
                    update("$name：正在解压并校验（$label）")
                    val extractMs = elapsed { extract(archive, destination) }
                    verifyOutput(destination)
                    destination.deleteRecursively()
                    if (round > 0) samples += Sample(createMs, extractMs, archiveSize)
                }
                archive.delete()
                results += Result(name, samples, peakPss.get())
            }

            fun measureRar(name: String, encoded: String) {
                val archive = File(root, "$name.rar").apply {
                    writeBytes(Base64.getDecoder().decode(encoded))
                }
                val expected = mapOf("FILE1.TXT" to "file1\r\n", "FILE2.TXT" to "file2\r\n")
                val samples = mutableListOf<Sample>()
                repeat(4) { round ->
                    val destination = File(root, "$name-out-$round")
                    destination.deleteRecursively()
                    update("$name：正在解压并校验（${if (round == 0) "预热" else "第${round}次"}）")
                    val time = elapsed { RarArchiveExtractor.extract(archive, destination, null) }
                    expected.forEach { (filename, contents) ->
                        check(File(destination, filename).readText() == contents) { "$name 文件校验失败：$filename" }
                    }
                    check(destination.listFiles()?.count { it.isFile } == expected.size) { "$name 文件数量不正确" }
                    destination.deleteRecursively()
                    if (round > 0) samples += Sample(null, time, archive.length())
                }
                archive.delete()
                results += Result(name, samples, peakPss.get())
            }

            try {
                measureRoundTrip("ZIP", "zip",
                    { archive -> Zip4jArchiveCreator.create(archive, sources, 1, null) },
                    { archive, destination -> Zip4jArchiveReader.extract(archive, destination, null) })
                measureRoundTrip("7Z", "7z",
                    { archive ->
                        SevenZipArchiveCreator.create(
                            sources, archive, null, null, codecThreads = 2,
                            solidMode = false, compressionLevel = 1, context = context
                        )
                    },
                    { archive, destination ->
                        SevenZipArchiveExtractor.extract(archive, destination, null, context = context)
                    })
                listOf(
                    Triple("TAR", "tar", "tar"),
                    Triple("TAR.GZ", "tar.gz", "tar.gz"),
                    Triple("TAR.BZ2", "tar.bz2", "tar.bz2"),
                    Triple("TAR.XZ", "tar.xz", "tar.xz")
                ).forEach { (name, extension, format) ->
                    measureRoundTrip(name, extension,
                        { archive -> TarArchiveCreator.create(sources, archive, format) },
                        { archive, destination -> TarArchiveExtractor.extract(archive, destination) })
                }
                measureRar("RAR4", rar4Fixture)
                measureRar("RAR5", rar5Fixture)
            } finally {
                sampling.set(false)
                sampler.interrupt()
                sampler.join(2000L)
            }

            return buildString {
                appendLine("归档速度测试结果")
                appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}；Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
                appendLine("测试数据：8 个文件，共 ${totalBytes / (1024 * 1024)} MiB；每种格式预热 1 次、正式测试 3 次，取中位数")
                results.forEach { result ->
                    val extraction = result.samples.map { it.extractMs }.sorted()[1]
                    appendLine()
                    appendLine(result.name)
                    if (result.samples.first().createMs != null) {
                        val creation = result.samples.mapNotNull { it.createMs }.sorted()[1]
                        appendLine("创建：${String.format(Locale.ROOT, "%.2f", totalBytes * 1000.0 / creation / 1048576.0)} MiB/s（${creation} ms）")
                    } else {
                        appendLine("创建：不支持")
                    }
                    val measuredBytes = if (result.name.startsWith("RAR")) 14L else totalBytes
                    if (result.name.startsWith("RAR")) {
                        appendLine("解压：${extraction} ms（内置兼容性小样本，仅验证 RAR4/RAR5 解压正确性，不代表大文件速度）")
                    } else {
                        appendLine("解压：${String.format(Locale.ROOT, "%.2f", measuredBytes * 1000.0 / extraction / 1048576.0)} MiB/s（${extraction} ms）")
                    }
                    appendLine("归档大小：${result.samples.map { it.size }.sorted()[1] / 1024} KiB")
                }
                appendLine()
                appendLine("进程峰值内存采样：${peakPss.get()} KiB")
                appendLine("说明：温度、电量、可用空间和后台负载会影响结果。请在相近条件下重复测试比较。")
                appendLine("RAR 当前仅支持解压，故只做 RAR4/RAR5 解压兼容性验证。")
            }.also { File(context.filesDir, "archive-speed-benchmark.txt").writeText(it) }
        } finally {
            root.deleteRecursively()
        }
    }
}
