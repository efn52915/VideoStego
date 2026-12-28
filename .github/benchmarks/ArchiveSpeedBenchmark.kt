package com.example.videostego.archive

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.content.Intent
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.example.videostego.ArchiveBenchmarkForegroundService
import com.example.videostego.configuredArchiveBufferSize
import com.example.videostego.configuredSevenZCompression
import com.example.videostego.core.DevicePerformanceProfile
import android.widget.Toast
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** On-device archive benchmark for formats the app actually supports. */
internal object ArchiveSpeedBenchmark {
    private data class Sample(val createMs: Long?, val extractMs: Long, val size: Long, val engine: String? = null, val verifyMs: Long = 0L, val scanMs: Long? = null, val round: Int = 0)
    private data class Result(val name: String, val samples: List<Sample>, val peakPssKb: Long, val warmup: Sample? = null)

    private val rar4Fixture = "UmFyIRoHAM+QcwAADQAAAAAAAAAJl3QggCkABwAAAAcAAAACun0Zem4DYz0dMAkAIAAAAEZJTEUxLlRYVGZpbGUxDQo8d3QggCkABwAAAAcAAAAC48NfeHEDYz0dMAkAIAAAAEZJTEUyLlRYVGZpbGUyDQrEPXsAQAcA"
    private val rar5Fixture = "UmFyIRoHAQDz4YLrCwEFBwAGAQGAgIAATS800SUCAwuHAASHACC6fRl6gAAACU ZJTEUxLlRYVAoDAgDwWYPlessBZmlsZTENCqOo3u8lAgMLhwAEhwAg48NfeIAAAAlGSUxFMi5UWFQKAwIAd+2G5XrLAWZpbGUyDQodd1ZRAwUEAA==".replace(" ", "")

    private val testSizes = longArrayOf(
        128L * 1024 * 1024,
        512L * 1024 * 1024,
        2L * 1024 * 1024 * 1024,
        4L * 1024 * 1024 * 1024
    )

