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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** User-triggered real-device ZIP / native 7Z speed test. */
internal object ArchiveSpeedBenchmark {
    private data class Sample(val create: Long, val extract: Long, val size: Long)
    private data class Result(val name: String, val samples: List<Sample>, val pss: Long)

    fun show(activity: Activity) {
        AlertDialog.Builder(activity).setTitle("归档速度测试")
            .setMessage("将使用 8 个临时文件（共约 16 MiB）测试 ZIP 和本机 ARM64 原生 7Z 的压缩、解压速度，并逐个校验文件内容。测试文件自动清理，不会改动你的文件。建议测试时不要运行其他大型应用。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始测试") { _, _ -> start(activity) }.show()
    }

    private fun start(activity: Activity) {
        val dialog = ProgressDialog(activity).apply {
            setTitle("归档速度测试"); setMessage("正在准备…")
            setProgressStyle(ProgressDialog.STYLE_SPINNER); setCancelable(false); show()
        }
        Thread({
            val result = runCatching { execute(activity.applicationContext) { msg ->
                activity.runOnUiThread { if (!activity.isFinishing) dialog.setMessage(msg) }
            } }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                dialog.dismiss()
                result.onSuccess { report ->
                    AlertDialog.Builder(activity).setTitle("速度测试完成").setMessage(report)
                        .setPositiveButton("复制结果") { _, _ ->
                            val cb = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("归档速度测试", report))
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

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun execute(context: Context, update: (String) -> Unit): String {
        val root = File(context.cacheDir, "archive-speed-${System.nanoTime()}")
        check(root.mkdirs()) { "无法创建临时测试目录" }
        try {
            val files = (0 until 8).map { index ->
                File(root, "speed-$index.bin").also { file ->
                    file.outputStream().buffered().use { out ->
                        val b = ByteArray(256 * 1024); var offset = 0
                        repeat(8) {
                            for (i in b.indices) {
                                val p = offset + i
                                b[i] = if (p % 4096 < 3072) ((p / 17 + index * 11) % 31).toByte()
                                else ((p * 73 + p / 101 + index * 29 + (p ushr 7)) and 255).toByte()
                            }
                            out.write(b); offset += b.size
                        }
                    }
                }
            }
            val hashes = files.associate { it.name to hash(it) }
            val total = files.sumOf { it.length() }
            val results = mutableListOf<Result>()

            fun measure(name: String, archive: File, create: () -> Unit, extract: (File) -> Unit) {
                val peak = AtomicLong(Debug.getPss())
                val sampling = AtomicBoolean(true)
                val sampler = Thread {
                    while (sampling.get()) {
                        runCatching { peak.updateAndGet { old -> maxOf(old, Debug.getPss()) } }
                        try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    }
                }
                val samples = mutableListOf<Sample>()
                fun one(label: String): Sample {
                    archive.delete()
                    update("$name：正在压缩（$label）")
                    val a = System.nanoTime(); create()
                    val createMs = ((System.nanoTime() - a) / 1_000_000).coerceAtLeast(1)
                    check(archive.isFile && archive.length() > 0) { "$name 未生成归档" }
                    val size = archive.length()
                    val dest = File(root, "${name.replace(' ', '-')}-out-$label")
                    dest.deleteRecursively()
                    update("$name：正在解压并校验（$label）")
                    val b = System.nanoTime(); extract(dest)
                    val extractMs = ((System.nanoTime() - b) / 1_000_000).coerceAtLeast(1)
                    hashes.forEach { (filename, expected) ->
                        val output = File(dest, filename)
                        check(output.isFile && hash(output) == expected) { "$name 文件校验失败：$filename" }
                    }
                    check(dest.listFiles()?.count { it.isFile } == hashes.size) { "$name 解压文件数量不正确" }
                    dest.deleteRecursively()
                    return Sample(createMs, extractMs, size)
                }
                sampler.start()
                try { one("预热"); repeat(3) { samples += one("第${it + 1}次") } }
                finally { sampling.set(false); sampler.interrupt(); sampler.join(2000); check(!sampler.isAlive) }
                results += Result(name, samples, peak.get()); archive.delete()
            }

            val zip = File(root, "speed.zip")
            measure("ZIP", zip, { Zip4jArchiveCreator.create(zip, files, 1, null) }) {
                Zip4jArchiveReader.extract(zip, it, null)
            }
            val hasNative = Build.SUPPORTED_ABIS.contains("arm64-v8a") && NativeSevenZipBridge.isAvailable(context)
            if (hasNative) {
                val seven = File(root, "speed.7z")
                measure("7Z ARM64 原生", seven, {
                    NativeSevenZipRunner.create(context, files, seven, total, 2, false, 1, { false }, { _, _, _, _ -> })
                }) {
                    NativeSevenZipRunner.extract(context, seven, it, total, files.size, 2, { false }, { _, _, _ -> })
                }
            }
            return buildString {
                appendLine("归档速度测试结果")
                appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}；Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
                appendLine("数据：8 个文件，共 ${total / (1024 * 1024)} MiB；预热 1 次，正式测试 3 次，取中位数")
                results.forEach { r ->
                    val c = r.samples.map { it.create }.sorted()[1]
                    val e = r.samples.map { it.extract }.sorted()[1]
                    appendLine()
                    appendLine(r.name)
                    appendLine("压缩：${String.format(Locale.ROOT, "%.2f", total * 1000.0 / c / 1048576)} MiB/s（${c} ms）")
                    appendLine("解压：${String.format(Locale.ROOT, "%.2f", total * 1000.0 / e / 1048576)} MiB/s（${e} ms）")
                    appendLine("归档大小：${r.samples.map { it.size }.sorted()[1] / 1024} KiB；进程内存采样：${r.pss} KiB")
                }
                if (!hasNative) appendLine("\n7Z 未测试：没有检测到 ARM64 原生引擎。")
                appendLine("\n说明：温度、电量、剩余空间和后台负载会影响结果；每次使用相同条件比较更有意义。")
            }.also { File(context.filesDir, "archive-speed-benchmark.txt").writeText(it) }
        } finally { root.deleteRecursively() }
    }
}
