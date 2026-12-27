package com.example.videostego.archive

import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveSpeedBenchmarkDeviceTest {
    private data class Sample(val createMs: Long, val extractMs: Long, val archiveBytes: Long)
    private data class Result(val format: String, val samples: List<Sample>, val peakPssKb: Long)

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

    private fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun createDataset(root: File): Pair<List<File>, Map<String, String>> {
        val files = (0 until 8).map { fileIndex ->
            File(root, "speed-data-$fileIndex.bin").also { file ->
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var offset = 0
                    repeat(8) {
                        for (i in buffer.indices) {
                            val position = offset + i
                            buffer[i] = if (position % 4096 < 3072) {
                                ((position / 17 + fileIndex * 11) % 31).toByte()
                            } else {
                                ((position * 73 + position / 101 + fileIndex * 29 + (position ushr 7)) and 0xff).toByte()
                            }
                        }
                        output.write(buffer)
                        offset += buffer.size
                    }
                }
            }
        }
        return files to files.associate { it.name to sha256(it) }
    }

    @Test
    fun measuresZipAndArm64Native7zCreateExtractSpeedOnThisDevice() {
        assumeTrue("Requires an ARM64 Android device", Build.SUPPORTED_ABIS.contains("arm64-v8a"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("ARM64 native 7-Zip library is missing", NativeSevenZipBridge.isAvailable(context))
        val root = File(context.cacheDir, "archive-speed-${System.nanoTime()}").apply { mkdirs() }
        try {
            val (sources, expectedHashes) = createDataset(root)
            val inputBytes = sources.sumOf { it.length() }
            val results = mutableListOf<Result>()

            fun benchmark(format: String, archive: File, create: () -> Unit, extract: (File) -> Unit) {
                val peakPss = java.util.concurrent.atomic.AtomicLong(Debug.getPss())
                val sampling = AtomicBoolean(true)
                val sampler = Thread({
                    while (sampling.get()) {
                        runCatching { peakPss.updateAndGet { maxOf(it, Debug.getPss()) } }
                        try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    }
                }, "archive-speed-memory-sampler")
                val samples = mutableListOf<Sample>()
                fun oneRun(label: String): Sample {
                    if (archive.exists()) assertTrue("Cannot remove old benchmark archive", archive.delete())
                    val createStart = System.nanoTime()
                    create()
                    val createMs = ((System.nanoTime() - createStart) / 1_000_000L).coerceAtLeast(1L)
                    assertTrue("$format did not create an archive", archive.isFile && archive.length() > 0L)
                    val archiveBytes = archive.length()
                    val destination = File(root, "$format-$label")
                    if (destination.exists()) assertTrue("Cannot clear old extraction", destination.deleteRecursively())
                    val extractStart = System.nanoTime()
                    extract(destination)
                    val extractMs = ((System.nanoTime() - extractStart) / 1_000_000L).coerceAtLeast(1L)
                    expectedHashes.forEach { (name, hash) ->
                        val output = File(destination, name)
                        assertTrue("$format missing extracted file $name", output.isFile)
                        assertEquals("$format data mismatch for $name", hash, sha256(output))
                    }
                    assertEquals("Unexpected extracted file count for $format", expectedHashes.size, destination.listFiles()?.count { it.isFile } ?: 0)
                    assertTrue(destination.deleteRecursively())
                    return Sample(createMs, extractMs, archiveBytes)
                }
                sampler.start()
                try {
                    oneRun("warmup")
                    repeat(3) { samples += oneRun("run-$it") }
                } finally {
                    sampling.set(false)
                    sampler.interrupt()
                    sampler.join(2_000L)
                    assertTrue("Memory sampler did not stop", !sampler.isAlive)
                }
                results += Result(format, samples.toList(), peakPss.get())
                archive.delete()
            }

            val zip = File(root, "benchmark.zip")
            benchmark("ZIP", zip, {
                Zip4jArchiveCreator.create(zip, sources, 1, null)
            }) { destination ->
                Zip4jArchiveReader.extract(zip, destination, null)
            }

            val sevenZip = File(root, "benchmark.7z")
            benchmark("7Z-native-ARM64", sevenZip, {
                NativeSevenZipRunner.create(context, sources, sevenZip, inputBytes, 2, false, 1, { false }, { _, _, _, _ -> })
            }) { destination ->
                NativeSevenZipRunner.extract(context, sevenZip, destination, inputBytes, sources.size, 2, { false }, { _, _, _ -> })
            }

            val report = buildString {
                appendLine("Archive speed benchmark (real Android device)")
                appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}; android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("abis=${Build.SUPPORTED_ABIS.joinToString()}; processors=${Runtime.getRuntime().availableProcessors()}")
                appendLine("datasetFiles=${sources.size}; inputBytes=$inputBytes; warmup=1; measuredRuns=3")
                results.forEach { result ->
                    val createMedian = median(result.samples.map { it.createMs })
                    val extractMedian = median(result.samples.map { it.extractMs })
                    val createRate = inputBytes * 1000.0 / createMedian / (1024.0 * 1024.0)
                    val extractRate = inputBytes * 1000.0 / extractMedian / (1024.0 * 1024.0)
                    appendLine("${result.format}: createMedianMs=$createMedian; createMiBPerSec=${"%.2f".format(createRate)}; extractMedianMs=$extractMedian; extractMiBPerSec=${"%.2f".format(extractRate)}; archiveBytesMedian=${median(result.samples.map { it.archiveBytes })}; peakProcessPssSampledKb=${result.peakPssKb}; rawSamples=${result.samples}")
                }
                appendLine("note=Throughput uses original input bytes; PSS is sampled process memory, not a guaranteed absolute peak; results depend on thermal state, free storage, battery and background load.")
            }
            val output = File(context.getExternalFilesDir(null) ?: context.filesDir, "archive-speed-benchmark.txt")
            output.writeText(report)
            Log.i("ArchiveSpeedBenchmark", report)
            assertTrue("Benchmark report was not written", output.isFile && output.length() > 0L)
        } finally {
            root.deleteRecursively()
        }
    }
}