    fun show(activity: Activity) {
        val labels = arrayOf("快速测试 · 128MB", "标准测试 · 512MB", "大型测试 · 2GB", "极限测试 · 4GB（上限）")
        val chooser = AlertDialog.Builder(activity)
            .setTitle("归档速度测试")
            .setMessage("选择本次测试数据量。将测试 ZIP、7Z、TAR 系列创建与解压，以及 RAR4/RAR5 解压兼容性。开始前检查可用空间；临时文件自动清理，不会改动原文件。4GB 为最高上限。")
            .setSingleChoiceItems(labels, 1, null)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始测试", null)
            .create()
        chooser.setOnShowListener {
            chooser.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = chooser.listView.checkedItemPosition.coerceIn(0, testSizes.lastIndex)
                chooser.dismiss()
                start(activity, testSizes[selected])
            }
        }
        chooser.show()
    }

    private fun start(activity: Activity, sizeBytes: Long) {
        val cancelled = AtomicBoolean(false)
        val workerThread = AtomicReference<Thread?>()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            ContextCompat.startForegroundService(activity, Intent(activity, ArchiveBenchmarkForegroundService::class.java))
        } catch (error: Exception) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(activity, "无法启动后台测速服务：${error.message ?: error.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            return
        }
        val dialog = ProgressDialog(activity).apply {
            setTitle("归档速度测试"); setMessage("正在准备…")
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            setMessage("可取消；正在进行的单项操作结束后停止")
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setButton(ProgressDialog.BUTTON_NEGATIVE, "取消") { _, _ -> cancelled.set(true) }
            show()
            getButton(ProgressDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (cancelled.compareAndSet(false, true)) {
                    setMessage("正在停止当前操作并清理临时文件…")
                    workerThread.get()?.interrupt()
                    getButton(ProgressDialog.BUTTON_NEGATIVE).isEnabled = false
                }
            }
        }
        val worker = Thread({
            val result = runCatching {
                execute(activity.applicationContext, sizeBytes, cancelled) { message ->
                    activity.runOnUiThread { if (!activity.isFinishing && !cancelled.get()) dialog.setMessage(message) }
                }
            }
            activity.runOnUiThread {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                activity.applicationContext.stopService(Intent(activity, ArchiveBenchmarkForegroundService::class.java))
                if (activity.isFinishing) return@runOnUiThread
                if (dialog.isShowing) dialog.dismiss()
                if (cancelled.get()) {
                    Toast.makeText(activity, "测试已取消，临时文件已清理", Toast.LENGTH_LONG).show()
                } else result.onSuccess { report ->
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
        }, "archive-speed-benchmark")
        workerThread.set(worker)
        worker.start()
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

    private fun execute(
        context: Context,
        sizeBytes: Long,
        cancelled: AtomicBoolean,
        update: (String) -> Unit
    ): String {
        val overallStartedAt = System.nanoTime()
        require(sizeBytes in testSizes.first()..testSizes.last()) { "测试数据量超出允许范围（最高 4GB）" }
        fun checkCancelled() {
            if (cancelled.get()) throw InterruptedException("测试已取消")
        }
        val parent = context.cacheDir.canonicalFile
        val requiredBytes = sizeBytes * 3L + 512L * 1024 * 1024
        val requiredGb = (requiredBytes + 1024L * 1024 * 1024 - 1L) / (1024L * 1024 * 1024)
        check(parent.usableSpace >= requiredBytes) {
            "可用空间不足。当前档位至少需要约 ${requiredGb}GB 可用空间，请清理空间或选择较小档位。"
        }
        val root = File(parent, "archive-speed-${System.nanoTime()}")
        check(root.mkdirs()) { "无法创建临时测试目录" }
        try {
            val datasetStartedAt = System.nanoTime()
            val hashes = linkedMapOf<String, String>()
            val sources = (0 until 8).map { index ->
                checkCancelled()
                File(root, "speed-$index.bin").also { file ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        val fileBytes = sizeBytes / 8L
                        var offset = 0L
                        while (offset < fileBytes) {
                            checkCancelled()
                            val count = minOf(buffer.size.toLong(), fileBytes - offset).toInt()
                            for (i in 0 until count) {
                                val position = offset + i.toLong()
                                buffer[i] = if (position % 4096L < 3072L) {
                                    ((position / 17L + index * 11L) % 31L).toByte()
                                } else {
                                    ((position * 73L + position / 101L + index * 29L + (position ushr 7)) and 255L).toByte()
                                }
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            offset += count.toLong()
                        }
                    }
                    hashes[file.name] = digest.digest().joinToString("") { "%02x".format(it) }
                }
            }
            val datasetGenerationMs = ((System.nanoTime() - datasetStartedAt) / 1_000_000L).coerceAtLeast(1L)
            val totalBytes = sources.sumOf { it.length() }
            val results = mutableListOf<Result>()
            val peakPss = AtomicLong(Debug.getPss())
            val activeFormatPeakPss = AtomicReference(AtomicLong(peakPss.get()))
            val sampling = AtomicBoolean(true)
            val sampler = Thread({
                while (sampling.get()) {
                    runCatching {
                        val current = Debug.getPss()
                        peakPss.updateAndGet { old -> maxOf(old, current) }
                        activeFormatPeakPss.get().updateAndGet { old -> maxOf(old, current) }
                    }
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
                create: (File, (String) -> Unit) -> Unit,
                extract: (File, File) -> Unit,
                diagnostics: (() -> String)? = null
            ) {
                val archive = File(root, "$name.$extension")
                val formatPeakPss = AtomicLong(Debug.getPss())
                activeFormatPeakPss.set(formatPeakPss)
                val samples = mutableListOf<Sample>()
                var warmupSample: Sample? = null
                repeat(4) { round ->
                    checkCancelled()
                    archive.delete()
                    val label = if (round == 0) "预热" else "第${round}次"
                    update("$name：正在创建（$label）")
                    var scanStartedAt = 0L
                    var scanMs: Long? = null
                    val scanStage: (String) -> Unit = { stage ->
                        if (stage.contains("正在扫描") && scanStartedAt == 0L) scanStartedAt = System.nanoTime()
                        if (scanStartedAt > 0L && (stage.contains("扫描完成") || stage.contains("打开压缩流"))) {
                            scanMs = ((System.nanoTime() - scanStartedAt) / 1_000_000L).coerceAtLeast(1L)
                        }
                    }
                    val createMs = elapsed { create(archive, scanStage) }
                    val engine = diagnostics?.invoke()
                    checkCancelled()
                    check(archive.isFile && archive.length() > 0L) { "$name 未生成归档" }
                    val archiveSize = archive.length()
                    val destination = File(root, "$name-out-$round")
                    destination.deleteRecursively()
                    update("$name：正在解压并校验（$label）")
                    val extractMs = elapsed { extract(archive, destination) }
                    checkCancelled()
                    val verifyMs = elapsed { verifyOutput(destination) }
                    destination.deleteRecursively()
                    val sample = Sample(createMs, extractMs, archiveSize, engine, verifyMs, scanMs, round)
                    if (round == 0) warmupSample = sample else samples += sample
                }
                archive.delete()
                results += Result(name, samples, formatPeakPss.get(), warmupSample)
            }

            fun measureRar(name: String, encoded: String) {
                val formatPeakPss = AtomicLong(Debug.getPss())
                activeFormatPeakPss.set(formatPeakPss)
                val archive = File(root, "$name.rar").apply {
                    writeBytes(Base64.getDecoder().decode(encoded))
                }
                val expected = mapOf("FILE1.TXT" to "file1\r\n", "FILE2.TXT" to "file2\r\n")
                val samples = mutableListOf<Sample>()
                var warmupSample: Sample? = null
                repeat(4) { round ->
                    checkCancelled()
                    val destination = File(root, "$name-out-$round")
                    destination.deleteRecursively()
                    update("$name：正在解压并校验（${if (round == 0) "预热" else "第${round}次"}）")
                    val time = elapsed { RarArchiveExtractor.extract(archive, destination, null) }
                    val verifyMs = elapsed {
                        expected.forEach { (filename, contents) ->
                            check(File(destination, filename).readText() == contents) { "$name 文件校验失败：$filename" }
                        }
                        check(destination.listFiles()?.count { it.isFile } == expected.size) { "$name 文件数量不正确" }
                    }
                    destination.deleteRecursively()
                    val sample = Sample(null, time, archive.length(), verifyMs = verifyMs, round = round)
                    if (round == 0) warmupSample = sample else samples += sample
                }
                archive.delete()
                results += Result(name, samples, formatPeakPss.get(), warmupSample)
            }

            val settings = context.getSharedPreferences("professional_file_manager", Context.MODE_PRIVATE)
            val zipMethodPreference = settings.getString("zip_default_method", "默认 ZIP 压缩方式") ?: "默认 ZIP 压缩方式"
            val zipLevel = when (zipMethodPreference) {
                "存储" -> 0
                "最快" -> 3
                "标准" -> 1
                "最佳" -> 2
                else -> when {
                    settings.contains("compression_level") -> settings.getInt("compression_level", 3)
                    settings.contains("archive_zip_level") -> settings.getInt("archive_zip_level", 3)
                    else -> 3
                }
            }.coerceIn(0, 3)
            val archiveBufferBytes = configuredArchiveBufferSize(context)
            val sevenZipLevel = settings.getInt("sevenz_compression_level", 1).coerceIn(0, 9)
            val sevenZipSolid = settings.getBoolean("sevenz_solid", false)
            val sevenZipThreads = DevicePerformanceProfile.cryptoThreads().coerceAtLeast(1)
            val sevenZipMethod = configuredSevenZCompression(context)

            try {
                checkCancelled()
                measureRoundTrip("ZIP", "zip",
                    { archive, stage -> Zip4jArchiveCreator.createWithProgress(archive, sources, zipLevel, null, null, totalBytes, null, { _, detail -> stage(detail) }, 4, archiveBufferBytes) },
                    { archive, destination -> Zip4jArchiveReader.extract(archive, destination, null) },
                    diagnostics = { "Zip4j compressionLevel=$zipLevel; bufferBytes=$archiveBufferBytes; setting=$zipMethodPreference" })
                var sevenZipEngine = "未记录"
                measureRoundTrip("7Z", "7z",
                    { archive, stage ->
                        sevenZipEngine = SevenZipArchiveCreator.create(
                            sources, archive, null, null, bufferSize = archiveBufferBytes,
                            contentCompression = sevenZipMethod, codecThreads = sevenZipThreads,
                            solidMode = sevenZipSolid, compressionLevel = sevenZipLevel, context = context,
                            onProgress = { phase, _, _, _ -> stage(phase) }
                        ).engine
                    },
                    { archive, destination ->
                        SevenZipArchiveExtractor.extract(archive, destination, null, context = context)
                    },
                    diagnostics = {
                        val threads = NativeSevenZipRunner.effectiveThreadCount(sevenZipThreads)
                        if (sevenZipEngine.startsWith("7zip")) {
                            "engine=$sevenZipEngine; nativeThreads=$threads; dictionaryBytes=${NativeSevenZipRunner.dictionaryBytes(totalBytes, threads, Runtime.getRuntime().maxMemory())}; method=$sevenZipMethod; compressionLevel=$sevenZipLevel; solid=$sevenZipSolid; bufferBytes=$archiveBufferBytes"
                        } else {
                            "engine=$sevenZipEngine; requestedThreads=$sevenZipThreads; actualCodecThreads=1; method=$sevenZipMethod; compressionLevel=$sevenZipLevel; solid=$sevenZipSolid; bufferBytes=$archiveBufferBytes; fallback=Commons Compress"
                        }
                    })
                listOf(
                    Triple("TAR", "tar", "tar"),
                    Triple("TAR.GZ", "tar.gz", "tar.gz"),
                    Triple("TAR.BZ2", "tar.bz2", "tar.bz2"),
                    Triple("TAR.XZ", "tar.xz", "tar.xz")
                ).forEach { (name, extension, format) ->
                    measureRoundTrip(name, extension,
                        { archive, stage -> TarArchiveCreator.create(sources, archive, format, bufferSize = archiveBufferBytes, onProgress = { _, _, entry -> stage(entry) }) },
                        { archive, destination -> TarArchiveExtractor.extract(archive, destination) },
                        diagnostics = {
                            when (format) {
                                "tar.gz" -> "Deflate compressionLevel=BEST_SPEED"
                                "tar.bz2" -> "BZIP2 workers=${ParallelArchiveCodecStreams.workerCount()}; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"
                                "tar.xz" -> "XZ workers=${ParallelArchiveCodecStreams.workerCount()}; memberChunkBytes=${ParallelMemberCompressorOutputStream.DEFAULT_CHUNK_BYTES}"
                                else -> "TAR streaming; no compression codec"
                            }
                        })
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
                appendLine("测试数据：8 个文件，共 ${totalBytes / (1024 * 1024)} MiB；每种支持创建的格式预热 1 次、正式测试 3 次，取中位数")
                appendLine("测试档位上限：4GB；开始前按源文件、归档文件和解压文件预估所需空间。")
                appendLine("准备耗时：测试数据生成（含同步 SHA-256）${datasetGenerationMs} ms；源文件基准哈希随数据写入完成，无额外整文件读取。")
                appendLine("预热计入总测试耗时，但不混入正式成绩；扫描耗时是创建耗时中的独立子项，不重复累加。")
                appendLine("本次实际读取默认设置：ZIP等级=$zipLevel（$zipMethodPreference）；归档缓冲=${archiveBufferBytes} B；7Z方法=$sevenZipMethod、等级=$sevenZipLevel、线程请求=$sevenZipThreads、固体模式=$sevenZipSolid。")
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
                    result.warmup?.let { warm ->
                        appendLine("预热：扫描 ${warm.scanMs?.let { "$it ms" } ?: "未单独暴露，计入创建"}；创建 ${warm.createMs ?: 0L} ms；解压 ${warm.extractMs} ms；校验 ${warm.verifyMs} ms；归档 ${warm.size / 1024} KiB")
                    }
                    result.samples.forEach { sample ->
                        val createRate = sample.createMs?.let { String.format(Locale.ROOT, "%.2f", totalBytes * 1000.0 / it / 1048576.0) } ?: "不适用"
                        val extractRate = if (result.name.startsWith("RAR")) "小样本" else String.format(Locale.ROOT, "%.2f", totalBytes * 1000.0 / sample.extractMs / 1048576.0)
                        appendLine("第${sample.round}次：扫描 ${sample.scanMs?.let { "$it ms" } ?: "未单独暴露，计入创建"}；创建 ${sample.createMs ?: 0L} ms（$createRate MiB/s）；解压 ${sample.extractMs} ms（$extractRate MiB/s）；校验 ${sample.verifyMs} ms；归档 ${sample.size / 1024} KiB")
                    }
                    if (!result.name.startsWith("RAR")) {
                        if (result.samples.mapNotNull { it.createMs }.sorted()[1] > 0L && totalBytes * 1000.0 / result.samples.mapNotNull { it.createMs }.sorted()[1] / 1048576.0 < 20.0) appendLine("异常提示：创建速度低于 20 MiB/s，建议检查压缩参数、CPU负载和存储写入。")
                        if (totalBytes * 1000.0 / extraction / 1048576.0 < 50.0) appendLine("异常提示：解压速度低于 50 MiB/s，建议检查解码线程、存储读取和温度。")
                    }
                    if (result.samples.any { it.scanMs == null }) appendLine("扫描诊断：该格式尚未提供独立扫描结束标记，扫描时间包含在创建耗时内。")
                    appendLine("该格式峰值内存采样：${result.peakPssKb} KiB")
                    result.samples.first().engine?.let { appendLine("实际执行参数：$it") }
                }
                appendLine()
                appendLine("进程峰值内存采样：${peakPss.get()} KiB")
                appendLine("总测试耗时（含预热、扫描、压缩、解压、校验和准备）：${((System.nanoTime() - overallStartedAt) / 1_000_000L)} ms")
                appendLine("说明：温度、电量、可用空间和后台负载会影响结果。请在相近条件下重复测试比较。")
                appendLine("RAR 当前仅支持解压，故只做 RAR4/RAR5 解压兼容性验证。")
            }.also { File(context.filesDir, "archive-speed-benchmark.txt").writeText(it) }
        } finally {
            root.deleteRecursively()
        }
    }
}
